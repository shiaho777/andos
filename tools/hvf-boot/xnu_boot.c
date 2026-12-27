/*
 * Boot the prebuilt XNU and the raw-syscall hello under Hypervisor.framework.
 *
 * The guest image is what xnuloader/loader.c builds for one CPU on the QEMU
 * virt machine: Mach-O segments, a RAM disk, an Apple device tree, boot_args.
 * The host supplies the GICv3, a PL011, and PSCI over HVC. MMU is off at the
 * jump; x0 is the physical address of boot_args.
 *
 *   xnu_boot KERNEL HELLO
 */
#include "../../xnuloader/bootstub/hkgpu.h"
#ifdef ANDOS_HVF_VULKAN
#include "vk_host.h"
#endif
#include <Hypervisor/Hypervisor.h>
#include <fcntl.h>
#include <libkern/OSCacheControl.h>
#include <signal.h>
#include <pthread.h>
#include <sys/socket.h>
#include "../reims/widget_capture.h"
#include "../reims/prism_capture.h"
#include "../reims/luma_frames.h"
#include <stdint.h>
#include <stdio.h>
#include <limits.h>
#include <sys/mman.h>
#include <sys/stat.h>
#include <stdlib.h>
#include <string.h>
#include <sys/time.h>
#include <time.h>
#include <unistd.h>

#define KERNEL_VIRT_BASE  0xFFFFFFF004000000ULL
#define PAGE              16384u
#define PHYS_BASE         0x80000000ULL
#define MEM_SIZE          0x20000000ULL          /* 512 MB, unless the images need more */
#define IOS_MEM_SIZE      0x80000000ULL
#define MEM_SIZE_MAX      0x180000000ULL         /* 6 GB: the kernel's own ceiling */
#define IO_BASE           0x08000000ULL
#define IO_SIZE           0x08000000ULL
#define UART_PA           0x09000000ULL
#define STUB_PA           0x70000000ULL          /* return stub, outside the window */
#define PRAM_PA           0xF3F00000ULL
#define PRAM_SIZE         0x80000u
#define VIRTIO_BUS        0x0a000000ULL          /* where the prebuilt kernel probes */
#define VIRTIO_SLOT       0x200u
#define VIRTIO_BLK_SPI     48u
#define FB_PA             0x60000000ULL
#define FB_WIDTH          1125u
#define FB_HEIGHT         2436u
#define FB_ROW            (FB_WIDTH * 4u)
#define VIRTIO_BLK_F_RO    (1u << 5)
#define NVRAM_SIZE        0x2000u
#define BOOT_LINE         608
#define MH_MAGIC_64       0xFEEDFACFu
#define LC_SEGMENT_64     0x19u
#define LC_UNIXTHREAD     0x5u
#define XNULDRST          0x545352444C554E58ULL
#define PSCI_VERSION      0x84000000u
#define PSCI_CPU_OFF      0x84000002u
#define PSCI_FEATURES     0x8400000Au
#define PSCI_SYSTEM_OFF   0x84000008u
#define PSCI_SYSTEM_RESET 0x84000009u
#define PSCI_CPU_ON       0xC4000003u
#define PSCI_AFFINITY     0xC4000004u
#define PSCI_NOT_SUPPORTED (-1)

struct boot_video {
	uint64_t base, display, row, width, height, depth;
};

struct boot_args {
	uint16_t revision;
	uint16_t version;
	uint64_t virtBase;
	uint64_t physBase;
	uint64_t memSize;
	uint64_t topOfKernelData;
	struct boot_video video;
	uint32_t machineType;
	uint64_t deviceTreeP;
	uint32_t deviceTreeLength;
	char commandLine[BOOT_LINE];
	uint64_t bootFlags;
	uint64_t memSizeActual;
};

struct dt_writer {
	uint8_t *cur;
	uint32_t *counts[8];
	int depth;
};

static uint8_t *ram;
static uint64_t mem_size = MEM_SIZE;
static uint64_t pram_pa = PRAM_PA;
static char uart_log[1 << 22];
static size_t uart_len;
static int saw_gpu_line;
static unsigned post_draws;
static uint8_t *hkgpu_mem;
static unsigned hkgpu_doorbells, hkgpu_frames;
static struct hkgpu_ctrl *apk_probe;
static long apk_host_delay_ms;
static uint64_t apk_offer_at;
static unsigned apk_draws;
static int apk_context, apk_renderer;

static void
offer_apk_queue(void)
{
	struct hkgpu_apk_queue *queue = (void *)((uint8_t *)apk_probe + HKGPU_APK_QUEUE_OFFSET);
	queue->host_generation = 1;
	__atomic_store_n(&apk_probe->features, 0x484b474c, __ATOMIC_RELEASE);
	fprintf(stderr, "[gpu probe] simulated host ready (configured delay %ld ms)\n", apk_host_delay_ms);
}

static int
check_apk_queue(void)
{
	if (!apk_probe->features) {
		if (apk_offer_at && clock_gettime_nsec_np(CLOCK_UPTIME_RAW) >= apk_offer_at) offer_apk_queue();
		return 0;
	}
	struct hkgpu_apk_queue *queue = (void *)((uint8_t *)apk_probe + HKGPU_APK_QUEUE_OFFSET);
	uint64_t published = __atomic_load_n(&apk_probe->doorbell, __ATOMIC_ACQUIRE);
	uint64_t consumed = apk_probe->epoch_host_ns;
	if (published - consumed > HKGPU_APK_QUEUE_SLOTS) return -1;
	while (consumed < published) {
		unsigned slot = consumed % HKGPU_APK_QUEUE_SLOTS;
		uint32_t length = queue->lengths[slot];
		if (!length || length > HKGPU_APK_SLOT_BYTES) return -1;
		const uint8_t *batch = (uint8_t *)apk_probe + (HKGPU_GL_RING_PA - HKGPU_GL_CTRL_PA) + slot * HKGPU_APK_SLOT_BYTES;
		for (uint32_t offset = 0; offset < length;) {
			const struct hkgpu_rec *record = (const void *)(batch + offset);
			if (length - offset < sizeof(*record) || record->bytes % 16 || record->bytes > length - offset - sizeof(*record)) return -1;
			if (record->op == HKGPU_DRAW || record->op == HKGPU_DRAW_INDEXED) apk_draws++;
			offset += sizeof(*record) + record->bytes;
		}
		__atomic_store_n(&apk_probe->epoch_host_ns, ++consumed, __ATOMIC_RELEASE);
	}
	return 0;
}

#define HKGPU_SURFACES 8
struct hkgpu_scan {
	uint32_t sid, width, height, stride, skip, npages;
	uint64_t *pages;
};
static struct hkgpu_scan hkgpu_scan[HKGPU_SURFACES];
static uint32_t hkgpu_front;
#ifdef ANDOS_HVF_VULKAN
static uint8_t *gl_mem;
static unsigned gl_draws, gl_frames, gl_doorbells, gl_steady, gl_setup, gl_shaders, gl_pipes;
static unsigned gl_spirv_ok, gl_spirv_fail;
#endif
static uint64_t gic_dist, gic_redist, gic_redist_size;
static int timer_masked;

static void
die(const char *what, hv_return_t err)
{
	fprintf(stderr, "%s: %d\n", what, (int)err);
	exit(1);
}

static int reims_fd;
static pthread_t reims_thread;
static int reims_stopping;
static int widgets;
static int player_pending;
static int media_pending;
static int prism_pending;
static int luma_pending;
static uint8_t ring_progress;
static uint8_t *reims_data;
static int reims_waiting[HK_REIMS_SESSIONS + 1];
static struct HkMirror reims_mirrors[HK_REIMS_SESSIONS + 1];

static void
reims_exchange(struct HkReimsMailbox *box, unsigned i)
{
	struct HkMirror *mirror = &reims_mirrors[i];
	struct HkReimsMessage message = box->message;
	message.slot = i;
	uint32_t selector = message.selector;
	uint64_t arg = message.words[0];
	int sync = selector == kReimsDoorbell || selector == kReimsQueueCreate || selector == kReimsSubmit;
	uint64_t producer = selector == kReimsDoorbell ? (arg & ~1ull) : 0;
	if (!hk_transfer(reims_fd, &message, sizeof(message), 1) ||
	    (sync && !hk_send_changes(reims_fd, mirror, producer)) ||
	    !hk_transfer(reims_fd, &message, sizeof(message), 0) || message.selector != selector || message.slot != i)
		die("reims control link", -1);
	if (!message.result && selector == kReimsAlloc) {
		if (message.mapOffset >= mirror->limit ||
		    !hk_add(mirror, message.mapOffset, message.mapSize, reims_data + message.mapOffset))
			die("reims block grant", -1);
	} else if (!message.result && selector == kReimsFree) {
		struct HkMirrorBlock *block = hk_find(mirror, arg, 1);
		if (!block || block->offset != arg) die("reims free", -1);
		hk_drop(mirror, block);
	} else if (!message.result && selector == kReimsDisconnect) {
		for (unsigned j = 0; j < HK_REIMS_MAX_BLOCKS; j++) {
			struct HkMirrorBlock *block = &mirror->blocks[j];
			if (block->live) hk_drop(mirror, block);
		}
	} else if (!message.result && (sync || (selector == kReimsEventPoll && message.words[0]))) {
		if (!hk_receive_batch(reims_fd, mirror, 1)) die("reims readback", -1);
	}
	if (widgets && hk_widget_queue_reply(&message) && !hk_receive_rings(reims_fd, &ring_progress))
		die("reims ring progress", -1);
	if (!message.result && sync) reims_waiting[i] = message.event != 0;
	if (selector == kReimsDisconnect) reims_waiting[i] = 0;
	box->message = message;
}

static void
reims_poll(unsigned i)
{
	struct HkReimsMessage m = {.slot = i, .selector = kReimsEventPoll};
	if (!hk_transfer(reims_fd, &m, sizeof(m), 1) || !hk_transfer(reims_fd, &m, sizeof(m), 0) ||
	    m.selector != kReimsEventPoll || m.slot != i || m.result || m.words[0] > 1 || m.words[1] > 1 ||
	    (m.words[0] && !hk_receive_batch(reims_fd, &reims_mirrors[i], 1))) die("reims completion poll", -1);
	reims_waiting[i] = m.words[1] != 0;
}

static void *
reims_worker(void *memory)
{
	struct HkReimsControl *control = memory;
	for (;;) {
		int idle = 1;
		for (unsigned i = 0; i <= HK_REIMS_SESSIONS; i++) {
			if (__atomic_load_n(&reims_stopping, __ATOMIC_ACQUIRE)) return NULL;
			struct HkReimsMailbox *box = &control->boxes[i];
			uint32_t next = __atomic_load_n(&box->request, __ATOMIC_ACQUIRE);
			if (next == box->reply) {
				if (reims_waiting[i]) reims_poll(i);
				continue;
			}
			if (next != box->reply + 1) die("reims request sequence", -1);
			idle = 0;
			reims_exchange(box, i);
			__atomic_store_n(&box->reply, next, __ATOMIC_RELEASE);
		}
		if (idle) usleep(500);
	}
}

static void
reims_start(const char *value)
{
	char *end;
	long fd = strtol(value, &end, 10);
	if (*end || fd < 3 || fd > INT32_MAX) die("reims fd", -1);
	reims_fd = (int)fd;
	int on = 1;
	struct timeval timeout = {10, 0};
	if (setsockopt(reims_fd, SOL_SOCKET, SO_NOSIGPIPE, &on, sizeof(on)) ||
	    setsockopt(reims_fd, SOL_SOCKET, SO_RCVTIMEO, &timeout, sizeof(timeout)) ||
	    setsockopt(reims_fd, SOL_SOCKET, SO_SNDTIMEO, &timeout, sizeof(timeout))) die("reims socket", -1);
	struct HkReimsControl *box = mmap(NULL, HK_REIMS_SIZE, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANON, -1, 0);
	if (box == MAP_FAILED || recv(reims_fd, &box->hello, sizeof(box->hello), MSG_WAITALL) != sizeof(box->hello) ||
	    box->hello.magic != HK_REIMS_MAGIC || box->hello.version != HK_REIMS_VERSION) die("reims hello", -1);
	hv_return_t err = hv_vm_map(box, HK_REIMS_PA, HK_REIMS_SIZE, HV_MEMORY_READ | HV_MEMORY_WRITE);
	if (err) die("map reims", err);
	uint64_t limit = box->hello.regionSize;
	for (unsigned i = 0; i <= HK_REIMS_SESSIONS; i++) reims_mirrors[i].limit = limit;
	if (limit <= HK_REIMS_FIRST_BLOCK || limit > (1ull << 32) ||
	    (limit & (limit - 1))) die("reims region size", -1);
	reims_data = mmap(NULL, limit, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANON, -1, 0);
	if (reims_data == MAP_FAILED) die("reims region allocation", -1);
	err = hv_vm_map(reims_data, HK_REIMS_DATA_PA, limit, HV_MEMORY_READ | HV_MEMORY_WRITE);
	if (err) die("map reims data", err);
	if (pthread_create(&reims_thread, NULL, reims_worker, box)) die("start reims", -1);
}

static void
write_panel_to(const unsigned char *fb, const char *path, unsigned stride)
{
	FILE *ppm = fopen(path, "wb");
	unsigned int i, n = FB_WIDTH * FB_HEIGHT, changed = 0, color = 0;
	unsigned char *rgb;

	if (!ppm) {
		return;
	}
	rgb = malloc((size_t)n * 3);
	if (!rgb) {
		fclose(ppm);
		return;
	}
	for (i = 0; i < n; i++) {
		const unsigned char *pixel = fb + (i / FB_WIDTH) * stride + (i % FB_WIDTH) * 4;
		unsigned char b = pixel[0], g = pixel[1], r = pixel[2];
		int spread = (r > g ? r - g : g - r) + (g > b ? g - b : b - g);

		if (b != 0x20 || g != 0x20 || r != 0x20) {
			changed++;
		}
		if (spread > 24) {
			color++;
		}
		rgb[i * 3] = r;
		rgb[i * 3 + 1] = g;
		rgb[i * 3 + 2] = b;
	}
	fprintf(ppm, "P6\n%u %u\n255\n", FB_WIDTH, FB_HEIGHT);
	fwrite(rgb, 3, n, ppm);
	fclose(ppm);
	free(rgb);
	fprintf(stderr, "%s %ux%u, %u pixels changed, %u of them colored\n",
	    path, FB_WIDTH, FB_HEIGHT, changed, color);
}

static int
has_color(const unsigned char *fb, unsigned stride)
{
	unsigned colored = 0;
	for (unsigned y = 0; y < FB_HEIGHT; y += 8) {
		for (unsigned x = 0; x < FB_WIDTH; x += 8) {
			const unsigned char *p = fb + y * stride + x * 4;
			if (abs(p[2] - p[1]) + abs(p[1] - p[0]) > 24) colored++;
		}
	}
	return colored > 1500;
}

static int
luma_visible(const unsigned char *fb, unsigned stride)
{
	const unsigned char *sky = fb + 664 * stride + 562 * 4;
	const unsigned char *sun = fb + 998 * stride + 713 * 4;
	return abs(sky[0] - 148) <= 3 && abs(sky[1] - 60) <= 3 && abs(sky[2] - 81) <= 3 &&
	    abs(sun[0] - 175) <= 3 && abs(sun[1] - 239) <= 3 && abs(sun[2] - 255) <= 3;
}

static int
luma_star_visible(const unsigned char *fb, unsigned stride, unsigned frame)
{
	unsigned x = 60 + 3 * lumaStarX(LumaFrames - frame) / 2;
	const unsigned char *star = fb + 753 * stride + x * 4;
	return star[0] == 175 && star[1] == 239 && star[2] == 255;
}

static int
has_widget_content(const unsigned char *fb, unsigned stride)
{
	unsigned sky = 0, weather_text = 0, weekday = 0, date = 0, agenda = 0, agenda_end = 0;
	for (unsigned y = 200; y < 508; y += 4) {
		for (unsigned x = 136; x < 466; x += 4) {
			const unsigned char *p = fb + y * stride + x * 4;
			if (p[0] - p[2] > 55 && p[0] - p[1] > 20) sky++;
			if (y >= 276 && y <= 432 && p[2] > 145 && p[1] > 155 && p[0] > 170) weather_text++;
		}
	}
	if (sky < 4500 || weather_text < 55) return 0;
	for (unsigned y = 168; y < 504; y += 4) {
		for (unsigned x = 632; x < 932; x += 4) {
			const unsigned char *p = fb + y * stride + x * 4;
			if (y < 236 && p[2] > 165 && p[2] - p[1] > 75 && p[2] - p[0] > 55) weekday++;
			if (y >= 236 && y <= 336 && p[0] < 110 && p[1] < 110 && p[2] < 110) date++;
			if (y >= 364 && p[2] >= 90 && p[2] <= 212 && abs(p[2] - p[1]) < 18) {
				agenda++;
				if (x >= 864) agenda_end++;
			}
		}
	}
	return weekday >= 18 && date >= 20 && agenda >= 75 && agenda_end >= 12;
}

static void
write_panel(const unsigned char *fb)
{
	write_panel_to(fb, "/tmp/andos-hvf-boot/panel.ppm", FB_ROW);
}

/* The scanout the guest published: its own surface pages, not the boot framebuffer. */
static void
write_scanout(void)
{
	struct hkgpu_scan *slot = NULL;
	unsigned char *rgb;
	unsigned int i, n, colored = 0;
	FILE *ppm;
	uint32_t y, x;

	for (i = 0; i < HKGPU_SURFACES; i++) {
		if (hkgpu_scan[i].sid == hkgpu_front && hkgpu_scan[i].pages != NULL) {
			slot = &hkgpu_scan[i];
			break;
		}
	}
	if (slot == NULL || slot->width == 0 || slot->height == 0) {
		fprintf(stderr, "andos-gpu: no scanout surface\n");
		return;
	}
	n = slot->width * slot->height;
	rgb = malloc((size_t)n * 3);
	if (!rgb) {
		return;
	}
	memset(rgb, 0, (size_t)n * 3);
	for (y = 0; y < slot->height; y++) {
		for (x = 0; x < slot->width; x++) {
			uint32_t off = slot->skip + y * slot->stride + x * 4;
			uint32_t page = off / 16384u;
			uint32_t poff = off % 16384u;
			uint8_t *src;
			unsigned char b, g, r;

			if (page >= slot->npages) {
				continue;
			}
			if (slot->pages[page] < PHYS_BASE || slot->pages[page] >= PHYS_BASE + mem_size) {
				continue;
			}
			src = ram + (slot->pages[page] - PHYS_BASE) + poff;
			b = src[0];
			g = src[1];
			r = src[2];
			if ((r > g ? r - g : g - r) + (g > b ? g - b : b - g) > 24) {
				colored++;
			}
			rgb[((size_t)y * slot->width + x) * 3] = r;
			rgb[((size_t)y * slot->width + x) * 3 + 1] = g;
			rgb[((size_t)y * slot->width + x) * 3 + 2] = b;
		}
	}
	ppm = fopen("/tmp/andos-hvf-boot/scanout.ppm", "wb");
	if (ppm) {
		fprintf(ppm, "P6\n%u %u\n255\n", slot->width, slot->height);
		fwrite(rgb, 3, n, ppm);
		fclose(ppm);
	}
	free(rgb);
	fprintf(stderr, "andos-gpu: scanout surface %u %ux%u colored %u\n",
	    slot->sid, slot->width, slot->height, colored);
}

static void
on_alarm(int sig)
{
	(void)sig;
	if (widgets) {
		uint8_t rings = __atomic_load_n(&ring_progress, __ATOMIC_ACQUIRE);
		fprintf(stderr, "\n[timeout] ActivityRingsUI readbacks empty=%d filled=%d\n",
		    !!(rings & HK_RING_EMPTY), !!(rings & HK_RING_FILL));
	}
	fprintf(stderr, "\n[timeout] uart bytes %zu\n", uart_len);
	fwrite(uart_log, 1, uart_len, stderr);
	_exit(2);
}

static uint64_t
mrs_cntfrq(void)
{
	uint64_t v;

	__asm__ volatile("mrs %0, cntfrq_el0" : "=r"(v));
	return v;
}

static uint64_t
mrs_cntvct(void)
{
	uint64_t v;

	__asm__ volatile("mrs %0, cntvct_el0" : "=r"(v));
	return v;
}

static void *
guest(uint64_t pa)
{
	if (pa >= PHYS_BASE && pa < PHYS_BASE + mem_size) {
		return ram + (pa - PHYS_BASE);
	}
	return NULL;
}

static void
dt_prop(struct dt_writer *w, const char *name, const void *data, uint32_t len)
{
	memset(w->cur, 0, 32);
	memcpy(w->cur, name, strlen(name));
	memcpy(w->cur + 32, &len, 4);
	memset(w->cur + 36, 0, (len + 3u) & ~3u);
	memcpy(w->cur + 36, data, len);
	w->cur += 36 + ((len + 3u) & ~3u);
	w->counts[w->depth - 1][0]++;
}

static void
dt_str(struct dt_writer *w, const char *name, const char *value)
{
	dt_prop(w, name, value, (uint32_t)strlen(value) + 1);
}

static void
dt_u32(struct dt_writer *w, const char *name, uint32_t v)
{
	dt_prop(w, name, &v, 4);
}

static void
dt_u64(struct dt_writer *w, const char *name, uint64_t v)
{
	dt_prop(w, name, &v, 8);
}

static void
dt_begin(struct dt_writer *w, const char *name)
{
	if (w->depth > 0) {
		w->counts[w->depth - 1][1]++;
	}
	w->counts[w->depth++] = (uint32_t *)w->cur;
	memset(w->cur, 0, 8);
	w->cur += 8;
	dt_str(w, "name", name);
}

static void
dt_end(struct dt_writer *w)
{
	w->depth--;
}

static void
nvram_header(uint8_t *h, uint8_t sig, uint32_t bytes, const char *name)
{
	uint16_t blocks = (uint16_t)(bytes / 16);
	uint16_t sum = sig;
	int i;

	memset(h, 0, 16);
	h[0] = sig;
	h[2] = (uint8_t)blocks;
	h[3] = (uint8_t)(blocks >> 8);
	memcpy(h + 4, name, strlen(name));
	for (i = 2; i < 16; i++) {
		sum = (uint16_t)(sum + h[i]);
	}
	while (sum > 0xff) {
		sum = (uint16_t)((sum & 0xff) + (sum >> 8));
	}
	h[1] = (uint8_t)sum;
}

static void
build_nvram(uint8_t *image)
{
	uint32_t lo = 1, hi = 0, generation = 1, adler, i;

	memset(image, 0, NVRAM_SIZE);
	nvram_header(image, 0x5a, 0x20, "nvram");
	nvram_header(image + 0x20, 0x70, NVRAM_SIZE - 0x20, "common");
	memcpy(image + 20, &generation, 4);
	for (i = 20; i < NVRAM_SIZE; i++) {
		lo = (lo + image[i]) % 65521;
		hi = (hi + lo) % 65521;
	}
	adler = (hi << 16) | lo;
	memcpy(image + 16, &adler, 4);
}

/* Load the kernel. Returns the physical entry, and the first free physical address after it. */
static int
load_kernel(const char *path, uint64_t *entry_pa, uint64_t *kern_end)
{
	FILE *f = fopen(path, "rb");
	uint8_t *file;
	long flen;
	uint32_t magic, ncmds, commands_size, i;
	uint64_t vm_lo = ~0ULL, vm_hi = 0, entry = 0;
	uint64_t slide, off, commands_end;

	if (!f) {
		perror(path);
		return -1;
	}
	if (fseek(f, 0, SEEK_END) != 0 || (flen = ftell(f)) < 32) {
		fprintf(stderr, "kernel has an incomplete Mach-O header\n");
		fclose(f);
		return -1;
	}
	rewind(f);
	file = malloc((size_t)flen);
	if (!file || fread(file, 1, (size_t)flen, f) != (size_t)flen) {
		fprintf(stderr, "could not read the kernel Mach-O\n");
		free(file);
		fclose(f);
		return -1;
	}
	fclose(f);
	memcpy(&magic, file, 4);
	memcpy(&ncmds, file + 16, 4);
	if (magic != MH_MAGIC_64) {
		fprintf(stderr, "kernel is not a 64-bit Mach-O\n");
		free(file);
		return -1;
	}
	memcpy(&commands_size, file + 20, 4);
	commands_end = 32ULL + commands_size;
	if (commands_end > (uint64_t)flen) {
		goto invalid_commands;
	}
	off = 32;
	for (i = 0; i < ncmds; i++) {
		uint32_t cmd, cmdsize;

		if (commands_end - off < 8) {
			goto invalid_commands;
		}
		memcpy(&cmd, file + off, 4);
		memcpy(&cmdsize, file + off + 4, 4);
		if (cmdsize < 8 || cmdsize > commands_end - off) {
			goto invalid_commands;
		}
		if (cmd == LC_SEGMENT_64) {
			uint64_t vmaddr, vmsize;

			if (cmdsize < 72) {
				goto invalid_commands;
			}
			memcpy(&vmaddr, file + off + 24, 8);
			memcpy(&vmsize, file + off + 32, 8);
			if (vmsize != 0) {
				if (vmaddr < KERNEL_VIRT_BASE || vmaddr % sizeof(uint64_t) || vmsize > UINT64_MAX - vmaddr) {
					goto invalid_commands;
				}
				if (vmaddr < vm_lo) {
					vm_lo = vmaddr;
				}
				if (vmaddr + vmsize > vm_hi) {
					vm_hi = vmaddr + vmsize;
				}
			}
		} else if (cmd == LC_UNIXTHREAD) {
			if (cmdsize < 16 + 33 * 8) {
				goto invalid_commands;
			}
			memcpy(&entry, file + off + 16 + 32 * 8, 8);
		}
		off += cmdsize;
	}
	if (entry < vm_lo || entry >= vm_hi) {
		fprintf(stderr, "kernel has no entry\n");
		free(file);
		return -1;
	}
	if (vm_hi - KERNEL_VIRT_BASE > mem_size - 0x4000000ULL) {
		fprintf(stderr, "kernel does not fit in the window\n");
		free(file);
		return -1;
	}
	slide = PHYS_BASE - KERNEL_VIRT_BASE;
	*entry_pa = entry + slide;
	*kern_end = (vm_hi + slide + PAGE - 1) & ~(uint64_t)(PAGE - 1);
	fprintf(stderr, "kernel va %#llx..%#llx entry pa %#llx end pa %#llx\n",
	    (unsigned long long)vm_lo, (unsigned long long)vm_hi,
	    (unsigned long long)*entry_pa, (unsigned long long)*kern_end);
	off = 32;
	for (i = 0; i < ncmds; i++) {
		uint32_t cmd, cmdsize;

		memcpy(&cmd, file + off, 4);
		memcpy(&cmdsize, file + off + 4, 4);
		if (cmd == LC_SEGMENT_64) {
			uint64_t vmaddr, vmsize, fileoff, filesize;

			memcpy(&vmaddr, file + off + 24, 8);
			memcpy(&vmsize, file + off + 32, 8);
			memcpy(&fileoff, file + off + 40, 8);
			memcpy(&filesize, file + off + 48, 8);
			if (vmsize != 0) {
				uint8_t *dst = guest(vmaddr + slide);

				if (!dst || filesize > vmsize || fileoff > (uint64_t)flen || filesize > (uint64_t)flen - fileoff) {
					fprintf(stderr, "segment does not fit\n");
					free(file);
					return -1;
				}
				memset(dst, 0, vmsize);
				memcpy(dst, file + fileoff, filesize);
			}
		}
		off += cmdsize;
	}
	{
		uint64_t *q = guest(vm_lo + slide);
		uint64_t *end = guest(*kern_end);

		for (; q + 4 <= end; q++) {
			if (*q == XNULDRST) {
				q[1] = STUB_PA;
				q[2] = 0;
				q[3] = slide;
				fprintf(stderr, "return slot at pa %#llx\n",
				    (unsigned long long)(PHYS_BASE + ((uint8_t *)q - ram)));
				break;
			}
		}
	}
	free(file);
	return 0;

invalid_commands:
	fprintf(stderr, "kernel has invalid Mach-O load commands\n");
	free(file);
	return -1;
}

static uint32_t
build_tree(uint64_t dt_pa, uint64_t rd_pa, uint64_t rd_size, uint64_t rd1_pa, uint64_t rd1_size)
{
	uint8_t *base = guest(dt_pa);
	struct dt_writer w = { .cur = base };
	uint8_t seed[64], nvram[NVRAM_SIZE];
	uint8_t wifi[6] = { 0x02, 0x52, 0x44, 0x57, 0x00, 0x01 };
	uint8_t bt[6] = { 0x02, 0x52, 0x44, 0x57, 0x00, 0x02 };
	uint8_t hash[48] = { 0x72, 0x65, 0x64, 0x77, 0x6f, 0x6f, 0x64 };
	uint8_t zeros[16];
	uint64_t ranges[3] = { 0, IO_BASE, IO_SIZE };
	uint64_t gic_reg[4];
	uint64_t uart_reg[2];
	uint64_t rd_reg[2] = { rd_pa, rd_size };
	uint64_t rd1_reg[2] = { rd1_pa, rd1_size };
	uint64_t pram_reg[2] = { pram_pa, PRAM_SIZE };
	uint64_t freq = mrs_cntfrq();
	uint32_t i;
	for (i = 0; i < sizeof(seed); i++) {
		seed[i] = (uint8_t)(0xA5 ^ i);
	}
	memset(zeros, 0, sizeof(zeros));
	build_nvram(nvram);
	gic_reg[0] = gic_dist - IO_BASE;
	gic_reg[1] = 0x10000;
	gic_reg[2] = gic_redist - IO_BASE;
	gic_reg[3] = gic_redist_size < 0x20000 ? 0x20000 : gic_redist_size;
	uart_reg[0] = UART_PA - IO_BASE;
	uart_reg[1] = 0x1000;

	dt_begin(&w, "device-tree");
	dt_str(&w, "platform-name", "t8015");
	/* hw.target (libignition) is the board. hw.machine is "model", and it has to be
	 * the product type: anything else and MobileGestalt settles for an iPod touch,
	 * screen class stays empty, and ~iphone resources (the boot logo among them) miss. */
	dt_str(&w, "target-type", "D221AP");
	dt_str(&w, "compatible", "D221AP");
	dt_str(&w, "model", "iPhone10,3");
	dt_u32(&w, "#address-cells", 2);
	dt_u32(&w, "#size-cells", 2);

	dt_begin(&w, "chosen");
	dt_prop(&w, "random-seed", seed, sizeof(seed));
	dt_u64(&w, "dram-base", PHYS_BASE);
	dt_u64(&w, "dram-size", mem_size);
	dt_u32(&w, "debug-enabled", 1);
	/* MobileGestalt's main-screen-scale. 3 device pixels per point, as on the iPhone X. */
	dt_u32(&w, "display-scale", 3);
	dt_u32(&w, "display-rotation", 0);
	dt_str(&w, "psci-method", "hvc");
	dt_u64(&w, "unique-chip-id", 0x000052445730001ULL);
	dt_u32(&w, "chip-id", 0x8015);
	dt_u32(&w, "board-id", 0x06);
	dt_prop(&w, "mac-address-wifi0", wifi, sizeof(wifi));
	dt_prop(&w, "mac-address-bluetooth0", bt, sizeof(bt));
	dt_prop(&w, "boot-manifest-hash", hash, sizeof(hash));
	dt_prop(&w, "software-behavior", zeros, sizeof(zeros));
	dt_str(&w, "firmware-version", "iBoot-8422.100.650");
	dt_u32(&w, "certificate-production-status", 1);
	dt_u32(&w, "certificate-security-mode", 1);
	dt_u32(&w, "secure-boot", 1);
	dt_u32(&w, "nvram-bank-size", NVRAM_SIZE);
	dt_u32(&w, "nvram-bank-count", 1);
	dt_u32(&w, "nvram-current-bank", 0);
	dt_u32(&w, "embedded-panic-log-size", PRAM_SIZE);
	dt_prop(&w, "nvram-proxy-data", nvram, sizeof(nvram));
	dt_begin(&w, "memory-map");
	dt_prop(&w, "RAMDisk", rd_reg, sizeof(rd_reg));
	if (rd1_size != 0) {
		dt_prop(&w, "RAMDisk1", rd1_reg, sizeof(rd1_reg));
	}
	dt_end(&w);
	dt_end(&w);

	dt_begin(&w, "defaults");
	dt_u32(&w, "kern.vm_compressor", 2);
	dt_end(&w);
	dt_begin(&w, "product");
	dt_u32(&w, "artwork-scale-factor", 3);
	dt_end(&w);
	dt_begin(&w, "options");
	dt_end(&w);
	dt_begin(&w, "pram");
	dt_prop(&w, "reg", pram_reg, sizeof(pram_reg));
	dt_end(&w);

	dt_begin(&w, "cpus");
	dt_begin(&w, "cpu0");
	dt_str(&w, "device_type", "cpu");
	dt_str(&w, "state", "running");
	dt_u32(&w, "reg", 0);
	dt_u32(&w, "cpu-id", 0);
	dt_u64(&w, "timebase-frequency", freq);
	dt_u64(&w, "fixed-frequency", freq);
	dt_u64(&w, "clock-frequency", freq);
	dt_end(&w);
	dt_end(&w);

	dt_begin(&w, "arm-io");
	dt_str(&w, "device_type", "qemu-virt");
	dt_prop(&w, "ranges", ranges, sizeof(ranges));
	dt_u32(&w, "#address-cells", 2);
	dt_u32(&w, "#size-cells", 2);
	dt_begin(&w, "gic");
	dt_str(&w, "device_type", "interrupt-controller");
	dt_str(&w, "compatible", "arm,gic-v3");
	dt_prop(&w, "reg", gic_reg, sizeof(gic_reg));
	dt_end(&w);
	dt_begin(&w, "uart0");
	dt_str(&w, "device_type", "uart");
	dt_str(&w, "compatible", "arm,pl011");
	dt_prop(&w, "reg", uart_reg, sizeof(uart_reg));
	dt_u32(&w, "boot-console", 1);
	dt_end(&w);
	dt_end(&w);
	dt_end(&w);
	return (uint32_t)(w.cur - base);
}

struct vblk {
	uint32_t status;
	uint32_t dev_sel;
	uint32_t drv_sel;
	uint32_t q_num;
	uint32_t q_ready;
	uint32_t desc_lo, desc_hi;
	uint32_t drv_lo, drv_hi;
	uint32_t dev_lo, dev_hi;
	uint32_t interrupt_status;
	unsigned interrupt_acks;
	uint16_t last_avail;
	const uint8_t *disk;
	uint64_t disk_file_bytes;
	uint64_t disk_bytes;
	int reads_logged;
};

static struct vblk vblk;

struct vq_desc {
	uint64_t addr;
	uint32_t len;
	uint16_t flags;
	uint16_t next;
};
struct vq_avail {
	uint16_t flags;
	uint16_t idx;
	uint16_t ring[64];
};
struct vq_used {
	uint16_t flags;
	uint16_t idx;
	struct { uint32_t id; uint32_t len; } ring[64];
};
struct vblk_hdr {
	uint32_t type;
	uint32_t reserved;
	uint64_t sector;
};

static void *
gpa(uint64_t pa, uint32_t len)
{
	if (len == 0) {
		return NULL;
	}
	if (pa >= PHYS_BASE && len <= mem_size && pa - PHYS_BASE <= mem_size - len) {
		return ram + (pa - PHYS_BASE);
	}
	return NULL;
}

static uint64_t
pair(uint32_t lo, uint32_t hi)
{
	return (uint64_t)lo | ((uint64_t)hi << 32);
}

static void
vblk_reset(void)
{
	if (vblk.interrupt_status != 0) {
		hv_gic_set_spi(VIRTIO_BLK_SPI, false);
	}
	vblk.interrupt_status = 0;
	vblk.status = 0;
	vblk.q_ready = 0;
	vblk.q_num = 0;
	vblk.last_avail = 0;
	vblk.desc_lo = vblk.desc_hi = 0;
	vblk.drv_lo = vblk.drv_hi = 0;
	vblk.dev_lo = vblk.dev_hi = 0;
}

static void
vblk_serve(void)
{
	struct vq_desc *desc = gpa(pair(vblk.desc_lo, vblk.desc_hi), 64 * sizeof(struct vq_desc));
	struct vq_avail *avail = gpa(pair(vblk.drv_lo, vblk.drv_hi), sizeof(struct vq_avail));
	struct vq_used *used = gpa(pair(vblk.dev_lo, vblk.dev_hi), sizeof(struct vq_used));
	int completed = 0;

	if (!vblk.q_ready || vblk.q_num != 64 || !desc || !avail || !used || !vblk.disk) {
		return;
	}
	while (vblk.last_avail != avail->idx) {
		uint16_t head = avail->ring[vblk.last_avail % 64];
		uint16_t i = head;
		uint8_t status = 2;
		uint32_t wrote = 0;
		uint64_t sector = 0;
		uint32_t type = 0xff;
		int step;

		vblk.last_avail++;
		for (step = 0; step < 64 && i < 64; step++) {
			struct vq_desc *d = &desc[i];
			void *p = gpa(d->addr, d->len);

			if (!p || (step == 0 && d->len < sizeof(struct vblk_hdr))) {
				status = 1;
				break;
			}
			if (step == 0) {
				struct vblk_hdr *hdr = p;

				type = hdr->type;
				sector = hdr->sector;
			} else if ((d->flags & 2) && d->len == 1 && (d->flags & 1) == 0) {
				if (type == 0 && status != 1) {
					status = 0;
				}
				*(uint8_t *)p = status;
			} else if ((d->flags & 2) && type == 0 && status != 1) {
				if (sector < vblk.disk_bytes / 512 && (uint64_t)wrote + d->len <= vblk.disk_bytes - sector * 512) {
					uint64_t off = sector * 512 + wrote;
					size_t n = off < vblk.disk_file_bytes ? vblk.disk_file_bytes - off : 0;

					if (n > d->len) {
						n = d->len;
					}
					if (n != 0) {
						memcpy(p, vblk.disk + off, n);
					}
					memset((uint8_t *)p + n, 0, d->len - n);
					wrote += d->len;
				} else {
					status = 1;
				}
			}
			if ((d->flags & 1) == 0) {
				break;
			}
			i = d->next;
		}
		used->ring[used->idx % 64].id = head;
		used->ring[used->idx % 64].len = wrote;
		__asm__ volatile("dmb ish" ::: "memory");
		used->idx++;
		completed = 1;
		if (type == 0 && wrote && vblk.reads_logged < 4) {
			vblk.reads_logged++;
			fprintf(stderr, "[virtio-blk] read sector %llu, %u bytes\n",
			    (unsigned long long)sector, wrote);
		}
	}
	if (completed && !(avail->flags & 1) && vblk.interrupt_status == 0) {
		hv_return_t err = hv_gic_set_spi(VIRTIO_BLK_SPI, true);

		if (err) {
			die("virtio-blk interrupt", err);
		}
		vblk.interrupt_status = 1;
	}
}

static int
emulate_vblk(hv_vcpu_t vcpu, uint64_t esr, uint64_t ipa)
{
	uint32_t isv = (uint32_t)((esr >> 24) & 1);
	uint32_t srt = (uint32_t)((esr >> 16) & 31);
	uint32_t wnr = (uint32_t)((esr >> 6) & 1);
	uint64_t val = 0;
	uint64_t pc = 0;
	uint32_t off;

	if (!isv || ipa < VIRTIO_BUS || ipa >= VIRTIO_BUS + 32 * VIRTIO_SLOT) {
		return 0;
	}
	off = (uint32_t)(ipa - VIRTIO_BUS);
	if (off >= VIRTIO_SLOT) {
		val = 0;                        /* other slots: no device */
	} else if (wnr) {
		if (srt < 31) {
			hv_vcpu_get_reg(vcpu, (hv_reg_t)srt, &val);
		}
		switch (off) {
		case 0x014: vblk.dev_sel = (uint32_t)val; break;
		case 0x020: break;              /* driver features, accepted */
		case 0x024: vblk.drv_sel = (uint32_t)val; break;
		case 0x030: break;              /* queue sel: only queue 0 */
		case 0x038: vblk.q_num = (uint32_t)val; break;
		case 0x044: vblk.q_ready = (uint32_t)val; break;
		case 0x050: vblk_serve(); break;
		case 0x064:
			if (vblk.interrupt_status & (uint32_t)val) {
				hv_return_t err = hv_gic_set_spi(VIRTIO_BLK_SPI, false);

				if (err) {
					die("virtio-blk interrupt ack", err);
				}
				vblk.interrupt_status = 0;
				vblk.interrupt_acks++;
			}
			break;
		case 0x070:
			vblk.status = (uint32_t)val;
			if (vblk.status == 0) {
				vblk_reset();
			}
			break;
		case 0x080: vblk.desc_lo = (uint32_t)val; break;
		case 0x084: vblk.desc_hi = (uint32_t)val; break;
		case 0x090: vblk.drv_lo = (uint32_t)val; break;
		case 0x094: vblk.drv_hi = (uint32_t)val; break;
		case 0x0a0: vblk.dev_lo = (uint32_t)val; break;
		case 0x0a4: vblk.dev_hi = (uint32_t)val; break;
		default: break;
		}
	} else if (srt < 31) {
		switch (off) {
		case 0x000: val = 0x74726976; break;
		case 0x004: val = 2; break;
		case 0x008: val = 2; break;     /* block */
		case 0x00c: val = 0x554d4551; break;
		case 0x010: val = vblk.dev_sel == 0 ? VIRTIO_BLK_F_RO : vblk.dev_sel == 1; break;
		case 0x034: val = 64; break;
		case 0x044: val = vblk.q_ready; break;
		case 0x060: val = vblk.interrupt_status; break;
		case 0x070: val = vblk.status; break;
		case 0x100: val = (uint32_t)(vblk.disk_bytes / 512); break;
		case 0x104: val = (vblk.disk_bytes / 512) >> 32; break;
		default: val = 0; break;
		}
		hv_vcpu_set_reg(vcpu, (hv_reg_t)srt, val);
	}
	hv_vcpu_get_reg(vcpu, HV_REG_PC, &pc);
	hv_vcpu_set_reg(vcpu, HV_REG_PC, pc + 4);
	return 1;
}

static void
uart_putc(unsigned char c)
{
	static const char gpu[] = "no GPU draws";
	static const char glring[] = "draw ring mapped";
	static const char drawn[] = "surfaces in layers";
	static size_t gpu_i, glring_i, drawn_i;

	if (uart_len + 1 < sizeof(uart_log)) {
		uart_log[uart_len++] = (char)c;
	}
	if (gpu[gpu_i] == (char)c) {
		if (gpu[++gpu_i] == 0) {
			saw_gpu_line = 1;
		}
	} else {
		gpu_i = ((char)c == gpu[0]) ? 1 : 0;
	}
	if (glring[glring_i] == (char)c) {
		if (glring[++glring_i] == 0) {
			saw_gpu_line = 1;
		}
	} else {
		glring_i = ((char)c == glring[0]) ? 1 : 0;
	}
	if (drawn[drawn_i] == (char)c) {
		if (drawn[++drawn_i] == 0) {
			post_draws++;
			drawn_i = 0;
		}
	} else {
		drawn_i = ((char)c == drawn[0]) ? 1 : 0;
	}
	fputc(c, stdout);
}

/* One store to the unmapped doorbell page. The records are already in the mapped ring. */
static int
emulate_hkgpu(hv_vcpu_t vcpu, uint64_t ipa)
{
	struct hkgpu_ctrl *ctrl;
	uint8_t *ring;
	uint32_t cons, prod;
	uint64_t pc = 0;

	if (hkgpu_mem == NULL || ipa < HKGPU_XNU_BELL_PA || ipa >= HKGPU_XNU_BELL_PA + PAGE) {
		return 0;
	}
	hv_vcpu_get_reg(vcpu, HV_REG_PC, &pc);
	hv_vcpu_set_reg(vcpu, HV_REG_PC, pc + 4);
	ctrl = (struct hkgpu_ctrl *)hkgpu_mem;
	ring = hkgpu_mem + (HKGPU_XNU_RING_PA - HKGPU_XNU_CTRL_PA);
	cons = ctrl->cons;
	prod = ctrl->prod;
	while (cons + 16 <= prod && cons + 16 <= HKGPU_XNU_RING_SIZE) {
		uint32_t op = *(uint32_t *)(ring + cons);
		uint32_t bytes = *(uint32_t *)(ring + cons + 4);

		if (bytes > HKGPU_XNU_RING_SIZE || cons + 16 + bytes > prod || cons + 16 + bytes > HKGPU_XNU_RING_SIZE) {
			break;
		}
		if (op == HKGPU_CREATE_IMAGE && bytes >= 24) {
			uint32_t *c = (uint32_t *)(ring + cons + 16);
			struct hkgpu_scan *slot = NULL;
			unsigned s;

			ctrl->create_status = 0;
			ctrl->front_surface = c[0];
			for (s = 0; s < HKGPU_SURFACES; s++) {
				if (hkgpu_scan[s].sid == 0 || hkgpu_scan[s].sid == c[0]) {
					slot = &hkgpu_scan[s];
					break;
				}
			}
			if (slot != NULL && bytes >= 40) {
				uint32_t npages = c[8];
				uint64_t *pages = (uint64_t *)(c + 10);

				free(slot->pages);
				slot->pages = NULL;
				slot->sid = c[0];
				slot->width = c[1];
				slot->height = c[2];
				slot->stride = c[6];
				slot->skip = c[7];
				slot->npages = 0;
				if (npages > 0 && npages < 4096 && 40 + npages * 8 <= bytes) {
					slot->pages = calloc(npages, sizeof(uint64_t));
					if (slot->pages != NULL) {
						memcpy(slot->pages, pages, npages * sizeof(uint64_t));
						slot->npages = npages;
					}
				}
			}
			fprintf(stderr, "andos-gpu: image %u %ux%u stride %u pages %u ipa %#llx\n",
			    c[0], c[1], c[2], bytes >= 40 ? c[6] : 0, bytes >= 40 ? c[8] : 0,
			    (unsigned long long)ctrl->create_ipa);
		} else if (op == HKGPU_FRAME_END && bytes >= 8) {
			uint32_t *e = (uint32_t *)(ring + cons + 16);

			ctrl->completed_frame = e[0];
			ctrl->front_surface = e[1];
			if (e[1] != 0) {
				hkgpu_front = e[1];
			}
			hkgpu_frames++;
		}
		cons += 16 + bytes;
	}
	ctrl->cons = cons;
	hkgpu_doorbells++;
	if (hkgpu_doorbells <= 6) {
		fprintf(stderr, "andos-gpu: doorbell %u frames %u\n", hkgpu_doorbells, hkgpu_frames);
	}
	return 1;
}

/* One GLSL ES 3.00 shader, compiled to Vulkan SPIR-V on the host. The guest does not
 * have glslang yet; the bytes in the SHADER record are the rewritten source. */
#ifdef ANDOS_HVF_VULKAN
static void
spirv_compile(uint32_t id, uint32_t stage, const uint8_t *src, uint32_t n)
{
	static uint64_t seen[64];
	static unsigned seen_n;
	char in[96], out[96], cmd[768];
	FILE *f;
	uint64_t h = 14695981039346656037ull;
	unsigned i;
	int rc;

	if (n == 0 || n > 8192 || src == NULL) {
		return;
	}
	for (i = 0; i < n; i++) {
		h ^= src[i];
		h *= 1099511628211ull;
	}
	for (i = 0; i < seen_n; i++) {
		if (seen[i] == h) {
			return;
		}
	}
	if (seen_n < 64) {
		seen[seen_n++] = h;
	}
	snprintf(in, sizeof(in), "/tmp/andos-hvf-boot/sh-%u.%s", id, stage == 1 ? "vert" : "frag");
	snprintf(out, sizeof(out), "/tmp/andos-hvf-boot/sh-%u.spv", id);
	f = fopen(in, "wb");
	if (f == NULL) {
		return;
	}
	if (fwrite(src, 1, n, f) != n) {
		fclose(f);
		return;
	}
	fclose(f);
	/* ES 3.00, as CoreAnimation wrote it, is not Vulkan SPIR-V. es2spirv.py lifts the
	 * version, gathers uniforms into one block, and drops the fetch extension. */
	snprintf(cmd, sizeof(cmd),
	    "python3 \"$ANDOS_ES2SPIRV\" %s %s.vk && "
	    "/opt/homebrew/bin/glslangValidator -V -S %s -o %s %s.vk "
	    "> /tmp/andos-hvf-boot/glslang.out 2>&1",
	    in, in, stage == 1 ? "vert" : "frag", out, in);
	rc = system(cmd);
	if (rc == 0) {
		gl_spirv_ok++;
		vk_host_shader(id, stage, out);
		fprintf(stderr, "andos-gl: spirv shader %u stage %u (%u bytes)\n", id, stage, n);
	} else if (gl_spirv_fail++ == 0) {
		fprintf(stderr, "andos-gl: spirv shader %u stage %u failed, log glslang.out\n", id, stage);
	}
}

/* The window server's draw ring. DRAW is opcode 5, FRAME_END is 7. */
static int
emulate_glring(hv_vcpu_t vcpu, uint64_t ipa)
{
	struct hkgpu_ctrl *gpu;
	uint8_t *recs;
	uint32_t cons, prod;
	uint64_t pc = 0;

	if (gl_mem == NULL || ipa < HKGPU_GL_BELL_PA || ipa >= HKGPU_GL_BELL_PA + PAGE) {
		return 0;
	}
	hv_vcpu_get_reg(vcpu, HV_REG_PC, &pc);
	hv_vcpu_set_reg(vcpu, HV_REG_PC, pc + 4);
	gpu = (struct hkgpu_ctrl *)gl_mem;
	recs = gl_mem + (HKGPU_GL_RING_PA - HKGPU_GL_CTRL_PA);
	cons = gpu->cons;
	prod = gpu->prod;
	{
		int setup = 0, ends = 0;

		while (cons + 16 <= prod && cons + 16 <= HKGPU_GL_RING_SIZE) {
			uint32_t op = *(uint32_t *)(recs + cons);
			uint32_t bytes = *(uint32_t *)(recs + cons + 4);

			if (bytes > HKGPU_GL_RING_SIZE || cons + 16 + bytes > prod || cons + 16 + bytes > HKGPU_GL_RING_SIZE) {
				break;
			}
			if (op == HKGPU_DRAW) {
				uint32_t *s = (uint32_t *)(recs + cons + 16);

				gl_draws++;
				if (bytes >= 128 && s[1] > 0 && s[1] <= 96 && 128u + s[1] * 64u <= bytes) {
					vk_host_draw(s[0], s[3], (float *)(s + 16), (float *)(s + 16) + 16, s[1],
					    (int)s[4], (int)s[5], (int)s[6], (int)s[7], (int)s[8], (int)s[9],
					    (int)s[11], (int)s[12]);
				}
			} else if (op == HKGPU_TEX) {
				uint32_t *s = (uint32_t *)(recs + cons + 16);

				setup = 1;
				if (bytes >= 16 && s[1] > 0 && s[2] > 0 && (bytes - 16u) >= s[1] * 4u &&
				    ((bytes - 16u) / (s[1] * 4u)) > 0) {
					vk_host_tex(s[0], s[1], s[2], s[3], s + 4, (bytes - 16u) / (s[1] * 4u));
				}
			} else if (op == HKGPU_SHADER) {
				uint32_t *e = (uint32_t *)(recs + cons + 16);

				setup = 1;
				gl_shaders++;
				if (bytes >= 16 && e[3] >= 16 && e[3] + e[2] <= bytes) {
					spirv_compile(e[0], e[1], recs + cons + 16 + e[3], e[2]);
				}
			} else if (op == HKGPU_PIPELINE) {
				uint32_t *e = (uint32_t *)(recs + cons + 16);

				setup = 1;
				gl_pipes++;
				if (bytes >= 12) {
					vk_host_pipeline(e[0], e[1], e[2]);
				}
			} else if (op == HKGPU_FRAME_END) {
				uint32_t *e = (uint32_t *)(recs + cons + 16);

				ends++;
				gpu->completed_frame = e[0];
				gl_frames++;
				vk_host_frame(e[0]);
			} else {
				setup = 1;
			}
			cons += 16 + bytes;
		}
		if (ends == 1 && !setup) {
			gl_steady++;
		} else {
			gl_setup++;
		}
	}
	if (cons == prod) {
		gpu->cons = 0;
		gpu->prod = 0;
	} else {
		gpu->cons = cons;
	}
	gl_doorbells++;
	if (gl_doorbells <= 4 || gl_doorbells == 30) {
		fprintf(stderr, "andos-gl: doorbell %u steady %u setup %u draws %u\n",
		    gl_doorbells, gl_steady, gl_setup, gl_draws);
	}
	return 1;
}

#endif

static int
emulate_uart(hv_vcpu_t vcpu, uint64_t esr, uint64_t ipa)
{
	uint32_t isv = (uint32_t)((esr >> 24) & 1);
	uint32_t sas = (uint32_t)((esr >> 22) & 3);
	uint32_t srt = (uint32_t)((esr >> 16) & 31);
	uint32_t wnr = (uint32_t)((esr >> 6) & 1);
	uint64_t val = 0;
	uint64_t pc = 0;
	unsigned off = (unsigned)(ipa - UART_PA);

	(void)sas;
	if (!isv || ipa < UART_PA || ipa >= UART_PA + 0x1000) {
		return 0;
	}
	if (wnr) {
		if (srt < 31) {
			hv_vcpu_get_reg(vcpu, (hv_reg_t)srt, &val);
		}
		if (off == 0) {
			uart_putc((unsigned char)val);
		}
	} else if (srt < 31) {
		if (off == 0x18) {
			val = 0x90;             /* TXFE | RXFE: transmitter idle, nothing to read */
		}
		hv_vcpu_set_reg(vcpu, (hv_reg_t)srt, val);
	}
	hv_vcpu_get_reg(vcpu, HV_REG_PC, &pc);
	hv_vcpu_set_reg(vcpu, HV_REG_PC, pc + 4);
	return 1;
}

static void
psci(hv_vcpu_t vcpu, uint64_t fn)
{
	uint64_t pc = 0;
	int64_t ret = PSCI_NOT_SUPPORTED;

	if (fn == PSCI_VERSION) {
		ret = 0x00010001;
	} else if (fn == PSCI_AFFINITY) {
		ret = 1;                        /* every other core is off */
	} else if (fn == PSCI_FEATURES || fn == PSCI_CPU_OFF ||
	    fn == PSCI_SYSTEM_OFF || fn == PSCI_SYSTEM_RESET) {
		ret = 0;
	}
	hv_vcpu_set_reg(vcpu, HV_REG_X0, (uint64_t)ret);
	hv_vcpu_get_reg(vcpu, HV_REG_PC, &pc);
	hv_vcpu_set_reg(vcpu, HV_REG_PC, pc + 4);
	if (fn == PSCI_SYSTEM_OFF || fn == PSCI_SYSTEM_RESET || fn == PSCI_CPU_OFF) {
		fprintf(stderr, "\n[psci] kernel asked to stop (%#llx)\n", (unsigned long long)fn);
	}
}

/* Trapped MSR/MRS and SYS (EC 0x18). Writes are ignored. Reads return 0 unless
 * the register is one the kernel needs a real value for, in which case the
 * host's own register is read. */
static int
emulate_sys(hv_vcpu_t vcpu, uint64_t esr)
{
	uint32_t iss = (uint32_t)(esr & 0x1ffffffu);
	uint32_t op0 = (iss >> 20) & 3;
	uint32_t op2 = (iss >> 17) & 7;
	uint32_t op1 = (iss >> 14) & 7;
	uint32_t crn = (iss >> 10) & 15;
	uint32_t rt = (iss >> 5) & 31;
	uint32_t crm = (iss >> 1) & 15;
	uint32_t dir = iss & 1;
	uint64_t pc = 0;
	uint64_t val = 0;

	if (dir && rt < 31) {
		if (op0 == 3 && op1 == 3 && crn == 0 && crm == 0 && op2 == 1) {
			__asm__ volatile("mrs %0, ctr_el0" : "=r"(val));
		} else if (op0 == 3 && op1 == 3 && crn == 0 && crm == 0 && op2 == 7) {
			__asm__ volatile("mrs %0, dczid_el0" : "=r"(val));
		} else if (op0 == 3 && op1 == 3 && crn == 14 && crm == 0 && op2 == 0) {
			val = mrs_cntfrq();
		}
		hv_vcpu_set_reg(vcpu, (hv_reg_t)rt, val);
	}
	hv_vcpu_get_reg(vcpu, HV_REG_PC, &pc);
	hv_vcpu_set_reg(vcpu, HV_REG_PC, pc + 4);
	return 1;
}

static void
timer_check(hv_vcpu_t vcpu)
{
	uint64_t ctl = 0, cval = 0, now = mrs_cntvct();

	hv_vcpu_get_sys_reg(vcpu, HV_SYS_REG_CNTV_CTL_EL0, &ctl);
	hv_vcpu_get_sys_reg(vcpu, HV_SYS_REG_CNTV_CVAL_EL0, &cval);
	if ((ctl & 1) == 0 || (int64_t)(cval - now) > 0) {
		if (timer_masked) {
			hv_vcpu_set_vtimer_mask(vcpu, 0);
			timer_masked = 0;
		}
	}
}

static void
timer_fire(hv_vcpu_t vcpu)
{
	hv_gic_set_redistributor_reg(vcpu, HV_GIC_REDISTRIBUTOR_REG_GICR_ISPENDR0, 1u << 27);
	timer_masked = 1;
}

static int
is_nxsb(const char *path)
{
	FILE *f = fopen(path, "rb");
	unsigned char b[36];

	if (!f || fread(b, 1, sizeof(b), f) != sizeof(b)) {
		if (f) {
			fclose(f);
		}
		return 0;
	}
	fclose(f);
	return memcmp(b + 32, "NXSB", 4) == 0;
}

static int
disk_boot_result(void)
{
	static const char *const markers[] = {
		"disk-stage0: mounted the iOS system disk",
		"[ ok ] run a program through dyld and the shared cache",
		"Darwin Bootstrapper Version",
		"MiniIOSurface: SpringBoard[",
	};
	static size_t line_start;
	static size_t next_marker;
	const char *line;

	if (uart_len == line_start || uart_log[uart_len - 1] != '\n') {
		return 0;
	}
	line = uart_log + line_start;
	line_start = uart_len;
	if (luma_pending) {
		if (strstr(line, "reims: luma failed") || strstr(line, "userabort: Luma[")) return -1;
		if (strstr(line, "reims: luma rendered")) luma_pending = 0;
	}
	if (prism_pending) {
		if (strstr(line, "reims: prism failed") || strstr(line, "userabort: Prism[")) return -1;
		if (strstr(line, "reims: prism playback ended")) prism_pending = 0;
	}
	if (media_pending) {
		if (strstr(line, "userabort: media-test[") || strstr(line, "userabort: mediaserverd[")) return -1;
		if (strstr(line, "reims: media default VideoToolbox sessions verified")) media_pending = 0;
	}
	if (player_pending) {
		if (strstr(line, "reims: player failed") || strstr(line, "userabort: media-test[")) return -1;
		if (strstr(line, "reims: player playback verified")) player_pending = 0;
	}
	if (apk_probe) {
		if (!apk_offer_at && strstr(line, "MiniIOMobileFramebuffer: draw ring mapped for a client")) {
			apk_offer_at = clock_gettime_nsec_np(CLOCK_UPTIME_RAW) + apk_host_delay_ms * 1000000ULL;
			fprintf(stderr, "[gpu probe] guest requested the draw ring\n");
		}
		if (strstr(line, "context for CoreAnimation, by virtio-andos:")) apk_context = 1;
		if (strstr(line, "the server has an accelerated renderer")) apk_renderer = 1;
	}
	if (strstr(line, "panic(cpu ") || strstr(line, "[FAIL] run a program through dyld and the shared cache")) {
		return -1;
	}
	if (next_marker < sizeof(markers) / sizeof(markers[0]) && strstr(line, markers[next_marker])) {
		next_marker++;
	}
	return next_marker == sizeof(markers) / sizeof(markers[0]);
}

int
main(int argc, char **argv)
{
#ifdef ANDOS_HVF_VULKAN
	if (setenv("ANDOS_ES2SPIRV", ANDOS_ES2SPIRV, 0) != 0) {
		perror("ANDOS_ES2SPIRV");
		return 1;
	}
#endif
	int disk_boot = argc > 1 && strcmp(argv[1], "--disk-boot") == 0;
	const char *reims = disk_boot ? getenv("ANDOS_REIMS_FD") : NULL;
	const char *panel_dir = reims ? getenv("ANDOS_REIMS_PANEL") : NULL;
	int metal_board = panel_dir && getenv("ANDOS_REIMS_SPRINGBOARD");
	widgets = metal_board && getenv("ANDOS_REIMS_WIDGETS");
	media_pending = metal_board && getenv("ANDOS_REIMS_MEDIA");
	player_pending = metal_board && getenv("ANDOS_REIMS_PLAYER");
	int prism = metal_board && getenv("ANDOS_REIMS_PRISM");
	prism_pending = prism;
	int luma = metal_board && getenv("ANDOS_REIMS_LUMA");
	luma_pending = luma;
	int luma_xpc = luma && getenv("ANDOS_REIMS_LUMA_XPC");
	unsigned luma_frames = 0;
	unsigned prism_frames = 0;
	uint64_t prism_refresh = 0;
	unsigned fb_row = FB_ROW + (metal_board ? 8 : 0);
	size_t fb_size = (fb_row * FB_HEIGHT + PAGE - 1) & ~(PAGE - 1);
	if (disk_boot) {
		if (argc == 7 && strcmp(argv[5], "--gpu-host-delay-ms") == 0) {
			char *end;
			apk_host_delay_ms = strtol(argv[6], &end, 10);
			if (end == argv[6] || *end || apk_host_delay_ms < 0 || apk_host_delay_ms > 30000) return 2;
			apk_probe = mmap(NULL, HKGPU_APK_LEGACY_SPAN, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANON, -1, 0);
			if (apk_probe == MAP_FAILED) { perror("map APK GPU queue"); return 1; }
			argc -= 2;
		}
		if (argc != 5) {
			fprintf(stderr, "usage: xnu_boot --disk-boot KERNEL BOOTSTRAP SYSTEM_DISK [--gpu-host-delay-ms MS]\n");
			return 2;
		}
		argc--;
		argv++;
	}
	const char *kernel = argc > 1 ? argv[1] : "prebuilt/mach.development.bcm2837";
	const char *hello = argc > 2 ? argv[2] : "prebuilt/userland/hello";
	const char *disk_path = argc > 3 ? argv[3] : NULL;
	void *stub = NULL, *pram = NULL, *fb = NULL;
	FILE *hf;
	hv_vcpu_t vcpu = 0;
	hv_vcpu_exit_t *exitp = NULL;
	hv_return_t err;
	hv_gic_config_t gic;
	size_t dist_align = 0, redist_align = 0, redist_size = 0;
	uint64_t entry = 0, kern_end = 0, rd_pa, rd_size, rd1_pa = 0, rd1_size = 0;
	uint64_t dt_pa, ba_pa, top;
	int root_pair = !disk_boot && disk_path && is_nxsb(hello) && is_nxsb(disk_path);
	uint32_t dt_len;
	struct boot_args *ba;
	long hello_len;
	unsigned steps;

	if (disk_boot) {
		mem_size = IOS_MEM_SIZE;
		setvbuf(stdout, NULL, _IOLBF, 0);
	}
	{
		uint64_t need = 0x10000000ULL;
		struct stat st;

		if (hello && stat(hello, &st) == 0) {
			need += (uint64_t)st.st_size + 0x2000000ULL;
		}
		if (root_pair && stat(disk_path, &st) == 0) {
			need += (uint64_t)st.st_size + 0x2000000ULL;
		}
		while (mem_size < need && mem_size < MEM_SIZE_MAX) {
			mem_size = mem_size < 0x80000000ULL ? mem_size << 1 : mem_size + 0x40000000ULL;
		}
		if (mem_size < need) {
			fprintf(stderr, "images need %llu MB, kernel allows %llu MB\n",
			    (unsigned long long)(need >> 20), (unsigned long long)(MEM_SIZE_MAX >> 20));
			return 1;
		}
		fprintf(stderr, "guest ram %llu MB\n", (unsigned long long)(mem_size >> 20));
		if (pram_pa >= PHYS_BASE && pram_pa < PHYS_BASE + mem_size) {
			pram_pa = PHYS_BASE + mem_size;
		}
	}
	ram = mmap(NULL, mem_size, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANON, -1, 0);
	if (ram == MAP_FAILED) {
		perror("mmap guest ram");
		return 1;
	}
	if (posix_memalign(&stub, PAGE, PAGE) != 0 ||
	    posix_memalign(&pram, PAGE, PRAM_SIZE) != 0 ||
	    posix_memalign(&fb, PAGE, fb_size) != 0) {
		perror("memalign");
		return 1;
	}
	memset(stub, 0, PAGE);
	memset(pram, 0, PRAM_SIZE);
	memset(fb, 0x20, fb_size);
	if (disk_path && !root_pair) {
		int fd = open(disk_path, O_RDONLY);
		struct stat st;
		void *disk;

		if (fd < 0) {
			perror(disk_path);
			return 1;
		}
		if (fstat(fd, &st) != 0 || !S_ISREG(st.st_mode) || st.st_size < 512 || (uint64_t)st.st_size > SIZE_MAX - 511) {
			fprintf(stderr, "%s: expected a disk image of at least 512 bytes\n", disk_path);
			close(fd);
			return 1;
		}
		disk = mmap(NULL, st.st_size, PROT_READ, MAP_PRIVATE, fd, 0);
		if (disk == MAP_FAILED) {
			perror(disk_path);
			close(fd);
			return 1;
		}
		close(fd);
		vblk.disk = disk;
		vblk.disk_file_bytes = st.st_size;
		vblk.disk_bytes = (vblk.disk_file_bytes + 511) & ~511ULL;
	} else {
		static const uint8_t blank_disk[512] = "ANDOSBLK";

		vblk.disk_bytes = 4u * 1024u * 1024u;
		vblk.disk = blank_disk;
		vblk.disk_file_bytes = sizeof(blank_disk);
	}
	{
		uint32_t insn[2] = { 0xD4000002u, 0x14000000u }; /* hvc #0; b . */

		memcpy(stub, insn, sizeof(insn));
	}
	if (load_kernel(kernel, &entry, &kern_end) != 0) {
		return 1;
	}
	hf = fopen(hello, "rb");
	if (!hf) {
		perror(hello);
		return 1;
	}
	fseek(hf, 0, SEEK_END);
	hello_len = ftell(hf);
	rewind(hf);
	rd_pa = kern_end;
	rd_size = ((uint64_t)hello_len + PAGE - 1) & ~(uint64_t)(PAGE - 1);
	if (rd_pa + rd_size >= PHYS_BASE + mem_size) {
		fprintf(stderr, "root image does not fit\n");
		return 1;
	}
	if (fread(guest(rd_pa), 1, (size_t)hello_len, hf) != (size_t)hello_len) {
		fprintf(stderr, "short root image\n");
		return 1;
	}
	fclose(hf);
	if (root_pair) {
		FILE *sf = fopen(disk_path, "rb");
		long n;

		if (!sf) {
			perror(disk_path);
			return 1;
		}
		fseek(sf, 0, SEEK_END);
		n = ftell(sf);
		rewind(sf);
		rd1_pa = rd_pa + rd_size;
		rd1_size = ((uint64_t)n + PAGE - 1) & ~(uint64_t)(PAGE - 1);
		if (rd1_pa + rd1_size >= PHYS_BASE + mem_size ||
		    fread(guest(rd1_pa), 1, (size_t)n, sf) != (size_t)n) {
			fprintf(stderr, "small image does not fit\n");
			return 1;
		}
		fclose(sf);
		fprintf(stderr, "md0 %#llx (%llu bytes) md1 %#llx (%ld bytes)\n",
		    (unsigned long long)rd_pa, (unsigned long long)hello_len,
		    (unsigned long long)rd1_pa, n);
	}

	err = hv_vm_create(NULL);
	if (err) {
		die("hv_vm_create", err);
	}
	hv_gic_get_distributor_base_alignment(&dist_align);
	hv_gic_get_redistributor_base_alignment(&redist_align);
	hv_gic_get_redistributor_size(&redist_size);
	gic_dist = IO_BASE;
	gic_redist = IO_BASE + 0x20000;
	if (redist_align && gic_redist % redist_align) {
		gic_redist = (gic_redist + redist_align - 1) & ~(redist_align - 1);
	}
	gic_redist_size = redist_size ? redist_size : 0x20000;
	fprintf(stderr, "gic dist %#llx redist %#llx size %#llx align d %#zx r %#zx\n",
	    (unsigned long long)gic_dist, (unsigned long long)gic_redist,
	    (unsigned long long)gic_redist_size, dist_align, redist_align);
	gic = hv_gic_config_create();
	err = hv_gic_config_set_distributor_base(gic, gic_dist);
	if (err) {
		die("gic dist", err);
	}
	err = hv_gic_config_set_redistributor_base(gic, gic_redist);
	if (err) {
		die("gic redist", err);
	}
	err = hv_gic_create(gic);
	if (err) {
		die("hv_gic_create", err);
	}
	err = hv_vm_map(ram, PHYS_BASE, mem_size, HV_MEMORY_READ | HV_MEMORY_WRITE | HV_MEMORY_EXEC);
	if (err) {
		die("map ram", err);
	}
	err = hv_vm_map(stub, STUB_PA, PAGE, HV_MEMORY_READ | HV_MEMORY_WRITE | HV_MEMORY_EXEC);
	if (err) {
		die("map stub", err);
	}
	err = hv_vm_map(pram, pram_pa, PRAM_SIZE, HV_MEMORY_READ | HV_MEMORY_WRITE);
	if (err) {
		die("map pram", err);
	}
	err = hv_vm_map(fb, FB_PA, fb_size,
	    HV_MEMORY_READ | HV_MEMORY_WRITE);
	if (err) {
		die("map fb", err);
	}
	hkgpu_mem = calloc(1, HKGPU_XNU_BELL_PA - HKGPU_XNU_CTRL_PA);
	if (!hkgpu_mem) {
		die("hkgpu mem", 0);
	}
	err = hv_vm_map(hkgpu_mem, HKGPU_XNU_CTRL_PA, HKGPU_XNU_BELL_PA - HKGPU_XNU_CTRL_PA,
	    HV_MEMORY_READ | HV_MEMORY_WRITE);
	if (err) {
		die("map hkgpu", err);
	}
	if (apk_probe) {
		err = hv_vm_map(apk_probe, 0x47000000, HKGPU_APK_LEGACY_SPAN, HV_MEMORY_READ | HV_MEMORY_WRITE);
		if (err) die("map APK GPU queue", err);
		if (!apk_host_delay_ms) offer_apk_queue();
	}
#ifdef ANDOS_HVF_VULKAN
	gl_mem = calloc(1, HKGPU_GL_BELL_PA - HKGPU_GL_CTRL_PA);
	if (!gl_mem) {
		die("gl ring", 0);
	}
	err = hv_vm_map(gl_mem, HKGPU_GL_CTRL_PA, HKGPU_GL_BELL_PA - HKGPU_GL_CTRL_PA,
	    HV_MEMORY_READ | HV_MEMORY_WRITE);
	if (err) {
		die("map gl ring", err);
	}
#endif

	dt_pa = rd1_size ? rd1_pa + rd1_size : rd_pa + rd_size;
	dt_len = build_tree(dt_pa, rd_pa, rd_size, rd1_pa, rd1_size);
	ba_pa = (dt_pa + dt_len + PAGE - 1) & ~(uint64_t)(PAGE - 1);
	top = ba_pa + PAGE;
	ba = guest(ba_pa);
	memset(ba, 0, sizeof(*ba));
	ba->revision = 2;
	ba->version = 2;
	ba->virtBase = KERNEL_VIRT_BASE;
	ba->physBase = PHYS_BASE;
	ba->memSize = mem_size;
	ba->memSizeActual = mem_size;
	ba->topOfKernelData = top;
	ba->video.base = FB_PA;
	ba->video.display = (root_pair && rd_size >= 64u * 1024u * 1024u) ? 1 : 0;
	ba->video.row = fb_row;
	ba->video.width = FB_WIDTH;
	ba->video.height = FB_HEIGHT;
	ba->video.depth = 32;
	ba->deviceTreeP = dt_pa - (PHYS_BASE - KERNEL_VIRT_BASE);
	ba->deviceTreeLength = dt_len;
	snprintf(ba->commandLine, sizeof(ba->commandLine),
	    apk_probe ? "debug=0x8 serial=3 -v cpus=1 rd=md0 apk_boot=1 virtio_blk=1 apk_scanout=1 gl=1 glblit=0 apk_draw_pa=0x47000000"
	    : disk_boot ? "debug=0x8 serial=3 -v cpus=1 rd=md0 apk_boot=1 virtio_blk=1"
	    : root_pair && rd_size >= 64u * 1024u * 1024u
	    ? "debug=0x8 serial=3 cpus=1 rd=md0 virtio_andos=1 fb_pa=0x60000000"
#ifdef ANDOS_HVF_VULKAN
	    " gl=1"
#endif
	    : root_pair ? "debug=0x8 serial=3 -v cpus=1 rd=md0"
	    : disk_path ? "debug=0x8 serial=3 -v cpus=1 rd=md0 virtio_blk=1 apfs_check=6 apfs_mnt=/"
	    : "debug=0x8 serial=3 -v cpus=1 rd=md0 virtio_blk=1");
	if (metal_board) {
		strlcat(ba->commandLine, " apk_scanout=1 fbscale=2 fb_beat=0", sizeof(ba->commandLine));
		if (media_pending) strlcat(ba->commandLine, " surftrace=64", sizeof(ba->commandLine));
	}
	if (reims) {
		reims_start(reims);
		strlcat(ba->commandLine, " hk_reims=1", sizeof(ba->commandLine));
		if (panel_dir) strlcat(ba->commandLine, " fb_filter=0", sizeof(ba->commandLine));
	}
	fprintf(stderr, "dt %#llx len %#x boot_args %#llx top %#llx\n%s\n",
	    (unsigned long long)dt_pa, dt_len, (unsigned long long)ba_pa,
	    (unsigned long long)top, ba->commandLine);

	err = hv_vcpu_create(&vcpu, &exitp, NULL);
	if (err) {
		die("hv_vcpu_create", err);
	}
	hv_vcpu_set_sys_reg(vcpu, HV_SYS_REG_MPIDR_EL1, 0);
	hv_vcpu_set_sys_reg(vcpu, HV_SYS_REG_SCTLR_EL1, 0);
	hv_vcpu_set_reg(vcpu, HV_REG_PC, entry);
	hv_vcpu_set_reg(vcpu, HV_REG_X0, ba_pa);
	hv_vcpu_set_reg(vcpu, HV_REG_X1, 0);
	hv_vcpu_set_reg(vcpu, HV_REG_CPSR, 0x3c5);
	sys_icache_invalidate(ram, kern_end - PHYS_BASE);
	sys_icache_invalidate(stub, PAGE);

#ifdef ANDOS_HVF_VULKAN
	vk_host_init();
#endif
	signal(SIGALRM, on_alarm);
	alarm(widgets ? 180 : root_pair && mem_size > 0x40000000ULL ? 420 : disk_boot || root_pair ? 90 : disk_path ? 45 : 25);
	{
	time_t draw_at = 0;
	int saw_draw = 0;
	unsigned snapped = 0;
	uint32_t screen_seq = 0;
	int board_ready = 0;
	unsigned colored_frames = 0;
	int waiting_for_rings = 0;
	time_t widget_snapshot = time(NULL) + 30;
	for (steps = 0; steps < 40000000; steps++) {
		uint64_t esr, pc = 0;
		uint32_t ec;

		err = hv_vcpu_run(vcpu);
		if (err) {
			die("hv_vcpu_run", err);
		}
		if (root_pair && rd_size >= 64u * 1024u * 1024u && (saw_draw || saw_gpu_line)) {
			saw_draw = 1;
			if (draw_at == 0) {
				draw_at = time(NULL);
				fprintf(stderr, "\n[SpringBoard is up, waiting for the software renderer]\n");
			}
		}
		int capture = post_draws > snapped && snapped < 8 && uart_len && uart_log[uart_len - 1] == '\n';
		if (metal_board) {
			uint32_t *screen = (uint32_t *)((uint8_t *)fb + FB_ROW);
			uint32_t seq = __atomic_load_n(screen + 1, __ATOMIC_ACQUIRE);
			int stable = screen[0] == 0x484b5343 && seq && !(seq & 1);
			int new_frame = stable && seq != screen_seq;
			if (new_frame) {
				screen_seq = seq;
				if (board_ready) {
					snapped++;
					int visible = has_color(fb, fb_row) && (!widgets || has_widget_content(fb, fb_row));
					colored_frames = visible ? colored_frames + 1 : 0;
				}
			}
			uint8_t rings = __atomic_load_n(&ring_progress, __ATOMIC_ACQUIRE);
			if (luma_xpc && new_frame && luma_frames < LumaFrames && luma_star_visible(fb, fb_row, luma_frames)) {
				char path[PATH_MAX];
				int n = snprintf(path, sizeof(path), "%s/luma-%u.ppm", panel_dir, luma_frames);
				if (n < 0 || (size_t)n >= sizeof(path)) die("Luma path", -1);
				write_panel_to(fb, path, fb_row);
				fprintf(stderr, "[ok] Luma frame %u at scanout %u\n", luma_frames++, seq);
			}
			if (prism && new_frame) {
				uint64_t now = clock_gettime_nsec_np(CLOCK_UPTIME_RAW);
				int first = hk_prism_visible(fb, fb_row, prism_frames);
				if (first || (prism_refresh && now >= prism_refresh && hk_prism_visible(fb, fb_row, prism_frames - 1))) {
					char path[PATH_MAX];
					unsigned frame = first ? prism_frames++ : prism_frames - 1;
					int n = snprintf(path, sizeof(path), "%s/prism-%u.ppm", panel_dir, frame);
					if (n < 0 || (size_t)n >= sizeof(path)) die("Prism path", -1);
					write_panel_to(fb, path, fb_row);
					if (first) fprintf(stderr, "[ok] Prism frame %u at scanout %u\n", frame, seq);
					prism_refresh = first ? now + 150000000ULL : 0;
				}
			}
			capture = stable && !media_pending && !player_pending && !prism_pending && !luma_pending &&
			    (luma ? snapped >= 3 && luma_visible(fb, fb_row) : hk_panel_ready(colored_frames, widgets, rings));
			if (widgets && colored_frames >= 3 && rings != HK_RINGS_READY && !waiting_for_rings) {
				fprintf(stderr, "\n[widgets] waiting for ActivityRingsUI readbacks empty=%d filled=%d\n",
				    !!(rings & HK_RING_EMPTY), !!(rings & HK_RING_FILL));
				waiting_for_rings = 1;
			}
			if (widgets && board_ready && new_frame && !capture && time(NULL) >= widget_snapshot) {
				char path[PATH_MAX];
				int n = snprintf(path, sizeof(path), "%s/widgets-pending.ppm", panel_dir);
				if (n < 0 || (size_t)n >= sizeof(path)) die("widget path", -1);
				write_panel_to(fb, path, fb_row);
				widget_snapshot = time(NULL) + 30;
			}
		}
		if (panel_dir && capture) {
			char path[PATH_MAX];
			int n = metal_board ? snprintf(path, sizeof(path), "%s/springboard.ppm", panel_dir)
			    : snprintf(path, sizeof(path), "%s/panel-%u.ppm", panel_dir, ++snapped);
			if (n < 0 || (size_t)n >= sizeof(path)) die("panel path", -1);
			write_panel_to(fb, path, fb_row);
			if (metal_board) {
				__atomic_store_n(&reims_stopping, 1, __ATOMIC_RELEASE);
				if (pthread_join(reims_thread, NULL)) die("stop reims", -1);
				if (widgets) {
					fprintf(stderr, "\n[ok] Weather and Calendar content visible for three frames\n");
					fprintf(stderr, "[ok] ActivityRingsUI empty and filled readbacks complete\n");
				}
				fprintf(stderr, "\n[ok] SpringBoard submitted %u display frames\n", snapped);
				return 0;
			}
		}
		while (root_pair && post_draws > snapped && snapped < 8) {
			char path[80];

			snapped++;
			snprintf(path, sizeof(path), "/tmp/andos-hvf-boot/panel-%u.ppm", snapped);
			fprintf(stderr, "\n[frame %u is in the panel]\n", snapped);
			write_panel_to(fb, path, FB_ROW);
		}
		if (saw_draw && time(NULL) - draw_at >= 90) {
			alarm(0);
			write_panel(fb);
			write_scanout();
			fprintf(stderr, "\n[ok] lock screen had time to reach the panel\n");
			fprintf(stderr, "andos-gpu: frames %u doorbells %u completed %u\n",
			    hkgpu_frames, hkgpu_doorbells,
			    hkgpu_mem ? ((struct hkgpu_ctrl *)hkgpu_mem)->completed_frame : 0);
#ifdef ANDOS_HVF_VULKAN
			fprintf(stderr, "andos-gl: steady %u setup %u shaders %u pipelines %u draws %u frames %u doorbells %u spirv %u/%u\n",
			    gl_steady, gl_setup, gl_shaders, gl_pipes, gl_draws, gl_frames, gl_doorbells, gl_spirv_ok, gl_spirv_fail);
			vk_host_shutdown("/tmp/andos-hvf-boot/vulkan-frame.ppm");
#endif
			return 0;
		}
		if (disk_boot) {
			int result = disk_boot_result();
			if (apk_probe && check_apk_queue() < 0) {
				fprintf(stderr, "[failed] malformed guest GPU queue\n");
				return 1;
			}

			if (result < 0) {
				fprintf(stderr, "\n[failed] iOS disk boot did not reach SpringBoard\n");
				return 1;
			}
			if (result > 0 && vblk.interrupt_acks != 0) board_ready = 1;
			if (board_ready && !metal_board && (!apk_probe || (apk_context && apk_renderer && apk_draws))) {
				alarm(0);
				if (apk_probe) fprintf(stderr, "[ok] verified CoreAnimation context, accelerated renderer and %u draw commands; no host rasterization\n", apk_draws);
				fprintf(stderr, "\n[ok] iOS APFS, dyld shared cache, launchd and SpringBoard; %u virtio-blk IRQ acknowledgements\n",
				    vblk.interrupt_acks);
				return 0;
			}
		} else if (root_pair && rd_size < 64u * 1024u * 1024u) {
			if (strstr(uart_log, "=== init: process 1") &&
			    strstr(uart_log, "=== init: done ===")) {
				alarm(0);
				write_panel(fb);
				fprintf(stderr, "\n[ok] stage0 mounted md1 and init finished\n");
				return 0;
			}
		} else if (disk_path) {
			if (strstr(uart_log, "apfs-check: entries") &&
			    strstr(uart_log, "apfs-check: errors 0")) {
				alarm(0);
				fprintf(stderr, "\n[ok] the kernel read the APFS volume over virtio-blk\n");
				return 0;
			}
		} else if (uart_len > 24 && strstr(uart_log, "Hello from user space on Darwin!") &&
		    strstr(uart_log, "virtio-blk: /dev/rvblk0") &&
		    strstr(uart_log, "MiniIOMobileFramebuffer: display")) {
			alarm(0);
			fprintf(stderr, "\n[ok] hello, virtio-blk and the framebuffer are up\n");
			return 0;
		}
		if (exitp->reason == HV_EXIT_REASON_VTIMER_ACTIVATED) {
			timer_fire(vcpu);
			continue;
		}
		if (exitp->reason != HV_EXIT_REASON_EXCEPTION) {
			fprintf(stderr, "exit reason %u\n", exitp->reason);
			break;
		}
		esr = exitp->exception.syndrome;
		ec = (uint32_t)((esr >> 26) & 0x3f);
		hv_vcpu_get_reg(vcpu, HV_REG_PC, &pc);
		if (ec == 0x16 || ec == 0x17) {
			uint64_t fn = 0;

			hv_vcpu_get_reg(vcpu, HV_REG_X0, &fn);
			if (pc == STUB_PA) {
				fprintf(stderr, "\n[kernel returned]\n");
				break;
			}
			psci(vcpu, fn);
			timer_check(vcpu);
			continue;
		}
		if (ec == 0x18) {
			emulate_sys(vcpu, esr);
			timer_check(vcpu);
			continue;
		}
		if (ec == 0x1) {
			hv_vcpu_set_reg(vcpu, HV_REG_PC, pc + 4);
			timer_check(vcpu);
			continue;
		}
		if (ec == 0x24 || ec == 0x25) {
			uint64_t ipa = exitp->exception.physical_address;

			if (emulate_hkgpu(vcpu, ipa) ||
#ifdef ANDOS_HVF_VULKAN
			    emulate_glring(vcpu, ipa) ||
#endif
			    emulate_uart(vcpu, esr, ipa) || emulate_vblk(vcpu, esr, ipa)) {
				timer_check(vcpu);
				continue;
			}
		}
		fprintf(stderr, "\nexception ec %#x esr %#llx pc %#llx far %#llx ipa %#llx\n",
		    ec, (unsigned long long)esr, (unsigned long long)pc,
		    (unsigned long long)exitp->exception.virtual_address,
		    (unsigned long long)exitp->exception.physical_address);
		break;
	}
	fprintf(stderr, "\nstopped after %u exits, uart %zu bytes\n", steps, uart_len);
	fwrite(uart_log, 1, uart_len > 4000 ? 4000 : uart_len, stderr);
	return 1;
	}
}
