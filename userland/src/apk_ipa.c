#include "apk_ipa.h"

int
main(void)
{
	uint8_t header[512], digest[CC_SHA256_DIGEST_LENGTH];
	int peer = -1, file = -1;
	const char *stage = "request";
	int disk = open("/dev/rrvblk1", O_RDONLY);
	if (disk < 0) goto fail;
	ssize_t n = pread(disk, header, sizeof(header), 1536);
	close(disk);
	if (n != sizeof(header) || memcmp(header, "HKIPA001", 8)) goto fail;
	uint64_t length = ipa_length(header);
	stage = "storage";
	file = ipa_begin(length);
	if (file < 0) goto fail;
	stage = "connect";
	peer = ipa_connect(header);
	if (peer < 0) goto fail;
	stage = "copy";
	if (receive_file(peer, file, length, digest)) goto fail;
	stage = "digest";
	if (memcmp(digest, header + 56, sizeof(digest))) goto fail;
	stage = "commit";
	if (rename(PART, ARCHIVE) != 0 || send_all(peer, digest, sizeof(digest))) goto fail;
	close(file);
	close(peer);
	char hex[65];
	for (int i = 0; i < 32; i++) snprintf(hex + i * 2, 3, "%02x", digest[i]);
	printf("apk-ipa: received %llu bytes sha256=%s\n", (unsigned long long)length, hex);
	return 0;

fail:
	printf("apk-ipa: failed %s (errno %d)\n", stage, errno);
	if (peer >= 0) close(peer);
	if (file >= 0) {
		close(file);
		ipa_discard();
	}
	return 1;
}
