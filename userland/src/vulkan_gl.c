/*
 * hakios.gl.h for the virtio-hakios draw ring. eagl.c stays the OpenGL ES front;
 * this file is the library behind it. Calls that carry a draw are appended to the
 * ring mapped from IOMobileFramebuffer (memory type 2). One store to the doorbell
 * page ends a frame. The other gl* entry points are generated beside this file.
 */
#include <IOKit/IOKitLib.h>
#include <mach/mach.h>
#include <mach/mach_time.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>

#ifdef HAKIOS_APK_GPU
#include <arm_neon.h>
#include "../../xnu/files/bsd/sys/hakios.apkgpu.h"
#endif

#include "../../xnuloader/bootstub/hkgpu.h"

#ifdef HAKIOS_APK_GPU
#define HKGPU_WRITE_BYTES HKGPU_APK_SLOT_BYTES
#else
#define HKGPU_WRITE_BYTES HKGPU_GL_RING_SIZE
#endif

typedef unsigned int GLenum;
typedef int GLint;
typedef int GLsizei;
typedef unsigned int GLuint;
typedef unsigned char GLboolean;
typedef signed int GLbitfield;
typedef float GLfloat;
typedef intptr_t GLintptr;
typedef int64_t GLsizeiptr;
typedef char GLchar;
typedef unsigned char GLubyte;
typedef void GLvoid;

#define GL_FALSE 0
#define GL_TRUE 1
#define GL_VENDOR 0x1f00
#define GL_RENDERER 0x1f01
#define GL_VERSION 0x1f02
#define GL_EXTENSIONS 0x1f03
#define GL_NUM_EXTENSIONS 0x821d
#define GL_TEXTURE_2D 0x0de1
#define GL_FRAMEBUFFER 0x8d40
#define GL_ARRAY_BUFFER 0x8892
#define GL_TEXTURE_BINDING_2D 0x8069
#define GL_FRAMEBUFFER_BINDING 0x8ca6
#define GL_MAX_TEXTURE_SIZE 0x0d33
#define GL_MAX_VIEWPORT_DIMS 0x0d3a
#define GL_MAX_VERTEX_ATTRIBS 0x8869
#define GL_MAX_TEXTURE_IMAGE_UNITS 0x8872
#define GL_COMPILE_STATUS 0x8b81
#define GL_LINK_STATUS 0x8b82
#define GL_INFO_LOG_LENGTH 0x8b84
#define GL_SHADING_LANGUAGE_VERSION 0x8b8c
#define GL_FRAGMENT_SHADER 0x8b30
#define GL_VERTEX_SHADER 0x8b31
#define GL_FRAMEBUFFER_COMPLETE 0x8cd5
#define GL_FRAMEBUFFER_INCOMPLETE_ATTACHMENT 0x8cd6
#define GL_FRAMEBUFFER_INCOMPLETE_MISSING_ATTACHMENT 0x8cd7
#define GL_OUT_OF_MEMORY 0x0505
#define GL_DELETE_STATUS 0x8b80
#define GL_INVALID_ENUM 0x0500
#define GL_INVALID_VALUE 0x0501
#define GL_INVALID_OPERATION 0x0502
#define GL_TEXTURE_MIN_FILTER 0x2801
#define GL_TEXTURE_MAG_FILTER 0x2800
#define GL_TEXTURE_WRAP_S 0x2802
#define GL_TEXTURE_WRAP_T 0x2803
#define GL_MAJOR_VERSION 0x821b
#define GL_MINOR_VERSION 0x821c
#define GL_CURRENT_PROGRAM 0x8b8d
#define GL_TEXTURE 0x1702
#define GL_UNSIGNED_BYTE 0x1401
#define GL_FLOAT 0x1406
#define GL_HALF_FLOAT 0x140b
#define GL_UNSIGNED_SHORT 0x1403
#define GL_UNSIGNED_INT 0x1405
#define GL_RGB 0x1907
#define GL_RGBA 0x1908
#define GL_RGBA16F 0x881a
#define GL_BGRA 0x80e1
#define GL_ALPHA 0x1906
#define GL_LUMINANCE_ALPHA 0x190a
#define GL_RED 0x1903
#define GL_RG 0x8227
#define GL_COLOR_BUFFER_BIT 0x4000
#define GL_SCISSOR_TEST 0x0c11
#define GL_BLEND 0x0be2
#define GL_SCISSOR_BOX 0x0c10
#define GL_VIEWPORT 0x0ba2
#define GL_READ_FRAMEBUFFER 0x8ca8
#define GL_DRAW_FRAMEBUFFER 0x8ca9
#define GL_READ_FRAMEBUFFER_BINDING 0x8caa
#define GL_COLOR_ATTACHMENT0 0x8ce0
#define GL_FRAMEBUFFER_ATTACHMENT_OBJECT_TYPE 0x8cd0
#define GL_FRAMEBUFFER_ATTACHMENT_OBJECT_NAME 0x8cd1
#define MAX_TEX 1024
#define MAX_FBO 256
#define MAX_ATTRIB 8
#ifdef HAKIOS_APK_GPU
#define DRAW_ATTRIBS 5
#else
#define DRAW_ATTRIBS MAX_ATTRIB
#endif

struct gpu_tex {
	struct hakios_gl *owner;
	GLuint id;
	int w, h;
	int uploaded;
	uint8_t *px;
#ifdef HAKIOS_APK_GPU
	int gpu_written, cpu_valid, deleted, half_float, packed_alpha;
	uint32_t surface;
	uint32_t sampler[4];
	GLenum fbo_status;
	int sampler_sent, mipmap, mipmap_sent;
#endif
};
struct gpu_fbo {
	struct hakios_gl *owner;
	GLuint id;
	GLuint color;
};
struct gpu_attrib {
	int on, size, stride;
	GLenum type;
	const uint8_t *ptr;
};

static struct gpu_tex gtex[MAX_TEX];
static struct gpu_fbo gfbo[MAX_FBO];
#ifdef HAKIOS_APK_GPU
static struct gpu_tex *texture_cache[MAX_TEX];
static struct gpu_fbo *framebuffer_cache[MAX_FBO];
#endif
struct hakios_gl {
	int version;
	uint32_t token, slot;
	struct hakios_gl *next;
	struct gpu_attrib gattr[MAX_ATTRIB];
	GLuint draw_fbo, read_fbo, bound_program;
	GLuint unit_tex[HKGPU_APK_SAMPLERS];
	unsigned tex_unit;
	int scissor_on, blend_on, mvp_set;
	GLenum blend_factors[4], blend_equations[2];
	float line_width;
	int scissor_box[4], view_box[4], unpack_row, pack_row, unpack_alignment;
	float clear_color[4], mvp[16];
	GLenum error;
};

static const struct hakios_gl initial_state = {
	.blend_factors = {1, 0, 1, 0}, .blend_equations = {0x8006, 0x8006},
	.line_width = 1.f, .unpack_alignment = 4,
	.mvp = {1, 0, 0, 0, 0, 1, 0, 0, 0, 0, 1, 0, 0, 0, 0, 1}
};
static struct hakios_gl default_gl;
static __thread struct hakios_gl *current_state;
static int screen_clears, other_clears;

static struct hakios_gl *
gl_state(void)
{
	if (current_state) return current_state;
	if (!default_gl.unpack_alignment) default_gl = initial_state;
	return &default_gl;
}

static void
set_error(GLenum error)
{
	if (!gl_state()->error) gl_state()->error = error;
}

static void release_context_bindings(struct hakios_gl *gl);

static struct {
	volatile uint32_t version, features, prod, cons, completed_frame, front_surface, create_seq, create_status;
	volatile uint64_t create_ipa, vsync_cntvct, epoch_host_ns, epoch_cntvct, doorbell;
} *ctrl;
static uint8_t *ring;
#ifdef HAKIOS_APK_GPU
static struct hkgpu_apk_queue *apk_queue;
static io_connect_t apk_notify_port;
static unsigned apk_host_caps;
static uint32_t apk_generation;
static uint32_t sent_context, next_context;
static GLuint sent_extra_units[HKGPU_APK_SAMPLERS - 4];
static int apk_ensure_generation(void);
static int apk_fetch_requested = 1;
static int apk_timing;

static int
apk_framebuffer_fetch(void)
{
	return apk_fetch_requested && (apk_host_caps & HKGPU_APK_CAP_FRAMEBUFFER_FETCH);
}

static void
apk_report_wait(const char *kind, uint64_t start, mach_timebase_info_data_t scale)
{
	if (!apk_timing) return;
	uint64_t duration = (mach_continuous_time() - start) * scale.numer / scale.denom / 1000;
	if (duration < 1000) return;
	uint64_t now = mach_absolute_time() * scale.numer / scale.denom / 1000;
	char line[96];
	int length = snprintf(line, sizeof(line), "tl: f %s %llu at %llu\n", kind,
	    (unsigned long long)duration, (unsigned long long)now);
	if (length > 0 && (size_t)length < sizeof(line)) write(2, line, (size_t)length);
}

static void
apk_wait_progress(uint64_t ticket)
{
	if ((apk_host_caps & HKGPU_APK_CAP_WAIT_IRQ) &&
	    __atomic_load_n((uint32_t *)((uint8_t *)ctrl + HAKIOS_APKGPU_ONLINE_OFFSET), __ATOMIC_ACQUIRE)) {
		const uint64_t args[] = {ticket, apk_generation};
		if (IOConnectCallScalarMethod(apk_notify_port, HAKIOS_APKGPU_WAIT_SELECTOR, args, 2, NULL, NULL) == KERN_SUCCESS) return;
		apk_host_caps &= ~HKGPU_APK_CAP_WAIT_IRQ;
	}
	usleep(250);
}

static int
ring_wait_for_room(uint64_t published)
{
	if (published - __atomic_load_n(&ctrl->epoch_host_ns, __ATOMIC_ACQUIRE) < HKGPU_APK_QUEUE_SLOTS) {
		return 1;
	}
	uint64_t start = mach_continuous_time();
	mach_timebase_info_data_t scale;
	mach_timebase_info(&scale);
	while (published - __atomic_load_n(&ctrl->epoch_host_ns, __ATOMIC_ACQUIRE) >= HKGPU_APK_QUEUE_SLOTS) {
		if (__atomic_load_n(&apk_queue->host_generation, __ATOMIC_ACQUIRE) != apk_generation ||
		    __atomic_load_n(&ctrl->features, __ATOMIC_ACQUIRE) != 0x484b474c) return 0;
		if ((mach_continuous_time() - start) * scale.numer / scale.denom >= 500000000) {
			apk_report_wait("queue", start, scale);
			return 0;
		}
		apk_wait_progress(published - HKGPU_APK_QUEUE_SLOTS + 1);
	}
	apk_report_wait("queue", start, scale);
	return 1;
}
#endif
static volatile uint32_t *bell;
static uint64_t seq;
static uint32_t frame_id, draws, shaders, next_id = 1;
static int frame_open; /* draws are in the ring and FRAME_END has not doorbell'd */
#define MAX_SHADER HKGPU_APK_PROGRAMS
#define SHADER_KEEP 8192
#ifdef HAKIOS_APK_GPU
struct gpu_status {
	unsigned generation;
	GLint value;
	char log[HKGPU_APK_LOG_BYTES];
};
#endif

struct compiled_shader {
	unsigned refs;
	uint32_t id, stage, length, offset;
	char source[];
};

struct gpu_shader {
	GLuint id;
	GLenum type;
	unsigned attached, deleted;
	struct hakios_gl *owner;
	struct compiled_shader *compiled;
	GLuint retired;
	char *src;
	int n;
	int sent;
#ifdef HAKIOS_APK_GPU
	struct gpu_status status;
#endif
};
struct gpu_prog {
	GLuint id, vert, frag;
	unsigned bindings, deleted;
	struct hakios_gl *owner;
	GLuint retired;
	struct compiled_shader *linked[2];
	int sent;
#ifdef HAKIOS_APK_GPU
	struct gpu_status status;
#endif
};
static struct gpu_shader gshader[MAX_SHADER];
static struct gpu_prog gprog[MAX_SHADER];
#ifdef HAKIOS_APK_GPU
static struct {
	GLuint program;
	char name[64];
	int sent;
	void *value;
	uint32_t capacity, bytes, count, kind;
} apk_uniforms[1024];
static unsigned apk_uniform_count;
#endif

static struct gpu_shader *shader_of(GLuint id);
static struct gpu_prog *prog_of(GLuint id);
static unsigned map_said;

static struct gpu_tex *
tex_of(GLuint id)
{
	int i;

	if (id == 0) {
		return NULL;
	}
#ifdef HAKIOS_APK_GPU
	struct gpu_tex **slot = &texture_cache[id % MAX_TEX];
	if (*slot != NULL && (*slot)->id == id) return *slot;
#endif
	for (i = 0; i < MAX_TEX; i++) {
		if (gtex[i].id == id) {
#ifdef HAKIOS_APK_GPU
			*slot = &gtex[i];
#endif
			return &gtex[i];
		}
	}
	return NULL;
}

static struct gpu_tex *
tex_slot(GLuint id)
{
	struct gpu_tex *t = tex_of(id);
	if (!id) return NULL;
	if (t == NULL) {
		for (unsigned i = 0; i < MAX_TEX; i++) {
			if (gtex[i].id == 0) {
				t = &gtex[i];
				break;
			}
		}
		if (t == NULL) {
			return NULL;
		}
		t->id = id;
		t->owner = gl_state();
#ifdef HAKIOS_APK_GPU
		texture_cache[id % MAX_TEX] = t;
#endif
	}
	return t;
}

static struct gpu_tex *
tex_make(GLuint id, int w, int h)
{
	if (w <= 0 || h <= 0 || w > 4096 || h > 4096) return NULL;
	struct gpu_tex *t = tex_slot(id);
	if (!t) return NULL;
	if (t->w != w || t->h != h || t->px == NULL) {
		free(t->px);
		t->px = calloc((size_t)w * (size_t)h, 4);
		t->w = w;
		t->h = h;
		t->uploaded = 0;
#ifdef HAKIOS_APK_GPU
		t->gpu_written = t->cpu_valid = t->packed_alpha = 0;
		t->sampler_sent = t->mipmap = t->mipmap_sent = 0;
		t->fbo_status = 0;
#endif
	}
	return t;
}

#ifdef HAKIOS_APK_GPU
static void
tex_expand_alpha(struct gpu_tex *texture)
{
	if (texture == NULL || texture->px == NULL || !texture->packed_alpha) return;
	for (size_t i = (size_t)texture->w * texture->h; i != 0;) {
		i--;
		uint32_t bgra = (uint32_t)texture->px[i] << 24;
		memcpy(texture->px + i * 4, &bgra, sizeof(bgra));
	}
	texture->packed_alpha = 0;
}
#endif

static struct gpu_fbo *
fbo_find(GLuint id)
{
	if (id == 0) return NULL;
#ifdef HAKIOS_APK_GPU
	struct gpu_fbo **slot = &framebuffer_cache[id % MAX_FBO];
	if (*slot != NULL && (*slot)->id == id && (*slot)->owner == gl_state()) return *slot;
#endif
	for (unsigned i = 0; i < MAX_FBO; i++) {
		if (gfbo[i].id == id && gfbo[i].owner == gl_state()) {
#ifdef HAKIOS_APK_GPU
			*slot = &gfbo[i];
#endif
			return &gfbo[i];
		}
	}
	return NULL;
}

static struct gpu_fbo *
fbo_of(GLuint id)
{
	if (id == 0) return NULL;
	struct gpu_fbo *f = fbo_find(id);
	if (f != NULL) return f;
	for (unsigned i = 0; i < MAX_FBO; i++) {
		if (gfbo[i].id == 0) {
			gfbo[i].id = id;
			gfbo[i].owner = gl_state();
#ifdef HAKIOS_APK_GPU
			framebuffer_cache[id % MAX_FBO] = &gfbo[i];
#endif
			return &gfbo[i];
		}
	}
	return NULL;
}

static struct gpu_tex *
bound_draw_tex(void)
{
	struct gpu_fbo *f = fbo_of(gl_state()->draw_fbo);

	return f != NULL ? tex_of(f->color) : NULL;
}

static void
say(const char *line)
{
	size_t n = strlen(line);

	write(2, line, n);
}

static void
ring_u32(uint8_t *dst, uint32_t v)
{
	__asm__ volatile("str %w0, [%1]" :: "r"(v), "r"(dst) : "memory");
}

static void
ring_u64(uint8_t *dst, uint64_t v)
{
	__asm__ volatile("str %x0, [%1]" :: "r"(v), "r"(dst) : "memory");
}

static void
ring_bytes(uint8_t *dst, const uint8_t *src, uint32_t n)
{
#ifdef HAKIOS_APK_GPU
	memcpy(dst, src, n);
#else
	uint32_t i = 0;
	for (; i + 8 <= n; i += 8) {
		uint64_t w;

		memcpy(&w, src + i, 8);
		ring_u64(dst + i, w);
	}
	for (; i < n; i++) {
		uint32_t b = src[i];

		__asm__ volatile("strb %w0, [%1]" :: "r"(b), "r"(dst + i) : "memory");
	}
#endif
}

static uint8_t *
ring_space(uint32_t bytes)
{
	/* 16, not 8. FRAME_END's 8-byte payload used to leave prod 8 mod 16, and the next
	 * DRAW then stored with stp q and raised SIGBUS. bytes stays a multiple of 8. */
	if (ctrl == NULL || ring == NULL || bytes > HKGPU_WRITE_BYTES - 16u) return NULL;
	uint32_t prod = ctrl->prod;
	if (prod + 16u + ((bytes + 15u) & ~15u) > HKGPU_WRITE_BYTES) return NULL;
	uint8_t *dst = ring + prod;
#ifdef HAKIOS_APK_GPU
	uint64_t published = ctrl->doorbell;
	if (prod == 0 && !ring_wait_for_room(published)) {
		return NULL;
	}
	dst += (published % HKGPU_APK_QUEUE_SLOTS) * HKGPU_APK_SLOT_BYTES;
#endif
	return dst;
}

static void
ring_commit(uint8_t *dst, uint32_t op, uint32_t bytes)
{
	uint32_t padded = (bytes + 15u) & ~15u;
	ring_u32(dst, op);
	ring_u32(dst + 4, padded);
	ring_u64(dst + 8, ++seq);
	for (uint32_t i = bytes; i < padded; i++) {
		__asm__ volatile("strb wzr, [%0]" :: "r"(dst + 16 + i) : "memory");
	}
#ifndef HAKIOS_APK_GPU
	__asm__ volatile("dmb ish" ::: "memory");
#endif
	ctrl->prod += 16u + padded;
}

static void ring_doorbell(void);

static uint8_t *
ring_reserve(uint32_t bytes)
{
#ifdef HAKIOS_APK_GPU
	if (!apk_ensure_generation() || bytes > HKGPU_WRITE_BYTES - 16u) return NULL;
	struct hakios_gl *gl = gl_state();
	if ((apk_host_caps & HKGPU_APK_CAP_CONTEXT_ERRORS) && sent_context != gl->token) {
		if (ctrl->prod + 32u > HKGPU_WRITE_BYTES) ring_doorbell();
		uint8_t *entry = ring_space(8);
		if (!entry) return NULL;
		uint32_t context[2] = {gl->slot, gl->token};
		memcpy(entry + 16, context, sizeof(context));
		ring_commit(entry, HKGPU_APK_CONTEXT, sizeof(context));
		sent_context = gl->token;
	}
	if (ctrl->prod + 16u + ((bytes + 15u) & ~15u) > HKGPU_WRITE_BYTES) ring_doorbell();
#endif
	return ring_space(bytes);
}

static int
ring_append_parts(uint32_t op, const void *payload, uint32_t payload_bytes, const void *tail, uint32_t tail_bytes)
{
	uint32_t bytes = payload_bytes + tail_bytes;
	uint8_t *dst = ring_reserve(bytes);
	if (dst == NULL) return 0;
	if (payload_bytes != 0 && payload != NULL) {
		ring_bytes(dst + 16, payload, payload_bytes);
	}
	if (tail_bytes != 0) {
		ring_bytes(dst + 16 + payload_bytes, tail, tail_bytes);
	}
	ring_commit(dst, op, bytes);
	return 1;
}

static int
ring_append(uint32_t op, const void *payload, uint32_t bytes)
{
	return ring_append_parts(op, payload, bytes, NULL, 0);
}

static void
ring_doorbell(void)
{
#ifdef HAKIOS_APK_GPU
	if (ctrl == NULL || ctrl->prod == 0 ||
	    __atomic_load_n(&ctrl->features, __ATOMIC_ACQUIRE) != 0x484b474c ||
	    __atomic_load_n(&apk_queue->host_generation, __ATOMIC_ACQUIRE) != apk_generation) {
		return;
	}
	uint64_t ticket = ctrl->doorbell + 1;
	apk_queue->lengths[(ticket - 1) % HKGPU_APK_QUEUE_SLOTS] = ctrl->prod;
	ctrl->prod = 0;
	__atomic_store_n(&ctrl->doorbell, ticket, __ATOMIC_RELEASE);
	if ((apk_host_caps & HKGPU_APK_CAP_NOTIFY) != 0 &&
	    !__atomic_exchange_n(&apk_queue->notification_armed, 1, __ATOMIC_ACQ_REL) &&
	    IOConnectCallScalarMethod(apk_notify_port, HAKIOS_APKGPU_KICK_SELECTOR, NULL, 0, NULL, NULL) != KERN_SUCCESS) {
		apk_host_caps &= ~HKGPU_APK_CAP_NOTIFY;
	}
#else
	uint64_t va;
	uint32_t id;

	if (bell == NULL || ctrl == NULL) {
		return;
	}
	id = frame_id;
	ctrl->doorbell++;
	__asm__ volatile("dsb sy" ::: "memory");
	va = (uint64_t)bell;
	__asm__ volatile("str %w1, [%0]" :: "r"(va), "r"(id) : "memory");
#endif
}

#ifdef HAKIOS_APK_GPU
static uint8_t *
apk_reserve(uint32_t size)
{
	return ring_reserve(size);
}

static int
apk_record(uint32_t op, const void *data, uint32_t size)
{
	uint8_t *record = apk_reserve(size);
	if (record == NULL) return 0;
	ring_bytes(record + 16, data, size);
	ring_commit(record, op, size);
	return 1;
}

static int
apk_wait_readback(uint64_t ticket, const char *kind)
{
	uint64_t start = mach_continuous_time();
	mach_timebase_info_data_t scale;
	mach_timebase_info(&scale);
	while (__atomic_load_n(&ctrl->epoch_host_ns, __ATOMIC_ACQUIRE) < ticket) {
		if (__atomic_load_n(&apk_queue->host_generation, __ATOMIC_ACQUIRE) != apk_generation ||
		    __atomic_load_n(&ctrl->features, __ATOMIC_ACQUIRE) != 0x484b474c) return 0;
		if ((mach_continuous_time() - start) * scale.numer / scale.denom >= 500000000) {
			apk_report_wait(kind, start, scale);
			return 0;
		}
		apk_wait_progress(ticket);
	}
	apk_report_wait(kind, start, scale);
	return 1;
}

static int
apk_gles_query(const uint32_t *words, uint32_t bytes)
{
	if (!apk_ensure_generation() || !(apk_host_caps & HKGPU_APK_CAP_GLES_STATUS) ||
	    !apk_record(HKGPU_APK_QUERY, words, bytes)) return 0;
	uint64_t ticket = ctrl->doorbell + 1;
	ring_doorbell();
	if (apk_wait_readback(ticket, "gles-query") && apk_queue->query_ticket == ticket) return 1;
	set_error(GL_INVALID_OPERATION);
	return 0;
}
#endif

static void
ring_map(void)
{
	static io_connect_t connect;
	static mach_vm_address_t address;
	static mach_vm_size_t size;

	if (ctrl != NULL) return;
	if (!address) {
		io_service_t service;
		kern_return_t kr;
		service = IOServiceGetMatchingService(0, IOServiceMatching("IOMobileFramebuffer"));
		if (service == 0) {
			return;
		}
		if (IOServiceOpen(service, mach_task_self(), 0, &connect) != 0) {
			IOObjectRelease(service);
			return;
		}
		IOObjectRelease(service);
		IOOptionBits flags = kIOMapAnywhere;
#ifdef HAKIOS_APK_GPU
		flags |= kIOMapCopybackCache;
#endif
		kr = IOConnectMapMemory64(connect, 2, mach_task_self(), &address, &size, flags);
		if (kr != 0 || size < HKGPU_GL_BELL_PA - HKGPU_GL_CTRL_PA + 4) {
			if (kr == KERN_SUCCESS) IOConnectUnmapMemory64(connect, 2, mach_task_self(), address);
			address = 0;
			if (!map_said) {
				char line[80];

				snprintf(line, sizeof(line), "hakios-gl: draw ring map failed (%d)\n", kr);
				say(line);
				map_said = 1;
			}
			IOServiceClose(connect);
			return;
		}
	}
#ifdef HAKIOS_APK_GPU
	struct hkgpu_ctrl *shared = (void *)address;
	if (__atomic_load_n(&shared->features, __ATOMIC_ACQUIRE) != 0x484b474c) {
		return;
	}
#endif
	ctrl = (void *)address;
#ifdef HAKIOS_APK_GPU
	apk_queue = (struct hkgpu_apk_queue *)((uint8_t *)ctrl + HKGPU_APK_QUEUE_OFFSET);
	apk_notify_port = connect;
	apk_host_caps = apk_queue->host_caps;
	(void)apk_ensure_generation();
	if (size < HKGPU_APK_BULK_SPAN) apk_host_caps &= ~HKGPU_APK_CAP_BULK_READBACK;
	for (unsigned i = 0; i < apk_uniform_count; i++) apk_uniforms[i].sent = 0;
#endif
	ring = (uint8_t *)address + (HKGPU_GL_RING_PA - HKGPU_GL_CTRL_PA);
	bell = (volatile uint32_t *)(address + (HKGPU_GL_BELL_PA - HKGPU_GL_CTRL_PA));
	ctrl->version = 1;
	say("hakios-gl: draw ring mapped\n");
}

#ifdef HAKIOS_APK_GPU
int
hakios_apk_gpu_ready(void)
{
	ring_map();
	return ctrl != NULL;
}

int
hakios_apk_gpu_configure(int fetch, int timing)
{
	apk_fetch_requested = fetch;
	apk_timing = timing;
	return apk_framebuffer_fetch();
}

int
hakios_apk_gpu_target(int width, int height)
{
	return ctrl != NULL && width >= 540 && height >= 1160 &&
	    height * 100 >= width * 210 && height * 100 <= width * 225;
}

static int
apk_display_target(const struct gpu_tex *target)
{
	return target != NULL && hakios_apk_gpu_target(target->w, target->h);
}

void
hakios_apk_gpu_bind_target(unsigned texture, unsigned surface, int width, int height)
{
	if (!hakios_apk_gpu_target(width, height)) return;
	struct gpu_tex *t = tex_of(texture);
	if (t != NULL) t->surface = surface;
	uint32_t rec[] = {texture, surface, (uint32_t)width, (uint32_t)height};
	apk_record(HKGPU_TARGET, rec, sizeof(rec));
}
#endif

void
vkgl_count(const char *name)
{
	(void)name;
}

struct hakios_gl *
hakios_gl_create(int version)
{
	struct hakios_gl *gl = calloc(1, sizeof(*gl));

	if (gl == NULL) {
		return NULL;
	}
	(void)gl_state();
	*gl = initial_state;
	gl->version = version;
#ifdef HAKIOS_APK_GPU
	unsigned used = 0;
	for (struct hakios_gl *other = default_gl.next; other; other = other->next) used |= 1u << other->slot;
	while (gl->slot < HKGPU_APK_CONTEXTS && (used & (1u << gl->slot))) gl->slot++;
	if (gl->slot == HKGPU_APK_CONTEXTS) {
		free(gl);
		return NULL;
	}
	do { gl->token = ++next_context; } while (!gl->token);
#endif
	gl->next = default_gl.next;
	default_gl.next = gl;
	ring_map();
	return gl;
}

int
hakios_gl_make_current(struct hakios_gl *gl)
{
	current_state = gl;
	return 1;
}

void
hakios_gl_destroy(struct hakios_gl *gl)
{
	if (!gl) return;
	if (current_state == gl) current_state = NULL;
	struct hakios_gl **link = &default_gl.next;
	while (*link && *link != gl) link = &(*link)->next;
	if (*link) *link = gl->next;
	release_context_bindings(gl);
	free(gl);
}

const char *
hakios_gl_library(void)
{
	return "virtio-hakios";
}

int
hakios_gl_surface_texture(struct hakios_gl *gl, uint32_t surface)
{
	(void)gl;
	(void)surface;
	return 0;
}

const GLubyte *
glGetString(GLenum name)
{
	switch (name) {
	case GL_VENDOR: return (const GLubyte *)"hakios";
	case GL_RENDERER: return (const GLubyte *)"virtio-hakios";
	case GL_VERSION: return (const GLubyte *)"OpenGL ES 3.0";
	case GL_SHADING_LANGUAGE_VERSION: return (const GLubyte *)"OpenGL ES GLSL ES 3.00";
#ifdef HAKIOS_APK_GPU
	case GL_EXTENSIONS:
		if (apk_framebuffer_fetch()) {
			return (const GLubyte *)"GL_OES_framebuffer_object GL_OES_rgb8_rgba8 GL_EXT_shader_framebuffer_fetch";
		}
		return (const GLubyte *)"GL_OES_framebuffer_object GL_OES_rgb8_rgba8";
#endif
	default: return (const GLubyte *)"GL_OES_framebuffer_object GL_OES_rgb8_rgba8";
	}
}

const GLubyte *
glGetStringi(GLenum name, GLuint index)
{
	static const char *const extensions[] = {"GL_OES_framebuffer_object", "GL_OES_rgb8_rgba8"};
	if (name != GL_EXTENSIONS) return NULL;
	if (index < sizeof(extensions) / sizeof(extensions[0])) return (const GLubyte *)extensions[index];
#ifdef HAKIOS_APK_GPU
	if (index == 2 && apk_framebuffer_fetch()) {
		return (const GLubyte *)"GL_EXT_shader_framebuffer_fetch";
	}
#endif
	return NULL;
}

static unsigned
texture_units(void)
{
#ifdef HAKIOS_APK_GPU
	return apk_host_caps & HKGPU_APK_CAP_TEXTURE_UNITS ? HKGPU_APK_SAMPLERS : 4;
#else
	return 8;
#endif
}

void
glGetIntegerv(GLenum pname, GLint *params)
{
	struct hakios_gl *gl = gl_state();
	if (params == NULL) {
		return;
	}
	switch (pname) {
	case GL_TEXTURE_BINDING_2D: *params = (GLint)gl->unit_tex[gl->tex_unit]; return;
	case 0x0cf2: *params = gl->unpack_row; return;
	case 0x0cf5: *params = gl->unpack_alignment; return;
	case 0x0d02: *params = gl->pack_row; return;
	case 0x80c9: *params = (GLint)gl->blend_factors[0]; return;
	case 0x80c8: *params = (GLint)gl->blend_factors[1]; return;
	case 0x80cb: *params = (GLint)gl->blend_factors[2]; return;
	case 0x80ca: *params = (GLint)gl->blend_factors[3]; return;
	case 0x8009: *params = (GLint)gl->blend_equations[0]; return;
	case 0x883d: *params = (GLint)gl->blend_equations[1]; return;
	case GL_CURRENT_PROGRAM: *params = (GLint)gl->bound_program; return;
	case GL_MAJOR_VERSION: *params = 3; return;
	case GL_MINOR_VERSION: *params = 0; return;
	case GL_NUM_EXTENSIONS:
		*params = 2;
#ifdef HAKIOS_APK_GPU
		if (apk_framebuffer_fetch()) (*params)++;
#endif
		return;
	case GL_MAX_VERTEX_ATTRIBS: *params = DRAW_ATTRIBS; return;
	case 0x84e0: *params = (GLint)(0x84c0 + gl->tex_unit); return;
	case 0x8b4d:
	case GL_MAX_TEXTURE_IMAGE_UNITS: *params = texture_units(); return;
	case GL_MAX_VIEWPORT_DIMS: params[0] = 4096; params[1] = 4096; return;
	case GL_MAX_TEXTURE_SIZE: *params = 4096; return;
	case GL_VIEWPORT:
		params[0] = gl->view_box[0];
		params[1] = gl->view_box[1];
		params[2] = gl->view_box[2];
		params[3] = gl->view_box[3];
		return;
	case GL_SCISSOR_BOX:
		params[0] = gl->scissor_box[0];
		params[1] = gl->scissor_box[1];
		params[2] = gl->scissor_box[2];
		params[3] = gl->scissor_box[3];
		return;
	case GL_READ_FRAMEBUFFER_BINDING: *params = (GLint)gl->read_fbo; return;
	case GL_FRAMEBUFFER_BINDING: *params = (GLint)gl->draw_fbo; return;
	default: *params = 256; return;
	}
}

void
glGetFramebufferAttachmentParameteriv(GLenum target, GLenum attachment, GLenum pname, GLint *params)
{
	struct gpu_fbo *f;
	GLuint which;

	if (params == NULL) {
		return;
	}
	which = target == GL_READ_FRAMEBUFFER ? gl_state()->read_fbo : gl_state()->draw_fbo;
	f = fbo_of(which);
	*params = 0;
	if (f == NULL || attachment != GL_COLOR_ATTACHMENT0 || f->color == 0) {
		return;
	}
	if (pname == GL_FRAMEBUFFER_ATTACHMENT_OBJECT_TYPE) {
		*params = GL_TEXTURE;
	} else if (pname == GL_FRAMEBUFFER_ATTACHMENT_OBJECT_NAME) {
		*params = (GLint)f->color;
	}
}

GLboolean
glIsEnabled(GLenum cap)
{
	if (cap == GL_SCISSOR_TEST) {
		return gl_state()->scissor_on ? GL_TRUE : GL_FALSE;
	}
	if (cap == GL_BLEND) {
		return gl_state()->blend_on ? GL_TRUE : GL_FALSE;
	}
	return GL_FALSE;
}

GLenum
glGetError(void)
{
	if (gl_state()->error) {
		GLenum error = gl_state()->error;
		gl_state()->error = 0;
		return error;
	}
#ifdef HAKIOS_APK_GPU
	if (apk_ensure_generation() && (apk_host_caps & HKGPU_APK_CAP_GLES_STATUS)) {
		ring_doorbell();
		uint64_t ticket = __atomic_load_n(&ctrl->doorbell, __ATOMIC_RELAXED);
		if (__atomic_load_n(&ctrl->epoch_host_ns, __ATOMIC_ACQUIRE) < ticket && !apk_wait_readback(ticket, "gles-error")) {
			return GL_INVALID_OPERATION;
		}
		struct hakios_gl *gl = gl_state();
		if (gl->token && (apk_host_caps & HKGPU_APK_CAP_CONTEXT_ERRORS)) {
			if (__atomic_load_n(&apk_queue->contexts[gl->slot].owner, __ATOMIC_ACQUIRE) != gl->token) return 0;
			return __atomic_exchange_n(&apk_queue->contexts[gl->slot].error, 0, __ATOMIC_ACQ_REL);
		}
		return __atomic_exchange_n(&apk_queue->gl_error, 0, __ATOMIC_ACQ_REL);
	}
#endif
	return 0;
}

#ifdef HAKIOS_APK_GPU
static struct gpu_status *
apk_status(uint32_t kind, GLuint id)
{
	if (!id || !apk_ensure_generation()) return NULL;
	for (unsigned i = 0; i < MAX_SHADER; i++) {
		struct gpu_status *status;
		if (kind == HKGPU_QUERY_SHADER && gshader[i].id == id) status = &gshader[i].status;
		else if (kind == HKGPU_QUERY_PROGRAM && gprog[i].id == id) status = &gprog[i].status;
		else continue;
		if (status->generation != apk_generation) {
			const uint32_t request[] = {kind, id};
			if (!apk_gles_query(request, sizeof(request))) return NULL;
			status->value = (GLint)apk_queue->query_value;
			memcpy(status->log, apk_queue->query_log, sizeof(status->log));
			status->log[sizeof(status->log) - 1] = 0;
			status->generation = apk_generation;
		}
		return status;
	}
	return NULL;
}
#endif

void
glGetShaderiv(GLuint shader, GLenum pname, GLint *params)
{
	if (!params) return;
	struct gpu_shader *object = shader ? shader_of(shader) : NULL;
	if (!object) {
		set_error(GL_INVALID_VALUE);
		return;
	}
	if (pname == 0x8b4f) {
		*params = (GLint)object->type;
		return;
	}
	if (pname == GL_DELETE_STATUS) {
		*params = object->deleted;
		return;
	}
#ifdef HAKIOS_APK_GPU
	if (pname == GL_COMPILE_STATUS || pname == GL_INFO_LOG_LENGTH) {
		struct gpu_status *status = apk_status(HKGPU_QUERY_SHADER, shader);
		*params = 0;
		if (status) {
			if (pname == GL_COMPILE_STATUS) *params = status->value;
			else if (status->log[0]) *params = (GLint)strlen(status->log) + 1;
		}
		return;
	}
#endif
	*params = pname == GL_INFO_LOG_LENGTH ? 0 : GL_TRUE;
}

void
glGetProgramiv(GLuint program, GLenum pname, GLint *params)
{
	if (!params) return;
	struct gpu_prog *object = program ? prog_of(program) : NULL;
	if (!object) {
		set_error(GL_INVALID_VALUE);
		return;
	}
	if (pname == 0x8b85) {
		*params = (object->vert != 0) + (object->frag != 0);
		return;
	}
	if (pname == GL_DELETE_STATUS) {
		*params = object->deleted;
		return;
	}
#ifdef HAKIOS_APK_GPU
	if (pname == GL_LINK_STATUS || pname == GL_INFO_LOG_LENGTH) {
		struct gpu_status *status = apk_status(HKGPU_QUERY_PROGRAM, program);
		*params = 0;
		if (status) {
			if (pname == GL_LINK_STATUS) *params = status->value;
			else if (status->log[0]) *params = (GLint)strlen(status->log) + 1;
		}
		return;
	}
#endif
	*params = pname == GL_INFO_LOG_LENGTH ? 0 : GL_TRUE;
}

#ifdef HAKIOS_APK_GPU
static void
apk_info_log(uint32_t kind, GLuint id, GLsizei max, GLsizei *length, GLchar *log)
{
	if (length) *length = 0;
	if (max < 0) set_error(GL_INVALID_VALUE);
	if (!log || max <= 0) return;
	log[0] = 0;
	struct gpu_status *status = apk_status(kind, id);
	if (!status) return;
	size_t n = strlen(status->log);
	if (n > (size_t)max - 1) n = (size_t)max - 1;
	memcpy(log, status->log, n);
	log[n] = 0;
	if (length) *length = (GLsizei)n;
}
#endif

void
glGetShaderInfoLog(GLuint shader, GLsizei max, GLsizei *length, GLchar *log)
{
#ifdef HAKIOS_APK_GPU
	apk_info_log(HKGPU_QUERY_SHADER, shader, max, length, log);
#else
	(void)shader;
	if (length) {
		*length = 0;
	}
	if (log && max > 0) {
		log[0] = 0;
	}
#endif
}

void
glGetProgramInfoLog(GLuint program, GLsizei max, GLsizei *length, GLchar *log)
{
#ifdef HAKIOS_APK_GPU
	apk_info_log(HKGPU_QUERY_PROGRAM, program, max, length, log);
#else
	(void)program;
	glGetShaderInfoLog(0, max, length, log);
#endif
}

void
glGenTextures(GLsizei n, GLuint *textures)
{
	GLsizei i;

	for (i = 0; i < n; i++) {
		textures[i] = next_id++;
	}
}

#ifdef HAKIOS_APK_GPU
static void
release_deleted_texture(GLuint id)
{
	struct gpu_tex *texture = tex_of(id);
	if (texture == NULL || !texture->deleted) return;
	for (struct hakios_gl *context = &default_gl; context; context = context->next) {
		for (unsigned unit = 0; unit < HKGPU_APK_SAMPLERS; unit++) {
			if (context->unit_tex[unit] == id) return;
		}
	}
	for (unsigned i = 0; i < MAX_FBO; i++) {
		if (gfbo[i].color == id) return;
	}
	apk_record(HKGPU_TEX_DELETE, &id, sizeof(id));
	free(texture->px);
	*texture = (struct gpu_tex){0};
}
#endif

void
glDeleteTextures(GLsizei n, const GLuint *textures)
{
	struct hakios_gl *gl = gl_state();
#ifdef HAKIOS_APK_GPU
	for (GLsizei i = 0; textures != NULL && i < n; i++) {
		GLuint id = textures[i];
		struct gpu_tex *texture = tex_of(id);
		if (texture == NULL) continue;
		texture->deleted = 1;
		for (unsigned unit = 0; unit < sizeof(gl->unit_tex) / sizeof(gl->unit_tex[0]); unit++) {
			if (gl->unit_tex[unit] == id) gl->unit_tex[unit] = 0;
		}
		struct gpu_fbo *draw = fbo_find(gl->draw_fbo);
		struct gpu_fbo *read = fbo_find(gl->read_fbo);
		if (draw != NULL && draw->color == id) draw->color = 0;
		if (read != NULL && read->color == id) read->color = 0;
		release_deleted_texture(id);
	}
#else
	(void)n;
	(void)textures;
#endif
}

void
glBindTexture(GLenum target, GLuint texture)
{
	struct hakios_gl *gl = gl_state();
	(void)target;
	GLuint previous = gl->unit_tex[gl->tex_unit];
	gl->unit_tex[gl->tex_unit] = texture;
#ifdef HAKIOS_APK_GPU
	if (texture != previous) release_deleted_texture(previous);
#else
	(void)previous;
#endif
}

GLboolean
glIsTexture(GLuint texture)
{
	return texture != 0;
}

static void
store_texel(uint8_t *dst, GLenum format, const uint8_t *src)
{
	if (format == GL_BGRA) {
		memcpy(dst, src, 4);
	} else if (format == GL_RGBA) {
		dst[0] = src[2];
		dst[1] = src[1];
		dst[2] = src[0];
		dst[3] = src[3];
	} else if (format == GL_RGB) {
		dst[0] = src[2];
		dst[1] = src[1];
		dst[2] = src[0];
		dst[3] = 255;
	} else if (format == GL_RG || format == GL_RED) {
		dst[0] = 0;
		dst[1] = format == GL_RG ? src[1] : 0;
		dst[2] = src[0];
		dst[3] = 255;
	} else if (format == GL_ALPHA) {
		dst[0] = dst[1] = dst[2] = 0;
		dst[3] = src[0];
	} else {
		dst[0] = dst[1] = dst[2] = src[0];
		dst[3] = format == GL_LUMINANCE_ALPHA ? src[1] : 255;
	}
}

static int
texel_bytes(GLenum format)
{
	if (format == GL_BGRA || format == GL_RGBA) {
		return 4;
	}
	if (format == GL_RGB) {
		return 3;
	}
	if (format == GL_RG || format == GL_LUMINANCE_ALPHA) {
		return 2;
	}
	return 1;
}

static void
copy_luminance_alpha(uint8_t *restrict dst, const uint8_t *restrict src, size_t width)
{
	for (size_t i = 0; i < width; i++) {
		uint8_t luminance = src[i * 2];
		dst[i * 4] = luminance;
		dst[i * 4 + 1] = luminance;
		dst[i * 4 + 2] = luminance;
		dst[i * 4 + 3] = src[i * 2 + 1];
	}
}

#ifdef HAKIOS_APK_GPU
static void
swap_red_blue(uint8_t *restrict dst, const uint8_t *restrict src, size_t width)
{
	const uint8x16_t order = { 2, 1, 0, 3, 6, 5, 4, 7, 10, 9, 8, 11, 14, 13, 12, 15 };
	size_t pixel = 0;
	for (; width - pixel >= 4; pixel += 4) {
		vst1q_u8(dst + pixel * 4, vqtbl1q_u8(vld1q_u8(src + pixel * 4), order));
	}
	for (; pixel < width; pixel++) {
		store_texel(dst + pixel * 4, GL_RGBA, src + pixel * 4);
	}
}
#endif

/* Pixels for one GLES texture. A screen-sized image does not fit in the ring,
 * so it goes in row chunks. Each chunk doorbells, and the host puts the ring
 * back at zero before the next one. */
#ifdef HAKIOS_APK_GPU
static void
apk_texture_options(struct gpu_tex *t)
{
	if (!(apk_host_caps & HKGPU_APK_CAP_GLES_STATUS) || !t->w || !t->h) return;
	int mipmap = t->mipmap && !t->mipmap_sent;
	if (!mipmap && (t->sampler_sent || !(t->sampler[0] | t->sampler[1] | t->sampler[2] | t->sampler[3]))) return;
	const uint32_t data[] = {t->id, t->w, t->h, (uint32_t)t->half_float,
	    t->sampler[0], t->sampler[1], t->sampler[2], t->sampler[3]};
	if (apk_record(mipmap ? HKGPU_APK_MIPMAP : HKGPU_APK_SAMPLER, data, sizeof(data))) {
		t->sampler_sent = 1;
		if (mipmap) t->mipmap_sent = 1;
	}
}
#endif

static void
tex_publish(struct gpu_tex *t)
{
	uint32_t y, row_bytes, rows_budget;

#ifdef HAKIOS_APK_GPU
	if (!apk_ensure_generation()) return;
#endif
	if (t == NULL) return;
#ifdef HAKIOS_APK_GPU
	if (t->uploaded || t->gpu_written || !t->cpu_valid) {
		apk_texture_options(t);
		return;
	}
#endif
	if (t->px == NULL || t->uploaded) {
		return;
	}
	if (t->w <= 0 || t->h <= 0 || t->w > 1200 || t->h > 2500) {
		return;
	}
	row_bytes = (uint32_t)t->w * 4u;
	if (row_bytes == 0 || row_bytes > 512u * 1024u) {
		return;
	}
#ifdef HAKIOS_APK_GPU
	rows_budget = (HKGPU_WRITE_BYTES - 48u) / row_bytes;
	if (t->packed_alpha) row_bytes = (uint32_t)t->w;
#else
	rows_budget = (256u * 1024u) / row_bytes;
#endif
	if (rows_budget < 1u) {
		rows_budget = 1u;
	}
	for (y = 0; y < (uint32_t)t->h; ) {
		uint32_t n = rows_budget;

		if (y + n > (uint32_t)t->h) {
			n = (uint32_t)t->h - y;
		}
		const uint8_t *pixels = t->px + (size_t)y * row_bytes;
#ifdef HAKIOS_APK_GPU
		const uint32_t header[] = {t->id, (uint32_t)t->w, (uint32_t)t->h, y, n};
		uint32_t pixel_bytes = n * row_bytes;
		uint32_t padded = (sizeof(header) + pixel_bytes + 15u) & ~15u;
		if (ctrl != NULL && ctrl->prod + 16u + padded > HKGPU_WRITE_BYTES) ring_doorbell();
		uint32_t op = t->packed_alpha ? HKGPU_TEX_ALPHA_ROWS : HKGPU_TEX_ROWS;
		if (!ring_append_parts(op, header, sizeof(header), pixels, pixel_bytes)) return;
#else
		uint32_t bytes = 16 + n * row_bytes;
		uint32_t padded = (bytes + 15u) & ~15u;
		if (ctrl != NULL && ctrl->prod + 16u + padded > HKGPU_WRITE_BYTES) {
			ring_doorbell();
		}
		uint8_t *rec = malloc(bytes);
		if (rec == NULL) {
			return;
		}
		((uint32_t *)rec)[0] = t->id;
		((uint32_t *)rec)[1] = (uint32_t)t->w;
		((uint32_t *)rec)[2] = (uint32_t)t->h;
		((uint32_t *)rec)[3] = y;
		memcpy(rec + 16, pixels, (size_t)n * row_bytes);
		if (!ring_append(HKGPU_TEX, rec, bytes)) {
			free(rec);
			return;
		}
		free(rec);
		ring_doorbell();
#endif
		y += n;
	}
	t->uploaded = 1;
#ifdef HAKIOS_APK_GPU
	apk_texture_options(t);
#endif
}

#ifdef HAKIOS_APK_GPU
static int
apk_renderable(const struct gpu_tex *texture)
{
	return ctrl != NULL && texture != NULL && texture->w > 0 && texture->w <= 1200 &&
	    texture->h > 0 && texture->h <= 2500;
}

static void
apk_upload_rect(const struct gpu_tex *texture, uint32_t op, int x, int y, unsigned width,
    unsigned height, const uint8_t *pixels, size_t stride, unsigned row_bytes)
{
	unsigned max_rows = (HKGPU_WRITE_BYTES - 48u) / row_bytes;
	if (op == HKGPU_TEX_ALPHA_RECT) max_rows /= 4u;
	for (unsigned first = 0; first < height;) {
		unsigned rows = height - first;
		if (rows > max_rows) rows = max_rows;
		const uint32_t header[] = {texture->id, (uint32_t)texture->w, (uint32_t)texture->h,
		    (uint32_t)x, (uint32_t)y + first, width, rows};
		uint32_t bytes = sizeof(header) + rows * row_bytes;
		uint8_t *record = apk_reserve(bytes);
		if (record == NULL) return;
		memcpy(record + 16, header, sizeof(header));
		uint8_t *destination = record + 16 + sizeof(header);
		const uint8_t *source = pixels + (size_t)first * stride;
		if (stride == row_bytes) {
			memcpy(destination, source, rows * row_bytes);
		} else {
			for (unsigned row = 0; row < rows; row++) {
				memcpy(destination + row * row_bytes, source + row * stride, row_bytes);
			}
		}
		ring_commit(record, op, bytes);
		first += rows;
	}
}

static void
apk_upload_half_texture(struct gpu_tex *texture, int x, int y, int width, int height, const void *pixels)
{
	struct hakios_gl *gl = gl_state();
	if (!apk_renderable(texture) || pixels == NULL || x < 0 || y < 0 || width <= 0 ||
	    height <= 0 || width > texture->w - x || height > texture->h - y) return;
	const unsigned row_bytes = (unsigned)width * 8u;
	const unsigned stride = ((gl->unpack_row > 0 ? (unsigned)gl->unpack_row * 8u : row_bytes) +
	    gl->unpack_alignment - 1u) & -(unsigned)gl->unpack_alignment;
	apk_upload_rect(texture, HKGPU_TEX_RGBA16F, x, y, (unsigned)width, (unsigned)height, pixels, stride, row_bytes);
}

static void
apk_finish_sub_image(struct gpu_tex *texture, int x, int y, int width, int height)
{
	texture->uploaded = 0;
	texture->cpu_valid = 1;
	if (!texture->gpu_written || !apk_renderable(texture) ||
	    x < 0 || y < 0 || width < 1 || height < 1 || width > texture->w - x || height > texture->h - y) return;
	unsigned bytes_per_pixel = texture->packed_alpha ? 1u : 4u;
	uint32_t op = texture->packed_alpha ? HKGPU_TEX_ALPHA_RECT : HKGPU_TEX_RECT;
	const uint8_t *pixels = texture->px + ((size_t)y * texture->w + x) * bytes_per_pixel;
	apk_upload_rect(texture, op, x, y, (unsigned)width, (unsigned)height,
	    pixels, (size_t)texture->w * bytes_per_pixel, (unsigned)width * bytes_per_pixel);
}
#endif

void
glTexImage2D(GLenum target, GLint level, GLint internal, GLsizei width, GLsizei height, GLint border, GLenum format, GLenum type, const void *pixels)
{
	struct hakios_gl *gl = gl_state();
	struct gpu_tex *t;
	int bpp, stride, x, y;
	GLuint id = gl->unit_tex[gl->tex_unit];

	(void)target;
	(void)level;
	(void)internal;
	(void)border;
	(void)type;
	t = tex_make(id, width, height);
#ifdef HAKIOS_APK_GPU
	if (t != NULL) {
		t->cpu_valid = 0;
		t->gpu_written = 0;
		t->uploaded = 0;
		t->fbo_status = 0;
		t->half_float = level == 0 && internal == GL_RGBA16F && format == GL_RGBA && type == GL_HALF_FLOAT;
		if (pixels == NULL || type != GL_UNSIGNED_BYTE) tex_expand_alpha(t);
		t->packed_alpha = 0;
	}
	if (t != NULL && t->half_float) {
		apk_upload_half_texture(t, 0, 0, width, height, pixels);
		return;
	}
#endif
	if (t == NULL || t->px == NULL || pixels == NULL || type != GL_UNSIGNED_BYTE) {
		return;
	}
	bpp = texel_bytes(format);
	stride = ((gl->unpack_row > 0 ? gl->unpack_row : width) * bpp + gl->unpack_alignment - 1) & -gl->unpack_alignment;
#ifdef HAKIOS_APK_GPU
	if (level == 0 && format == GL_ALPHA && stride >= width && apk_renderable(t) &&
	    (apk_host_caps & HKGPU_APK_CAP_ALPHA_UPLOAD)) {
		for (y = 0; y < height; y++) {
			memcpy(t->px + (size_t)y * width, (const uint8_t *)pixels + (size_t)y * stride, (size_t)width);
		}
		t->cpu_valid = t->packed_alpha = 1;
		return;
	}
#endif
	for (y = 0; y < height; y++) {
		const uint8_t *row = (const uint8_t *)pixels + (size_t)y * stride;
		uint8_t *destination = t->px + (size_t)y * width * 4;
		if (format == GL_BGRA) {
			memcpy(destination, row, (size_t)width * 4);
#ifdef HAKIOS_APK_GPU
		} else if (format == GL_RGBA) {
			swap_red_blue(destination, row, (size_t)width);
#endif
		} else if (format == GL_LUMINANCE_ALPHA) {
			copy_luminance_alpha(destination, row, (size_t)width);
		} else {
			for (x = 0; x < width; x++) {
				store_texel(destination + (size_t)x * 4, format, row + (size_t)x * bpp);
			}
		}
	}
	t->uploaded = 0;
#ifdef HAKIOS_APK_GPU
	t->cpu_valid = 1;
#else
	tex_publish(t);
#endif
}

void
glTexSubImage2D(GLenum target, GLint level, GLint xoff, GLint yoff, GLsizei width, GLsizei height, GLenum format, GLenum type, const void *pixels)
{
	struct hakios_gl *gl = gl_state();
	struct gpu_tex *t;
	int bpp, stride, x, y;
	GLuint id = gl->unit_tex[gl->tex_unit];

	(void)target;
	(void)level;
	(void)type;
	t = tex_of(id);
#ifdef HAKIOS_APK_GPU
	if (t != NULL && t->half_float && level == 0 && format == GL_RGBA && type == GL_HALF_FLOAT) {
		apk_upload_half_texture(t, xoff, yoff, width, height, pixels);
		return;
	}
#endif
	if (t == NULL || t->px == NULL || pixels == NULL || type != GL_UNSIGNED_BYTE) {
		glTexImage2D(target, level, 0, width, height, 0, format, type, pixels);
		return;
	}
	bpp = texel_bytes(format);
	stride = ((gl->unpack_row > 0 ? gl->unpack_row : width) * bpp + gl->unpack_alignment - 1) & -gl->unpack_alignment;
	int full_rect = xoff >= 0 && yoff >= 0 && width > 0 && height > 0 && width <= t->w - xoff && height <= t->h - yoff;
#ifdef HAKIOS_APK_GPU
	if (level == 0 && t->packed_alpha && format == GL_ALPHA && full_rect && stride >= width &&
	    (!t->gpu_written || (apk_host_caps & HKGPU_APK_CAP_ALPHA_RECT))) {
		for (y = 0; y < height; y++) {
			memcpy(t->px + (size_t)(yoff + y) * t->w + xoff, (const uint8_t *)pixels + (size_t)y * stride,
			    (size_t)width);
		}
		apk_finish_sub_image(t, xoff, yoff, width, height);
		return;
	}
	tex_expand_alpha(t);
#endif
	if (full_rect && (format == GL_BGRA || format == GL_RGBA || format == GL_LUMINANCE_ALPHA)) {
		for (y = 0; y < height; y++) {
			uint8_t *destination = t->px + ((size_t)(yoff + y) * t->w + xoff) * 4;
			const uint8_t *row = (const uint8_t *)pixels + (size_t)y * stride;
			if (format == GL_BGRA) {
				memcpy(destination, row, (size_t)width * 4);
			} else if (format == GL_RGBA) {
#ifdef HAKIOS_APK_GPU
				swap_red_blue(destination, row, (size_t)width);
#else
				for (x = 0; x < width; x++) store_texel(destination + (size_t)x * 4, format, row + (size_t)x * 4);
#endif
			} else {
				copy_luminance_alpha(destination, row, (size_t)width);
			}
		}
#ifdef HAKIOS_APK_GPU
		apk_finish_sub_image(t, xoff, yoff, width, height);
#else
		t->uploaded = 0;
		tex_publish(t);
#endif
		return;
	}
	for (y = 0; y < height; y++) {
		if (yoff + y < 0 || yoff + y >= t->h) {
			continue;
		}
		for (x = 0; x < width; x++) {
			if (xoff + x < 0 || xoff + x >= t->w) {
				continue;
			}
			store_texel(t->px + ((size_t)(yoff + y) * t->w + (xoff + x)) * 4, format,
			    (const uint8_t *)pixels + (size_t)y * stride + (size_t)x * bpp);
		}
	}
#ifdef HAKIOS_APK_GPU
	apk_finish_sub_image(t, xoff, yoff, width, height);
#else
	t->uploaded = 0;
	tex_publish(t);
#endif
}

void
glTexParameteri(GLenum target, GLenum pname, GLint param)
{
#ifdef HAKIOS_APK_GPU
	if (target != GL_TEXTURE_2D) {
		set_error(GL_INVALID_ENUM);
		return;
	}
	unsigned slot;
	switch (pname) {
	case GL_TEXTURE_MIN_FILTER:
		slot = 0;
		if (param == 0x2600 || param == 0x2601 || (param >= 0x2700 && param <= 0x2703)) break;
		goto invalid;
	case GL_TEXTURE_MAG_FILTER:
		slot = 1;
		if (param == 0x2600 || param == 0x2601) break;
		goto invalid;
	case GL_TEXTURE_WRAP_S:
	case GL_TEXTURE_WRAP_T:
		slot = pname == GL_TEXTURE_WRAP_S ? 2 : 3;
		if (param == 0x2901 || param == 0x812f || param == 0x8370) break;
		goto invalid;
	default:
		return;
	}
	struct gpu_tex *t = tex_slot(gl_state()->unit_tex[gl_state()->tex_unit]);
	if (t && t->sampler[slot] != (uint32_t)param) {
		t->sampler[slot] = param;
		t->sampler_sent = 0;
		if (t->uploaded || t->gpu_written) apk_texture_options(t);
	}
	return;

invalid:
	set_error(GL_INVALID_ENUM);
#else
	(void)target;
	(void)pname;
	(void)param;
#endif
}

#ifdef HAKIOS_APK_GPU
void
glTexParameterf(GLenum target, GLenum pname, GLfloat param)
{
	if (param >= 0 && param <= 65535 && (GLfloat)(int)param == param) glTexParameteri(target, pname, (GLint)param);
	else set_error(GL_INVALID_ENUM);
}
#endif

void
glGenFramebuffers(GLsizei n, GLuint *ids)
{
	glGenTextures(n, ids);
}

void
glGenFramebuffersOES(GLsizei n, GLuint *ids)
{
	glGenFramebuffers(n, ids);
}

void
glBindFramebuffer(GLenum target, GLuint fbo)
{
	struct hakios_gl *gl = gl_state();
	if (target == GL_READ_FRAMEBUFFER) {
		gl->read_fbo = fbo;
	} else if (target == GL_DRAW_FRAMEBUFFER) {
		gl->draw_fbo = fbo;
	} else {
		gl->read_fbo = gl->draw_fbo = fbo;
	}

	if (fbo != 0) {
		fbo_of(fbo);
	}
}

void
glBindFramebufferOES(GLenum target, GLuint fbo)
{
	glBindFramebuffer(target, fbo);
}

void
glDeleteFramebuffers(GLsizei n, const GLuint *ids)
{
	struct hakios_gl *gl = gl_state();
	for (GLsizei i = 0; ids != NULL && i < n; i++) {
		struct gpu_fbo *framebuffer = fbo_find(ids[i]);
		if (framebuffer == NULL) continue;
		GLuint texture = framebuffer->color;
		*framebuffer = (struct gpu_fbo){0};
		if (gl->draw_fbo == ids[i]) gl->draw_fbo = 0;
		if (gl->read_fbo == ids[i]) gl->read_fbo = 0;
#ifdef HAKIOS_APK_GPU
		release_deleted_texture(texture);
#else
		(void)texture;
#endif
	}
}

void
glDeleteFramebuffersOES(GLsizei n, const GLuint *ids)
{
	glDeleteFramebuffers(n, ids);
}

void
glFramebufferTexture2D(GLenum target, GLenum attachment, GLenum textarget, GLuint texture, GLint level)
{
	struct gpu_fbo *f;

	if (attachment != GL_COLOR_ATTACHMENT0 || textarget != GL_TEXTURE_2D || level != 0) {
		return;
	}
	f = fbo_of(target == GL_READ_FRAMEBUFFER ? gl_state()->read_fbo : gl_state()->draw_fbo);
	if (f != NULL) {
		GLuint previous = f->color;
		f->color = texture;
#ifdef HAKIOS_APK_GPU
		release_deleted_texture(previous);
#else
		(void)previous;
#endif
	}
}

void
glFramebufferTexture2DOES(GLenum target, GLenum attachment, GLenum textarget, GLuint texture, GLint level)
{
	glFramebufferTexture2D(target, attachment, textarget, texture, level);
}

GLenum
glCheckFramebufferStatus(GLenum target)
{
#ifdef HAKIOS_APK_GPU
	if (target != GL_FRAMEBUFFER && target != GL_READ_FRAMEBUFFER && target != GL_DRAW_FRAMEBUFFER) {
		set_error(GL_INVALID_ENUM);
		return 0;
	}
	GLuint id = target == GL_READ_FRAMEBUFFER ? gl_state()->read_fbo : gl_state()->draw_fbo;
	if (!id) return GL_FRAMEBUFFER_COMPLETE;
	struct gpu_fbo *fbo = fbo_find(id);
	if (!fbo || !fbo->color) return GL_FRAMEBUFFER_INCOMPLETE_MISSING_ATTACHMENT;
	struct gpu_tex *t = tex_of(fbo->color);
	if (!t || !t->w || !t->h) return GL_FRAMEBUFFER_INCOMPLETE_ATTACHMENT;
	if (!apk_ensure_generation()) return GL_FRAMEBUFFER_INCOMPLETE_ATTACHMENT;
	if (!(apk_host_caps & HKGPU_APK_CAP_GLES_STATUS)) return GL_FRAMEBUFFER_COMPLETE;
	if (t->fbo_status) return t->fbo_status;
	tex_publish(t);
	const uint32_t request[] = {HKGPU_QUERY_FBO, t->id, t->w, t->h, (uint32_t)t->half_float};
	if (!apk_gles_query(request, sizeof(request))) return GL_FRAMEBUFFER_INCOMPLETE_ATTACHMENT;
	t->fbo_status = apk_queue->query_value;
	return t->fbo_status;
#else
	(void)target;
	return GL_FRAMEBUFFER_COMPLETE;
#endif
}

GLenum
glCheckFramebufferStatusOES(GLenum target)
{
	return glCheckFramebufferStatus(target);
}

void
glGenBuffers(GLsizei n, GLuint *ids)
{
	glGenTextures(n, ids);
}

void
glBindBuffer(GLenum target, GLuint buffer)
{
	(void)target;
	(void)buffer;
}

void
glBufferData(GLenum target, GLsizeiptr size, const void *data, GLenum usage)
{
	(void)target;
	(void)size;
	(void)data;
	(void)usage;
}

static struct gpu_shader *
shader_of(GLuint id)
{
	for (unsigned i = 0; i < MAX_SHADER; i++)
		if (gshader[i].id == id) return &gshader[i];
	return NULL;
}

static struct gpu_prog *
prog_of(GLuint id)
{
	for (unsigned i = 0; i < MAX_SHADER; i++)
		if (gprog[i].id == id) return &gprog[i];
	return NULL;
}

static int
retire_name(unsigned op, GLuint *id)
{
#ifdef HAKIOS_APK_GPU
	if (*id && (apk_host_caps & HKGPU_APK_CAP_RESOURCE_DELETE) && !apk_record(op, id, sizeof(*id))) return 0;
#else
	(void)op;
#endif
	*id = 0;
	return 1;
}

static void
release_binary(struct compiled_shader *binary)
{
	if (binary && --binary->refs == 0) free(binary);
}

GLuint
glCreateShader(GLenum type)
{
	if (type != GL_VERTEX_SHADER && type != GL_FRAGMENT_SHADER) {
		set_error(GL_INVALID_ENUM);
		return 0;
	}
	struct gpu_shader *s = shader_of(0);
	if (!s || !retire_name(HKGPU_APK_DELETE_SHADER, &s->retired)) {
		set_error(GL_OUT_OF_MEMORY);
		return 0;
	}
	shaders++;
	s->type = type;
	s->owner = gl_state();
	s->id = next_id++;
	return s->id;
}

void
glShaderSource(GLuint shader, GLsizei count, const GLchar *const *string, const GLint *length)
{
	struct gpu_shader *s = shader_of(shader);
	int i, n = 0;

	if (!shader || !s || count < 0 || (count && !string)) {
		set_error(GL_INVALID_VALUE);
		return;
	}
	char *source = malloc(SHADER_KEEP);
	if (!source) {
		set_error(GL_OUT_OF_MEMORY);
		return;
	}
	free(s->src);
	s->src = source;
	for (i = 0; i < count && string != NULL && string[i] != NULL && n < SHADER_KEEP - 1; i++) {
		int len = length != NULL && length[i] >= 0 ? length[i] : (int)strlen(string[i]);

		if (len > SHADER_KEEP - 1 - n) {
			len = SHADER_KEEP - 1 - n;
		}
		memcpy(s->src + n, string[i], (size_t)len);
		n += len;
	}
	s->src[n] = 0;
	s->n = n;
	s->sent = 0;
}

static int
setup_record(uint32_t op, const void *payload, uint32_t size)
{
#ifdef HAKIOS_APK_GPU
	return apk_record(op, payload, size);
#else
	if (!ring_append(op, payload, size)) return 0;
	if (!frame_open) ring_doorbell();
	return 1;
#endif
}

void
glCompileShader(GLuint shader)
{
	struct gpu_shader *s = shader_of(shader);
	if (!shader || !s) {
		set_error(GL_INVALID_VALUE);
		return;
	}
	if (s->sent) return;
	struct compiled_shader *binary = malloc(sizeof(*binary) + s->n);
	if (!binary) {
		set_error(GL_OUT_OF_MEMORY);
		return;
	}
	binary->refs = 1;
	binary->id = shader;
	binary->stage = s->type == GL_VERTEX_SHADER ? 1 : 2;
	binary->length = s->n;
	binary->offset = 16;
	if (s->n) memcpy(binary->source, s->src, s->n);
	if (!setup_record(HKGPU_SHADER, &binary->id, 16 + binary->length)) {
		free(binary);
		return;
	}
	release_binary(s->compiled);
	s->compiled = binary;
	s->sent = 1;
#ifdef HAKIOS_APK_GPU
	s->status.generation = 0;
#endif
}

GLuint
glCreateProgram(void)
{
	struct gpu_prog *p = prog_of(0);
	if (!p || !retire_name(HKGPU_APK_DELETE_PROGRAM, &p->retired)) {
		set_error(GL_OUT_OF_MEMORY);
		return 0;
	}
	p->owner = gl_state();
	p->id = next_id++;
	return p->id;
}

GLboolean
glIsProgram(GLuint id)
{
	return id && prog_of(id) != NULL;
}

GLboolean
glIsShader(GLuint id)
{
	return id && shader_of(id) != NULL;
}

void
glGetAttachedShaders(GLuint program, GLsizei max, GLsizei *count, GLuint *out)
{
	struct gpu_prog *p = program ? prog_of(program) : NULL;
	if (!p || max < 0) {
		set_error(GL_INVALID_VALUE);
		return;
	}
	GLsizei n = 0;
	if (n < max && p->vert) out[n++] = p->vert;
	if (n < max && p->frag) out[n++] = p->frag;
	if (count) *count = n;
}

static void
release_shader(struct gpu_shader *s)
{
	if (!s || !s->deleted || s->attached) return;
	GLuint id = s->compiled ? s->id : 0;
	free(s->src);
	release_binary(s->compiled);
	*s = (struct gpu_shader){.retired = id};
	retire_name(HKGPU_APK_DELETE_SHADER, &s->retired);
}

void
glAttachShader(GLuint program, GLuint shader)
{
	struct gpu_prog *p = prog_of(program);
	struct gpu_shader *s = shader_of(shader);
	if (!program || !shader || !p || !s) {
		set_error(GL_INVALID_VALUE);
		return;
	}
	GLuint *stage = s->type == GL_VERTEX_SHADER ? &p->vert : &p->frag;
	if (*stage) {
		set_error(GL_INVALID_OPERATION);
		return;
	}
	*stage = shader;
	s->attached++;
}

void
glDetachShader(GLuint program, GLuint shader)
{
	struct gpu_prog *p = prog_of(program);
	struct gpu_shader *s = shader_of(shader);
	if (!program || !shader || !p || !s) {
		set_error(GL_INVALID_VALUE);
		return;
	}
	GLuint *stage = s->type == GL_VERTEX_SHADER ? &p->vert : &p->frag;
	if (*stage != shader) {
		set_error(GL_INVALID_OPERATION);
		return;
	}
	*stage = 0;
	s->attached--;
	release_shader(s);
}

#ifdef HAKIOS_APK_GPU
static void
clear_uniforms(GLuint program)
{
	for (unsigned i = 0; i < apk_uniform_count; i++) {
		if (apk_uniforms[i].program != program) continue;
		free(apk_uniforms[i].value);
		memset(&apk_uniforms[i], 0, sizeof(apk_uniforms[i]));
	}
	while (apk_uniform_count && !apk_uniforms[apk_uniform_count - 1].program) apk_uniform_count--;
}
#endif

void
glLinkProgram(GLuint program)
{
	struct hakios_gl *gl = gl_state();
	struct gpu_prog *p = prog_of(program);
	uint32_t rec[8];

	if (!program || !p) {
		set_error(GL_INVALID_VALUE);
		return;
	}
#ifndef HAKIOS_APK_GPU
	if (p->sent) return;
#endif
	rec[0] = program;
	rec[1] = p->vert;
	rec[2] = p->frag;
	rec[3] = gl->blend_on ? 1u : 0u;
	rec[4] = 0; /* framebuffer fetch: not this pipeline */
	rec[5] = (uint32_t)(gl->view_box[2] > 0 ? gl->view_box[2] : 1125);
	rec[6] = (uint32_t)(gl->view_box[3] > 0 ? gl->view_box[3] : 2436);
	rec[7] = 0;
	if (setup_record(HKGPU_PIPELINE, rec, sizeof(rec))) {
		p->sent = 1;
		for (unsigned i = 0; i < 2; i++) {
			struct gpu_shader *s = rec[i + 1] ? shader_of(rec[i + 1]) : NULL;
			struct compiled_shader *binary = s ? s->compiled : NULL;
			if (binary) binary->refs++;
			release_binary(p->linked[i]);
			p->linked[i] = binary;
		}
#ifdef HAKIOS_APK_GPU
		p->status.generation = 0;
		clear_uniforms(program);
#endif
	}
}

static void
release_program(struct gpu_prog *p)
{
	if (!p || !p->deleted || p->bindings) return;
	if (p->vert) glDetachShader(p->id, p->vert);
	if (p->frag) glDetachShader(p->id, p->frag);
#ifdef HAKIOS_APK_GPU
	clear_uniforms(p->id);
#endif
	for (unsigned i = 0; i < 2; i++) release_binary(p->linked[i]);
	GLuint id = p->sent ? p->id : 0;
	*p = (struct gpu_prog){.retired = id};
	retire_name(HKGPU_APK_DELETE_PROGRAM, &p->retired);
}

static void
unbind_program(GLuint id)
{
	struct gpu_prog *p = id ? prog_of(id) : NULL;
	if (!p) return;
	p->bindings--;
	release_program(p);
}

void
glUseProgram(GLuint program)
{
	struct hakios_gl *gl = gl_state();
	if (gl->bound_program == program) return;
	struct gpu_prog *p = program ? prog_of(program) : NULL;
	if (program && (!p || !p->sent)) {
		set_error(p ? GL_INVALID_OPERATION : GL_INVALID_VALUE);
		return;
	}
	if (p) p->bindings++;
	GLuint previous = gl->bound_program;
	gl->bound_program = program;
	unbind_program(previous);
}

void
glDeleteShader(GLuint shader)
{
	if (!shader) return;
	struct gpu_shader *s = shader_of(shader);
	if (!s) {
		set_error(GL_INVALID_VALUE);
		return;
	}
	s->deleted = 1;
	release_shader(s);
}

void
glDeleteProgram(GLuint program)
{
	if (!program) return;
	struct gpu_prog *p = prog_of(program);
	if (!p) {
		set_error(GL_INVALID_VALUE);
		return;
	}
	p->deleted = 1;
	release_program(p);
}

static void
release_context_bindings(struct hakios_gl *gl)
{
	unbind_program(gl->bound_program);
	for (unsigned i = 0; i < MAX_SHADER; i++) {
		if (gprog[i].owner == gl) {
			gprog[i].owner = NULL;
			glDeleteProgram(gprog[i].id);
		}
		if (gshader[i].owner == gl) {
			gshader[i].owner = NULL;
			glDeleteShader(gshader[i].id);
		}
	}
	for (unsigned i = 0; i < MAX_FBO; i++) {
		if (gfbo[i].owner != gl) continue;
		gfbo[i] = (struct gpu_fbo){0};
	}
#ifdef HAKIOS_APK_GPU
	for (unsigned i = 0; i < MAX_TEX; i++) {
		if (gtex[i].owner == gl) {
			gtex[i].owner = NULL;
			gtex[i].deleted = 1;
		}
		if (gtex[i].deleted) release_deleted_texture(gtex[i].id);
	}
#endif
}

GLint
glGetUniformLocation(GLuint program, const GLchar *name)
{
#ifdef HAKIOS_APK_GPU
	if (!program || !prog_of(program) || name == NULL || strlen(name) >= sizeof(apk_uniforms[0].name)) {
		return -1;
	}
	for (unsigned i = 0; i < apk_uniform_count; i++) {
		if (apk_uniforms[i].program == program && strcmp(apk_uniforms[i].name, name) == 0) {
			return (GLint)i;
		}
	}
	unsigned slot = 0;
	while (slot < apk_uniform_count && apk_uniforms[slot].program) slot++;
	if (slot == sizeof(apk_uniforms) / sizeof(apk_uniforms[0])) return -1;
	if (slot == apk_uniform_count) apk_uniform_count++;
	apk_uniforms[slot].program = program;
	strcpy(apk_uniforms[slot].name, name);
	return (GLint)slot;
#else
	(void)program;
	(void)name;
	return 0;
#endif
}

#ifdef HAKIOS_APK_GPU
static void
apk_send_uniform(GLint loc, unsigned kind, GLsizei count, const void *values, uint32_t bytes)
{
	if (!apk_ensure_generation()) return;
	const uint32_t header[] = {apk_uniforms[loc].program, (uint32_t)loc, kind, (uint32_t)count};
	int compact = (apk_host_caps & HKGPU_APK_CAP_COMPACT_UNIFORM) && apk_uniforms[loc].sent;
	uint32_t prefix = sizeof(header) + (compact ? 0 : sizeof(apk_uniforms[loc].name));
	uint8_t *record = apk_reserve(prefix + bytes);
	if (record == NULL) return;
	uint8_t *payload = record + 16;
	memcpy(payload, header, sizeof(header));
	if (!compact) memcpy(payload + sizeof(header), apk_uniforms[loc].name, sizeof(apk_uniforms[loc].name));
	memcpy(payload + prefix, values, bytes);
	ring_commit(record, compact ? HKGPU_UNIFORM_VALUE : HKGPU_UNIFORM, prefix + bytes);
	apk_uniforms[loc].sent = 1;
}

static void
apk_uniform(GLint loc, unsigned kind, GLsizei count, const void *values, unsigned elements)
{
	if (ctrl == NULL || loc < 0 || (unsigned)loc >= apk_uniform_count || count < 1 || count > 64 ||
	    values == NULL || !apk_uniforms[loc].program || apk_uniforms[loc].program != gl_state()->bound_program) return;
	uint32_t bytes = (uint32_t)count * elements * 4;
	if (bytes > apk_uniforms[loc].capacity) {
		void *value = realloc(apk_uniforms[loc].value, bytes);
		if (value) {
			apk_uniforms[loc].value = value;
			apk_uniforms[loc].capacity = bytes;
		}
	}
	if (bytes <= apk_uniforms[loc].capacity) {
		memcpy(apk_uniforms[loc].value, values, bytes);
		apk_uniforms[loc].bytes = bytes;
		apk_uniforms[loc].count = count;
		apk_uniforms[loc].kind = kind;
	}
	apk_send_uniform(loc, kind, count, values, bytes);
}

static int
replay_shader(const struct compiled_shader *binary, GLuint id)
{
	uint32_t header[4] = {id, binary->stage, binary->length, 16};
	uint8_t *record = apk_reserve(16 + binary->length);
	if (!record) return 0;
	memcpy(record + 16, header, sizeof(header));
	memcpy(record + 32, binary->source, binary->length);
	ring_commit(record, HKGPU_SHADER, 16 + binary->length);
	return 1;
}

static int
apk_ensure_generation(void)
{
	if (ctrl == NULL || !apk_queue || __atomic_load_n(&ctrl->features, __ATOMIC_ACQUIRE) != 0x484b474c) return 0;
	uint32_t generation = __atomic_load_n(&apk_queue->host_generation, __ATOMIC_ACQUIRE);
	if (generation == apk_generation) return 1;
	int recover = apk_generation != 0;
	apk_generation = generation;
	struct hakios_apk_layer_channel *layers = (void *)((uint8_t *)ctrl + HAKIOS_APKGPU_LAYER_OFFSET);
	if ((apk_queue->host_caps & HAKIOS_APKGPU_LAYER_CAP) && __atomic_load_n(&layers->kernel, __ATOMIC_ACQUIRE) == HAKIOS_APKGPU_LAYER_MAGIC)
		__atomic_store_n(&layers->client, HAKIOS_APKGPU_LAYER_MAGIC, __ATOMIC_RELEASE);
	sent_context = 0;
	apk_host_caps = apk_queue->host_caps;
	ctrl->prod = 0;
	frame_open = 0;
	apk_queue->discard_through = __atomic_load_n(&ctrl->doorbell, __ATOMIC_RELAXED);
	__atomic_store_n(&apk_queue->guest_generation, generation, __ATOMIC_RELEASE);
	if (!recover) return 1;
	memset(sent_extra_units, 0, sizeof(sent_extra_units));
	for (unsigned i = 0; i < MAX_SHADER; i++) {
		struct gpu_shader *s = &gshader[i];
		s->retired = 0;
		gprog[i].retired = 0;
		if (s->compiled) replay_shader(s->compiled, s->id);
	}
	for (unsigned i = 0; i < MAX_SHADER; i++) {
		struct gpu_prog *p = &gprog[i];
		if (!p->sent) continue;
		uint32_t link[8] = {p->id};
		for (unsigned stage = 0; stage < 2; stage++) {
			const struct compiled_shader *binary = p->linked[stage];
			if (!binary) continue;
			struct gpu_shader *live = shader_of(binary->id);
			GLuint id = binary->id;
			if (!live || live->compiled != binary) {
				id = UINT32_MAX - stage;
				if (!replay_shader(binary, id)) continue;
			}
			link[stage + 1] = id;
		}
		apk_record(HKGPU_PIPELINE, link, sizeof(link));
	}
	for (unsigned i = 0; i < apk_uniform_count; i++) {
		apk_uniforms[i].sent = 0;
		if (apk_uniforms[i].bytes) apk_send_uniform(i, apk_uniforms[i].kind, apk_uniforms[i].count,
		    apk_uniforms[i].value, apk_uniforms[i].bytes);
	}
	for (unsigned i = 0; i < MAX_TEX; i++) {
		struct gpu_tex *t = &gtex[i];
		if (!t->id || t->deleted) continue;
		if (t->gpu_written) t->cpu_valid = 0;
		if (!t->cpu_valid) t->mipmap = 0;
		t->gpu_written = 0;
		t->uploaded = 0;
		t->sampler_sent = t->mipmap_sent = 0;
		t->fbo_status = 0;
		if (t->surface) hakios_apk_gpu_bind_target(t->id, t->surface, t->w, t->h);
	}
	ring_doorbell();
	say("hakios-gl: restored GPU resource definitions\n");
	return 1;
}
#else
#define apk_uniform(loc, kind, count, values, elements) \
	((void)(loc), (void)(kind), (void)(count), (void)(values), (void)(elements))
#endif

void
glUniform1f(GLint loc, GLfloat v)
{
	apk_uniform(loc, 1, 1, &v, 1);
}

void
glUniform1fv(GLint loc, GLsizei count, const GLfloat *v)
{
	apk_uniform(loc, 1, count, v, 1);
}

void
glUniform1i(GLint loc, GLint v)
{
	apk_uniform(loc, 0, 1, &v, 1);
}

void
glUniform2f(GLint loc, GLfloat x, GLfloat y)
{
	float v[2] = {x, y};
	apk_uniform(loc, 2, 1, v, 2);
}

void
glUniform2fv(GLint loc, GLsizei count, const GLfloat *v)
{
	apk_uniform(loc, 2, count, v, 2);
}

void
glUniform3f(GLint loc, GLfloat x, GLfloat y, GLfloat z)
{
	float v[3] = {x, y, z};
	apk_uniform(loc, 3, 1, v, 3);
}

void
glUniform3fv(GLint loc, GLsizei count, const GLfloat *v)
{
	apk_uniform(loc, 3, count, v, 3);
}

void
glUniform4f(GLint loc, GLfloat x, GLfloat y, GLfloat z, GLfloat w)
{
	float v[4] = {x, y, z, w};
	apk_uniform(loc, 4, 1, v, 4);
}

void
glUniform4fv(GLint loc, GLsizei count, const GLfloat *v)
{
	apk_uniform(loc, 4, count, v, 4);
}

void
glUniformMatrix3fv(GLint loc, GLsizei count, GLboolean transpose, const GLfloat *v)
{
	if (!transpose) apk_uniform(loc, 9, count, v, 9);
}

void
glUniformMatrix4fv(GLint loc, GLsizei count, GLboolean transpose, const GLfloat *v)
{
	struct hakios_gl *gl = gl_state();
	if (!transpose) apk_uniform(loc, 16, count, v, 16);
	if (v != NULL
#ifdef HAKIOS_APK_GPU
	    && loc >= 0 && (unsigned)loc < apk_uniform_count && strcmp(apk_uniforms[loc].name, "vertex_matrix") == 0
#endif
	    ) {
		memcpy(gl->mvp, v, sizeof(gl->mvp));
		gl->mvp_set = 1;
	}
}

void
glVertexAttribPointer(GLuint index, GLint size, GLenum type, GLboolean normalized, GLsizei stride, const void *pointer)
{
	struct hakios_gl *gl = gl_state();
	(void)normalized;
	if (index >= DRAW_ATTRIBS) {
		set_error(GL_INVALID_VALUE);
		return;
	}
	gl->gattr[index].size = size;
	gl->gattr[index].type = type;
	gl->gattr[index].stride = stride;
	gl->gattr[index].ptr = pointer;
}

void
glEnableVertexAttribArray(GLuint index)
{
	if (index >= DRAW_ATTRIBS) set_error(GL_INVALID_VALUE);
	else gl_state()->gattr[index].on = 1;
}

void
glDisableVertexAttribArray(GLuint index)
{
	if (index >= DRAW_ATTRIBS) set_error(GL_INVALID_VALUE);
	else gl_state()->gattr[index].on = 0;
}

void
glGetVertexAttribiv(GLuint index, GLenum pname, GLint *value)
{
	if (value != NULL && index < DRAW_ATTRIBS && pname == 0x8622) {
		*value = gl_state()->gattr[index].on;
	}
}

static int
inside(int x, int y, struct gpu_tex *dest)
{
	struct hakios_gl *gl = gl_state();
	if (x < 0 || y < 0 || x >= dest->w || y >= dest->h) {
		return 0;
	}
	if (gl->scissor_on && (x < gl->scissor_box[0] || y < gl->scissor_box[1] ||
	    x >= gl->scissor_box[0] + gl->scissor_box[2] || y >= gl->scissor_box[1] + gl->scissor_box[3])) {
		return 0;
	}
	return 1;
}

static void
put_px(struct gpu_tex *dest, int x, int y, const uint8_t src[4])
{
	uint8_t *p;
	unsigned a, i;

	if (!inside(x, y, dest)) {
		return;
	}
	p = dest->px + ((size_t)y * dest->w + x) * 4;
	if (!gl_state()->blend_on || src[3] == 255) {
		memcpy(p, src, 4);
		return;
	}
	if (src[3] == 0) {
		return;
	}
	a = src[3];
	for (i = 0; i < 4; i++) {
		p[i] = (uint8_t)((src[i] * a + p[i] * (255 - a)) / 255);
	}
}

static void
sample_tex(struct gpu_tex *t, float u, float v, uint8_t out[4])
{
	int x, y;

	if (t == NULL || t->px == NULL || t->w <= 0 || t->h <= 0) {
		out[0] = out[1] = out[2] = 180;
		out[3] = 255;
		return;
	}
	if (u < 0) {
		u = 0;
	}
	if (v < 0) {
		v = 0;
	}
	if (u > 1) {
		u = 1;
	}
	if (v > 1) {
		v = 1;
	}
	x = (int)(u * (t->w - 1));
	y = (int)(v * (t->h - 1));
#ifdef HAKIOS_APK_GPU
	if (t->packed_alpha) {
		out[0] = out[1] = out[2] = 0;
		out[3] = t->px[(size_t)y * t->w + x];
		return;
	}
#endif
	memcpy(out, t->px + ((size_t)y * t->w + x) * 4, 4);
}

static int
fetch_vert(int attrib, int vertex, float out[4])
{
	const struct gpu_attrib *at;
	const float *p;
	int i;

	if (attrib < 0 || attrib >= MAX_ATTRIB) {
		return 0;
	}
	at = &gl_state()->gattr[attrib];
	if (!at->on || at->ptr == NULL || (uintptr_t)at->ptr < 0x10000 || at->size < 1) {
		return 0;
	}
	if (at->type == GL_UNSIGNED_BYTE) {
		const uint8_t *b = at->ptr + (size_t)vertex * (at->stride ? at->stride : at->size);

		for (i = 0; i < 4; i++) {
			out[i] = i < at->size ? b[i] / 255.f : (i == 3 ? 1.f : 0.f);
		}
		return 1;
	}
	if (at->type == GL_HALF_FLOAT || at->type == 0x8d61) {
		const uint8_t *bytes = at->ptr + (size_t)vertex * (at->stride ? at->stride : at->size * 2);
		for (i = 0; i < 4; i++) {
			if (i < at->size) {
				_Float16 value;
				memcpy(&value, bytes + 2 * i, sizeof(value));
				out[i] = (float)value;
			} else {
				out[i] = i == 3 ? 1.f : 0.f;
			}
		}
		return 1;
	}
	if (at->type != GL_FLOAT) {
		return 0;
	}
	p = (const float *)(at->ptr + (size_t)vertex * (at->stride ? at->stride : at->size * (int)sizeof(float)));
	for (i = 0; i < 4; i++) {
		out[i] = i < at->size ? p[i] : (i == 3 ? 1.f : 0.f);
	}
	return 1;
}

static int
fetch_uv(int vertex, float uv[2])
{
	int a;

	for (a = 1; a < MAX_ATTRIB; a++) {
		float o[4];

		if (!fetch_vert(a, vertex, o)) {
			continue;
		}
		if (o[0] >= -0.25f && o[0] <= 1.25f && o[1] >= -0.25f && o[1] <= 1.25f) {
			uv[0] = o[0];
			uv[1] = o[1];
			return 1;
		}
	}
	return 0;
}

static void
to_pixel(const float in[4], float *x, float *y, struct gpu_tex *dest)
{
	struct hakios_gl *gl = gl_state();
	float x0 = in[0], y0 = in[1], z = in[2], w = in[3];
	int vw, vh;

	if (gl->mvp_set && x0 >= -0.01f && x0 <= 1.01f && y0 >= -0.01f && y0 <= 1.01f) {
		float cx = gl->mvp[0] * x0 + gl->mvp[4] * y0 + gl->mvp[8] * z + gl->mvp[12] * w;
		float cy = gl->mvp[1] * x0 + gl->mvp[5] * y0 + gl->mvp[9] * z + gl->mvp[13] * w;
		float cw = gl->mvp[3] * x0 + gl->mvp[7] * y0 + gl->mvp[11] * z + gl->mvp[15] * w;

		if (cw != 0.f) {
			cx /= cw;
			cy /= cw;
		}
		x0 = cx;
		y0 = cy;
	}
	vw = gl->view_box[2] ? gl->view_box[2] : dest->w;
	vh = gl->view_box[3] ? gl->view_box[3] : dest->h;
	if (x0 >= -2.5f && x0 <= 2.5f && y0 >= -2.5f && y0 <= 2.5f) {
		*x = gl->view_box[0] + (x0 * 0.5f + 0.5f) * vw;
		*y = gl->view_box[1] + (y0 * 0.5f + 0.5f) * vh;
	} else {
		*x = x0;
		*y = y0;
	}
}

static void
draw_tri(struct gpu_tex *dest, struct gpu_tex *src, const float p0[4], const float p1[4], const float p2[4],
    const float t0[2], const float t1[2], const float t2[2])
{
	float x0, y0, x1, y1, x2, y2, area, minx, miny, maxx, maxy;
	int x, y;

	to_pixel(p0, &x0, &y0, dest);
	to_pixel(p1, &x1, &y1, dest);
	to_pixel(p2, &x2, &y2, dest);
	area = (y1 - y2) * (x0 - x2) + (x2 - x1) * (y0 - y2);
	if (area > -0.5f && area < 0.5f) {
		return;
	}
	minx = x0 < x1 ? (x0 < x2 ? x0 : x2) : (x1 < x2 ? x1 : x2);
	miny = y0 < y1 ? (y0 < y2 ? y0 : y2) : (y1 < y2 ? y1 : y2);
	maxx = x0 > x1 ? (x0 > x2 ? x0 : x2) : (x1 > x2 ? x1 : x2);
	maxy = y0 > y1 ? (y0 > y2 ? y0 : y2) : (y1 > y2 ? y1 : y2);
	if (maxx - minx > 1400 || maxy - miny > 2600) {
		return;
	}
	for (y = (int)miny; y <= (int)maxy; y++) {
		for (x = (int)minx; x <= (int)maxx; x++) {
			float w0 = ((y1 - y2) * (x - x2) + (x2 - x1) * (y - y2)) / area;
			float w1 = ((y2 - y0) * (x - x2) + (x0 - x2) * (y - y2)) / area;
			float w2 = 1.f - w0 - w1;
			float u, v;
			uint8_t px[4];

			if (w0 < -0.001f || w1 < -0.001f || w2 < -0.001f) {
				continue;
			}
			u = w0 * t0[0] + w1 * t1[0] + w2 * t2[0];
			v = w0 * t0[1] + w1 * t1[1] + w2 * t2[1];
			sample_tex(src, u, v, px);
			put_px(dest, x, y, px);
		}
	}
}

static int
elem(int i, GLenum type, const void *indices)
{
	if (indices == NULL) {
		return i;
	}
	if ((uintptr_t)indices < 0x10000) {
		return -1;
	}
	if (type == GL_UNSIGNED_BYTE) {
		return ((const uint8_t *)indices)[i];
	}
	if (type == GL_UNSIGNED_SHORT) {
		return ((const uint16_t *)indices)[i];
	}
	if (type == GL_UNSIGNED_INT) {
		return (int)((const uint32_t *)indices)[i];
	}
	return -1;
}

#ifndef HAKIOS_APK_GPU
static void
pack_vert(float *o, int index, struct gpu_tex *dest)
{
	float p[4], c[4], u0[4], u1[4], n[4], x, y, uv[2];

	memset(o, 0, 16 * sizeof(float));
	if (dest == NULL || !fetch_vert(0, index, p)) {
		return;
	}
	/* Same pixel position the CPU rasterizer uses, then clip space, with an
	 * identity vertex_matrix so the guest shader does not transform it again. */
	to_pixel(p, &x, &y, dest);
	o[0] = dest->w > 0 ? (x / (float)dest->w) * 2.f - 1.f : x;
	o[1] = dest->h > 0 ? 1.f - (y / (float)dest->h) * 2.f : -y;
	o[2] = 0.f;
	o[3] = 1.f;
	if (fetch_vert(1, index, c)) {
		o[4] = c[0];
		o[5] = c[1];
		o[6] = c[2];
		o[7] = c[3];
	} else {
		o[4] = o[5] = o[6] = o[7] = 1.f;
	}
	if (fetch_uv(index, uv)) {
		o[8] = uv[0];
		o[9] = uv[1];
	} else if (fetch_vert(2, index, u0)) {
		o[8] = u0[0];
		o[9] = u0[1];
	}
	if (fetch_vert(3, index, u1)) {
		o[10] = u1[0];
		o[11] = u1[1];
	}
	if (fetch_vert(4, index, n)) {
		o[12] = n[0];
		o[13] = n[1];
		o[14] = n[2];
	}
}
#else
static inline __attribute__((always_inline)) int
pack_apk_attribute(float *out, const struct gpu_attrib *attribute, int index, unsigned limit)
{
	if (!attribute->on || (uintptr_t)attribute->ptr < 0x10000 || attribute->size < 1) return 0;
	unsigned count = (unsigned)attribute->size < limit ? (unsigned)attribute->size : limit;
	if (attribute->type == GL_FLOAT) {
		size_t stride = attribute->stride ? (size_t)attribute->stride : (size_t)attribute->size * sizeof(float);
		const uint8_t *bytes = attribute->ptr + (size_t)index * stride;
		if (count == limit) {
			memcpy(out, bytes, limit * sizeof(float));
		} else {
			for (unsigned i = 0; i < count; i++) memcpy(out + i, bytes + i * sizeof(float), sizeof(float));
		}
	} else if (attribute->type == GL_UNSIGNED_BYTE) {
		size_t stride = attribute->stride ? (size_t)attribute->stride : (size_t)attribute->size;
		const uint8_t *bytes = attribute->ptr + (size_t)index * stride;
		for (unsigned i = 0; i < count; i++) out[i] = bytes[i] / 255.f;
	} else if (attribute->type == GL_HALF_FLOAT || attribute->type == 0x8d61) {
		size_t stride = attribute->stride ? (size_t)attribute->stride : (size_t)attribute->size * sizeof(_Float16);
		const uint8_t *bytes = attribute->ptr + (size_t)index * stride;
		for (unsigned i = 0; i < count; i++) {
			_Float16 value;
			memcpy(&value, bytes + i * sizeof(value), sizeof(value));
			out[i] = (float)value;
		}
	} else {
		return 0;
	}
	return 1;
}

static void
pack_apk_vert(float *out, int index)
{
	struct hakios_gl *gl = gl_state();
	static const float defaults[16] = {0.f, 0.f, 0.f, 1.f, 0.f, 0.f, 0.f, 1.f};
	memcpy(out, defaults, sizeof(defaults));
	pack_apk_attribute(out, &gl->gattr[0], index, 4);
	if (!pack_apk_attribute(out + 4, &gl->gattr[1], index, 4)) out[4] = out[5] = out[6] = 1.f;
	pack_apk_attribute(out + 8, &gl->gattr[2], index, 2);
	pack_apk_attribute(out + 10, &gl->gattr[3], index, 2);
	pack_apk_attribute(out + 12, &gl->gattr[4], index, 3);
}

static int
paint_apk_indexed(uint32_t state[32], GLenum mode, GLsizei count, GLenum type, const void *indices)
{
	unsigned minimum = INT32_MAX, maximum = 0;
	for (GLsizei i = 0; i < count; i++) {
		int index = elem(i, type, indices);
		if (index < 0) return 0;
		if ((unsigned)index < minimum) minimum = (unsigned)index;
		if ((unsigned)index > maximum) maximum = (unsigned)index;
	}
	unsigned span = maximum - minimum + 1;
	if (span >= (unsigned)count) return 0;
	const unsigned vertex_bytes = 16 * sizeof(float);
	unsigned bytes = 128 + span * vertex_bytes;
	if (bytes + (unsigned)count * sizeof(uint16_t) >= 128 + (unsigned)count * vertex_bytes) {
		return 0;
	}
	bytes += (unsigned)count * sizeof(uint16_t);
	uint8_t *record = apk_reserve(bytes);
	if (record == NULL) return 0;
	float (*vertices)[16] = (void *)(record + 16 + 128);
	uint16_t *remapped = (void *)(vertices + span);
	uint64_t seen[(HKGPU_APK_DRAW_VERTICES + 63) / 64] = {0};
	for (GLsizei i = 0; i < count; i++) {
		unsigned index = (unsigned)elem(i, type, indices);
		unsigned offset = index - minimum;
		if (offset >= span) return 0;
		remapped[i] = (uint16_t)offset;
		uint64_t mask = UINT64_C(1) << (offset % 64);
		if (!(seen[offset / 64] & mask)) {
			pack_apk_vert(vertices[offset], (int)index);
			seen[offset / 64] |= mask;
		}
	}
	for (unsigned i = 0; i < span; i++) {
		if (!(seen[i / 64] & (UINT64_C(1) << (i % 64)))) memset(vertices[i], 0, vertex_bytes);
	}
	state[1] = (uint32_t)count;
	state[16] = mode;
	state[29] = span;
	memcpy(record + 16, state, 128);
	ring_commit(record, HKGPU_DRAW_INDEXED, bytes);
	return 1;
}

static void
paint_apk(struct gpu_tex *dest, GLenum mode, GLsizei count, GLenum type, const void *indices, GLint first)
{
	struct hakios_gl *gl = gl_state();
	static const unsigned offsets[] = {1, 2, 2, 2, 3, 3, 3};
	const unsigned vertex_limit = HKGPU_APK_DRAW_VERTICES;
	const unsigned vertex_bytes = 16 * sizeof(float);
	if (mode > 6 || count <= 0 || first < 0 || first > INT32_MAX - count) return;
	unsigned verts_per_primitive = offsets[mode];
	unsigned primitives = mode == 0 || mode == 1 || mode == 4 ? (unsigned)count / verts_per_primitive :
	    mode == 2 ? (count > 1 ? (unsigned)count : 0) : mode == 3 ? (unsigned)(count - 1) : count > 2 ? (unsigned)(count - 2) : 0;
	if (!primitives) return;
	uint32_t state[32] = {0};
	state[0] = gl->bound_program;
	state[2] = 16;
	state[3] = gl->unit_tex[0];
	if (gl->scissor_on) memcpy(state + 4, gl->scissor_box, sizeof(gl->scissor_box));
	state[28] = gl->scissor_on != 0;
	state[8] = (uint32_t)dest->w;
	state[9] = (uint32_t)dest->h;
	state[10] = dest->id;
	state[11] = gl->blend_on ? 1 : 0;
	memcpy(state + 17, gl->blend_factors, sizeof(gl->blend_factors));
	memcpy(state + 21, gl->blend_equations, sizeof(gl->blend_equations));
	memcpy(state + 23, &gl->line_width, sizeof(gl->line_width));
	memcpy(state + 24, gl->view_box, sizeof(gl->view_box));
	if (!apk_display_target(dest)) tex_publish(dest);
	for (unsigned unit = 0; unit < texture_units(); unit++) {
		if (unit != 0 && unit < 4) state[12 + unit] = gl->unit_tex[unit];
		struct gpu_tex *source = tex_of(gl->unit_tex[unit]);
		if (source != dest) tex_publish(source);
	}
	if ((apk_host_caps & HKGPU_APK_CAP_TEXTURE_UNITS) &&
	    memcmp(sent_extra_units, gl->unit_tex + 4, sizeof(sent_extra_units)) != 0) {
		if (!apk_record(HKGPU_APK_TEXTURE_UNITS, gl->unit_tex + 4, sizeof(sent_extra_units))) return;
		memcpy(sent_extra_units, gl->unit_tex + 4, sizeof(sent_extra_units));
	}
	if ((unsigned)count <= vertex_limit) {
		if (indices != NULL && first == 0 && count >= 3 && (apk_host_caps & HKGPU_APK_CAP_INDEXED_DRAW) &&
		    paint_apk_indexed(state, mode, count, type, indices)) {
			dest->gpu_written = 1;
			frame_open = 1;
			return;
		}
		uint32_t bytes = sizeof(state) + (uint32_t)count * vertex_bytes;
		uint8_t *record = apk_reserve(bytes);
		if (record == NULL) return;
		float (*vertices)[16] = (void *)(record + 16 + sizeof(state));
		int valid = 1;
		for (GLsizei i = 0; i < count; i++) {
			int index = elem(first + i, type, indices);
			if (index < 0) {
				valid = 0;
				break;
			}
			pack_apk_vert(vertices[i], index);
		}
		if (valid) {
			state[1] = (uint32_t)count;
			state[16] = mode;
			memcpy(record + 16, state, sizeof(state));
			ring_commit(record, HKGPU_DRAW, bytes);
			dest->gpu_written = 1;
			frame_open = 1;
			return;
		}
	}
	state[16] = mode == 0 ? 0 : verts_per_primitive == 2 ? 1 : 4;
	const unsigned batch_size = vertex_limit / verts_per_primitive;
	for (unsigned next = 0; next < primitives;) {
		unsigned end = next + batch_size;
		if (end > primitives) end = primitives;
		uint8_t *record = apk_reserve(sizeof(state) + (end - next) * verts_per_primitive * vertex_bytes);
		if (record == NULL) return;
		float (*packed)[16] = (void *)(record + 16 + sizeof(state));
		unsigned written = 0;
		for (; next < end; next++) {
			unsigned vertices[3];
			if (mode == 0 || mode == 1 || mode == 4) {
				vertices[0] = next * verts_per_primitive;
				vertices[1] = vertices[0] + 1;
				vertices[2] = vertices[0] + 2;
			} else {
				vertices[0] = mode == 6 ? 0 : mode == 5 && (next & 1) ? next + 1 : next;
				vertices[1] = mode == 2 && next + 1 == (unsigned)count ? 0 : mode == 5 && (next & 1) ? next : next + 1;
				vertices[2] = next + 2;
			}
			int mapped[3];
			int valid = 1;
			for (unsigned i = 0; i < verts_per_primitive; i++) {
				mapped[i] = elem(first + (int)vertices[i], type, indices);
				valid &= mapped[i] >= 0;
			}
			if (valid) {
				for (unsigned i = 0; i < verts_per_primitive; i++) pack_apk_vert(packed[written++], mapped[i]);
			}
		}
		if (!written) continue;
		state[1] = written;
		memcpy(record + 16, state, sizeof(state));
		ring_commit(record, HKGPU_DRAW, sizeof(state) + written * vertex_bytes);
		dest->gpu_written = 1;
		frame_open = 1;
	}
}
#endif

static void
paint(GLenum mode, GLsizei count, GLenum type, const void *indices, GLint first)
{
	struct hakios_gl *gl = gl_state();
#ifdef HAKIOS_APK_GPU
	if (gl->bound_program == 0) {
		return;
	}
#endif
	struct gpu_tex *dest = bound_draw_tex();
	int i, step, ntri;

	draws++;
#ifdef HAKIOS_APK_GPU
	if (apk_renderable(dest)) {
		paint_apk(dest, mode, count, type, indices, first);
		return;
	}
	tex_expand_alpha(dest);
#endif
	struct gpu_tex *src = tex_of(gl->unit_tex[0]);
#ifndef HAKIOS_APK_GPU
	{
		/* Triangle list, 16 floats a vertex: pos, color, uv0, uv1, normal, pad.
		 * The host's pipeline reads this layout. 96 vertices is 6 KB. */
		static float pack[96 * 16];
		static uint8_t rec[128 + 96 * 64];
		int step = mode == 0x0005 ? 1 : 3;
		int ntri = dest != NULL && count >= 3 ? (mode == 0x0005 ? count - 2 : count / 3) : 0;
		int nv = 0;
		uint32_t *spec = (uint32_t *)rec;

		for (i = 0; i < ntri && nv + 3 <= 96; i++) {
			int i0 = elem(first + (step == 1 ? i : i * 3), type, indices);
			int i1 = elem(first + (step == 1 ? i + 1 : i * 3 + 1), type, indices);
			int i2 = elem(first + (step == 1 ? i + 2 : i * 3 + 2), type, indices);
			float *v;

			if (i0 < 0 || i1 < 0 || i2 < 0) {
				continue;
			}
			v = pack + nv * 16;
			pack_vert(v, i0, dest);
			pack_vert(v + 16, i1, dest);
			pack_vert(v + 32, i2, dest);
			nv += 3;
		}
		if (nv > 0) {
			memset(spec, 0, 128);
			spec[0] = gl->bound_program;
			spec[1] = (uint32_t)nv;
			spec[2] = 4;
			spec[3] = gl->unit_tex[0];
			if (gl->scissor_on) {
				spec[4] = (uint32_t)gl->scissor_box[0];
				spec[5] = (uint32_t)gl->scissor_box[1];
				spec[6] = (uint32_t)gl->scissor_box[2];
				spec[7] = (uint32_t)gl->scissor_box[3];
			}
			/* Host only composites a phone-sized destination. Clip space is
			 * relative to this FBO, so a widget surface must not be drawn
			 * into the 1125x2436 image. */
			spec[8] = (uint32_t)dest->w;
			spec[9] = (uint32_t)dest->h;
			spec[10] = dest->id;
			/* CPU put_px copies the texel when blend is off, including a
			 * black pixel whose alpha is 0. The host must not blend that away. */
			spec[11] = gl->blend_on ? 1u : 0u;
			/* The CPU rasterizer has the widget pixels. Publish them before
			 * the screen samples the texture. A phone-sized snapshot stays
			 * on the CPU path. */
			if (src != NULL && src != dest && !src->uploaded && src->w > 0 && src->h > 0 &&
			    dest->w >= 1000 && dest->h >= 2000 && src->w <= 1000 && src->h <= 1600) {
				tex_publish(src);
			}
			/* Identity: positions are already clip space. */
			((float *)(rec + 64))[0] = 1.f;
			((float *)(rec + 64))[5] = 1.f;
			((float *)(rec + 64))[10] = 1.f;
			((float *)(rec + 64))[15] = 1.f;
			uint32_t bytes = (uint32_t)nv * 64;
			memcpy(rec + 128, pack, bytes);
			if (ring_append(HKGPU_DRAW, rec, 128u + bytes)) {
				frame_open = 1;
			}
		}
	}
#endif
	if (dest == NULL || count < 3) {
		return;
	}
	step = mode == 0x0005 ? 1 : 3; /* strip or list */
	ntri = mode == 0x0005 ? count - 2 : count / 3;
	for (i = 0; i < ntri; i++) {
		int i0 = elem(first + (step == 1 ? i : i * 3), type, indices);
		int i1 = elem(first + (step == 1 ? i + 1 : i * 3 + 1), type, indices);
		int i2 = elem(first + (step == 1 ? i + 2 : i * 3 + 2), type, indices);
		float p0[4], p1[4], p2[4], uv0[2], uv1[2], uv2[2];

		if (i0 < 0 || i1 < 0 || i2 < 0) {
			continue;
		}
		if (!fetch_vert(0, i0, p0) || !fetch_vert(0, i1, p1) || !fetch_vert(0, i2, p2)) {
			continue;
		}
		if (!fetch_uv(i0, uv0) || !fetch_uv(i1, uv1) || !fetch_uv(i2, uv2)) {
			uv0[0] = uv0[1] = 0;
			uv1[0] = 1;
			uv1[1] = 0;
			uv2[0] = 0;
			uv2[1] = 1;
		}
		draw_tri(dest, src, p0, p1, p2, uv0, uv1, uv2);
	}
	dest->uploaded = 0;
}

void
glDrawArrays(GLenum mode, GLint first, GLsizei count)
{
	paint(mode, count, 0, NULL, first);
}

void
glDrawElements(GLenum mode, GLsizei count, GLenum type, const void *indices)
{
	paint(mode, count, type, indices, 0);
}

void
glClearColor(GLfloat r, GLfloat g, GLfloat b, GLfloat a)
{
	struct hakios_gl *gl = gl_state();
	gl->clear_color[0] = r;
	gl->clear_color[1] = g;
	gl->clear_color[2] = b;
	gl->clear_color[3] = a;
}

void
glClear(GLbitfield mask)
{
	struct hakios_gl *gl = gl_state();
	struct gpu_tex *dest;
	uint8_t px[4];
	size_t i, n;

	if ((mask & GL_COLOR_BUFFER_BIT) == 0) {
		return;
	}
	dest = bound_draw_tex();
	if (dest == NULL || dest->px == NULL) {
		return;
	}
	{
		static int clear_said;

		if (clear_said < 8) {
			char line[180];

			snprintf(line, sizeof(line),
			    "hakios-gl: clear dest %dx%d scissor %d %d,%d %dx%d rgba %.2f %.2f %.2f %.2f\n",
			    dest->w, dest->h, gl->scissor_on, gl->scissor_box[0], gl->scissor_box[1], gl->scissor_box[2],
			    gl->scissor_box[3], gl->clear_color[0], gl->clear_color[1], gl->clear_color[2], gl->clear_color[3]);
			say(line);
			clear_said++;
		}
	}
	px[0] = (uint8_t)(gl->clear_color[2] * 255.f);
	px[1] = (uint8_t)(gl->clear_color[1] * 255.f);
	px[2] = (uint8_t)(gl->clear_color[0] * 255.f);
	px[3] = (uint8_t)(gl->clear_color[3] * 255.f);
	n = (size_t)dest->w * dest->h;
#ifdef HAKIOS_APK_GPU
	const int remote = apk_renderable(dest);
	if (!remote) dest->packed_alpha = 0;
	if (!remote)
#endif
		for (i = 0; i < n; i++) {
			memcpy(dest->px + i * 4, px, 4);
		}
	dest->uploaded = 0;
	if (dest->w >= 1000 && dest->h >= 2000) {
		screen_clears++;
	} else {
		other_clears++;
	}
	/* Scanout keeps RGB, so a (0,0,0,0) clear is black. Record it for the host
	 * or the widget rectangles stay the gray page. */
#ifdef HAKIOS_APK_GPU
	if (remote) {
#else
	if (dest->w >= 1000 && dest->h >= 2000 && ctrl != NULL) {
#endif
		static float pack[6 * 16];
		static uint8_t rec[128 + 6 * 64];
		uint32_t *spec = (uint32_t *)rec;
		float px0 = 0, py0 = 0, px1 = (float)dest->w, py1 = (float)dest->h;
		float cx0, cx1, cy0, cy1, tri[6][2];
		int v;

		if (gl->scissor_on && gl->scissor_box[2] > 0 && gl->scissor_box[3] > 0) {
			px0 = (float)gl->scissor_box[0];
			py0 = (float)gl->scissor_box[1];
			px1 = px0 + (float)gl->scissor_box[2];
			py1 = py0 + (float)gl->scissor_box[3];
		}
#ifdef HAKIOS_APK_GPU
		if (gl->scissor_on && !apk_display_target(dest)) tex_publish(dest);
#endif
		cx0 = px0 / (float)dest->w * 2.f - 1.f;
		cx1 = px1 / (float)dest->w * 2.f - 1.f;
		cy0 = 1.f - py1 / (float)dest->h * 2.f;
		cy1 = 1.f - py0 / (float)dest->h * 2.f;
		tri[0][0] = cx0; tri[0][1] = cy1;
		tri[1][0] = cx0; tri[1][1] = cy0;
		tri[2][0] = cx1; tri[2][1] = cy0;
		tri[3][0] = cx0; tri[3][1] = cy1;
		tri[4][0] = cx1; tri[4][1] = cy0;
		tri[5][0] = cx1; tri[5][1] = cy1;
		memset(pack, 0, sizeof(pack));
		for (v = 0; v < 6; v++) {
			pack[v * 16] = tri[v][0];
			pack[v * 16 + 1] = tri[v][1];
			pack[v * 16 + 3] = 1.f;
			pack[v * 16 + 4] = gl->clear_color[0];
			pack[v * 16 + 5] = gl->clear_color[1];
			pack[v * 16 + 6] = gl->clear_color[2];
			pack[v * 16 + 7] = gl->clear_color[3];
		}
		memset(spec, 0, 128);
		spec[1] = 6;
		spec[2] = 4;
		if (gl->scissor_on) {
			memcpy(spec + 4, gl->scissor_box, sizeof(gl->scissor_box));
#ifdef HAKIOS_APK_GPU
			spec[28] = 1;
#endif
		}
		spec[8] = (uint32_t)dest->w;
		spec[9] = (uint32_t)dest->h;
		spec[10] = dest->id;
		spec[12] = 1;
		((float *)(rec + 64))[0] = 1.f;
		((float *)(rec + 64))[5] = 1.f;
		((float *)(rec + 64))[10] = 1.f;
		((float *)(rec + 64))[15] = 1.f;
		memcpy(rec + 128, pack, sizeof(pack));
		if (ctrl->prod + 16u + ((128u + 6u * 64u + 15u) & ~15u) > HKGPU_WRITE_BYTES) {
			ring_doorbell();
		}
		if (ring_append(HKGPU_DRAW, rec, 128u + 6u * 64u)) {
			frame_open = 1;
#ifdef HAKIOS_APK_GPU
			dest->gpu_written = 1;
#endif
		}
	}
}

void
glViewport(GLint x, GLint y, GLsizei w, GLsizei h)
{
	struct hakios_gl *gl = gl_state();
	gl->view_box[0] = x;
	gl->view_box[1] = y;
	gl->view_box[2] = w;
	gl->view_box[3] = h;
}

void
glScissor(GLint x, GLint y, GLsizei w, GLsizei h)
{
	struct hakios_gl *gl = gl_state();
	gl->scissor_box[0] = x;
	gl->scissor_box[1] = y;
	gl->scissor_box[2] = w;
	gl->scissor_box[3] = h;
}

void
glEnable(GLenum cap)
{
	if (cap == GL_SCISSOR_TEST) {
		gl_state()->scissor_on = 1;
	} else if (cap == GL_BLEND) {
		gl_state()->blend_on = 1;
	}
}

void
glDisable(GLenum cap)
{
	if (cap == GL_SCISSOR_TEST) {
		gl_state()->scissor_on = 0;
	} else if (cap == GL_BLEND) {
		gl_state()->blend_on = 0;
	}
}

void
glBlendFunc(GLenum s, GLenum d)
{
	struct hakios_gl *gl = gl_state();
	gl->blend_factors[0] = gl->blend_factors[2] = s;
	gl->blend_factors[1] = gl->blend_factors[3] = d;
}

void
glBlendFuncSeparate(GLenum sr, GLenum dr, GLenum sa, GLenum da)
{
	struct hakios_gl *gl = gl_state();
	gl->blend_factors[0] = sr;
	gl->blend_factors[1] = dr;
	gl->blend_factors[2] = sa;
	gl->blend_factors[3] = da;
}

void
glBlendFuncSeparateOES(GLenum sr, GLenum dr, GLenum sa, GLenum da)
{
	glBlendFuncSeparate(sr, dr, sa, da);
}

void
glBlendEquation(GLenum mode)
{
	gl_state()->blend_equations[0] = gl_state()->blend_equations[1] = mode;
}

void
glBlendEquationSeparate(GLenum rgb, GLenum alpha)
{
	gl_state()->blend_equations[0] = rgb;
	gl_state()->blend_equations[1] = alpha;
}

void
glLineWidth(GLfloat width)
{
	if (width > 0) gl_state()->line_width = width;
}

void
glBlendEquationOES(GLenum mode)
{
	glBlendEquation(mode);
}

void
glActiveTexture(GLenum texture)
{
	unsigned unit = texture - 0x84c0;
	if (unit >= texture_units()) {
		set_error(GL_INVALID_ENUM);
		return;
	}
	gl_state()->tex_unit = unit;
}

void
glPixelStorei(GLenum pname, GLint param)
{
	struct hakios_gl *gl = gl_state();
	if (pname == 0x0cf2) {
		gl->unpack_row = param;
	} else if (pname == 0x0cf5 && (param == 1 || param == 2 || param == 4 || param == 8)) {
		gl->unpack_alignment = param;
	} else if (pname == 0x0d02) {
		gl->pack_row = param;
	}
}

void
glCopyTexSubImage2D(GLenum target, GLint level, GLint dst_x, GLint dst_y,
    GLint src_x, GLint src_y, GLsizei width, GLsizei height)
{
	struct hakios_gl *gl = gl_state();
#ifdef HAKIOS_APK_GPU
	struct gpu_fbo *from = fbo_find(gl->read_fbo);
	struct gpu_tex *source = from != NULL ? tex_of(from->color) : NULL;
	struct gpu_tex *dest = tex_of(gl->unit_tex[gl->tex_unit]);
	if (target != GL_TEXTURE_2D || level != 0 || source == dest || !apk_renderable(source) ||
	    !apk_renderable(dest) || width <= 0 || height <= 0) return;
	tex_publish(source);
	tex_publish(dest);
	uint32_t data[] = {source->id, dest->id, dest->w, dest->h, src_x, src_y, dst_x, dst_y, width, height};
	if (apk_record(HKGPU_TEX_COPY, data, sizeof(data))) dest->gpu_written = 1;
#else
	(void)target; (void)level; (void)dst_x; (void)dst_y; (void)src_x; (void)src_y; (void)width; (void)height;
#endif
}

void
glBlitFramebuffer(GLint sx0, GLint sy0, GLint sx1, GLint sy1, GLint dx0, GLint dy0, GLint dx1, GLint dy1,
    GLbitfield mask, GLenum filter)
{
#ifdef HAKIOS_APK_GPU
	struct gpu_fbo *from = fbo_find(gl_state()->read_fbo);
	struct gpu_tex *source = from != NULL ? tex_of(from->color) : NULL;
	struct gpu_tex *dest = bound_draw_tex();
	if (!(mask & GL_COLOR_BUFFER_BIT) || source == dest || !apk_renderable(source) || !apk_renderable(dest)) return;
	tex_publish(source);
	tex_publish(dest);
	uint32_t data[] = {source->id, dest->id, dest->w, dest->h, sx0, sy0, sx1, sy1, dx0, dy0, dx1, dy1, filter};
	if (apk_record(HKGPU_TEX_BLIT, data, sizeof(data))) dest->gpu_written = 1;
#else
	(void)sx0; (void)sy0; (void)sx1; (void)sy1; (void)dx0; (void)dy0; (void)dx1; (void)dy1; (void)mask; (void)filter;
#endif
}

#ifdef HAKIOS_APK_GPU
static int
apk_read_pixels(struct gpu_tex *texture, GLint x, GLint y, GLsizei width, GLsizei height,
    GLenum format, uint8_t *pixels, size_t stride, int invert)
{
	if (!apk_renderable(texture) || !texture->gpu_written || (format != GL_RGBA && format != GL_BGRA) ||
	    pixels == NULL || width <= 0 || height <= 0 || stride < (size_t)width * 4 ||
	    x < 0 || y < 0 || width > texture->w - x || height > texture->h - y) return 0;
	const unsigned row_bytes = (unsigned)width * 4;
	const int bulk = (apk_host_caps & HKGPU_APK_CAP_BULK_READBACK) &&
	    (unsigned)height > HKGPU_APK_READBACK_BYTES / row_bytes;
	const unsigned capacity = bulk ? HKGPU_APK_BULK_READBACK_BYTES : HKGPU_APK_READBACK_BYTES;
	const unsigned limit = capacity / row_bytes;
	if (!limit) return 0;
	struct hkgpu_apk_readback *reply = (void *)((uint8_t *)ctrl +
	    (bulk ? HKGPU_APK_BULK_READBACK_OFFSET : HKGPU_APK_READBACK_OFFSET));
	for (unsigned first = 0; first < (unsigned)height;) {
		unsigned rows = (unsigned)height - first;
		if (rows > limit) rows = limit;
		uint32_t data[] = {texture->id, (uint32_t)x, (uint32_t)y + first, (uint32_t)width, rows};
		if (!apk_record(bulk ? HKGPU_READ_PIXELS_BULK : HKGPU_READ_PIXELS, data, sizeof(data))) return 0;
		uint64_t ticket = ctrl->doorbell + 1;
		ring_doorbell();
		if (!apk_wait_readback(ticket, bulk ? "bulk-readback" : "readback") ||
		    reply->size != rows * row_bytes || (bulk && reply->ticket != ticket)) return 0;
		for (unsigned row = 0; row < rows; row++) {
			size_t y_out = (size_t)first + row;
			uint8_t *dst = pixels + (invert ? (size_t)height - 1 - y_out : y_out) * stride;
			const uint8_t *src = reply->pixels + (size_t)row * row_bytes;
			if (format == GL_BGRA) swap_red_blue(dst, src, (size_t)width);
			else memcpy(dst, src, row_bytes);
		}
		first += rows;
	}
	return 1;
}

int
hakios_apk_gpu_read_surface(GLuint texture, GLsizei width, GLsizei height, void *pixels, size_t stride)
{
	return apk_read_pixels(tex_of(texture), 0, 0, width, height, GL_BGRA, pixels, stride, 1);
}
#endif

void
glReadPixels(GLint x, GLint y, GLsizei width, GLsizei height, GLenum format, GLenum type, void *pixels)
{
	struct hakios_gl *gl = gl_state();
	struct gpu_fbo *f = fbo_find(gl->read_fbo);
	struct gpu_tex *t = f != NULL ? tex_of(f->color) : NULL;
	int row_stride, ix, iy;

	(void)type;
	if (pixels == NULL || width <= 0 || height <= 0) {
		return;
	}
	row_stride = gl->pack_row > 0 ? gl->pack_row * 4 : width * 4;
#ifdef HAKIOS_APK_GPU
	if (type == GL_UNSIGNED_BYTE && apk_read_pixels(t, x, y, width, height, format, pixels, row_stride, 0)) return;
	tex_expand_alpha(t);
#endif
	if (t == NULL || t->px == NULL) {
		memset(pixels, 0, (size_t)row_stride * height);
		return;
	}
	for (iy = 0; iy < height; iy++) {
		uint8_t *dst = (uint8_t *)pixels + (size_t)iy * row_stride;

		for (ix = 0; ix < width; ix++) {
			int sx = x + ix, sy = y + iy;
			uint8_t bgra[4] = { 0, 0, 0, 0 };

			if (sx >= 0 && sy >= 0 && sx < t->w && sy < t->h) {
				memcpy(bgra, t->px + ((size_t)sy * t->w + sx) * 4, 4);
			}
			if (format == GL_RGBA) {
				dst[ix * 4] = bgra[2];
				dst[ix * 4 + 1] = bgra[1];
				dst[ix * 4 + 2] = bgra[0];
				dst[ix * 4 + 3] = bgra[3];
			} else {
				memcpy(dst + (size_t)ix * 4, bgra, 4);
			}
		}
	}
}

static void
frame_end(void)
{
	uint32_t rec[2];

#ifdef HAKIOS_APK_GPU
	if (!apk_ensure_generation()) return;
	if (!frame_open) {
		ring_doorbell();
		return;
	}
	if (ctrl != NULL && ctrl->prod + 32 > HKGPU_WRITE_BYTES) {
		ring_doorbell();
	}
#endif

	frame_id++;
	if (frame_id == 80) {
		char line[80];

		snprintf(line, sizeof(line), "hakios-gl: clears screen %d other %d\n", screen_clears, other_clears);
		say(line);
	}
	rec[0] = frame_id;
	rec[1] = draws;
	ring_append(HKGPU_FRAME_END, rec, sizeof(rec));
	frame_open = 0;
	ring_doorbell();
}

#ifdef HAKIOS_APK_GPU
int
hakios_apk_gpu_scanout(GLuint texture, unsigned surface)
{
	if (!apk_ensure_generation()) return 0;
	struct hakios_apk_layer_channel *layers = (void *)((uint8_t *)ctrl + HAKIOS_APKGPU_LAYER_OFFSET);
	if (!(apk_host_caps & HAKIOS_APKGPU_LAYER_CAP) ||
	    __atomic_load_n(&layers->kernel, __ATOMIC_ACQUIRE) != HAKIOS_APKGPU_LAYER_MAGIC) return 1;
	struct gpu_tex *t = tex_of(texture);
	if (!t || !t->gpu_written || t->surface != surface) return 0;
	frame_end();
	uint64_t ticket = __atomic_load_n(&ctrl->doorbell, __ATOMIC_ACQUIRE);
	if (!ticket || ctrl->prod || apk_queue->host_generation != apk_generation) return 0;
	const uint64_t args[] = {surface, texture, apk_generation, ticket};
	return IOConnectCallScalarMethod(apk_notify_port, HAKIOS_APKGPU_SURFACE_SELECTOR, args, 4, NULL, NULL) == KERN_SUCCESS;
}
#endif

void
glFlush(void)
{
	frame_end();
}

void
glFinish(void)
{
	frame_end();
#ifdef HAKIOS_APK_GPU
	if ((apk_host_caps & HKGPU_APK_CAP_FINISH) && apk_record(HKGPU_APK_FINISH, NULL, 0)) {
		uint64_t ticket = ctrl->doorbell + 1;
		ring_doorbell();
		if (!apk_wait_readback(ticket, "finish") || apk_queue->finish_ticket != ticket || !apk_queue->finish_ok) {
			say("hakios-gl: host GPU finish did not complete\n");
		}
	}
#endif
}

void
glFinishObjectAPPLE(GLenum object, GLint name)
{
	(void)object;
	(void)name;
	glFinish();
}

void
glGenerateMipmap(GLenum target)
{
#ifdef HAKIOS_APK_GPU
	if (target != GL_TEXTURE_2D) {
		set_error(GL_INVALID_ENUM);
		return;
	}
	struct gpu_tex *t = tex_of(gl_state()->unit_tex[gl_state()->tex_unit]);
	if (!t || !t->w || !t->h) {
		set_error(GL_INVALID_OPERATION);
		return;
	}
	if (!apk_ensure_generation()) return;
	t->mipmap = 1;
	t->mipmap_sent = 0;
	tex_publish(t);
#else
	(void)target;
#endif
}

void
glGenerateMipmapOES(GLenum target)
{
	glGenerateMipmap(target);
}
