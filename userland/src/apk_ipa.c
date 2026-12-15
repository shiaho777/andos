#include <CommonCrypto/CommonDigest.h>
#include <arpa/inet.h>
#include <errno.h>
#include <fcntl.h>
#include <netinet/in.h>
#include <stdint.h>
#include <stdio.h>
#include <string.h>
#include <sys/mount.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/time.h>
#include <unistd.h>

#define INBOX "/private/var/tmp/hakios-ipa"
#define PART INBOX "/transfer.part"
#define ARCHIVE INBOX "/package.ipa"

static int
send_all(int fd, const uint8_t *data, size_t size)
{
	while (size) {
		ssize_t n = write(fd, data, size);
		if (n < 0 && errno == EINTR) continue;
		if (n <= 0) return -1;
		data += n;
		size -= n;
	}
	return 0;
}

static int
receive_file(int peer, int output, uint64_t length, uint8_t *digest)
{
	static uint8_t buffer[65536];
	uint64_t left = length;
	CC_SHA256_CTX ctx;

	while (left) {
		ssize_t n = read(peer, buffer, left < sizeof(buffer) ? (size_t)left : sizeof(buffer));
		if (n < 0 && errno == EINTR) continue;
		if (n <= 0 || send_all(output, buffer, n)) return -1;
		left -= n;
	}
	if (lseek(output, 0, SEEK_SET) != 0) return -1;
	CC_SHA256_Init(&ctx);
	left = length;
	while (left) {
		ssize_t n = read(output, buffer, left < sizeof(buffer) ? (size_t)left : sizeof(buffer));
		if (n < 0 && errno == EINTR) continue;
		if (n <= 0) return -1;
		CC_SHA256_Update(&ctx, buffer, (CC_LONG)n);
		left -= n;
	}
	CC_SHA256_Final(digest, &ctx);
	return 0;
}

int
main(void)
{
	uint8_t header[512], digest[CC_SHA256_DIGEST_LENGTH];
	uint64_t length;
	uint16_t port;
	struct sockaddr_in host = { .sin_len = sizeof(host), .sin_family = AF_INET };
	struct timeval timeout = { .tv_sec = 30 };
	struct statfs fs;
	int peer = -1, file = -1, one = 1;
	const char *stage = "request";
	int disk = open("/dev/rrvblk1", O_RDONLY);
	if (disk < 0) goto fail;
	ssize_t n = pread(disk, header, sizeof(header), 1536);
	close(disk);
	if (n != sizeof(header) || memcmp(header, "HKIPA001", 8)) goto fail;
	memcpy(&port, header + 8, sizeof(port));
	memcpy(&length, header + 16, sizeof(length));
	length = __builtin_bswap64(length);
	if (!port || length == 0 || length > (2ULL << 30)) goto fail;
	stage = "storage";
	if (statfs("/private/var/tmp", &fs) != 0 || (uint64_t)fs.f_bavail * fs.f_bsize < length + (64ULL << 20)) goto fail;
	if (mkdir(INBOX, 0700) != 0) goto fail;
	file = open(PART, O_RDWR | O_CREAT | O_EXCL, 0600);
	if (file < 0) goto fail;
	stage = "connect";
	peer = socket(AF_INET, SOCK_STREAM, 0);
	host.sin_port = port;
	host.sin_addr.s_addr = htonl(0x0a000202);
	if (peer < 0 || setsockopt(peer, SOL_SOCKET, SO_NOSIGPIPE, &one, sizeof(one)) ||
	    setsockopt(peer, SOL_SOCKET, SO_RCVTIMEO, &timeout, sizeof(timeout)) ||
	    setsockopt(peer, SOL_SOCKET, SO_SNDTIMEO, &timeout, sizeof(timeout)) ||
	    connect(peer, (struct sockaddr *)&host, sizeof(host)) != 0) goto fail;
	stage = "copy";
	if (send_all(peer, header + 24, 32) || receive_file(peer, file, length, digest)) goto fail;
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
		unlink(PART);
		unlink(ARCHIVE);
		rmdir(INBOX);
	}
	return 1;
}
