/* virtio-hakios step 3: CREATE_IMAGE carries a clear color, FRAME_END
 * is the only doorbell. This file does not start a guest. */
#include "ring.h"

#include <fcntl.h>
#include <string.h>
#include <unistd.h>

static uint32_t
ru32(const uint8_t *p)
{
	uint32_t v;

	memcpy(&v, p, 4);
	return v;
}

int
hakios_ring_take(const uint8_t *ring, uint32_t prod, uint32_t *clear, uint32_t *frame)
{
	uint32_t cons = 0;
	int saw_end = 0;

	if (ring == NULL || clear == NULL || frame == NULL || prod > HK_RING_BYTES) {
		return 0;
	}
	*clear = 0;
	*frame = 0;
	while (cons + 16u <= prod) {
		uint32_t op = ru32(ring + cons);
		uint32_t bytes = ru32(ring + cons + 4);
		const uint8_t *payload = ring + cons + 16;

		if (bytes > HK_RING_BYTES || cons + 16u + bytes > prod) {
			break;
		}
		if (op == HK_CREATE_IMAGE && bytes >= 24u) {
			*clear = ru32(payload + 20);
		} else if (op == HK_FRAME_END && bytes >= 4u) {
			*frame = ru32(payload);
			saw_end = 1;
		}
		cons += 16u + bytes;
	}
	return saw_end;
}

static void
wu32(uint8_t *p, uint32_t v)
{
	memcpy(p, &v, 4);
}

static void
wu64(uint8_t *p, uint64_t v)
{
	memcpy(p, &v, 8);
}

/* Same bytes xnuloader/bootstub/main.c gpu_frame() stores, then the host
 * side of that doorbell: cons catches prod, completed_frame becomes 1. */
uint32_t
hakios_bootstub_present(uint32_t *frame_out)
{
	uint8_t ctrl[80];
	uint8_t ring[64];
	uint32_t clear = 0;
	uint32_t frame = 0;

	memset(ctrl, 0, sizeof(ctrl));
	memset(ring, 0, sizeof(ring));
	wu32(ctrl + 0, 1);
	wu32(ring + 0, HK_CREATE_IMAGE);
	wu32(ring + 4, 24);
	wu64(ring + 8, 1);
	wu32(ring + 16, 1);
	wu32(ring + 20, 64);
	wu32(ring + 24, 64);
	wu32(ring + 28, 0);
	wu32(ring + 32, 0);
	wu32(ring + 36, HK_BOOT_CLEAR);
	wu32(ring + 40, HK_FRAME_END);
	wu32(ring + 44, 8);
	wu64(ring + 48, 2);
	wu32(ring + 56, 1);
	wu32(ring + 60, 1);
	wu32(ctrl + HK_CTRL_PROD, 64);
	if (!hakios_ring_take(ring, 64, &clear, &frame) || frame != 1u || clear != HK_BOOT_CLEAR) {
		return 0;
	}
	wu32(ctrl + HK_CTRL_CONS, 64);
	wu32(ctrl + HK_CTRL_DONE, frame);
	if (ru32(ctrl + HK_CTRL_DONE) != 1u) {
		return 0;
	}
	if (frame_out != NULL) {
		*frame_out = frame;
	}
	return clear;
}

int
hakios_kvm_open(void)
{
	int fd = open("/dev/kvm", 2 /* O_RDWR */);

	if (fd >= 0) {
		close(fd);
		return 1;
	}
	return 0;
}

#ifdef HAKIOS_RING_TEST
#include <stdio.h>
int
main(void)
{
	uint32_t frame = 0;
	uint32_t clear = hakios_bootstub_present(&frame);

	if (clear != HK_BOOT_CLEAR || frame != 1u) {
		fprintf(stderr, "clear %#x\n", clear);
		return 1;
	}
	return 0;
}
#endif
