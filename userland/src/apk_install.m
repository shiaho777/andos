#import <Foundation/Foundation.h>
#include <arpa/inet.h>
#include <dlfcn.h>
#include <fcntl.h>
#include <sys/mount.h>
#include <sys/stat.h>
#include <unistd.h>

#define INBOX "/private/var/tmp/hakios-ipa"
#define ARCHIVE INBOX "/package.ipa"

@interface LSApplicationWorkspace : NSObject
+ (instancetype)defaultWorkspace;
- (BOOL)installApplication:(NSURL *)url withOptions:(NSDictionary *)options error:(NSError **)error;
- (BOOL)uninstallApplication:(NSString *)identifier withOptions:(NSDictionary *)options;
- (BOOL)openApplicationWithBundleID:(NSString *)identifier;
@end

@interface LSApplicationProxy : NSObject
+ (instancetype)applicationProxyForIdentifier:(NSString *)identifier;
- (NSString *)bundleIdentifier;
- (NSURL *)bundleURL;
- (BOOL)isInstalled;
@end

enum Result { Installed = 1, Storage, Unavailable, Rejected, Signature, Unconfirmed, Protected, Removed, Changed, OpenRequested };

static BOOL
user_app(LSApplicationProxy *app, NSString *identifier)
{
	NSString *path = app.bundleURL.path.stringByResolvingSymlinksInPath;
	return app.isInstalled && [app.bundleIdentifier isEqualToString:identifier] &&
	    ([path hasPrefix:@"/private/var/containers/Bundle/Application/"] ||
	     [path hasPrefix:@"/var/containers/Bundle/Application/"]) &&
	    [[NSFileManager defaultManager] fileExistsAtPath:[path stringByAppendingPathComponent:@"Info.plist"]];
}

static enum Result
saved_action(LSApplicationWorkspace *ws, Class proxy, NSString *identifier, NSString *container, BOOL opening)
{
	if (![[NSUUID alloc] initWithUUIDString:container]) return Changed;
	LSApplicationProxy *app = [proxy applicationProxyForIdentifier:identifier];
	if (!user_app(app, identifier)) return Changed;
	NSString *path = app.bundleURL.path.stringByResolvingSymlinksInPath;
	if (![path.stringByDeletingLastPathComponent.lastPathComponent isEqualToString:container]) return Changed;
	if (opening) {
		if (![ws respondsToSelector:@selector(openApplicationWithBundleID:)]) return Unavailable;
		return [ws openApplicationWithBundleID:identifier] ? OpenRequested : Rejected;
	}
	if (![ws respondsToSelector:@selector(uninstallApplication:withOptions:)]) return Unavailable;
	if (![ws uninstallApplication:identifier withOptions:@{}]) return Rejected;
	for (int i = 0; i < 20; i++) {
		LSApplicationProxy *current = [proxy applicationProxyForIdentifier:identifier];
		if (!current.isInstalled && ![[NSFileManager defaultManager] fileExistsAtPath:path]) return Removed;
		usleep(250000);
	}
	return Unconfirmed;
}

static enum Result
apply(NSString *identifier, NSString *container, BOOL opening, uint64_t expanded, int32_t *code)
{
	if ([identifier.lowercaseString hasPrefix:@"com.apple."]) return Protected;
	if (!dlopen("/System/Library/Frameworks/CoreServices.framework/CoreServices", RTLD_LAZY)) return Unavailable;
	Class proxy = NSClassFromString(@"LSApplicationProxy");
	Class workspace = NSClassFromString(@"LSApplicationWorkspace");
	if (![proxy respondsToSelector:@selector(applicationProxyForIdentifier:)] ||
	    ![workspace respondsToSelector:@selector(defaultWorkspace)]) return Unavailable;
	LSApplicationWorkspace *ws = [workspace defaultWorkspace];
	if (container) return saved_action(ws, proxy, identifier, container, opening);
	if (![ws respondsToSelector:@selector(installApplication:withOptions:error:)]) return Unavailable;
	struct statfs fs;
	struct stat st;
	if (lstat(ARCHIVE, &st) || !S_ISREG(st.st_mode) || st.st_uid != 0) return Unavailable;
	if (expanded == 0 || expanded > (2ULL << 30) || statfs(INBOX, &fs) ||
	    (uint64_t)fs.f_bavail * fs.f_bsize < expanded + st.st_size + (64ULL << 20)) return Storage;
	LSApplicationProxy *old = [proxy applicationProxyForIdentifier:identifier];
	if (old.isInstalled && !user_app(old, identifier)) return Protected;
	NSError *error = nil;
	NSURL *url = [NSURL fileURLWithPath:@ARCHIVE];
	if (![ws installApplication:url withOptions:@{@"CFBundleIdentifier":identifier} error:&error]) {
		*code = (int32_t)error.code;
		printf("apk-install: rejected domain=%s code=%d\n", error.domain.UTF8String ?: "unknown", *code);
		if ([error.userInfo[@"LegacyErrorString"] isEqual:@"ApplicationVerificationFailed"] ||
		    ([error.domain isEqual:@"MIInstallerErrorDomain"] && error.code == 13)) return Signature;
		return Rejected;
	}
	for (int i = 0; i < 20; i++) {
		if (user_app([proxy applicationProxyForIdentifier:identifier], identifier)) return Installed;
		usleep(250000);
	}
	return Unconfirmed;
}

int
main(void)
{
	struct stat st;
	int disk = open("/dev/rrvblk1", O_RDWR);
	if (disk < 0) return 1;
	uint8_t header[512], reply[512] = {0};
	if (pread(disk, header, sizeof(header), 1536) != sizeof(header)) {
		close(disk);
		return 0;
	}
	header[304] = 0;
	if (!memcmp(header, "HKICHECK", 8)) {
		close(disk);
		@autoreleasepool {
			NSString *identifier = [NSString stringWithUTF8String:(char *)header + 104];
			if (!identifier.length || !dlopen("/System/Library/Frameworks/CoreServices.framework/CoreServices", RTLD_LAZY)) return 1;
			Class proxy = NSClassFromString(@"LSApplicationProxy");
			for (int i = 0; i < 90; i++) {
				if (user_app([proxy applicationProxyForIdentifier:identifier], identifier)) {
					printf("apk-install: restored %s\n", identifier.UTF8String);
					return 0;
				}
				sleep(1);
			}
			return 1;
		}
	}
	BOOL opening = !memcmp(header, "HKOPEN01", 8);
	BOOL saved = opening || !memcmp(header, "HKREMOVE", 8);
	if (!saved && (memcmp(header, "HKIPA001", 8) || memcmp(header + 88, "INST", 4) ||
	    lstat(INBOX, &st) || !S_ISDIR(st.st_mode) || st.st_uid || (st.st_mode & 077))) {
		close(disk);
		return 0;
	}
	if (opening && !header[8]) {
		uint8_t current[512];
		for (int i = 0; i < 3600 && !header[8]; i++) {
			usleep(250000);
			if (pread(disk, current, sizeof(current), 1536) != sizeof(current) ||
			    memcmp(header, current, 8) || memcmp(header + 9, current + 9, 503)) break;
			header[8] = current[8];
		}
	}
	if (opening && header[8] != 1) {
		close(disk);
		return 1;
	}
	@autoreleasepool {
		uint64_t expanded;
		memcpy(&expanded, header + 96, sizeof(expanded));
		NSString *identifier = [NSString stringWithUTF8String:(char *)header + 104];
		enum Result result = Unavailable;
		int32_t code = 0;
		header[356] = 0;
		NSString *container = saved ? [NSString stringWithUTF8String:(char *)header + 320] : nil;
		@try {
			if (identifier.length && (!saved || container.length == 36))
				result = apply(identifier, container, opening, __builtin_bswap64(expanded), &code);
		} @catch (NSException *exception) {
			printf("apk-install: exception %s\n", exception.name.UTF8String);
		}
		if (!saved) {
			unlink(ARCHIVE);
			rmdir(INBOX);
		}
		memcpy(reply, "HKIRES01", 8);
		reply[8] = result;
		uint32_t number = htonl((uint32_t)code);
		memcpy(reply + 12, &number, sizeof(number));
		memcpy(reply + 16, header + 24, 32);
		const char *status = result == Installed ? "registered" : result == Removed ? "removed" :
		    result == OpenRequested ? "open-requested" : "failed";
		printf("apk-install: %s %s result=%d\n", status, identifier.UTF8String ?: "unknown", result);
		if (pwrite(disk, reply, sizeof(reply), 2048) != sizeof(reply)) {
			printf("apk-install: reply failed\n");
			close(disk);
			return 1;
		}
	}
	close(disk);
	return 0;
}
