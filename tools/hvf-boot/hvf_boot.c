/*
 * Run xnuloader/bootstub under Hypervisor.framework.
 *
 * This is the Linux boot protocol crosvm uses (image at 0x80080000, x0 = FDT,
 * MMU off), on the Mac's own ARM cores. The Android emulator that is running
 * here has no /dev/kvm, so it cannot host this guest.
 *
 * The stub writes xnuloader/bootstub/mailbox.h and then executes HVC #0.
 */
#include <Hypervisor/Hypervisor.h>
#include <libkern/OSCacheControl.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>

#include "../../xnuloader/bootstub/mailbox.h"
#include "../../xnuloader/bootstub/hkgpu.h"

#define GUEST_RAM_PA   0x80000000ULL
#define GUEST_RAM_SIZE (64u * 1024u * 1024u)
#define IMAGE_PA       0x80080000ULL
#define FDT_PA         0x82000000ULL
#define PAGE           16384u

enum {
	FDT_BEGIN_NODE = 1,
	FDT_END_NODE = 2,
	FDT_PROP = 3,
	FDT_END = 9
};

static void
die(const char *what, hv_return_t err)
{
	fprintf(stderr, "%s: %d\n", what, (int)err);
	exit(1);
}

static void
put_be32(unsigned char *p, unsigned int v)
{
	p[0] = (unsigned char)(v >> 24);
	p[1] = (unsigned char)(v >> 16);
	p[2] = (unsigned char)(v >> 8);
	p[3] = (unsigned char)v;
}

static void
put_be64(unsigned char *p, unsigned long v)
{
	put_be32(p, (unsigned int)(v >> 32));
	put_be32(p + 4, (unsigned int)v);
}

static unsigned int
align4(unsigned int n)
{
	return (n + 3u) & ~3u;
}

/* One memory node whose reg is the guest RAM window. #address-cells = 2. */
static unsigned int
build_fdt(unsigned char *out, unsigned int cap)
{
	unsigned char strings[64];
	unsigned char body[256];
	unsigned int soff = 0;
	unsigned int boff = 0;
	unsigned int name_reg;
	unsigned int totalsize;
	unsigned int off_strings;
	unsigned int off_struct = 40 + 16; /* header + empty mem_rsvmap */

	memset(strings, 0, sizeof(strings));
	memset(body, 0, sizeof(body));
	name_reg = soff;
	memcpy(strings + soff, "reg", 4);
	soff += 4;

	put_be32(body + boff, FDT_BEGIN_NODE);
	boff += 4;                          /* root name is empty, already zero */
	boff += 4;

	put_be32(body + boff, FDT_BEGIN_NODE);
	boff += 4;
	memcpy(body + boff, "memory", 7);
	boff += align4(7);

	put_be32(body + boff, FDT_PROP);
	boff += 4;
	put_be32(body + boff, 16);
	put_be32(body + boff + 4, name_reg);
	boff += 8;
	put_be64(body + boff, GUEST_RAM_PA);
	put_be64(body + boff + 8, GUEST_RAM_SIZE);
	boff += 16;

	put_be32(body + boff, FDT_END_NODE);
	boff += 4;
	put_be32(body + boff, FDT_END_NODE);
	boff += 4;
	put_be32(body + boff, FDT_END);
	boff += 4;

	off_strings = off_struct + boff;
	totalsize = off_strings + soff;
	if (totalsize > cap) {
		fprintf(stderr, "fdt does not fit\n");
		exit(1);
	}
	memset(out, 0, cap);
	put_be32(out + 0, 0xd00dfeedu);
	put_be32(out + 4, totalsize);
	put_be32(out + 8, off_struct);
	put_be32(out + 12, off_strings);
	put_be32(out + 16, 40);             /* mem_rsvmap */
	put_be32(out + 20, 17);
	put_be32(out + 24, 16);
	put_be32(out + 32, soff);
	put_be32(out + 36, boff);
	memcpy(out + off_struct, body, boff);
	memcpy(out + off_strings, strings, soff);
	return totalsize;
}

static int
load_file(const char *path, unsigned char *dst, unsigned int cap, unsigned int *out_len)
{
	FILE *f = fopen(path, "rb");
	long n;

	if (!f) {
		perror(path);
		return -1;
	}
	if (fseek(f, 0, SEEK_END) != 0) {
		fclose(f);
		return -1;
	}
	n = ftell(f);
	rewind(f);
	if (n < 64 || (unsigned long)n > cap) {
		fprintf(stderr, "%s: unexpected size %ld\n", path, n);
		fclose(f);
		return -1;
	}
	if (fread(dst, 1, (size_t)n, f) != (size_t)n) {
		fclose(f);
		return -1;
	}
	fclose(f);
	*out_len = (unsigned int)n;
	return 0;
}

static unsigned int
ec_of(unsigned long esr)
{
	return (unsigned int)((esr >> 26) & 0x3f);
}

int
main(int argc, char **argv)
{
	const char *image = argc > 1 ? argv[1] : "/tmp/hakios-bootstub/bootstub.bin";
	void *ram = NULL;
	hv_vcpu_t vcpu = 0;
	hv_vcpu_exit_t *exitp = NULL;
	hv_return_t err;
	unsigned char *image_dst;
	unsigned int image_len = 0;
	unsigned int steps;
	struct bootstub_mailbox *box;

	if (posix_memalign(&ram, PAGE, GUEST_RAM_SIZE) != 0) {
		perror("posix_memalign");
		return 1;
	}
	memset(ram, 0, GUEST_RAM_SIZE);
	image_dst = (unsigned char *)ram + (IMAGE_PA - GUEST_RAM_PA);
	if (load_file(image, image_dst, GUEST_RAM_SIZE - (unsigned int)(IMAGE_PA - GUEST_RAM_PA),
		&image_len) != 0) {
		return 1;
	}
	/* A branch is the first instruction: top 6 bits are 000101. */
	if ((image_dst[3] >> 2) != 0x5) {
		fprintf(stderr, "image does not start with an ARM64 branch\n");
		return 1;
	}
	build_fdt((unsigned char *)ram + (FDT_PA - GUEST_RAM_PA), 4096);
	sys_icache_invalidate(ram, GUEST_RAM_SIZE);

	err = hv_vm_create(NULL);
	if (err) {
		die("hv_vm_create", err);
	}
	err = hv_vm_map(ram, GUEST_RAM_PA, GUEST_RAM_SIZE,
		HV_MEMORY_READ | HV_MEMORY_WRITE | HV_MEMORY_EXEC);
	if (err) {
		die("hv_vm_map", err);
	}
	err = hv_vcpu_create(&vcpu, &exitp, NULL);
	if (err) {
		die("hv_vcpu_create", err);
	}
	err = hv_vcpu_set_reg(vcpu, HV_REG_PC, IMAGE_PA);
	if (err) {
		die("set pc", err);
	}
	err = hv_vcpu_set_reg(vcpu, HV_REG_X0, FDT_PA);
	if (err) {
		die("set x0", err);
	}
	hv_vcpu_set_reg(vcpu, HV_REG_X1, 0);
	hv_vcpu_set_reg(vcpu, HV_REG_X2, 0);
	hv_vcpu_set_reg(vcpu, HV_REG_X3, 0);
	/* EL1h, DAIF masked. Stage-1 MMU stays off (SCTLR_EL1 = 0). */
	err = hv_vcpu_set_reg(vcpu, HV_REG_CPSR, 0x3c5);
	if (err) {
		die("set cpsr", err);
	}
	err = hv_vcpu_set_sys_reg(vcpu, HV_SYS_REG_SCTLR_EL1, 0);
	if (err) {
		die("set sctlr", err);
	}

	box = (struct bootstub_mailbox *)((unsigned char *)ram +
		(BOOTSTUB_MAILBOX_PA - GUEST_RAM_PA));
	{
		struct hkgpu_ctrl *gpu = (struct hkgpu_ctrl *)((unsigned char *)ram +
			(HKGPU_CTRL_PA - GUEST_RAM_PA));
		unsigned char *gring = (unsigned char *)ram + (HKGPU_RING_PA - GUEST_RAM_PA);
		unsigned char *scan = NULL;
		unsigned width = 0, height = 0, clear = 0;
		int presented = 0;
		int doorbells = 0;

		for (steps = 0; steps < 100000; steps++) {
		unsigned long esr;
		unsigned int ec;

		err = hv_vcpu_run(vcpu);
		if (err) {
			die("hv_vcpu_run", err);
		}
		if (exitp->reason == HV_EXIT_REASON_VTIMER_ACTIVATED) {
			hv_vcpu_set_vtimer_mask(vcpu, 0);
			continue;
		}
		if (exitp->reason != HV_EXIT_REASON_EXCEPTION) {
			fprintf(stderr, "exit reason %u\n", exitp->reason);
			break;
		}
		esr = exitp->exception.syndrome;
		ec = ec_of(esr);
		if (ec == 0x16) { /* HVC from AArch64 */
			uint64_t pc = 0;

			hv_vcpu_get_reg(vcpu, HV_REG_PC, &pc);
			hv_vcpu_set_reg(vcpu, HV_REG_PC, pc + 4);
			if (gpu->doorbell != 0 && gpu->prod != gpu->cons && !presented) {
				unsigned int off = gpu->cons;

				doorbells++;
				while (off + sizeof(struct hkgpu_rec) <= gpu->prod && off < HKGPU_RING_SIZE) {
					struct hkgpu_rec *rec = (struct hkgpu_rec *)(gring + off);
					unsigned char *payload = (unsigned char *)(rec + 1);

					if (rec->op == HKGPU_CREATE_IMAGE && rec->bytes >= sizeof(struct hkgpu_create)) {
						struct hkgpu_create *c = (struct hkgpu_create *)payload;

						width = c->width;
						height = c->height;
						clear = c->clear;
						free(scan);
						scan = malloc((size_t)width * height * 4);
						if (scan) {
							unsigned int n = width * height, i;
							unsigned char px[4] = {
								(unsigned char)clear,
								(unsigned char)(clear >> 8),
								(unsigned char)(clear >> 16),
								(unsigned char)(clear >> 24),
							};

							for (i = 0; i < n; i++) {
								memcpy(scan + i * 4, px, 4);
							}
						}
						gpu->create_seq = rec->seq;
						gpu->create_status = scan ? 0 : 1;
						gpu->create_ipa = 0;
					} else if (rec->op == HKGPU_FRAME_END && scan) {
						struct hkgpu_frame_end *e = (struct hkgpu_frame_end *)payload;
						FILE *ppm = fopen("/tmp/hakios-hvf-boot/frame.ppm", "wb");
						unsigned int i, bad = 0;
						unsigned char px[4] = {
							(unsigned char)clear,
							(unsigned char)(clear >> 8),
							(unsigned char)(clear >> 16),
							(unsigned char)(clear >> 24),
						};

						for (i = 0; i < width * height; i++) {
							if (memcmp(scan + i * 4, px, 4) != 0) {
								bad++;
							}
						}
						if (ppm) {
							fprintf(ppm, "P6\n%u %u\n255\n", width, height);
							for (i = 0; i < width * height; i++) {
								fputc(scan[i * 4 + 2], ppm);
								fputc(scan[i * 4 + 1], ppm);
								fputc(scan[i * 4], ppm);
							}
							fclose(ppm);
						}
						gpu->front_surface = e->surface_id;
						gpu->completed_frame = e->frame_id;
						presented = bad == 0 && doorbells == 1;
						fprintf(stderr, "frame %ux%u color %#x doorbells %d bad-pixels %u\n",
						    width, height, clear, doorbells, bad);
					}
					off += (unsigned int)sizeof(*rec) + rec->bytes;
				}
				gpu->cons = gpu->prod;
			}
			fwrite(box->text, 1, box->length, stdout);
			if (box->magic == BOOTSTUB_MAGIC && box->status == BOOTSTUB_STATUS_HALT &&
			    strstr(box->text, "hakios-bootstub\n") &&
			    strstr(box->text, "halt\n") && presented &&
			    gpu->completed_frame == 1) {
				hv_vcpu_destroy(vcpu);
				hv_vm_destroy();
				free(scan);
				free(ram);
				return 0;
			}
			if (box->status == BOOTSTUB_STATUS_HALT) {
				fprintf(stderr, "hvc at halt without a presented frame (status %u presented %d)\n",
				    box->status, presented);
				free(scan);
				return 1;
			}
			continue;
		}
		fprintf(stderr, "exception ec 0x%x esr 0x%lx far 0x%llx ipa 0x%llx status %u\n",
			ec, esr, (unsigned long long)exitp->exception.virtual_address,
			(unsigned long long)exitp->exception.physical_address, box->status);
		if (box->length) {
			fwrite(box->text, 1, box->length, stderr);
		}
		return 1;
	}
	fprintf(stderr, "guest did not yield\n");
	free(scan);
	return 1;
	}
}
