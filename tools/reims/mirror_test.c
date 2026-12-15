#define _POSIX_C_SOURCE 200809L
#include "mirror.h"
#ifdef NDEBUG
#undef NDEBUG
#endif
#include <assert.h>
#include <stdio.h>
#include <sys/socket.h>

static void
roundtrip(int pair[2], struct HkMirror *sender, struct HkMirror *receiver, uint64_t producer)
{
	assert(hk_send_changes(pair[0], sender, producer));
	assert(hk_receive_changes(pair[1], receiver));
}

static void
rejected(struct HkMirror *mirror, uint64_t offset, uint32_t length, uint32_t publish)
{
	FILE *stream = tmpfile();
	assert(stream);
	int fd = fileno(stream);
	struct HkMirrorRange invalid = {offset, length, publish};
	uint8_t payload[HK_REIMS_PAGE + 64 + sizeof(invalid)] = {0};
	assert(length <= HK_REIMS_PAGE + 64);
	assert(hk_transfer(fd, &invalid, sizeof(invalid), 1));
	if (length) assert(hk_transfer(fd, payload, length + sizeof(invalid), 1));
	assert(lseek(fd, 0, SEEK_SET) == 0);
	assert(!hk_receive_changes(fd, mirror));
	fclose(stream);
}

int
main(void)
{
	const uint64_t base = HK_REIMS_FIRST_BLOCK;
	const size_t span = HK_REIMS_PAGE * 2;
	struct HkMirror a = {.limit = base + span}, b = {.limit = base + span};
	uint8_t *x = malloc(span), *y = malloc(span);
	assert(x && y);
	assert(!hk_add(&a, base - HK_REIMS_PAGE, span, x));
	assert(!hk_add(&a, base, span + 1, x));
	assert(!hk_add(&a, base + 64, HK_REIMS_PAGE, x));
	assert(!hk_add(&a, UINT64_MAX - HK_REIMS_PAGE + 1, span, x));
	assert(hk_add(&a, base, span, x));
	assert(hk_add(&b, base, span, y));
	assert(!hk_add(&a, base + HK_REIMS_PAGE, HK_REIMS_PAGE, x));
	assert(!hk_find(&a, base + span - 1, 2));
	assert(!hk_find(&a, UINT64_MAX, 64));

	int pair[2];
	assert(!socketpair(AF_UNIX, SOCK_STREAM, 0, pair));
	x[1] = 19;
	x[67] = 3;
	x[HK_REIMS_PAGE - 1] = 5;
	x[HK_REIMS_PAGE] = 7;
	x[span - 1] = 23;
	roundtrip(pair, &a, &b, base + 64);
	assert(!memcmp(x, y, span));
	y[HK_REIMS_PAGE + 56] = 9;
	y[span - 1] = 43;
	roundtrip(pair, &b, &a, base + HK_REIMS_PAGE);
	assert(!memcmp(x, y, span));
	y[512] = 88;
	roundtrip(pair, &a, &b, 0);
	assert(y[512] == 88);
	roundtrip(pair, &b, &a, 0);
	assert(x[512] == 88);
	rejected(&a, base + span, 64, 0);
	rejected(&a, base, 128, 1);
	rejected(&a, base, 64, 2);
	rejected(&a, base + 1, 64, 0);
	rejected(&a, base, HK_REIMS_PAGE + 64, 0);
	struct HkMirrorRange shortData = {base, 64, 0};
	assert(hk_transfer(pair[0], &shortData, sizeof(shortData), 1));
	assert(!shutdown(pair[0], SHUT_WR));
	assert(!hk_receive_changes(pair[1], &a));
	hk_drop(&a, hk_find(&a, base, span));
	assert(!hk_find(&a, base, 1));
	rejected(&a, base, 64, 0);
	assert(hk_add(&a, base, span, x));
	assert(x[1] == 0 && x[span - 1] == 0);
	hk_drop(&a, hk_find(&a, base, span));
	hk_drop(&b, hk_find(&b, base, span));
	assert(!a.mapped && !b.mapped);
	close(pair[0]);
	close(pair[1]);
	free(x);
	free(y);
	puts("Reims mirror checks passed");
	return 0;
}
