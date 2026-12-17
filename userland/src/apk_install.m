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

static int
batch_reply(int peer, const uint8_t *entry, int32_t status, int32_t code)
{
	uint32_t result[] = { htonl((uint32_t)status), htonl((uint32_t)code) };
	return send_all(peer, (const uint8_t *)result, sizeof(result)) || send_all(peer, entry + 56, 32);
}

static int
install_batch(int peer, int disk, const uint8_t *header)
{
	uint8_t manifest[16][512], digest[CC_SHA256_DIGEST_LENGTH];
	unsigned count = header[10];
	if (count < 2 || count > 16) return 1;
	size_t size = count * sizeof(manifest[0]);
	if (recv(peer, manifest, size, MSG_WAITALL) != (ssize_t)size) return 1;
	CC_SHA256(manifest, (CC_LONG)size, digest);
	if (memcmp(digest, header + 56, sizeof(digest))) return 1;
	unsigned target = count;
	for (unsigned i = 0; i < count; i++) {
		if (!memcmp(manifest[i] + 92, "OPEN", 4)) {
			if (target != count) return 1;
			target = i;
		}
	}
	NSString *openIdentifier = nil;
	NSString *openContainer = nil;
	for (unsigned i = 0; i < count; i++) {
		const uint8_t *entry = manifest[i];
		uint64_t expanded;
		memcpy(&expanded, entry + 96, sizeof(expanded));
		expanded = __builtin_bswap64(expanded);
		if (memcmp(entry, "HKIPA001", 8) || memcmp(entry + 88, "INST", 4) ||
			entry[104] == 0 || entry[304] != 0 || !expanded || expanded > (2ULL << 30)) return 1;
		uint64_t length = ipa_length(entry);
		int file = ipa_begin(length);
		if (file < 0) {
			batch_reply(peer, entry, Storage, 0);
			return 1;
		}
		int failed = batch_reply(peer, entry, 0, 0) || receive_file(peer, file, length, digest) ||
			memcmp(digest, entry + 56, sizeof(digest)) || rename(PART, ARCHIVE);
		close(file);
		if (failed) {
			ipa_discard();
			return 1;
		}
		int32_t code = 0;
		enum Result result = Unavailable;
		@autoreleasepool {
			NSString *identifier = [NSString stringWithUTF8String:(const char *)entry + 104];
			@try {
				NSString *container = nil;
				if (identifier.length) result = apply(identifier, nil, NO, expanded, &code, &container);
				if (i == target && result == Installed) {
					openIdentifier = [identifier copy];
					openContainer = [container copy];
				}
			} @catch (NSException *exception) {
				printf("apk-install: exception %s\n", exception.name.UTF8String);
			}
			printf("apk-install: batch %u/%u %s result=%d\n", i + 1, count, identifier.UTF8String ?: "unknown", result);
		}
		ipa_discard();
		if (batch_reply(peer, entry, result, code) || result != Installed) return 1;
	}
	if (target < count) {
		int32_t code = 0;
		enum Result result = Installed;
		@autoreleasepool {
			@try {
				if (openIdentifier.length && openContainer.length == 36 && desktop_ready(disk, header, 360) &&
				    apply(openIdentifier, openContainer, YES, 0, &code, NULL) == OpenRequested)
					result = InstalledAndOpenRequested;
			} @catch (NSException *exception) {
				printf("apk-install: batch open exception %s\n", exception.name.UTF8String);
			}
			printf("apk-install: batch open %s result=%d\n", openIdentifier.UTF8String ?: "unknown", result);
		}
		batch_reply(peer, manifest[target], result, code);
	}
	return 0;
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
	if (!memcmp(header, "HKIBAT01", 8)) {
		int peer = ipa_connect(header);
		if (peer < 0) {
			close(disk);
			printf("apk-install: batch connection failed\n");
			return 1;
		}
		int failed = install_batch(peer, disk, header);
		close(disk);
		close(peer);
		return failed;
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
