#import "apk_install.h"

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
