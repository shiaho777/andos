#pragma once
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

static inline int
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

static inline int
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

static inline int
ipa_connect(const uint8_t *header)
{
	int one = 1;
	struct sockaddr_in host = { .sin_len = sizeof(host), .sin_family = AF_INET };
	struct timeval timeout = { .tv_sec = 30 };
	memcpy(&host.sin_port, header + 8, sizeof(host.sin_port));
	if (!host.sin_port) return -1;
	host.sin_addr.s_addr = htonl(0x0a000202);
	int peer = socket(AF_INET, SOCK_STREAM, 0);
	if (peer < 0) return -1;
	if (setsockopt(peer, SOL_SOCKET, SO_NOSIGPIPE, &one, sizeof(one)) ||
		setsockopt(peer, SOL_SOCKET, SO_RCVTIMEO, &timeout, sizeof(timeout)) ||
		setsockopt(peer, SOL_SOCKET, SO_SNDTIMEO, &timeout, sizeof(timeout)) ||
		connect(peer, (struct sockaddr *)&host, sizeof(host)) != 0 ||
		send_all(peer, header + 24, 32)) {
		close(peer);
		return -1;
	}
	return peer;
}

static inline uint64_t
ipa_length(const uint8_t *header)
{
	uint64_t value;
	memcpy(&value, header + 16, sizeof(value));
	return __builtin_bswap64(value);
}

static inline int
ipa_begin(uint64_t length)
{
	struct statfs fs;
	if (length == 0 || length > (2ULL << 30) ||
		statfs("/private/var/tmp", &fs) != 0 || (uint64_t)fs.f_bavail * fs.f_bsize < length + (64ULL << 20) ||
		mkdir(INBOX, 0700) != 0) return -1;
	int file = open(PART, O_RDWR | O_CREAT | O_EXCL, 0600);
	if (file < 0) rmdir(INBOX);
	return file;
}

static inline void
ipa_discard(void)
{
	unlink(PART);
	unlink(ARCHIVE);
	rmdir(INBOX);
}
