/* virtio-hakios, the first frame (docs/native-apk.md, step 3).
 * Addresses sit in the HVF guest RAM, under the 64 MB window and clear of
 * the mailbox (0x80004000) and the image (0x80080000). The production ring
 * is 1 MB; this proof uses 64 KB, which is all the layout has room for. */
#ifndef HAKIOS_HKGPU_H
#define HAKIOS_HKGPU_H

#define HKGPU_CTRL_PA     0x80028000ULL
#define HKGPU_RING_PA     0x80100000ULL
#define HKGPU_RING_SIZE   65536u

/* The running kernel (boot-arg virtio_hakios=1) keeps its own window outside RAM.
 * The doorbell page is not mapped in stage-2: one store there is one VM exit.
 * MiniIOMobileFramebuffer.cpp duplicates these numbers. */
#define HKGPU_XNU_CTRL_PA 0x4f000000ULL
#define HKGPU_XNU_RING_PA 0x4f010000ULL
#define HKGPU_XNU_RING_SIZE 0xF0000u
#define HKGPU_XNU_BELL_PA 0x4f100000ULL

/* A second ring for the window server's draw stream. The kernel does not write it. */
#define HKGPU_GL_CTRL_PA  0x4e000000ULL
#define HKGPU_GL_RING_PA  0x4e010000ULL
#define HKGPU_GL_RING_SIZE 0xF0000u
#define HKGPU_GL_BELL_PA  0x4e100000ULL

#define HKGPU_CREATE_IMAGE 1u
#define HKGPU_SHADER       3u
#define HKGPU_PIPELINE     4u
#define HKGPU_DRAW         5u
#define HKGPU_BARRIER      6u
#define HKGPU_FRAME_END    7u
#define HKGPU_TEX          10u          /* id, width, height, y0, then BGRA rows */
#define HKGPU_UNIFORM      11u
#define HKGPU_TARGET       12u
#define HKGPU_TEX_ROWS     13u
#define HKGPU_TEX_DELETE   14u
#define HKGPU_TEX_COPY     15u
#define HKGPU_READ_PIXELS  16u
#define HKGPU_TEX_RECT     17u
#define HKGPU_TEX_BLIT     18u
#define HKGPU_TEX_RGBA16F  19u
#define HKGPU_UNIFORM_VALUE 20u
#define HKGPU_TEX_ALPHA_ROWS 21u
#define HKGPU_DRAW_INDEXED 22u
#define HKGPU_READ_PIXELS_BULK 23u
#define HKGPU_TEX_ALPHA_RECT 24u
#define HKGPU_APK_FINISH   25u
#define HKGPU_APK_QUERY    26u
#define HKGPU_APK_SAMPLER  27u
#define HKGPU_APK_MIPMAP   28u
#define HKGPU_APK_DELETE_SHADER 29u
#define HKGPU_APK_DELETE_PROGRAM 30u
#define HKGPU_APK_TEXTURE_UNITS 31u
#define HKGPU_APK_CONTEXT 32u
#define HKGPU_QUERY_SHADER  1u
#define HKGPU_QUERY_PROGRAM 2u
#define HKGPU_QUERY_FBO     3u
#define HKGPU_APK_LOG_BYTES 384u
#define HKGPU_APK_CAP_COMPACT_UNIFORM 1u
#define HKGPU_APK_CAP_FRAMEBUFFER_FETCH 2u
#define HKGPU_APK_CAP_ALPHA_UPLOAD 4u
#define HKGPU_APK_CAP_INDEXED_DRAW 8u
#define HKGPU_APK_CAP_BULK_READBACK 16u
#define HKGPU_APK_CAP_ALPHA_RECT 32u
#define HKGPU_APK_CAP_NOTIFY 64u
#define HKGPU_APK_CAP_FINISH 128u
#define HKGPU_APK_CAP_GLES_STATUS 256u
#define HKGPU_APK_CAP_WAIT_IRQ 512u
#define HKGPU_APK_CAP_RESOURCE_DELETE 1024u
#define HKGPU_APK_CAP_TEXTURE_UNITS 2048u
#define HKGPU_APK_CAP_CONTEXT_ERRORS 4096u
#define HKGPU_APK_CONTEXTS 8u
#define HKGPU_APK_SAMPLERS 16u
#define HKGPU_APK_PROGRAMS 192u
#define HKGPU_APK_DRAW_VERTICES 1536u
#define HKGPU_APK_QUEUE_OFFSET 0x100u
#define HKGPU_APK_QUEUE_SLOTS 6u
#define HKGPU_APK_SLOT_BYTES (HKGPU_GL_RING_SIZE / HKGPU_APK_QUEUE_SLOTS)
#define HKGPU_APK_READBACK_OFFSET 0x2000u
#define HKGPU_APK_READBACK_BYTES (0x10000u - HKGPU_APK_READBACK_OFFSET - 16u)
#define HKGPU_APK_LEGACY_SPAN (HKGPU_GL_BELL_PA - HKGPU_GL_CTRL_PA + 0x10000u)
#define HKGPU_APK_BULK_READBACK_OFFSET HKGPU_APK_LEGACY_SPAN
#define HKGPU_APK_BULK_READBACK_BYTES (0x500000u - 16u)
#define HKGPU_APK_BULK_SPAN (HKGPU_APK_BULK_READBACK_OFFSET + HKGPU_APK_BULK_READBACK_BYTES + 16u)

struct hkgpu_apk_queue {
	unsigned int lengths[HKGPU_APK_QUEUE_SLOTS];
	unsigned int host_caps;
	unsigned int notification_armed;
	unsigned int host_generation;
	unsigned int guest_generation;
	unsigned long long discard_through;
	unsigned long long finish_ticket;
	unsigned int finish_ok;
	unsigned int gl_error;
	unsigned long long query_ticket;
	unsigned int query_value;
	char query_log[HKGPU_APK_LOG_BYTES];
	struct { unsigned int owner, error; } contexts[HKGPU_APK_CONTEXTS];
};

struct hkgpu_apk_readback {
	unsigned int size;
	unsigned int reserved;
	unsigned long long ticket;
	unsigned char pixels[];
};

struct hkgpu_ctrl {
	volatile unsigned int version;
	volatile unsigned int features;
	volatile unsigned int prod;
	volatile unsigned int cons;
	volatile unsigned int completed_frame;
	volatile unsigned int front_surface;
	volatile unsigned int create_seq;
	volatile unsigned int create_status;
	volatile unsigned long create_ipa;
	volatile unsigned long vsync_cntvct;
	volatile unsigned long epoch_host_ns;
	volatile unsigned long epoch_cntvct;
	volatile unsigned long doorbell;
};

struct hkgpu_rec {
	unsigned int op;
	unsigned int bytes;
	unsigned long seq;
};

/* CREATE_IMAGE payload. clear is the step-3 fill: B8G8R8A8 in a little-endian word. */
struct hkgpu_create {
	unsigned int surface_id;
	unsigned int width;
	unsigned int height;
	unsigned int format;
	unsigned int usage;
	unsigned int clear;
};

struct hkgpu_frame_end {
	unsigned int frame_id;
	unsigned int surface_id;
};

#endif
