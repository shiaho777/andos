/*
 * First instruction of the APK guest after crosvm's Linux boot protocol.
 * It does not start XNU yet. It records what the firmware handed us and
 * yields with an HVC, which is the doorbell a host can see without a UART.
 */
#include "mailbox.h"
#include "hkgpu.h"

static struct bootstub_mailbox *const box =
	(struct bootstub_mailbox *)BOOTSTUB_MAILBOX_PA;

static void
putc(char c)
{
	if (box->length + 1 >= BOOTSTUB_LOG_MAX) {
		return;
	}
	box->text[box->length++] = c;
	box->text[box->length] = 0;
}

static void
puts(const char *s)
{
	while (*s) {
		putc(*s++);
	}
}

static void
puthex(unsigned long v)
{
	static const char digits[] = "0123456789abcdef";
	int i;

	puts("0x");
	for (i = (int)(sizeof(v) * 2 - 1); i >= 0; i--) {
		putc(digits[(v >> (i * 4)) & 0xfu]);
	}
}

static unsigned int
be32(const void *p)
{
	const unsigned char *b = p;

	return ((unsigned int)b[0] << 24) | ((unsigned int)b[1] << 16) |
		((unsigned int)b[2] << 8) | b[3];
}

static unsigned long
be64(const void *p)
{
	const unsigned char *b = p;

	return ((unsigned long)be32(b) << 32) | be32(b + 4);
}

/* token, then a 4-byte-padded name. Returns the address after the name. */
static const unsigned char *
skip_name(const unsigned char *p, const unsigned char *end)
{
	while (p < end && *p++) {
	}
	return (const unsigned char *)(((unsigned long)p + 3u) & ~3ul);
}

static int
name_is(const unsigned char *p, const char *want)
{
	while (*want) {
		if (*p++ != (unsigned char)*want++) {
			return 0;
		}
	}
	return *p == 0 || *p == '@';
}

/* Filled while walking the firmware tree. phys is the window XNU will own. */
static unsigned long ram_base;
static unsigned long ram_size;

static void
read_fdt(unsigned long pa)
{
	const unsigned char *fdt = (const unsigned char *)pa;
	const unsigned char *struct_base;
	const unsigned char *p;
	const unsigned char *end;
	const char *strings;
	unsigned int magic;
	unsigned int totalsize;
	unsigned int off_struct;
	unsigned int off_strings;
	unsigned int size_struct;
	int in_memory = 0;
	int in_virtio = 0;

	if (pa == 0) {
		puts("fdt missing\n");
		return;
	}
	magic = be32(fdt);
	if (magic != 0xd00dfeedu) {
		puts("fdt bad magic ");
		puthex(magic);
		putc('\n');
		return;
	}
	totalsize = be32(fdt + 4);
	off_struct = be32(fdt + 8);
	off_strings = be32(fdt + 12);
	size_struct = be32(fdt + 36);
	if (off_struct > totalsize || off_strings > totalsize ||
	    size_struct > totalsize - off_struct) {
		puts("fdt bad size\n");
		return;
	}
	struct_base = fdt + off_struct;
	p = struct_base;
	end = struct_base + size_struct;
	strings = (const char *)fdt + off_strings;

	puts("fdt ");
	puthex(pa);
	putc('\n');

	while (p + 4 <= end) {
		unsigned int token = be32(p);

		p += 4;
		if (token == 1) {          /* FDT_BEGIN_NODE */
			in_memory = name_is(p, "memory");
			in_virtio = name_is(p, "virtio");
			p = skip_name(p, end);
		} else if (token == 2) {   /* FDT_END_NODE */
			in_memory = 0;
			in_virtio = 0;
		} else if (token == 9) {   /* FDT_END */
			break;
		} else if (token == 3) {   /* FDT_PROP */
			unsigned int len;
			unsigned int nameoff;
			const char *name;

			if (p + 8 > end) {
				break;
			}
			len = be32(p);
			nameoff = be32(p + 4);
			p += 8;
			name = strings + nameoff;
			if (name_is((const unsigned char *)name, "reg") && len >= 16 &&
			    p + 16 <= end) {
				if (in_memory) {
					ram_base = be64(p);
					ram_size = be64(p + 8);
					puts("memory ");
					puthex(ram_base);
					puts(" size ");
					puthex(ram_size);
					putc('\n');
				} else if (in_virtio) {
					puts("virtio ");
					puthex(be64(p));
					putc('\n');
				}
			} else if (in_virtio &&
			    name_is((const unsigned char *)name, "interrupts") &&
			    len >= 8 && p + 8 <= end) {
				/* GIC: type, irq, flags. The kernel probes this SPI. */
				puts("irq ");
				puthex(be32(p + 4));
				putc('\n');
			}
			p += (len + 3u) & ~3u;
		} else if (token == 4) {   /* FDT_NOP */
		} else {
			puts("fdt bad token\n");
			return;
		}
	}
	box->status = BOOTSTUB_STATUS_FDT;
}

static void
host_yield(void)
{
	__asm__ volatile("hvc #0" ::: "memory");
}

static struct hkgpu_ctrl *const gpu = (struct hkgpu_ctrl *)HKGPU_CTRL_PA;
static unsigned char *const ring = (unsigned char *)HKGPU_RING_PA;
static unsigned long rec_seq;

static void
rec_put(unsigned int op, const void *payload, unsigned int bytes)
{
	struct hkgpu_rec *header = (struct hkgpu_rec *)(ring + gpu->prod);
	const unsigned char *src = payload;
	unsigned int i;

	header->op = op;
	header->bytes = bytes;
	header->seq = rec_seq++;
	for (i = 0; i < bytes; i++) {
		((unsigned char *)(header + 1))[i] = src[i];
	}
	gpu->prod += (unsigned int)sizeof(*header) + bytes;
}

/* One scanout, one doorbell. The host fills the pixels; this code never does. */
static void
gpu_frame(void)
{
	struct hkgpu_create create = {
		.surface_id = 1, .width = 64, .height = 64,
		.format = 0, .usage = 0, .clear = 0xFF3366CCu,
	};
	struct hkgpu_frame_end end = { .frame_id = 1, .surface_id = 1 };

	gpu->version = 1;
	gpu->prod = 0;
	gpu->cons = 0;
	gpu->completed_frame = 0;
	rec_put(HKGPU_CREATE_IMAGE, &create, sizeof(create));
	rec_put(HKGPU_FRAME_END, &end, sizeof(end));
	gpu->doorbell = 1;
	host_yield();
	puts("frame ");
	puthex(gpu->completed_frame);
	putc('\n');
}

void
bootstub_main(unsigned long fdt_pa)
{
	box->magic = BOOTSTUB_MAGIC;
	box->status = BOOTSTUB_STATUS_ENTER;
	box->length = 0;
	box->text[0] = 0;

	puts("hakios-bootstub\n");
	read_fdt(fdt_pa);
	if (ram_size != 0) {
		unsigned long phys = ram_base & ~0x1fffffful;
		unsigned long size = ram_size;

		if (size > 0x180000000ul) {
			size = 0x180000000ul;
		}
		puts("phys ");
		puthex(phys);
		puts(" size ");
		puthex(size);
		putc('\n');
	}
	gpu_frame();
	puts("halt\n");
	box->status = BOOTSTUB_STATUS_HALT;
	host_yield();
	for (;;) {
	}
}
