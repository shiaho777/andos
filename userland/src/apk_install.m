#import "apk_install.h"

static BOOL
desktop_ready(int disk, const uint8_t *header, size_t flag)
{
	uint8_t current[512];
	for (int i = 0; i < 3600; i++) {
		if (pread(disk, current, sizeof(current), 1536) != sizeof(current) ||
		    memcmp(header, current, flag) || memcmp(header + flag + 1, current + flag + 1, sizeof(current) - flag - 1))
			return NO;
		if (current[flag]) return current[flag] == 1;
		usleep(250000);
	}
	return NO;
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
	if (opening && !desktop_ready(disk, header, 8)) {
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
		NSString *installedContainer = nil;
		@try {
			if (identifier.length && (!saved || container.length == 36))
				result = apply(identifier, container, opening, __builtin_bswap64(expanded), &code, &installedContainer);
		} @catch (NSException *exception) {
			printf("apk-install: exception %s\n", exception.name.UTF8String);
		}
		if (!saved) {
			unlink(ARCHIVE);
			rmdir(INBOX);
		}
		if (result == Installed && !memcmp(header + 92, "OPEN", 4)) {
			printf("apk-install: registered %s, waiting for desktop\n", identifier.UTF8String);
			@try {
				if (installedContainer.length == 36 && desktop_ready(disk, header, 360) &&
				    apply(identifier, installedContainer, YES, 0, &code, NULL) == OpenRequested)
					result = InstalledAndOpenRequested;
			} @catch (NSException *exception) {
				printf("apk-install: open exception %s\n", exception.name.UTF8String);
			}
		}
		memcpy(reply, "HKIRES01", 8);
		reply[8] = result;
		uint32_t number = htonl((uint32_t)code);
		memcpy(reply + 12, &number, sizeof(number));
		memcpy(reply + 16, header + 24, 32);
		const char *status = result == InstalledAndOpenRequested ? "registered-open-requested" :
		    result == Installed ? "registered" : result == Removed ? "removed" :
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
