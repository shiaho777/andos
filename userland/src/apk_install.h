#pragma once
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

enum Result { Installed = 1, Storage, Unavailable, Rejected, Signature, Unconfirmed, Protected, Removed, Changed, OpenRequested, InstalledAndOpenRequested };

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
apply(NSString *identifier, NSString *container, BOOL opening, uint64_t expanded, int32_t *code, NSString **installedContainer)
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
		LSApplicationProxy *installed = [proxy applicationProxyForIdentifier:identifier];
		if (user_app(installed, identifier)) {
			if (installedContainer)
				*installedContainer = installed.bundleURL.path.stringByResolvingSymlinksInPath.stringByDeletingLastPathComponent.lastPathComponent;
			return Installed;
		}
		usleep(250000);
	}
	return Unconfirmed;
}
