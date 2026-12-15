#include <GLES3/gl3.h>
#include <GLES2/gl2ext.h>
#include <EGL/egl.h>
#include <EGL/eglext.h>
#include <android/hardware_buffer_jni.h>
#include <android/log.h>
#include <jni.h>
#include <stddef.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>

#include "hkgpu.h"
#include "hakios.apkgpu.h"

#define RING_OFFSET (HKGPU_GL_RING_PA - HKGPU_GL_CTRL_PA)
#define RING_SPAN (RING_OFFSET + HKGPU_GL_RING_SIZE)
#define HOST_READY 0x484b474cu
#define TEXTURE_COUNT 1024u
#define PROGRAM_COUNT (HKGPU_APK_PROGRAMS + 2u)
#define TARGET_COUNT 12u
#define MAX_TEXTURE_BYTES (192ull << 20)
#define READBACK_TIMEOUT_NS 400000000ull

_Static_assert(HKGPU_APK_QUEUE_OFFSET + offsetof(struct hkgpu_apk_queue, notification_armed) ==
    HAKIOS_APKGPU_NOTIFY_OFFSET, "APK GPU notification offset does not match XNU");

#define SCANOUT_BUFFERS 3
#define OUTPUT_SLOTS (2 * SCANOUT_BUFFERS)
#define PRIVATE_OUTPUTS 2
#define CPU_DAMAGE_HISTORY (PRIVATE_OUTPUTS + SCANOUT_BUFFERS)
#define SPLIT_NEEDS_POOL (-2)

struct scanout_buffer {
	GLuint name;
	int owned, submitted;
	struct hakios_apk_layer cached;
};

struct texture {
	GLuint name;
	uint32_t id, width, height;
	GLenum format;
	unsigned completed;
	uint64_t write_ticket;
	struct scanout_buffer *output;
	int display_target, mipmapped;
	GLint sampler[4];
};

struct program {
	uint32_t id;
	GLuint name;
	int uses_vertex_id;
	char log[HKGPU_APK_LOG_BYTES];
};

struct uniform_binding {
	uint32_t program;
	GLint location, array_capacity;
	char name[64];
};

struct render_target {
	uint32_t id, surface;
};

struct plane_snapshot {
	struct hakios_apk_layer layer;
	GLuint backup;
};

struct rect {
	int x0, y0, x1, y1;
};

struct shift_damage {
	int distance;
	struct rect area;
};

struct shift_history {
	int period;
	struct shift_damage recent[2];
};

struct cpu_plane {
	GLuint texture;
	uint8_t *pixels;
	int width, height;
	struct shift_history shifts[2];
	uint64_t revision, resized_at;
	struct rect changes[CPU_DAMAGE_HISTORY];
};

typedef unsigned long long band_stamps[HAKIOS_APKGPU_BANDS];

struct composition_history {
	band_stamps bands;
	struct hakios_apk_scene scene;
	uint64_t cpu_revision[HAKIOS_APKGPU_LAYERS];
	int valid;
};

struct composition_update {
	int slot, reused, cpu_output;
	unsigned repainted, uploaded;
	uint64_t cpu_revision[HAKIOS_APKGPU_LAYERS];
};

struct layer_compositor {
	GLuint program, vao, copy_framebuffer, color[PRIVATE_OUTPUTS], cpu, sampler;
	GLuint framebuffers[PRIVATE_OUTPUTS + SCANOUT_BUFFERS];
	GLint destination, source, limits, source_pixels, destination_pixels, nearest, bgra, cpu_origin;
	unsigned width, height, cpu_width;
	int cpu_output_failed;
	uint32_t *packed_pixels;
	unsigned packed_capacity;
	struct hakios_apk_layer presented_layers[HAKIOS_APKGPU_LAYERS];
	struct hakios_apk_layer requested_layers[HAKIOS_APKGPU_LAYERS];
	struct plane_snapshot snapshots[2 * HAKIOS_APKGPU_LAYERS];
	struct cpu_plane cache[HAKIOS_APKGPU_LAYERS];
	struct composition_history history[PRIVATE_OUTPUTS + SCANOUT_BUFFERS];
	band_stamps uploaded_bands;
};

struct renderer {
	GLuint program, vao, vertices, batch_vao, batch_vertices, batch_indices, framebuffer, read_framebuffer, attachment, visible, retired;
	GLuint read_attachment;
	struct scanout_buffer outputs[OUTPUT_SLOTS];
	struct layer_compositor planes;
	int outputs_enabled, composed_outputs_enabled, composed_frame;
	struct hakios_apk_scene split_scene;
	GLuint split_images[HAKIOS_APKGPU_LAYERS];
	unsigned split_mask;
	unsigned output_width, output_height;
	uint64_t direct_size;
	GLuint readback_buffer;
	GLsync readback_fence;
	struct hkgpu_apk_readback *readback_reply;
	uint64_t readback_ticket, readback_started, decoded;
	unsigned readback_bytes, readback_capacity;
	uint32_t generation;
	int rebuilt;
	int prioritized_without_commands;
	GLint textured;
	unsigned draws, exact_draws, batch_draws, frames, linked;
	unsigned missing_pipeline_draws;
	unsigned compiled, frame_compiled, frame_linked;
	int trace;
	unsigned indexed_draws;
	uint64_t saved_vertex_bytes;
	uint64_t texture_bytes;
	uint64_t scanout_window, drain_nanos, max_drain_nanos;
	unsigned scanout_start, scanout_delivered, drain_count, draw_count_start;
	GLuint active_program, active_vao, active_textures[HKGPU_APK_SAMPLERS];
	unsigned active_unit, extra_unit_count;
	uint32_t context_slot, context_token;
	uint32_t extra_units[HKGPU_APK_SAMPLERS - 4];
	int viewport[4], scissor[4], scissor_enabled, blend_enabled;
	GLenum blend_state[6];
	struct texture textures[TEXTURE_COUNT];
	struct render_target targets[TARGET_COUNT];
	struct program shaders[PROGRAM_COUNT], pipelines[PROGRAM_COUNT];
	struct uniform_binding uniforms[1024];
	uint32_t upload[HKGPU_APK_SLOT_BYTES / 4];
	uint8_t vertex_batch[HKGPU_APK_SLOT_BYTES];
};

_Static_assert(HKGPU_APK_QUEUE_OFFSET + sizeof(struct hkgpu_apk_queue) <= HAKIOS_APKGPU_WAITER_OFFSET, "queue overlaps waiter");

static uint64_t monotonic_nanos(void);

static const char *vertex_source =
	"#version 300 es\n"
	"layout(location=0) in vec4 position;"
	"layout(location=1) in vec4 color;"
	"layout(location=2) in vec2 texCoord;"
	"out vec4 tint; out vec2 uv;"
	"void main(){gl_Position=position; tint=color; uv=texCoord;}";

static const char *fragment_source =
	"#version 300 es\n"
	"precision mediump float; uniform sampler2D source; uniform bool textured;"
	"in vec4 tint; in vec2 uv; out vec4 pixel;"
	"void main(){pixel=textured ? texture(source,uv)*tint : tint;}";

static GLuint
compile(GLenum type, const char *source, const GLint *length, char *log)
{
	GLint valid = 0;
	GLuint shader = glCreateShader(type);
	glShaderSource(shader, 1, &source, length);
	glCompileShader(shader);
	glGetShaderiv(shader, GL_COMPILE_STATUS, &valid);
	char reason[HKGPU_APK_LOG_BYTES] = {0};
	if (log || !valid) glGetShaderInfoLog(shader, sizeof(reason), NULL, reason);
	if (log) memcpy(log, reason, sizeof(reason));
	if (!valid) {
		__android_log_print(ANDROID_LOG_WARN, "HakiOS", "Guest GLES shader %u failed: %s", type, reason);
		glDeleteShader(shader);
		return 0;
	}
	return shader;
}

static GLuint
program_create(const char *vertex_text, const char *fragment_text)
{
	GLuint vertex = compile(GL_VERTEX_SHADER, vertex_text, NULL, NULL);
	GLuint fragment = compile(GL_FRAGMENT_SHADER, fragment_text, NULL, NULL);
	GLuint program = 0;
	if (vertex && fragment) {
		GLint linked = 0;
		program = glCreateProgram();
		glAttachShader(program, vertex);
		glAttachShader(program, fragment);
		glLinkProgram(program);
		glGetProgramiv(program, GL_LINK_STATUS, &linked);
		if (!linked) {
			glDeleteProgram(program);
			program = 0;
		}
	}
	if (vertex) glDeleteShader(vertex);
	if (fragment) glDeleteShader(fragment);
	return program;
}

static int
has_coherent_fetch(void)
{
	GLint count = 0;
	glGetIntegerv(GL_NUM_EXTENSIONS, &count);
	for (GLint i = 0; i < count; i++) {
		const char *extension = (const char *)glGetStringi(GL_EXTENSIONS, i);
		if (extension && strcmp(extension, "GL_EXT_shader_framebuffer_fetch") == 0) return 1;
	}
	return 0;
}

static int
probe_framebuffer_fetch(void)
{
	static const char *vertex =
	    "#version 300 es\n"
	    "const vec2 points[3]=vec2[3](vec2(-1.,-1.),vec2(3.,-1.),vec2(-1.,3.));"
	    "void main(){gl_Position=vec4(points[gl_VertexID%3],0.,1.);}";
	static const char *fragment =
	    "#version 300 es\n"
	    "#extension GL_EXT_shader_framebuffer_fetch : require\n"
	    "layout(location=0) inout highp vec4 pixel;"
	    "void main(){pixel.r+=0.25;}";
	GLuint program = program_create(vertex, fragment);
	if (!program) return 0;

	GLint viewport[4], prior_program, prior_texture, prior_vao, prior_draw, prior_read;
	glGetIntegerv(GL_VIEWPORT, viewport);
	glGetIntegerv(GL_CURRENT_PROGRAM, &prior_program);
	glGetIntegerv(GL_TEXTURE_BINDING_2D, &prior_texture);
	glGetIntegerv(GL_VERTEX_ARRAY_BINDING, &prior_vao);
	glGetIntegerv(GL_DRAW_FRAMEBUFFER_BINDING, &prior_draw);
	glGetIntegerv(GL_READ_FRAMEBUFFER_BINDING, &prior_read);
	GLboolean blend = glIsEnabled(GL_BLEND);
	GLboolean scissor = glIsEnabled(GL_SCISSOR_TEST);
	GLuint texture = 0, framebuffer = 0, vao = 0;
	glGenTextures(1, &texture);
	glGenFramebuffers(1, &framebuffer);
	glGenVertexArrays(1, &vao);
	glBindTexture(GL_TEXTURE_2D, texture);
	glTexStorage2D(GL_TEXTURE_2D, 1, GL_RGBA8, 2, 2);
	glBindFramebuffer(GL_FRAMEBUFFER, framebuffer);
	glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, texture, 0);
	int valid = 0;
	if (texture && framebuffer && vao && glCheckFramebufferStatus(GL_FRAMEBUFFER) == GL_FRAMEBUFFER_COMPLETE) {
		const GLfloat clear[] = {0.25f, 0.5f, 0.75f, 1.f};
		uint8_t pixel[4] = {0};
		glDisable(GL_BLEND);
		glDisable(GL_SCISSOR_TEST);
		glViewport(0, 0, 2, 2);
		glBindVertexArray(vao);
		glUseProgram(program);
		glClearBufferfv(GL_COLOR, 0, clear);
		glDrawArrays(GL_TRIANGLES, 0, 6);
		glReadPixels(0, 0, 1, 1, GL_RGBA, GL_UNSIGNED_BYTE, pixel);
		valid = pixel[0] >= 190 && pixel[0] <= 193 && pixel[1] >= 127 && pixel[1] <= 129 &&
		    pixel[2] >= 190 && pixel[2] <= 192 && pixel[3] == 255;
	}
	glUseProgram(prior_program);
	glBindVertexArray(prior_vao);
	glBindTexture(GL_TEXTURE_2D, prior_texture);
	glBindFramebuffer(GL_DRAW_FRAMEBUFFER, prior_draw);
	glBindFramebuffer(GL_READ_FRAMEBUFFER, prior_read);
	glViewport(viewport[0], viewport[1], viewport[2], viewport[3]);
	if (blend) glEnable(GL_BLEND);
	if (scissor) glEnable(GL_SCISSOR_TEST);
	glDeleteVertexArrays(1, &vao);
	glDeleteFramebuffers(1, &framebuffer);
	glDeleteTextures(1, &texture);
	glDeleteProgram(program);
	return valid;
}

static void
use_program(struct renderer *renderer, GLuint name)
{
	if (renderer->active_program != name) {
		glUseProgram(name);
		renderer->active_program = name;
	}
}

static void
bind_vertices(struct renderer *renderer, GLuint vao, GLuint buffer)
{
	if (renderer->active_vao != vao) {
		glBindVertexArray(vao);
		glBindBuffer(GL_ARRAY_BUFFER, buffer);
		renderer->active_vao = vao;
	}
}

static void
vertex_layout(GLsizei stride, uintptr_t position)
{
	glVertexAttribPointer(0, 4, GL_FLOAT, GL_FALSE, stride, (void *)position);
	glVertexAttribPointer(1, 4, GL_FLOAT, GL_FALSE, stride, (void *)(uintptr_t)16);
	glVertexAttribPointer(2, 2, GL_FLOAT, GL_FALSE, stride, (void *)(uintptr_t)32);
	glVertexAttribPointer(3, 2, GL_FLOAT, GL_FALSE, stride, (void *)(uintptr_t)40);
	glVertexAttribPointer(4, 3, GL_FLOAT, GL_FALSE, stride, (void *)(uintptr_t)48);
}

static void
bind_texture(struct renderer *renderer, unsigned unit, GLuint name)
{
	if (renderer->active_textures[unit] == name) return;
	if (renderer->active_unit != unit) {
		glActiveTexture(GL_TEXTURE0 + unit);
		renderer->active_unit = unit;
	}
	glBindTexture(GL_TEXTURE_2D, name);
	renderer->active_textures[unit] = name;
}

static void
bind_writable_texture(struct renderer *renderer, GLuint name)
{
	bind_texture(renderer, 0, name);
	if (renderer->active_unit != 0) {
		glActiveTexture(GL_TEXTURE0);
		renderer->active_unit = 0;
	}
}

static void
set_scissor(struct renderer *renderer, int enabled, const int *box)
{
	if (renderer->scissor_enabled != enabled) {
		if (enabled) glEnable(GL_SCISSOR_TEST);
		else glDisable(GL_SCISSOR_TEST);
		renderer->scissor_enabled = enabled;
	}
	if (enabled && memcmp(renderer->scissor, box, sizeof(renderer->scissor)) != 0) {
		glScissor(box[0], box[1], box[2], box[3]);
		memcpy(renderer->scissor, box, sizeof(renderer->scissor));
	}
}

static void
set_blend(struct renderer *renderer, int enabled, const GLenum *state)
{
	if (renderer->blend_enabled != enabled) {
		if (enabled) glEnable(GL_BLEND);
		else glDisable(GL_BLEND);
		renderer->blend_enabled = enabled;
	}
	if (!enabled) return;
	if (memcmp(renderer->blend_state, state, 4 * sizeof(GLenum)) != 0) {
		glBlendFuncSeparate(state[0], state[1], state[2], state[3]);
	}
	if (memcmp(renderer->blend_state + 4, state + 4, 2 * sizeof(GLenum)) != 0) {
		glBlendEquationSeparate(state[4], state[5]);
	}
	memcpy(renderer->blend_state, state, sizeof(renderer->blend_state));
}

static void
texture_allocate(struct renderer *renderer, GLuint name, uint32_t width, uint32_t height, GLenum format)
{
	bind_writable_texture(renderer, name);
	glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
	glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
	glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
	glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
	glTexImage2D(GL_TEXTURE_2D, 0, format, width, height, 0, GL_RGBA,
	    format == GL_RGBA16F ? GL_HALF_FLOAT : GL_UNSIGNED_BYTE, NULL);
}

static struct texture *
texture_find(struct renderer *renderer, uint32_t id)
{
	if (id == 0) return NULL;
	for (unsigned i = 0; i < TEXTURE_COUNT; i++) {
		struct texture *texture = &renderer->textures[i];
		if (texture->name && texture->id == id) {
			return texture;
		}
	}
	return NULL;
}

static GLuint
texture_image(const struct texture *texture)
{
	return texture->output ? texture->output->name : texture->name;
}

static GLuint
live_plane_image(const struct renderer *r, const struct hakios_apk_layer *layer, const struct texture *texture)
{
	if (!texture || texture->id != layer->texture || !texture->write_ticket ||
	    texture->write_ticket > layer->ticket || layer->ticket > r->decoded ||
	    texture->width != layer->width || texture->height != layer->height) return 0;
	for (unsigned i = 0; i < TARGET_COUNT; i++)
		if (r->targets[i].id == texture->id && r->targets[i].surface == layer->surface) return texture_image(texture);
	return 0;
}

static int
same_content(const struct hakios_apk_layer *a, const struct hakios_apk_layer *b)
{
	return a->surface == b->surface && a->texture == b->texture && a->ticket == b->ticket &&
	    a->width == b->width && a->height == b->height;
}

static int
includes_content(const struct hakios_apk_layer *layers, const struct hakios_apk_layer *layer)
{
	for (unsigned i = 0; i < HAKIOS_APKGPU_LAYERS; i++)
		if (same_content(&layers[i], layer)) return 1;
	return 0;
}

static void
track_scene_layers(struct layer_compositor *p, const struct hakios_apk_scene *scene, int presented)
{
	memcpy(p->requested_layers, scene->layers, sizeof(p->requested_layers));
	if (presented) memcpy(p->presented_layers, scene->layers, sizeof(p->presented_layers));
	for (unsigned i = 0; i < sizeof(p->snapshots) / sizeof(p->snapshots[0]); i++) {
		struct plane_snapshot *slot = &p->snapshots[i];
		if (!slot->backup || includes_content(p->requested_layers, &slot->layer) ||
		    (!presented && includes_content(p->presented_layers, &slot->layer))) continue;
		glDeleteTextures(1, &slot->backup);
		slot->backup = 0;
	}
}

static struct plane_snapshot *
find_snapshot(struct layer_compositor *p, const struct hakios_apk_layer *layer, struct plane_snapshot **vacant)
{
	for (unsigned i = 0; i < sizeof(p->snapshots) / sizeof(p->snapshots[0]); i++) {
		struct plane_snapshot *slot = &p->snapshots[i];
		if (slot->backup && same_content(&slot->layer, layer)) return slot;
		if (!slot->backup && vacant && !*vacant) *vacant = slot;
	}
	return NULL;
}

static void
preserve_layers(struct renderer *renderer, const struct texture *texture)
{
	struct layer_compositor *p = &renderer->planes;
	for (unsigned i = 0; i < HAKIOS_APKGPU_LAYERS; i++) {
		const struct hakios_apk_layer *layer = &p->requested_layers[i];
		GLuint image = live_plane_image(renderer, layer, texture);
		if (!image) continue;
		struct plane_snapshot *slot = NULL;
		if (find_snapshot(p, layer, &slot) || !slot) continue;
		GLuint backup = 0;
		glGenTextures(1, &backup);
		bind_writable_texture(renderer, backup);
		glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
		glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
		glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
		glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
		glBindFramebuffer(GL_READ_FRAMEBUFFER, renderer->read_framebuffer);
		renderer->read_attachment = image;
		glFramebufferTexture2D(GL_READ_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, renderer->read_attachment, 0);
		glTexStorage2D(GL_TEXTURE_2D, 1, texture->format, texture->width, texture->height);
		if (!p->copy_framebuffer) glGenFramebuffers(1, &p->copy_framebuffer);
		glBindFramebuffer(GL_DRAW_FRAMEBUFFER, p->copy_framebuffer);
		glFramebufferTexture2D(GL_DRAW_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, backup, 0);
		if (glCheckFramebufferStatus(GL_DRAW_FRAMEBUFFER) == GL_FRAMEBUFFER_COMPLETE &&
		    glCheckFramebufferStatus(GL_READ_FRAMEBUFFER) == GL_FRAMEBUFFER_COMPLETE) {
			GLboolean scissor = glIsEnabled(GL_SCISSOR_TEST);
			glDisable(GL_SCISSOR_TEST);
			glBlitFramebuffer(0, 0, texture->width, texture->height, 0, 0, texture->width, texture->height,
			    GL_COLOR_BUFFER_BIT, GL_NEAREST);
			if (scissor) glEnable(GL_SCISSOR_TEST);
			slot->layer = *layer;
			slot->backup = backup;
		} else glDeleteTextures(1, &backup);
		glBindFramebuffer(GL_DRAW_FRAMEBUFFER, renderer->framebuffer);
	}
}

static void
texture_remove(struct renderer *renderer, struct texture *texture)
{
	preserve_layers(renderer, texture);
	renderer->texture_bytes -= (uint64_t)texture->width * texture->height *
	    (texture->format == GL_RGBA16F ? 8u : 4u);
	if (texture->output) texture->output->owned = 0;
	if (renderer->attachment == texture->name) renderer->attachment = 0;
	if (renderer->read_attachment == texture->name) renderer->read_attachment = 0;
	for (unsigned unit = 0; unit < HKGPU_APK_SAMPLERS; unit++) {
		if (renderer->active_textures[unit] == texture->name) renderer->active_textures[unit] = UINT32_MAX;
	}
	if (renderer->visible == texture->name) renderer->retired = texture->name;
	else glDeleteTextures(1, &texture->name);
	*texture = (struct texture){0};
}

static struct texture *
texture_get(struct renderer *renderer, uint32_t id, uint32_t width, uint32_t height, GLenum format)
{
	if (!id || !width || !height || width > 1200 || height > 2500) return NULL;
	struct texture *texture = texture_find(renderer, id);
	if (texture != NULL && (texture->width != width || texture->height != height ||
	    (format != 0 && texture->format != format))) {
		texture_remove(renderer, texture);
	}
	if (texture == NULL) {
		for (unsigned i = 0; i < TEXTURE_COUNT; i++) {
			if (renderer->textures[i].name == 0) {
				texture = &renderer->textures[i];
				break;
			}
		}
	}
	if (texture == NULL) return NULL;
	if (!texture->name) {
		if (format == 0) format = GL_RGBA8;
		uint64_t bytes = (uint64_t)width * height * (format == GL_RGBA16F ? 8u : 4u);
		if (renderer->texture_bytes + bytes > MAX_TEXTURE_BYTES) return NULL;
		glGenTextures(1, &texture->name);
		if (texture->name == 0) return NULL;
		texture_allocate(renderer, texture->name, width, height, format);
		texture->id = id;
		texture->width = width;
		texture->height = height;
		texture->format = format;
		renderer->texture_bytes += bytes;
	}
	return texture;
}

static void
restore_texture(struct renderer *renderer, struct texture *texture, int discard)
{
	struct scanout_buffer *output = texture->output;
	if (!output) return;
	if (!discard) {
		glBindFramebuffer(GL_READ_FRAMEBUFFER, renderer->read_framebuffer);
		glFramebufferTexture2D(GL_READ_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, output->name, 0);
		renderer->read_attachment = output->name;
		bind_writable_texture(renderer, texture->name);
		glCopyTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0, 0, 0, texture->width, texture->height);
	}
	output->owned = 0;
	texture->output = NULL;
}

static const GLenum texture_parameters[] = {
	GL_TEXTURE_MIN_FILTER, GL_TEXTURE_MAG_FILTER, GL_TEXTURE_WRAP_S, GL_TEXTURE_WRAP_T
};

static int
output_in_use(const struct renderer *r, const struct scanout_buffer *output)
{
	if (output->submitted) return 1;
	for (unsigned i = 0; r->split_mask && i < HAKIOS_APKGPU_LAYERS; i++)
		if ((r->split_mask & (1u << i)) && r->split_images[i] == output->name) return 1;
	return 0;
}

static void
prepare_draw_target(struct renderer *renderer, struct texture *texture, int clear)
{
	if (texture->output && output_in_use(renderer, texture->output)) restore_texture(renderer, texture, clear);
	if (!renderer->outputs_enabled || !clear || !texture->display_target || texture->mipmapped || texture->output ||
	    texture->width != renderer->output_width || texture->height != renderer->output_height ||
	    texture->format != GL_RGBA8) return;
	for (unsigned i = 0; i < SCANOUT_BUFFERS; i++) {
		struct scanout_buffer *output = &renderer->outputs[i];
		if (!output->name || output_in_use(renderer, output) || output->owned || output->name == renderer->visible) continue;
		output->cached.surface = 0;
		output->owned = 1;
		texture->output = output;
		bind_writable_texture(renderer, output->name);
		for (unsigned j = 0; j < 4; j++) {
			GLint value = texture->sampler[j];
			glTexParameteri(GL_TEXTURE_2D, texture_parameters[j], value ? value : j < 2 ? GL_LINEAR : GL_CLAMP_TO_EDGE);
		}
		break;
	}
}

static void
texture_update(struct renderer *renderer, const uint32_t *data, uint32_t size, uint32_t op)
{
	int half = op == HKGPU_TEX_RGBA16F;
	int alpha = op == HKGPU_TEX_ALPHA_ROWS || op == HKGPU_TEX_ALPHA_RECT;
	int rectangle = op == HKGPU_TEX_RECT || op == HKGPU_TEX_ALPHA_RECT || half;
	int explicit_rows = op == HKGPU_TEX_ROWS || op == HKGPU_TEX_ALPHA_ROWS;
	uint32_t prefix = rectangle ? 28 : explicit_rows ? 20 : 16;
	if (size < prefix) return;
	uint32_t width = data[1], height = data[2];
	if (!width || width > 1200 || !height || height > 2500) return;
	uint32_t x = rectangle ? data[3] : 0;
	uint32_t y = rectangle ? data[4] : data[3];
	uint32_t columns = rectangle ? data[5] : width;
	if (x >= width || y >= height || !columns || columns > width - x) return;
	uint32_t available = (size - prefix) / (columns * (alpha ? 1u : half ? 8u : 4u));
	uint32_t rows = rectangle ? data[6] : explicit_rows ? data[4] : available;
	if (!rows || rows > height - y || rows > available || rows * columns > sizeof(renderer->upload) / 4) return;
	struct texture *texture = texture_get(renderer, data[0], width, height, half ? GL_RGBA16F : GL_RGBA8);
	if (texture == NULL) return;
	preserve_layers(renderer, texture);
	texture->write_ticket = renderer->decoded + 1;
	restore_texture(renderer, texture, x == 0 && y == 0 && columns == width && rows == height);
	const uint32_t *src = data + prefix / 4;
	if (half) {
		bind_writable_texture(renderer, texture->name);
		glTexSubImage2D(GL_TEXTURE_2D, 0, x, y, columns, rows, GL_RGBA, GL_HALF_FLOAT, src);
		return;
	}
	if (alpha) {
		const uint8_t *mask = (const uint8_t *)src;
		for (uint32_t i = 0; i < rows * columns; i++) renderer->upload[i] = (uint32_t)mask[i] << 24;
	} else {
		for (uint32_t i = 0; i < rows * columns; i++) {
			uint32_t bgra = src[i];
			renderer->upload[i] = (bgra & 0xff00ff00u) | ((bgra & 0xffu) << 16) | ((bgra >> 16) & 0xffu);
		}
	}
	bind_writable_texture(renderer, texture->name);
	glTexSubImage2D(GL_TEXTURE_2D, 0, x, y, columns, rows, GL_RGBA, GL_UNSIGNED_BYTE, renderer->upload);
}

static void
collect_errors(struct renderer *renderer, struct hkgpu_apk_queue *queue)
{
	unsigned *destination = renderer->context_token ? &queue->contexts[renderer->context_slot].error : &queue->gl_error;
	for (GLenum error; (error = glGetError()) != GL_NO_ERROR;) {
		unsigned empty = GL_NO_ERROR;
		__atomic_compare_exchange_n(destination, &empty, error, 0, __ATOMIC_RELEASE, __ATOMIC_RELAXED);
	}
}

static struct program *
program_entry(struct program entries[PROGRAM_COUNT], uint32_t id)
{
	if (!id) return NULL;
	for (unsigned i = 0; i < PROGRAM_COUNT; i++) {
		if (entries[i].id == id) {
			return &entries[i];
		}
	}
	return NULL;
}

static struct program *
program_slot(struct program *entries, uint32_t id)
{
	if (!id) return NULL;
	struct program *entry = program_entry(entries, id);
	if (entry) return entry;
	for (unsigned i = 0; i < PROGRAM_COUNT; i++)
		if (!entries[i].id) return entries + i;
	return NULL;
}

static void
delete_object(struct renderer *renderer, uint32_t op, uint32_t id)
{
	int shader = op == HKGPU_APK_DELETE_SHADER;
	struct program *entry = program_entry(shader ? renderer->shaders : renderer->pipelines, id);
	if (!entry) return;
	if (shader) {
		if (entry->name) glDeleteShader(entry->name);
	} else {
		if (entry->name && renderer->active_program == entry->name) use_program(renderer, 0);
		if (entry->name) glDeleteProgram(entry->name);
		for (unsigned i = 0; i < 1024; i++) {
			if (renderer->uniforms[i].program == id) renderer->uniforms[i].program = 0;
		}
	}
	memset(entry, 0, sizeof(*entry));
}

static void
shader_create(struct renderer *renderer, const uint32_t *data, uint32_t size)
{
	if (size < 16 || data[3] < 16 || data[3] > size || data[2] > size - data[3] || data[2] > 8192) {
		return;
	}
	struct program *entry = program_slot(renderer->shaders, data[0]);
	if (entry == NULL) return;
	if (entry->name) glDeleteShader(entry->name);
	GLint length = data[2];
	const char *source = (const char *)data + data[3];
	entry->id = data[0];
	entry->uses_vertex_id = data[1] == 1 &&
	    memmem(source, (size_t)length, "gl_VertexID", sizeof("gl_VertexID") - 1) != NULL;
	renderer->compiled++;
	entry->name = compile(data[1] == 1 ? GL_VERTEX_SHADER : GL_FRAGMENT_SHADER, source, &length, entry->log);
}

static void
pipeline_link(struct renderer *renderer, const uint32_t *data, uint32_t size)
{
	static const char *attributes[] = {
		"vertex_position", "vertex_color", "vertex_texcoord0", "vertex_texcoord1", "vertex_normal"
	};
	if (size < 12) return;
	delete_object(renderer, HKGPU_APK_DELETE_PROGRAM, data[0]);
	struct program *entry = program_slot(renderer->pipelines, data[0]);
	struct program *vertex = program_entry(renderer->shaders, data[1]);
	struct program *fragment = program_entry(renderer->shaders, data[2]);
	if (entry == NULL) return;
	entry->id = data[0];
	entry->name = 0;
	entry->log[0] = 0;
	if (vertex == NULL || !vertex->name || fragment == NULL || !fragment->name) {
		snprintf(entry->log, sizeof(entry->log), "An attached shader failed to compile");
		return;
	}
	GLuint program = glCreateProgram();
	glAttachShader(program, vertex->name);
	glAttachShader(program, fragment->name);
	for (unsigned i = 0; i < sizeof(attributes) / sizeof(attributes[0]); i++) {
		glBindAttribLocation(program, i, attributes[i]);
	}
	glLinkProgram(program);
	glDetachShader(program, vertex->name);
	glDetachShader(program, fragment->name);
	GLint linked = 0;
	glGetProgramiv(program, GL_LINK_STATUS, &linked);
	glGetProgramInfoLog(program, sizeof(entry->log), NULL, entry->log);
	if (!linked) {
		__android_log_print(ANDROID_LOG_WARN, "HakiOS", "Guest GLES pipeline %u failed: %s", data[0], entry->log);
		glDeleteProgram(program);
		return;
	}
	entry->name = program;
	entry->uses_vertex_id = vertex->uses_vertex_id;
	if (++renderer->linked == 1) {
		__android_log_print(ANDROID_LOG_INFO, "HakiOS", "Linked first CoreAnimation shader program on Android GPU");
	}
}

static GLint
uniform_array_capacity(GLuint program, const char *name)
{
	size_t base = strlen(name);
	long element = 0;
	if (base && name[base - 1] == ']') {
		const char *open = strrchr(name, '[');
		char *end;
		if (!open || open[1] < '0' || open[1] > '9') return 0;
		element = strtol(open + 1, &end, 10);
		if (end != name + base - 1) return 0;
		base = (size_t)(open - name);
	}
	char first[sizeof(((struct uniform_binding *)0)->name) + 3];
	memcpy(first, name, base);
	memcpy(first + base, "[0]", 4);
	const GLchar *query = first;
	GLuint index = GL_INVALID_INDEX;
	glGetUniformIndices(program, 1, &query, &index);
	if (index == GL_INVALID_INDEX) return 0;
	GLchar active[sizeof(first)];
	GLsizei length = 0;
	GLint size = 0;
	GLenum type;
	glGetActiveUniform(program, index, sizeof(active), &length, &size, &type, active);
	if ((size_t)length != base + 3 || memcmp(active, first, base + 3) || element >= size) return 0;
	return size - (GLint)element;
}

static void
uniform_update(struct renderer *renderer, const uint32_t *data, uint32_t size, int compact)
{
	uint32_t prefix = compact ? 16u : 80u;
	if (size < prefix || data[1] >= 1024 || !data[3] || data[3] > 64) return;
	struct program *entry = program_entry(renderer->pipelines, data[0]);
	if (entry == NULL || !entry->name) return;
	uint32_t kind = data[2], count = data[3];
	uint32_t components = kind == 0 ? 1 : kind;
	if (components > 16 || components * count > (size - prefix) / 4) return;
	struct uniform_binding *binding = &renderer->uniforms[data[1]];
	if (binding->program != data[0]) {
		if (compact || memchr(data + 4, 0, sizeof(binding->name)) == NULL) return;
		memcpy(binding->name, data + 4, sizeof(binding->name));
		binding->location = glGetUniformLocation(entry->name, binding->name);
		binding->program = data[0];
		binding->array_capacity = -1;
	}
	GLint loc = binding->location;
	if (loc < 0) return;
	if (count > 1) {
		if (binding->array_capacity < 0) binding->array_capacity = uniform_array_capacity(entry->name, binding->name);
		if (binding->array_capacity > 0 && count > (uint32_t)binding->array_capacity) count = binding->array_capacity;
	}
	const float *values = (const float *)(data + prefix / 4);
	use_program(renderer, entry->name);
	switch (kind) {
	case 0: glUniform1iv(loc, count, (const GLint *)values); break;
	case 1: glUniform1fv(loc, count, values); break;
	case 2: glUniform2fv(loc, count, values); break;
	case 3: glUniform3fv(loc, count, values); break;
	case 4: glUniform4fv(loc, count, values); break;
	case 9: glUniformMatrix3fv(loc, count, GL_FALSE, values); break;
	case 16: glUniformMatrix4fv(loc, count, GL_FALSE, values); break;
	}
}

static int
between(int64_t value, int limit)
{
	return value < 0 ? 0 : value > limit ? limit : (int)value;
}

static void
target_register(struct renderer *renderer, const uint32_t *data, uint32_t size)
{
	if (size < 16 || !data[0] || !data[1] || !data[2] || data[2] > 1200 || !data[3] || data[3] > 2500) return;
	struct render_target *target = NULL;
	for (unsigned i = 0; i < TARGET_COUNT; i++) {
		if (renderer->targets[i].id == data[0]) {
			target = &renderer->targets[i];
			break;
		}
		if (target == NULL && renderer->targets[i].id == 0) target = &renderer->targets[i];
	}
	if (target == NULL) return;
	struct texture *texture = texture_get(renderer, data[0], data[2], data[3], 0);
	if (texture == NULL) return;
	if (target->surface != data[1]) {
		if (target->surface) {
			preserve_layers(renderer, texture);
			texture->write_ticket = 0;
		}
		texture->completed = 0;
	}
	texture->display_target = 1;
	target->id = data[0];
	target->surface = data[1];
}

static void
texture_delete(struct renderer *renderer, uint32_t id)
{
	struct texture *texture = texture_find(renderer, id);
	if (texture != NULL) texture_remove(renderer, texture);
	for (unsigned i = 0; i < TARGET_COUNT; i++) {
		if (renderer->targets[i].id == id) renderer->targets[i] = (struct render_target){0};
	}
}

static void
bind_target(struct renderer *renderer, const struct texture *texture)
{
	GLuint name = texture_image(texture);
	if (renderer->attachment == name) return;
	glFramebufferTexture2D(GL_DRAW_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, name, 0);
	renderer->attachment = name;
}

static int
read_target(struct renderer *renderer, const struct texture *texture)
{
	glBindFramebuffer(GL_READ_FRAMEBUFFER, renderer->read_framebuffer);
	GLuint name = texture_image(texture);
	if (renderer->read_attachment == name) return 1;
	glFramebufferTexture2D(GL_READ_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, name, 0);
	int complete = glCheckFramebufferStatus(GL_READ_FRAMEBUFFER) == GL_FRAMEBUFFER_COMPLETE;
	renderer->read_attachment = complete ? name : 0;
	return complete;
}

static void
gles_query(struct renderer *renderer, struct hkgpu_apk_queue *queue, const uint32_t *data, uint32_t size, uint64_t ticket)
{
	if (size < 8) return;
	queue->query_log[0] = 0;
	queue->query_value = 0;
	if (data[0] == HKGPU_QUERY_SHADER || data[0] == HKGPU_QUERY_PROGRAM) {
		struct program *entries = data[0] == HKGPU_QUERY_SHADER ? renderer->shaders : renderer->pipelines;
		struct program *entry = program_entry(entries, data[1]);
		if (entry && entry->id == data[1]) {
			queue->query_value = entry->name != 0;
			memcpy(queue->query_log, entry->log, sizeof(entry->log));
		}
	} else if (data[0] == HKGPU_QUERY_FBO && size >= 20) {
		struct texture *texture = texture_get(renderer, data[1], data[2], data[3], data[4] ? GL_RGBA16F : GL_RGBA8);
		queue->query_value = GL_FRAMEBUFFER_INCOMPLETE_ATTACHMENT;
		if (texture) {
			glBindFramebuffer(GL_READ_FRAMEBUFFER, renderer->read_framebuffer);
			glFramebufferTexture2D(GL_READ_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, texture->name, 0);
			queue->query_value = glCheckFramebufferStatus(GL_READ_FRAMEBUFFER);
			renderer->read_attachment = queue->query_value == GL_FRAMEBUFFER_COMPLETE ? texture->name : 0;
		}
	}
	queue->query_ticket = ticket;
}

static void
texture_options(struct renderer *renderer, const uint32_t *data, uint32_t size, uint32_t op)
{
	if (size < 32) return;
	struct texture *texture = texture_get(renderer, data[0], data[1], data[2], data[3] ? GL_RGBA16F : GL_RGBA8);
	if (!texture) return;
	restore_texture(renderer, texture, 0);
	bind_writable_texture(renderer, texture->name);
	if (op == HKGPU_APK_MIPMAP) {
		texture->mipmapped = 1;
		glGenerateMipmap(GL_TEXTURE_2D);
	}
	for (unsigned i = 0; i < 4; i++) {
		if (data[4 + i]) {
			glTexParameteri(GL_TEXTURE_2D, texture_parameters[i], data[4 + i]);
			glGetTexParameteriv(GL_TEXTURE_2D, texture_parameters[i], &texture->sampler[i]);
		}
	}
}

static void
texture_copy(struct renderer *renderer, const uint32_t *data, uint32_t size, int blit)
{
	if (size < (blit ? 52u : 40u) || data[0] == data[1]) return;
	struct texture *source = texture_find(renderer, data[0]);
	if (source == NULL) return;
	struct texture *dest = texture_get(renderer, data[1], data[2], data[3], 0);
	if (dest == NULL) return;
	preserve_layers(renderer, dest);
	restore_texture(renderer, dest, 0);
	if (!read_target(renderer, source)) return;
	if (blit) {
		bind_target(renderer, dest);
		set_scissor(renderer, 0, NULL);
		glBlitFramebuffer((int32_t)data[4], (int32_t)data[5], (int32_t)data[6], (int32_t)data[7],
		    (int32_t)data[8], (int32_t)data[9], (int32_t)data[10], (int32_t)data[11], GL_COLOR_BUFFER_BIT,
		    data[12] == GL_LINEAR ? GL_LINEAR : GL_NEAREST);
	} else {
		if (data[4] >= source->width || data[5] >= source->height || data[6] >= dest->width || data[7] >= dest->height ||
		    data[8] > source->width - data[4] || data[9] > source->height - data[5] ||
		    data[8] > dest->width - data[6] || data[9] > dest->height - data[7]) return;
		bind_writable_texture(renderer, dest->name);
		glCopyTexSubImage2D(GL_TEXTURE_2D, 0, data[6], data[7], data[4], data[5], data[8], data[9]);
	}
	dest->write_ticket = renderer->decoded + 1;
	dest->completed = renderer->frames + 1;
	renderer->batch_draws++;
}

static int
start_readback(struct renderer *renderer, struct hkgpu_apk_readback *reply, unsigned capacity,
    const uint32_t *payload, uint32_t size, uint64_t ticket)
{
	reply->size = 0;
	uint32_t data[5];
	if (size < sizeof(data)) return 0;
	memcpy(data, payload, sizeof(data));
	struct texture *texture = texture_find(renderer, data[0]);
	if (texture == NULL || data[1] >= texture->width || data[2] >= texture->height || !data[3] || !data[4] ||
	    data[3] > texture->width - data[1] || data[4] > texture->height - data[2] ||
	    data[4] > capacity / (data[3] * 4u) || !read_target(renderer, texture)) return 0;
	unsigned bytes = data[3] * data[4] * 4u;
	uint64_t started = monotonic_nanos();
	if (!renderer->readback_buffer) glGenBuffers(1, &renderer->readback_buffer);
	if (!renderer->readback_buffer) return 0;
	glBindBuffer(GL_PIXEL_PACK_BUFFER, renderer->readback_buffer);
	if (bytes > renderer->readback_capacity) {
		glBufferData(GL_PIXEL_PACK_BUFFER, bytes, NULL, GL_STREAM_READ);
		if (glGetError() != GL_NO_ERROR) {
			glBindBuffer(GL_PIXEL_PACK_BUFFER, 0);
			return 0;
		}
		renderer->readback_capacity = bytes;
	}
	glPixelStorei(GL_PACK_ALIGNMENT, 4);
	glPixelStorei(GL_PACK_ROW_LENGTH, 0);
	glReadPixels(data[1], data[2], data[3], data[4], GL_RGBA, GL_UNSIGNED_BYTE, NULL);
	glBindBuffer(GL_PIXEL_PACK_BUFFER, 0);
	if (glGetError() != GL_NO_ERROR) return 0;
	GLsync fence = glFenceSync(GL_SYNC_GPU_COMMANDS_COMPLETE, 0);
	if (!fence) {
		glDeleteBuffers(1, &renderer->readback_buffer);
		renderer->readback_buffer = renderer->readback_capacity = 0;
		return 0;
	}
	glFlush();
	renderer->readback_fence = fence;
	renderer->readback_reply = reply;
	renderer->readback_ticket = ticket;
	renderer->readback_started = started;
	renderer->readback_bytes = bytes;
	return 1;
}

static void
start_finish(struct renderer *renderer, struct hkgpu_apk_queue *queue, uint64_t ticket)
{
	queue->finish_ticket = ticket;
	queue->finish_ok = 0;
	renderer->readback_fence = glFenceSync(GL_SYNC_GPU_COMMANDS_COMPLETE, 0);
	if (!renderer->readback_fence) return;
	glFlush();
	renderer->readback_reply = NULL;
	renderer->readback_ticket = ticket;
	renderer->readback_started = monotonic_nanos();
}

static int
finish_readback(struct renderer *renderer, struct hkgpu_ctrl *ctrl)
{
	if (!renderer->readback_fence) return 1;
	GLenum status = glClientWaitSync(renderer->readback_fence, 0, 0);
	uint64_t now = monotonic_nanos();
	if (status == GL_TIMEOUT_EXPIRED && now - renderer->readback_started < READBACK_TIMEOUT_NS) return 0;
	if (!renderer->readback_reply) {
		struct hkgpu_apk_queue *queue = (void *)((uint8_t *)ctrl + HKGPU_APK_QUEUE_OFFSET);
		queue->finish_ok = status == GL_ALREADY_SIGNALED || status == GL_CONDITION_SATISFIED;
		glDeleteSync(renderer->readback_fence);
		renderer->readback_fence = NULL;
		__atomic_store_n(&ctrl->epoch_host_ns, renderer->decoded, __ATOMIC_RELEASE);
		return 1;
	}

	int copied = 0;
	if (status == GL_ALREADY_SIGNALED || status == GL_CONDITION_SATISFIED) {
		glBindBuffer(GL_PIXEL_PACK_BUFFER, renderer->readback_buffer);
		void *pixels = glMapBufferRange(GL_PIXEL_PACK_BUFFER, 0, renderer->readback_bytes, GL_MAP_READ_BIT);
		if (pixels) {
			memcpy(renderer->readback_reply->pixels, pixels, renderer->readback_bytes);
			copied = glUnmapBuffer(GL_PIXEL_PACK_BUFFER) == GL_TRUE;
		}
		glBindBuffer(GL_PIXEL_PACK_BUFFER, 0);
	}
	if (!copied) {
		glDeleteBuffers(1, &renderer->readback_buffer);
		renderer->readback_buffer = renderer->readback_capacity = 0;
	}
	glDeleteSync(renderer->readback_fence);
	renderer->readback_fence = NULL;
	renderer->readback_reply->ticket = renderer->readback_ticket;
	renderer->readback_reply->size = copied ? renderer->readback_bytes : 0;
	__atomic_store_n(&ctrl->epoch_host_ns, renderer->decoded, __ATOMIC_RELEASE);
	if (renderer->trace) {
		__android_log_print(ANDROID_LOG_INFO, "HakiOSLatency", "lat: readback %llu %u %llu %llu %d",
		    (unsigned long long)renderer->readback_ticket, renderer->readback_bytes,
		    (unsigned long long)renderer->readback_started, (unsigned long long)monotonic_nanos(), copied);
	}
	return 1;
}

static uint32_t
record_size(const uint32_t *header, uint32_t available)
{
	uint32_t size = header[1];
	return size <= available - 16 && (size & 15) == 0 ? size + 16 : 0;
}

static uint32_t
native_vertex_bytes(const uint32_t *data, uint32_t size, int indexed)
{
	if (size < 128 || data[2] != 16 || data[12] || !data[1] || data[1] > HKGPU_APK_DRAW_VERTICES) return 0;
	uint32_t span = indexed ? data[29] : data[1];
	if (!span || span > data[1]) return 0;
	uint32_t vertices = span * 64;
	uint32_t indices = indexed ? data[1] * sizeof(uint16_t) : 0;
	if (indexed && vertices + indices >= data[1] * 64) return 0;
	return vertices + indices <= size - 128 ? vertices : 0;
}

static void
upload_vertices(struct renderer *renderer, const uint8_t *ring, uint32_t end)
{
	uint32_t used = 0, elements = 0;
	uint8_t *indices = (void *)renderer->upload;
	for (uint32_t offset = 0; end - offset >= 16;) {
		const uint32_t *header = (const void *)(ring + offset);
		uint32_t length = record_size(header, end - offset);
		if (!length) break;
		int indexed = header[0] == HKGPU_DRAW_INDEXED;
		if (header[0] == HKGPU_DRAW || indexed) {
			const uint32_t *data = header + 4;
			uint32_t bytes = native_vertex_bytes(data, length - 16, indexed);
			if (bytes) {
				const uint8_t *vertices = (const void *)(data + 32);
				memcpy(renderer->vertex_batch + used, vertices, bytes);
				if (indexed) {
					uint32_t first = used / 64;
					for (uint32_t i = 0; i < data[1]; i++) {
						uint16_t index;
						memcpy(&index, vertices + bytes + i * sizeof(index), sizeof(index));
						uint16_t rebased = (uint16_t)(first + (index < data[29] ? index : 0));
						memcpy(indices + elements * sizeof(rebased), &rebased, sizeof(rebased));
						elements++;
					}
				}
				used += bytes;
			}
		}
		offset += length;
	}
	if (used) {
		bind_vertices(renderer, renderer->batch_vao, renderer->batch_vertices);
		glBufferData(GL_ARRAY_BUFFER, used, renderer->vertex_batch, GL_STREAM_DRAW);
		if (elements != 0) {
			glBindBuffer(GL_ELEMENT_ARRAY_BUFFER, renderer->batch_indices);
			glBufferData(GL_ELEMENT_ARRAY_BUFFER, elements * sizeof(uint16_t), indices, GL_STREAM_DRAW);
		}
	}
}

static void
draw(struct renderer *renderer, const uint32_t *data, uint32_t bytes, unsigned first, unsigned element_offset,
    uint32_t indexed_vertex_bytes)
{
	if (bytes < 128 || data[1] == 0 || data[1] > (data[2] == 16 ? HKGPU_APK_DRAW_VERTICES : 96u) ||
	    data[8] == 0 || data[8] > 4096 || data[9] == 0 || data[9] > 4096) {
		return;
	}
	if (data[0] == 0 && data[12] == 0) {
		return;
	}
	int native = data[2] == 16;
	unsigned stride = data[2] == 20 ? 80 : 64;
	if (indexed_vertex_bytes == 0 && 128 + data[1] * stride > bytes) return;
	struct texture *target = texture_get(renderer, data[10], data[8], data[9], 0);
	if (target == NULL) return;
	int scissored = data[28] || (data[6] && data[7]);
	int x = (int32_t)data[4], y = (int32_t)data[5];
	int covers_target = !scissored || (x <= 0 && y <= 0 &&
	    (int64_t)x + data[6] >= data[8] && (int64_t)y + data[7] >= data[9]);
	preserve_layers(renderer, target);
	prepare_draw_target(renderer, target, data[12] && covers_target);
	bind_target(renderer, target);
	int width = target->width, height = target->height;
	int viewport[4] = {0, 0, width, height};
	if (native && data[26] > 0 && data[26] <= 4096 && data[27] > 0 && data[27] <= 4096) {
		viewport[0] = (int32_t)data[24];
		viewport[1] = (int32_t)data[25];
		viewport[2] = data[26];
		viewport[3] = data[27];
	}
	if (memcmp(renderer->viewport, viewport, sizeof(viewport)) != 0) {
		glViewport(viewport[0], viewport[1], viewport[2], viewport[3]);
		memcpy(renderer->viewport, viewport, sizeof(viewport));
	}
	const float *vertices = (const float *)(data + 32);
	if (scissored) {
		int left = between((int64_t)x * width / data[8], width);
		int right = between(((int64_t)x + data[6]) * width / data[8], width);
		int top = between((int64_t)y * height / data[9], height);
		int bottom = between(((int64_t)y + data[7]) * height / data[9], height);
		const int box[4] = {left, top, right - left, bottom - top};
		set_scissor(renderer, 1, box);
	} else {
		set_scissor(renderer, 0, NULL);
	}
	if (data[12]) {
		glClearColor(vertices[4], vertices[5], vertices[6], vertices[7]);
		glClear(GL_COLOR_BUFFER_BIT);
		target->write_ticket = renderer->decoded + 1;
		target->completed = renderer->frames + 1;
		renderer->batch_draws++;
		return;
	}
	struct texture *texture = data[3] ? texture_find(renderer, data[3]) : NULL;
	if (texture == target) texture = NULL;
	const GLenum defaults[6] = {GL_ONE, GL_ONE_MINUS_SRC_ALPHA, GL_ONE, GL_ONE_MINUS_SRC_ALPHA,
	    GL_FUNC_ADD, GL_FUNC_ADD};
	set_blend(renderer, data[11] != 0, native ? data + 17 : defaults);
	struct program *pipeline = program_entry(renderer->pipelines, data[0]);
	int exact = pipeline != NULL && pipeline->name != 0 && (native || stride == 80);
	if (native && !exact) {
		if (++renderer->missing_pipeline_draws <= 16) {
			__android_log_print(ANDROID_LOG_WARN, "HakiOS", "Guest GLES draw skipped for unavailable pipeline %u", data[0]);
		}
		return;
	}
	bind_texture(renderer, 0, texture == NULL ? 0 : texture_image(texture));
	if (exact) {
		use_program(renderer, pipeline->name);
		for (unsigned unit = 1; unit < 4 + renderer->extra_unit_count; unit++) {
			uint32_t id = unit < 4 ? data[12 + unit] : renderer->extra_units[unit - 4];
			struct texture *extra = id ? texture_find(renderer, id) : NULL;
			bind_texture(renderer, unit, extra == NULL || extra == target ? 0 : texture_image(extra));
		}
		renderer->exact_draws++;
	} else {
		use_program(renderer, renderer->program);
		glUniform1i(renderer->textured, texture != NULL);
	}
	int batched = native && !pipeline->uses_vertex_id;
	if (batched) {
		bind_vertices(renderer, renderer->batch_vao, renderer->batch_vertices);
	} else {
		bind_vertices(renderer, renderer->vao, renderer->vertices);
		vertex_layout(stride, exact && !native ? 64 : 0);
		if (indexed_vertex_bytes != 0) {
			const uint8_t *packed = (const void *)vertices;
			uint8_t *expanded = (void *)renderer->upload;
			for (uint32_t i = 0; i < data[1]; i++) {
				uint16_t index;
				memcpy(&index, packed + indexed_vertex_bytes + i * sizeof(index), sizeof(index));
				if (index >= data[29]) return;
				memcpy(expanded + i * 64, packed + index * 64, 64);
			}
			vertices = (const void *)expanded;
		}
		glBufferData(GL_ARRAY_BUFFER, data[1] * stride, vertices, GL_STREAM_DRAW);
	}
	GLenum mode = native ? data[16] : GL_TRIANGLES;
	if (mode > GL_TRIANGLE_FAN) return;
	if (mode >= GL_LINES && mode <= GL_LINE_STRIP) {
		float line;
		memcpy(&line, data + 23, sizeof(line));
		glLineWidth(line >= 1.f && line <= 16.f ? line : 1.f);
	}
	if (indexed_vertex_bytes != 0 && batched) {
		glDrawElements(mode, data[1], GL_UNSIGNED_SHORT, (const void *)(uintptr_t)(element_offset * sizeof(uint16_t)));
		renderer->indexed_draws++;
		renderer->saved_vertex_bytes += data[1] * (64 - sizeof(uint16_t)) - indexed_vertex_bytes;
	} else {
		glDrawArrays(mode, batched ? first : 0, data[1]);
	}
	renderer->draws++;
	renderer->batch_draws++;
	target->write_ticket = renderer->decoded + 1;
	target->completed = renderer->frames + 1;
}

static uint64_t
monotonic_nanos(void)
{
	struct timespec now;
	clock_gettime(CLOCK_MONOTONIC, &now);
	return (uint64_t)now.tv_sec * 1000000000ull + now.tv_nsec;
}

static void
record_scanout(struct renderer *renderer, uint32_t guest_sequence, int delivered, uint64_t processing)
{
	uint64_t now = monotonic_nanos();
	if (renderer->scanout_window == 0) {
		renderer->scanout_window = now;
		renderer->scanout_start = guest_sequence;
		renderer->draw_count_start = renderer->draws;
	}
	renderer->scanout_delivered += delivered;
	if (processing != 0) {
		renderer->drain_nanos += processing;
		if (processing > renderer->max_drain_nanos) renderer->max_drain_nanos = processing;
		renderer->drain_count++;
	}
	uint64_t interval = now - renderer->scanout_window;
	if (interval < 5000000000ull) return;
	unsigned swaps = guest_sequence - renderer->scanout_start;
	if (swaps || renderer->drain_count) {
		__android_log_print(ANDROID_LOG_INFO, "HakiOS",
		    "iOS scanout: %u guest swaps, %u textures selected, %u draws in %.2fs; %u drains total %.1fms max %.1fms",
		    swaps, renderer->scanout_delivered, renderer->draws - renderer->draw_count_start, interval / 1e9,
		    renderer->drain_count, renderer->drain_nanos / 1e6, renderer->max_drain_nanos / 1e6);
	}
	renderer->scanout_window = now;
	renderer->scanout_start = guest_sequence;
	renderer->draw_count_start = renderer->draws;
	renderer->scanout_delivered = renderer->drain_count = 0;
	renderer->drain_nanos = renderer->max_drain_nanos = 0;
}

static struct hkgpu_ctrl *
shared_ring(JNIEnv *env, jobject buffer)
{
	if ((*env)->GetDirectBufferCapacity(env, buffer) < (jlong)RING_SPAN) {
		return NULL;
	}
	return (*env)->GetDirectBufferAddress(env, buffer);
}

JNIEXPORT jboolean JNICALL
Java_com_hakios_vm_GuestGpu_hasWork(JNIEnv *env, jobject self, jobject buffer)
{
	(void)self;
	struct hkgpu_ctrl *ctrl = shared_ring(env, buffer);
	return ctrl && (__atomic_load_n(&ctrl->doorbell, __ATOMIC_ACQUIRE) !=
	    __atomic_load_n(&ctrl->epoch_host_ns, __ATOMIC_RELAXED) ||
	    __atomic_load_n(&ctrl->create_seq, __ATOMIC_ACQUIRE) !=
	    __atomic_load_n(&ctrl->create_status, __ATOMIC_RELAXED));
}

JNIEXPORT void JNICALL
Java_com_hakios_vm_GuestGpu_release(JNIEnv *env, jobject self, jlong handle, jobject buffer, jboolean delete_gl)
{
	(void)self;
	struct renderer *renderer = (void *)(uintptr_t)handle;
	struct hkgpu_ctrl *ctrl = shared_ring(env, buffer);
	if (ctrl) {
		__atomic_store_n(&ctrl->features, 0, __ATOMIC_RELEASE);
	}
	if (renderer == NULL) {
		return;
	}
	if (ctrl && renderer->readback_fence) {
		if (renderer->readback_reply) renderer->readback_reply->size = 0;
		__atomic_store_n(&ctrl->epoch_host_ns, renderer->readback_ticket, __ATOMIC_RELEASE);
	}
	if (delete_gl) {
		struct layer_compositor *p = &renderer->planes;
		for (unsigned i = 0; i < sizeof(p->snapshots) / sizeof(p->snapshots[0]); i++)
			glDeleteTextures(1, &p->snapshots[i].backup);
		for (unsigned i = 0; i < HAKIOS_APKGPU_LAYERS; i++) {
			glDeleteTextures(1, &p->cache[i].texture);
		}
		glDeleteTextures(PRIVATE_OUTPUTS, p->color);
		glDeleteTextures(1, &p->cpu);
		glDeleteSamplers(1, &p->sampler);
		glDeleteFramebuffers(PRIVATE_OUTPUTS + SCANOUT_BUFFERS, p->framebuffers);
		glDeleteFramebuffers(1, &p->copy_framebuffer);
		glDeleteVertexArrays(1, &p->vao);
		if (p->program) glDeleteProgram(p->program);
		if (renderer->readback_fence) glDeleteSync(renderer->readback_fence);
		glDeleteBuffers(1, &renderer->readback_buffer);
		for (unsigned i = 0; i < TEXTURE_COUNT; i++) {
			glDeleteTextures(1, &renderer->textures[i].name);
		}
		for (unsigned i = 0; i < PROGRAM_COUNT; i++) {
			if (renderer->pipelines[i].name) glDeleteProgram(renderer->pipelines[i].name);
			if (renderer->shaders[i].name) glDeleteShader(renderer->shaders[i].name);
		}
		for (unsigned i = 0; i < OUTPUT_SLOTS; i++) glDeleteTextures(1, &renderer->outputs[i].name);
		glDeleteTextures(1, &renderer->retired);
		glDeleteFramebuffers(1, &renderer->framebuffer);
		glDeleteFramebuffers(1, &renderer->read_framebuffer);
		glDeleteBuffers(1, &renderer->vertices);
		glDeleteBuffers(1, &renderer->batch_vertices);
		glDeleteBuffers(1, &renderer->batch_indices);
		glDeleteVertexArrays(1, &renderer->vao);
		glDeleteVertexArrays(1, &renderer->batch_vao);
		if (renderer->program) glDeleteProgram(renderer->program);
	}
	for (unsigned i = 0; i < HAKIOS_APKGPU_LAYERS; i++) free(renderer->planes.cache[i].pixels);
	free(renderer->planes.packed_pixels);
	free(renderer);
}

JNIEXPORT jlong JNICALL
Java_com_hakios_vm_GuestGpu_create(JNIEnv *env, jobject self, jobject buffer, jint width, jint height, jboolean trace)
{
	struct hkgpu_ctrl *ctrl = shared_ring(env, buffer);
	if (!ctrl || width <= 0 || height <= 0 || width > 4096 || height > 4096) {
		return 0;
	}
	struct renderer *renderer = calloc(1, sizeof(*renderer));
	if (renderer == NULL) {
		return 0;
	}
	renderer->trace = trace;
	renderer->planes.width = width;
	renderer->planes.height = height;
	renderer->program = program_create(vertex_source, fragment_source);
	glGenVertexArrays(1, &renderer->vao);
	glBindVertexArray(renderer->vao);
	glGenBuffers(1, &renderer->vertices);
	glBindBuffer(GL_ARRAY_BUFFER, renderer->vertices);
	for (unsigned i = 0; i < 5; i++) {
		glEnableVertexAttribArray(i);
	}
	glGenVertexArrays(1, &renderer->batch_vao);
	glBindVertexArray(renderer->batch_vao);
	glGenBuffers(1, &renderer->batch_vertices);
	glBindBuffer(GL_ARRAY_BUFFER, renderer->batch_vertices);
	glGenBuffers(1, &renderer->batch_indices);
	for (unsigned i = 0; i < 5; i++) {
		glEnableVertexAttribArray(i);
	}
	vertex_layout(64, 0);
	glGenFramebuffers(1, &renderer->framebuffer);
	glGenFramebuffers(1, &renderer->read_framebuffer);
	if (!renderer->program || !renderer->framebuffer || !renderer->read_framebuffer ||
	    !renderer->batch_vao || !renderer->batch_vertices || !renderer->batch_indices) {
		Java_com_hakios_vm_GuestGpu_release(env, self, (jlong)(uintptr_t)renderer, buffer, JNI_TRUE);
		return 0;
	}
	renderer->textured = glGetUniformLocation(renderer->program, "textured");
	struct hkgpu_apk_queue *queue = (void *)((uint8_t *)ctrl + HKGPU_APK_QUEUE_OFFSET);
	__atomic_store_n(&queue->notification_armed, 0, __ATOMIC_RELAXED);
	queue->host_caps = HKGPU_APK_CAP_COMPACT_UNIFORM | HKGPU_APK_CAP_ALPHA_UPLOAD | HKGPU_APK_CAP_INDEXED_DRAW |
	    HKGPU_APK_CAP_ALPHA_RECT | HKGPU_APK_CAP_NOTIFY | HKGPU_APK_CAP_FINISH | HKGPU_APK_CAP_GLES_STATUS | HKGPU_APK_CAP_WAIT_IRQ |
	    HKGPU_APK_CAP_RESOURCE_DELETE | HKGPU_APK_CAP_TEXTURE_UNITS | HKGPU_APK_CAP_CONTEXT_ERRORS | HAKIOS_APKGPU_LAYER_CAP | HAKIOS_APKGPU_BAND_CAP;
	memset(queue->contexts, 0, sizeof(queue->contexts));
	__atomic_store_n(&queue->gl_error, 0, __ATOMIC_RELAXED);
	int bulk_readback = (*env)->GetDirectBufferCapacity(env, buffer) >= (jlong)HKGPU_APK_BULK_SPAN;
	if (bulk_readback) queue->host_caps |= HKGPU_APK_CAP_BULK_READBACK;
	int coherent_fetch = has_coherent_fetch();
	int fetch_valid = coherent_fetch && probe_framebuffer_fetch();
	if (fetch_valid) queue->host_caps |= HKGPU_APK_CAP_FRAMEBUFFER_FETCH;
	renderer->generation = __atomic_add_fetch(&queue->host_generation, 1, __ATOMIC_RELEASE);
	renderer->rebuilt = renderer->generation == 1;
	__atomic_store_n(&ctrl->features, HOST_READY, __ATOMIC_RELEASE);
	__android_log_print(ANDROID_LOG_INFO, "HakiOS", "iOS draw ring ready on %s; coherent framebuffer fetch %s; bulk readback %s",
	    glGetString(GL_RENDERER), fetch_valid ? "verified" : coherent_fetch ? "failed probe" : "unavailable",
	    bulk_readback ? "available" : "unavailable");
	return (jlong)(uintptr_t)renderer;
}

static int
bind_output_framebuffer(GLuint *framebuffer, GLuint texture)
{
	if (*framebuffer) {
		glBindFramebuffer(GL_FRAMEBUFFER, *framebuffer);
		return 1;
	}
	glGenFramebuffers(1, framebuffer);
	if (!*framebuffer) return 0;
	glBindFramebuffer(GL_FRAMEBUFFER, *framebuffer);
	glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, texture, 0);
	if (glCheckFramebufferStatus(GL_FRAMEBUFFER) == GL_FRAMEBUFFER_COMPLETE) return 1;
	glDeleteFramebuffers(1, framebuffer);
	*framebuffer = 0;
	return 0;
}

JNIEXPORT jboolean JNICALL
Java_com_hakios_vm_GuestGpu_importOutput(JNIEnv *env, jobject self, jlong handle, jint slot, jobject hardware)
{
	(void)self;
	struct renderer *renderer = (void *)(uintptr_t)handle;
	if (!renderer || (unsigned)slot >= OUTPUT_SLOTS || !hardware || renderer->outputs[slot].name) return JNI_FALSE;
	AHardwareBuffer *buffer = AHardwareBuffer_fromHardwareBuffer(env, hardware);
	if (!buffer) return JNI_FALSE;
	AHardwareBuffer_Desc desc;
	AHardwareBuffer_describe(buffer, &desc);
	int composed = (unsigned)slot >= SCANOUT_BUFFERS;
	if (desc.format != AHARDWAREBUFFER_FORMAT_R8G8B8A8_UNORM || desc.layers != 1) return JNI_FALSE;
	if (composed) {
		if (desc.width != renderer->planes.width || desc.height != renderer->planes.height) return JNI_FALSE;
	} else if (!desc.width || desc.width > 1200 || !desc.height || desc.height > 2500 ||
	    (slot && (desc.width != renderer->output_width || desc.height != renderer->output_height))) return JNI_FALSE;
	PFNEGLGETNATIVECLIENTBUFFERANDROIDPROC client = (void *)eglGetProcAddress("eglGetNativeClientBufferANDROID");
	PFNEGLCREATEIMAGEKHRPROC create = (void *)eglGetProcAddress("eglCreateImageKHR");
	PFNEGLDESTROYIMAGEKHRPROC destroy = (void *)eglGetProcAddress("eglDestroyImageKHR");
	PFNGLEGLIMAGETARGETTEXTURE2DOESPROC target = (void *)eglGetProcAddress("glEGLImageTargetTexture2DOES");
	if (!client || !create || !destroy || !target) return JNI_FALSE;
	EGLDisplay display = eglGetCurrentDisplay();
	EGLImageKHR image = create(display, EGL_NO_CONTEXT, EGL_NATIVE_BUFFER_ANDROID, client(buffer), NULL);
	if (image == EGL_NO_IMAGE_KHR) return JNI_FALSE;
	GLuint name = 0;
	glGenTextures(1, &name);
	glActiveTexture(GL_TEXTURE0);
	glBindTexture(GL_TEXTURE_2D, name);
	target(GL_TEXTURE_2D, image);
	destroy(display, image);
	if (composed) {
		glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
		glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
		glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
		glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
	}
	GLuint framebuffer = 0;
	int complete = bind_output_framebuffer(&framebuffer, name);
	glBindFramebuffer(GL_FRAMEBUFFER, 0);
	if (!complete) {
		glDeleteTextures(1, &name);
		return JNI_FALSE;
	}
	renderer->outputs[slot].name = name;
	if (composed) {
		renderer->planes.framebuffers[PRIVATE_OUTPUTS + slot - SCANOUT_BUFFERS] = framebuffer;
	} else {
		glDeleteFramebuffers(1, &framebuffer);
		renderer->output_width = desc.width;
		renderer->output_height = desc.height;
	}
	return JNI_TRUE;
}

JNIEXPORT jlong JNICALL
Java_com_hakios_vm_GuestGpu_directSize(JNIEnv *env, jobject self, jlong handle)
{
	(void)env; (void)self;
	struct renderer *renderer = (void *)(uintptr_t)handle;
	return renderer ? (jlong)renderer->direct_size : 0;
}

JNIEXPORT jboolean JNICALL
Java_com_hakios_vm_GuestGpu_isComposedFrame(JNIEnv *env, jobject self, jlong handle)
{
	(void)env; (void)self;
	struct renderer *r = (void *)(uintptr_t)handle;
	return r && r->composed_frame;
}

JNIEXPORT jint JNICALL
Java_com_hakios_vm_GuestGpu_outputSlot(JNIEnv *env, jobject self, jlong handle, jint texture)
{
	(void)env; (void)self;
	struct renderer *renderer = (void *)(uintptr_t)handle;
	if (renderer && (renderer->direct_size || renderer->composed_frame) && renderer->visible == (GLuint)texture && texture) {
		int first = renderer->composed_frame ? SCANOUT_BUFFERS : 0;
		for (int i = first; i < first + (int)SCANOUT_BUFFERS; i++) {
			if (renderer->outputs[i].name == (GLuint)texture) return i;
		}
	}
	return -1;
}

JNIEXPORT void JNICALL
Java_com_hakios_vm_GuestGpu_setOutputPoolEnabled(JNIEnv *env, jobject self, jlong handle, jboolean composed, jboolean enabled)
{
	(void)env; (void)self;
	struct renderer *renderer = (void *)(uintptr_t)handle;
	if (!renderer) return;
	unsigned first = composed ? SCANOUT_BUFFERS : 0;
	if (!enabled && !renderer->outputs[first + SCANOUT_BUFFERS - 1].name) {
		for (unsigned i = first; i < first + SCANOUT_BUFFERS; i++) {
			if (composed) {
				unsigned slot = PRIVATE_OUTPUTS + i - first;
				glDeleteFramebuffers(1, &renderer->planes.framebuffers[slot]);
				renderer->planes.framebuffers[slot] = 0;
				renderer->planes.history[slot].valid = 0;
			}
			glDeleteTextures(1, &renderer->outputs[i].name);
			renderer->outputs[i].name = 0;
		}
	}
	if (composed) renderer->composed_outputs_enabled = enabled;
	else renderer->outputs_enabled = enabled;
}

JNIEXPORT void JNICALL
Java_com_hakios_vm_GuestGpu_setOutputSubmitted(JNIEnv *env, jobject self, jlong handle, jint slot, jboolean submitted)
{
	(void)env; (void)self;
	struct renderer *renderer = (void *)(uintptr_t)handle;
	if (renderer && (unsigned)slot < OUTPUT_SLOTS) renderer->outputs[slot].submitted = submitted;
}

JNIEXPORT jboolean JNICALL
Java_com_hakios_vm_GuestGpu_readbackPending(JNIEnv *env, jobject self, jlong handle)
{
	(void)env;
	(void)self;
	struct renderer *renderer = (void *)(uintptr_t)handle;
	return renderer && renderer->readback_fence ? JNI_TRUE : JNI_FALSE;
}

_Static_assert(sizeof(struct hakios_apk_layer) == 64 && sizeof(struct hakios_apk_scene) == 280, "layer ABI");
_Static_assert(HAKIOS_APKGPU_LAYER_OFFSET + sizeof(struct hakios_apk_layer_channel) <= 0x1000, "layer channel overlaps input");
_Static_assert(HKGPU_APK_QUEUE_OFFSET + offsetof(struct hkgpu_apk_queue, host_caps) == HAKIOS_APKGPU_HOST_CAPS_OFFSET, "host caps ABI");

static int
layers_active(const struct hakios_apk_layer_channel *channel)
{
	return __atomic_load_n(&channel->kernel, __ATOMIC_ACQUIRE) == HAKIOS_APKGPU_LAYER_MAGIC &&
	    __atomic_load_n(&channel->client, __ATOMIC_ACQUIRE) == HAKIOS_APKGPU_LAYER_MAGIC &&
	    __atomic_load_n(&channel->lock, __ATOMIC_ACQUIRE) != 0;
}

static unsigned
read_scene(const struct hakios_apk_layer_channel *channel, struct hakios_apk_scene *scene, unsigned long long *bands)
{
	if (!layers_active(channel)) return 0;
	unsigned serial = __atomic_load_n(&channel->lock, __ATOMIC_ACQUIRE);
	if (serial & 1) return 0;
	memcpy(scene, &channel->scene, sizeof(*scene));
	if (bands && scene->band_plane) memcpy(bands, channel->bands, sizeof(band_stamps));
	__atomic_thread_fence(__ATOMIC_ACQUIRE);
	return serial == __atomic_load_n(&channel->lock, __ATOMIC_RELAXED) ? serial : 0;
}

static GLuint
plane_image(struct renderer *r, const struct hakios_apk_layer *layer)
{
	if (!layer->ticket || layer->ticket > r->decoded) return 0;
	const struct plane_snapshot *saved = find_snapshot(&r->planes, layer, NULL);
	if (saved) return saved->backup;
	return live_plane_image(r, layer, texture_find(r, layer->texture));
}

static int
prepare_compositor(struct layer_compositor *p)
{
	if (p->program) return 1;
	const char *vertex =
	    "#version 300 es\n"
	    "uniform vec4 dst,src;out highp vec2 uv;"
	    "void main(){vec2 v=vec2(gl_VertexID&1,gl_VertexID>>1);uv=src.xy+v*src.zw;"
	    "gl_Position=vec4((dst.xy+v*dst.zw)*2.-1.,0.,1.);}";
	const char *fragment =
	    "#version 300 es\n"
	    "precision highp float;uniform sampler2D img;uniform vec4 limits;uniform bool bgra;"
	    "precision highp int;uniform ivec4 sourcePixels,destinationPixels;uniform ivec2 cpuOrigin;uniform bool nearest;"
	    "in vec2 uv;out vec4 pixel;"
	    "void main(){ivec2 xy=ivec2(gl_FragCoord.xy);vec3 c;"
	    "if(bgra)c=texelFetch(img,xy-cpuOrigin,0).bgr;"
	    "else if(nearest){uvec2 pos=uvec2(xy-destinationPixels.xy)*uvec2(sourcePixels.zw)/uvec2(destinationPixels.zw);"
	    "c=texelFetch(img,sourcePixels.xy+ivec2(pos),0).rgb;}"
	    "else c=texture(img,clamp(uv,limits.xy,limits.zw)).rgb;pixel=vec4(c,1.);}";
	p->program = program_create(vertex, fragment);
	if (!p->program) return 0;
	p->destination = glGetUniformLocation(p->program, "dst");
	p->source = glGetUniformLocation(p->program, "src");
	p->limits = glGetUniformLocation(p->program, "limits");
	p->source_pixels = glGetUniformLocation(p->program, "sourcePixels");
	p->destination_pixels = glGetUniformLocation(p->program, "destinationPixels");
	p->nearest = glGetUniformLocation(p->program, "nearest");
	p->bgra = glGetUniformLocation(p->program, "bgra");
	p->cpu_origin = glGetUniformLocation(p->program, "cpuOrigin");
	glGenVertexArrays(1, &p->vao);
	glGenSamplers(1, &p->sampler);
	glSamplerParameteri(p->sampler, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
	glSamplerParameteri(p->sampler, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
	glSamplerParameteri(p->sampler, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
	glSamplerParameteri(p->sampler, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
	return 1;
}

static GLuint
composition_target(struct renderer *r, uint32_t sequence, int *slot)
{
	struct layer_compositor *p = &r->planes;
	if (r->composed_outputs_enabled) {
		int best = -1;
		uint32_t best_age = UINT32_MAX;
		for (int i = 0; i < SCANOUT_BUFFERS; i++) {
			struct scanout_buffer *buffer = &r->outputs[SCANOUT_BUFFERS + i];
			if (!buffer->name || buffer->submitted || buffer->name == r->visible) continue;
			const struct composition_history *history = &p->history[PRIVATE_OUTPUTS + i];
			uint32_t age = history->valid ? sequence - history->scene.sequence : UINT32_MAX;
			if (best < 0 || age < best_age) {
				best = i;
				best_age = age;
			}
		}
		if (best >= 0) {
			*slot = PRIVATE_OUTPUTS + best;
			return r->outputs[SCANOUT_BUFFERS + best].name;
		}
		if (r->trace) __android_log_print(ANDROID_LOG_INFO, "HakiOSLatency", "lat: compose_busy %u", sequence);
	}
	*slot = p->color[0] && p->color[0] == r->visible ? 1 : 0;
	GLuint *color = &p->color[*slot];
	if (!*color) {
		glGenTextures(1, color);
		glBindTexture(GL_TEXTURE_2D, *color);
		glTexStorage2D(GL_TEXTURE_2D, 1, GL_RGBA8, p->width, p->height);
		glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
		glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
		glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
		glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
		if (glGetError() != GL_NO_ERROR) {
			glDeleteTextures(1, color);
			*color = 0;
		}
	}
	return *color;
}

static int
valid_layer(const struct hakios_apk_layer *l)
{
	const int *s = l->source, *d = l->destination;
	return l->width && l->height && l->width <= 16384 && l->height <= 16384 &&
	    s[0] >= 0 && s[1] >= 0 && s[2] > 0 && s[3] > 0 && (int64_t)s[0] + s[2] <= l->width &&
	    (int64_t)s[1] + s[3] <= l->height && d[0] >= -0x100000 && d[1] >= -0x100000 &&
	    d[2] > 0 && d[3] > 0 && (int64_t)d[0] + d[2] <= 0x100000 && (int64_t)d[1] + d[3] <= 0x100000;
}

struct damage {
	struct rect areas[3 * HAKIOS_APKGPU_LAYERS + HAKIOS_APKGPU_BANDS / 2];
	unsigned count;
};

static struct rect
plane_bounds(const struct hakios_apk_layer *layer, const struct layer_compositor *p)
{
	if (!layer->surface) return (struct rect){0};
	const int *dst = layer->destination;
	return (struct rect){dst[0] < 0 ? 0 : dst[0], dst[1] < 0 ? 0 : dst[1],
	    dst[0] + dst[2] > (int)p->width ? (int)p->width : dst[0] + dst[2],
	    dst[1] + dst[3] > (int)p->height ? (int)p->height : dst[1] + dst[3]};
}

static int
intersects(struct rect a, struct rect b)
{
	return a.x0 < b.x1 && b.x0 < a.x1 && a.y0 < b.y1 && b.y0 < a.y1;
}

static struct rect
rect_intersection(struct rect a, struct rect b)
{
	return (struct rect){a.x0 > b.x0 ? a.x0 : b.x0, a.y0 > b.y0 ? a.y0 : b.y0,
	    a.x1 < b.x1 ? a.x1 : b.x1, a.y1 < b.y1 ? a.y1 : b.y1};
}

static int
fully_covered(struct rect area, const struct rect *bounds, unsigned first)
{
	if (area.x0 >= area.x1 || area.y0 >= area.y1) return 1;
	for (unsigned i = first; i < HAKIOS_APKGPU_LAYERS; i++) {
		struct rect cover = rect_intersection(area, bounds[i]);
		if (cover.x0 >= cover.x1 || cover.y0 >= cover.y1) continue;
		return fully_covered((struct rect){area.x0, area.y0, cover.x0, area.y1}, bounds, i + 1) &&
		    fully_covered((struct rect){cover.x1, area.y0, area.x1, area.y1}, bounds, i + 1) &&
		    fully_covered((struct rect){cover.x0, area.y0, cover.x1, cover.y0}, bounds, i + 1) &&
		    fully_covered((struct rect){cover.x0, cover.y1, cover.x1, area.y1}, bounds, i + 1);
	}
	return 0;
}

static unsigned
damage_layers(struct rect area, const struct rect *bounds, unsigned visible, int *clear)
{
	struct rect clipped[HAKIOS_APKGPU_LAYERS] = {0};
	unsigned mask = 0;
	for (int i = HAKIOS_APKGPU_LAYERS - 1; i >= 0; i--) {
		if (!(visible & (1u << i))) continue;
		clipped[i] = rect_intersection(area, bounds[i]);
		if (fully_covered(clipped[i], clipped, i + 1)) continue;
		mask |= 1u << i;
		if (!memcmp(&clipped[i], &area, sizeof(area))) {
			*clear = 0;
			return mask;
		}
	}
	*clear = !fully_covered(area, clipped, 0);
	return mask;
}

static int
visible_layers(const struct layer_compositor *p, const struct hakios_apk_scene *scene, struct rect *bounds)
{
	if (scene->width != p->width || scene->height != p->height) return -1;
	for (unsigned i = 0; i < HAKIOS_APKGPU_LAYERS; i++) {
		const struct hakios_apk_layer *layer = &scene->layers[i];
		if (layer->surface && !valid_layer(layer)) return -1;
		bounds[i] = plane_bounds(layer, p);
	}
	int mask = 0;
	for (unsigned i = 0; i < HAKIOS_APKGPU_LAYERS; i++)
		if (scene->layers[i].surface && !fully_covered(bounds[i], bounds, i + 1)) mask |= 1 << i;
	return mask;
}

static struct rect
rect_union(struct rect a, struct rect b)
{
	if (b.x0 < a.x0) a.x0 = b.x0;
	if (b.y0 < a.y0) a.y0 = b.y0;
	if (b.x1 > a.x1) a.x1 = b.x1;
	if (b.y1 > a.y1) a.y1 = b.y1;
	return a;
}

static int
rect_area(struct rect r)
{
	return (r.x1 - r.x0) * (r.y1 - r.y0);
}

static void
add_damage(struct damage *damage, struct rect rect)
{
	if (rect.x1 <= rect.x0 || rect.y1 <= rect.y0) return;
	for (unsigned i = 0; i < damage->count;) {
		struct rect other = damage->areas[i];
		if (!intersects(other, rect)) {
			i++;
			continue;
		}
		if (other.x0 <= rect.x0 && other.y0 <= rect.y0 && other.x1 >= rect.x1 && other.y1 >= rect.y1) return;
		rect = rect_union(rect, other);
		damage->areas[i] = damage->areas[--damage->count];
		i = 0;
	}
	damage->areas[damage->count++] = rect;
}

static int
prepare_band_stamps(const struct hakios_apk_scene *scene, band_stamps bands, const struct rect *bounds, unsigned visible_mask)
{
	if (!scene->band_plane || scene->band_plane > HAKIOS_APKGPU_LAYERS) return 0;
	if (!(visible_mask & (1u << (scene->band_plane - 1)))) return 0;
	const struct hakios_apk_layer *l = &scene->layers[scene->band_plane - 1];
	if (!l->surface || l->texture || l->destination[0] || l->destination[1] ||
	    (unsigned)l->destination[2] != scene->width || (unsigned)l->destination[3] != scene->height) return 0;
	for (unsigned i = 0; i < HAKIOS_APKGPU_LAYERS; i++)
		if (scene->layers[i].surface && !scene->layers[i].texture && i + 1 != scene->band_plane) return 0;
	unsigned rows = hakios_apk_band_height(scene->height);
	unsigned upper = visible_mask >> scene->band_plane;
	for (unsigned i = 0, y = 0; y < scene->height; i++, y += rows) {
		if (!bands[i]) return 0;
		if (upper) {
			unsigned end = y + rows < scene->height ? y + rows : scene->height;
			struct rect strip = {0, (int)y, (int)scene->width, (int)end};
			if (fully_covered(strip, bounds, scene->band_plane)) bands[i] = 0;
		}
	}
	return 1;
}

static int
next_changed_bands(const band_stamps current, const band_stamps previous, unsigned *cursor,
    unsigned width, unsigned height, struct rect *area)
{
	unsigned rows = hakios_apk_band_height(height), n = (height + rows - 1) / rows;
	unsigned i = *cursor;
	while (i < n && (!current[i] || current[i] == previous[i])) i++;
	if (i == n) return 0;
	unsigned start = i++;
	while (i < n && current[i] && current[i] != previous[i]) i++;
	*cursor = i;
	*area = (struct rect){0, (int)(start * rows), (int)width, (int)(i * rows < height ? i * rows : height)};
	return 1;
}

static struct rect
cpu_window_damage(const struct cpu_plane *cache, uint64_t before, uint64_t after, struct rect bounds)
{
	if (!before || before >= after || before < cache->resized_at || after > cache->revision ||
	    cache->revision - before > CPU_DAMAGE_HISTORY) return bounds;
	struct rect changed = cache->changes[before % CPU_DAMAGE_HISTORY];
	while (++before < after) changed = rect_union(changed, cache->changes[before % CPU_DAMAGE_HISTORY]);
	return (struct rect){bounds.x0 + changed.x0, bounds.y0 + changed.y0,
	    bounds.x0 + changed.x1, bounds.y0 + changed.y1};
}

static struct rect
different_pixels(const uint8_t *a, const uint8_t *b, size_t stride, int w, int h)
{
	size_t bytes = (size_t)w * 4;
	int top = 0, bottom = h;
	while (top < h && !memcmp(a + top * stride, b + top * stride, bytes)) top++;
	if (top == h) return (struct rect){0};
	while (bottom > top + 1 && !memcmp(a + (bottom - 1) * stride, b + (bottom - 1) * stride, bytes)) bottom--;
	int left = w, right = 0;
	for (int y = top; y < bottom && (left || right < w); y++) {
		const uint8_t *first = a + y * stride, *second = b + y * stride;
		int x = 0;
		while (x < left && !memcmp(first + 4 * x, second + 4 * x, 4)) x++;
		left = x;
		x = w;
		while (x > right && !memcmp(first + 4 * (x - 1), second + 4 * (x - 1), 4)) x--;
		right = x;
	}
	return (struct rect){left, top, right, bottom};
}

static struct rect
shifted_damage(struct cpu_plane *cache, int dx, int dy)
{
	struct shift_history *axis = &cache->shifts[dy != 0];
	int distance = abs(dy ? dy : dx);
	if (axis->period && distance % axis->period == 0) return (struct rect){0};
	for (unsigned i = 0; i < 2; i++)
		if (axis->recent[i].distance == distance) return axis->recent[i].area;
	size_t stride = (size_t)cache->width * 4;
	size_t shift = (size_t)abs(dy) * stride + (size_t)abs(dx) * 4;
	struct rect area = different_pixels(cache->pixels, cache->pixels + shift, stride,
	    cache->width - abs(dx), cache->height - abs(dy));
	if (!area.x1) axis->period = distance;
	axis->recent[1] = axis->recent[0];
	axis->recent[0] = (struct shift_damage){distance, area};
	return area;
}

static int
add_move_damage(struct damage *damage, struct rect before, struct rect after, struct cpu_plane *stable, int for_drawing)
{
	int dx = after.x0 - before.x0, dy = after.y0 - before.y0;
	int w = after.x1 - after.x0, h = after.y1 - after.y0;
	if ((!dx && !dy) || (dx && dy) || before.x1 - before.x0 != w || before.y1 - before.y0 != h ||
	    abs(dx) >= w || abs(dy) >= h) return 0;
	struct rect exposed = before, entered = after;
	if (dx > 0) {
		exposed.x1 = after.x0;
		entered.x0 = before.x1;
	} else if (dx < 0) {
		exposed.x0 = after.x1;
		entered.x1 = before.x0;
	} else if (dy > 0) {
		exposed.y1 = after.y0;
		entered.y0 = before.y1;
	} else {
		exposed.y0 = after.y1;
		entered.y1 = before.y0;
	}
	add_damage(damage, exposed);
	if (!stable || stable->width != w || stable->height != h) {
		add_damage(damage, after);
		return 1;
	}
	struct rect changed = shifted_damage(stable, dx, dy);
	if (changed.x1) {
		struct rect overlap = rect_intersection(before, after);
		changed = (struct rect){overlap.x0 + changed.x0, overlap.y0 + changed.y0,
		    overlap.x0 + changed.x1, overlap.y0 + changed.y1};
		struct rect joined = rect_union(changed, entered);
		if (for_drawing || rect_area(joined) == rect_area(entered) + rect_area(changed))
			entered = joined;
		else
			add_damage(damage, changed);
	}
	add_damage(damage, entered);
	return 1;
}

static struct damage
scene_damage(struct layer_compositor *p, const struct composition_history *old,
    const struct hakios_apk_scene *scene, const uint64_t *cpu_revision, const band_stamps bands, int for_drawing)
{
	struct damage damage = {0};
	if (!old->valid || old->scene.generation != scene->generation || old->scene.linear != scene->linear) {
		add_damage(&damage, (struct rect){0, 0, (int)p->width, (int)p->height});
		return damage;
	}
	for (unsigned i = 0; i < HAKIOS_APKGPU_LAYERS; i++) {
		const struct hakios_apk_layer *a = &old->scene.layers[i], *b = &scene->layers[i];
		if (!a->surface && !b->surface) continue;
		if (scene->band_plane == i + 1 && old->scene.band_plane == i + 1) {
			unsigned cursor = 0;
			struct rect area;
			while (next_changed_bands(bands, old->bands, &cursor, p->width, p->height, &area)) add_damage(&damage, area);
			continue;
		}
		if (same_content(a, b) && !memcmp(a->source, b->source, sizeof(a->source))) {
			uint64_t from = old->cpu_revision[i], to = cpu_revision[i];
			if (!memcmp(a->destination, b->destination, sizeof(a->destination))) {
				if (b->texture || (to && from == to)) continue;
				add_damage(&damage, cpu_window_damage(&p->cache[i], from, to, plane_bounds(b, p)));
				continue;
			}
			struct cpu_plane *cache = &p->cache[i];
			struct cpu_plane *stable = !b->texture && from && from == to && to == cache->revision ? cache : NULL;
			if (a->destination[2] == b->destination[2] && a->destination[3] == b->destination[3] &&
			    add_move_damage(&damage, plane_bounds(a, p), plane_bounds(b, p), stable, for_drawing)) continue;
		}
		add_damage(&damage, plane_bounds(a, p));
		add_damage(&damage, plane_bounds(b, p));
	}
	return damage;
}

JNIEXPORT jint JNICALL
Java_com_hakios_vm_GuestGpu_outputDamage(JNIEnv *env, jobject self, jlong handle, jint slot,
    jint previous, jlong previous_frame, jintArray rectangles)
{
	(void)self;
	struct renderer *r = (void *)(uintptr_t)handle;
	if (!r || !r->composed_frame || !rectangles || slot < SCANOUT_BUFFERS || slot >= OUTPUT_SLOTS ||
	    previous < SCANOUT_BUFFERS || previous >= OUTPUT_SLOTS || slot == previous ||
	    r->visible != r->outputs[slot].name) return -1;
	struct layer_compositor *p = &r->planes;
	const struct composition_history *now = &p->history[PRIVATE_OUTPUTS + slot - SCANOUT_BUFFERS];
	const struct composition_history *old = &p->history[PRIVATE_OUTPUTS + previous - SCANOUT_BUFFERS];
	if (!now->valid || !old->valid || old->scene.sequence != previous_frame) return -1;
	struct damage damage = scene_damage(p, old, &now->scene, now->cpu_revision, now->bands, 0);
	if (!damage.count) return 0;
	if (damage.count * 4 > (unsigned)(*env)->GetArrayLength(env, rectangles)) return -1;
	jint coordinates[sizeof(damage.areas) / sizeof(struct rect) * 4];
	for (unsigned i = 0; i < damage.count; i++) {
		struct rect area = damage.areas[i];
		if (!area.x0 && !area.y0 && area.x1 == (int)p->width && area.y1 == (int)p->height) return -1;
		coordinates[4 * i] = area.x0;
		coordinates[4 * i + 1] = area.y0;
		coordinates[4 * i + 2] = area.x1;
		coordinates[4 * i + 3] = area.y1;
	}
	(*env)->SetIntArrayRegion(env, rectangles, 0, damage.count * 4, coordinates);
	return (jint)damage.count;
}

static const uint8_t *
panel_pixels(JNIEnv *env, jobject pixels, jint stride, const struct layer_compositor *p)
{
	if (!pixels || stride < (int)p->width * 4 || stride % 4 ||
	    (*env)->GetDirectBufferCapacity(env, pixels) < (jlong)(p->height - 1) * stride + p->width * 4) return NULL;
	return (*env)->GetDirectBufferAddress(env, pixels);
}

static unsigned
upload_panel_rect(struct renderer *r, const uint8_t *panel, int stride, struct rect rect, unsigned texture_width)
{
	int w = rect.x1 - rect.x0, h = rect.y1 - rect.y0;
	size_t row = (size_t)w * 4;
	const uint8_t *src = panel + (size_t)rect.y0 * stride + rect.x0 * 4;
	if ((size_t)stride == row || h == 1) {
		glTexSubImage2D(GL_TEXTURE_2D, 0, rect.x0, rect.y0, w, h, GL_RGBA, GL_UNSIGNED_BYTE, src);
		return row * h;
	}
	if (!rect.x0 && (unsigned)w == r->planes.width && texture_width == (unsigned)stride / 4) {
		int first = rect.y0, end = rect.y1;
		if (!first) {
			glTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0, w, 1, GL_RGBA, GL_UNSIGNED_BYTE, panel);
			first = 1;
		}
		if ((unsigned)end == r->planes.height) {
			end--;
			glTexSubImage2D(GL_TEXTURE_2D, 0, 0, end, w, 1, GL_RGBA, GL_UNSIGNED_BYTE, panel + (size_t)end * stride);
		}
		if (first < end)
			glTexSubImage2D(GL_TEXTURE_2D, 0, 0, first, texture_width, end - first, GL_RGBA, GL_UNSIGNED_BYTE,
			    panel + (size_t)first * stride);
		return row * h + (stride - row) * (end - first);
	}
	_Static_assert(sizeof(r->upload) >= 4096 * 4, "scanout staging must fit a panel row");
	int batch = (int)(sizeof(r->upload) / row);
	for (int y = 0; y < h; y += batch) {
		int rows = h - y < batch ? h - y : batch;
		for (int i = 0; i < rows; i++)
			memcpy(r->upload + (size_t)i * w, src + (size_t)(y + i) * stride, row);
		glTexSubImage2D(GL_TEXTURE_2D, 0, rect.x0, rect.y0 + y, w, rows, GL_RGBA, GL_UNSIGNED_BYTE, r->upload);
	}
	return row * h;
}

JNIEXPORT jboolean JNICALL
Java_com_hakios_vm_GuestGpu_uploadPanel(JNIEnv *env, jobject self, jlong handle, jobject pixels, jint stride)
{
	(void)self;
	struct renderer *r = (void *)(uintptr_t)handle;
	if (!r) return JNI_FALSE;
	const uint8_t *panel = panel_pixels(env, pixels, stride, &r->planes);
	if (!panel) return JNI_FALSE;
	glPixelStorei(GL_UNPACK_ROW_LENGTH, 0);
	upload_panel_rect(r, panel, stride, (struct rect){0, 0, (int)r->planes.width, (int)r->planes.height}, r->planes.width);
	return glGetError() == GL_NO_ERROR;
}

static struct rect
cache_cpu_pixels(struct cpu_plane *cache, const uint8_t *src, int stride, int resized)
{
	int w = cache->width, h = cache->height;
	size_t row = (size_t)w * 4;
	size_t last_x = (size_t)(w - 1) * 4;
	if (resized || (memcmp(cache->pixels, src, 4) &&
	    memcmp(cache->pixels + (h - 1) * row + last_x, src + (size_t)(h - 1) * stride + last_x, 4))) {
		for (int y = 0; y < h; y++) memcpy(cache->pixels + (size_t)y * row, src + (size_t)y * stride, row);
		return (struct rect){0, 0, w, h};
	}
	struct rect changed = {w, h, 0, 0};
	for (int y = 0; y < h; y++) {
		uint8_t *cached = cache->pixels + (size_t)y * row;
		const uint8_t *incoming = src + (size_t)y * stride;
		if (!memcmp(cached, incoming, row)) continue;
		int left = 0, right = w;
		while (left < changed.x0 && !memcmp(cached + left * 4, incoming + left * 4, 4)) left++;
		while (right > left && right > changed.x1 && !memcmp(cached + (right - 1) * 4, incoming + (right - 1) * 4, 4)) right--;
		if (left == right) continue;
		changed.x0 = left;
		changed.x1 = right;
		if (y < changed.y0) changed.y0 = y;
		changed.y1 = y + 1;
		memcpy(cached + left * 4, incoming + left * 4, (size_t)(right - left) * 4);
	}
	return changed;
}

static GLuint
upload_cpu_plane(struct renderer *r, unsigned index, struct rect rect, const uint8_t *panel,
    int stride, struct composition_update *update, const unsigned long long *bands)
{
	struct layer_compositor *p = &r->planes;
	int w = rect.x1 - rect.x0, h = rect.y1 - rect.y0;
	size_t row = (size_t)w * 4;
	const uint8_t *src = panel + (size_t)rect.y0 * stride + rect.x0 * 4;
	struct cpu_plane *c = &p->cache[index];
	if (!bands && (unsigned)(w * h) <= p->width * p->height / HAKIOS_APKGPU_LAYERS) {
		int resized = c->width != w || c->height != h;
		if (resized) {
			uint8_t *pixels = realloc(c->pixels, row * h);
			if (!pixels) goto stream;
			c->pixels = pixels;
			if (!c->texture) glGenTextures(1, &c->texture);
			glBindTexture(GL_TEXTURE_2D, c->texture);
			glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA8, w, h, 0, GL_RGBA, GL_UNSIGNED_BYTE, NULL);
			c->width = w;
			c->height = h;
		}
		struct rect changed = cache_cpu_pixels(c, src, stride, resized);
		if (changed.y0 < changed.y1) {
			memset(c->shifts, 0, sizeof(c->shifts));
			glBindTexture(GL_TEXTURE_2D, c->texture);
			update->uploaded += upload_panel_rect(r, c->pixels, (int)row, changed, w);
			c->changes[c->revision % CPU_DAMAGE_HISTORY] = changed;
			c->revision++;
			if (resized) c->resized_at = c->revision;
		}
		update->cpu_revision[index] = c->revision;
		return c->texture;
	}
stream:
	if (!p->cpu) {
		if (!p->cpu_width) {
			GLint limit = 0;
			glGetIntegerv(GL_MAX_TEXTURE_SIZE, &limit);
			unsigned pitch = (unsigned)stride / 4;
			p->cpu_width = pitch <= p->width + 64 && pitch <= (unsigned)limit ? pitch : p->width;
		}
		glGenTextures(1, &p->cpu);
		glBindTexture(GL_TEXTURE_2D, p->cpu);
		glTexStorage2D(GL_TEXTURE_2D, 1, GL_RGBA8, p->cpu_width, p->height);
		if (glGetError() != GL_NO_ERROR) {
			glDeleteTextures(1, &p->cpu);
			p->cpu = 0;
			p->cpu_width = p->width;
			return 0;
		}
	}
	glBindTexture(GL_TEXTURE_2D, p->cpu);
	if (bands) {
		unsigned cursor = 0;
		struct rect area;
		while (next_changed_bands(bands, p->uploaded_bands, &cursor, p->width, p->height, &area)) {
			update->uploaded += upload_panel_rect(r, panel, stride, area, p->cpu_width);
		}
	} else {
		memset(p->uploaded_bands, 0, sizeof(band_stamps));
		update->uploaded += upload_panel_rect(r, panel, stride, rect, p->cpu_width);
	}
	return p->cpu;
}

static void
bind_plane(const struct layer_compositor *p, const struct hakios_apk_layer *l, struct rect bounds, GLuint image)
{
	const int *dst = l->destination;
	const int *src = l->texture ? l->source : dst;
	float w = l->texture ? l->width : p->width, h = l->texture ? l->height : p->height;
	glBindTexture(GL_TEXTURE_2D, image);
	glUniform4f(p->destination, (float)dst[0]/p->width, (float)dst[1]/p->height,
	    (float)dst[2]/p->width, (float)dst[3]/p->height);
	glUniform4f(p->source, src[0]/w, src[1]/h, src[2]/w, src[3]/h);
	glUniform4f(p->limits, (src[0]+0.5f)/w, (src[1]+0.5f)/h, (src[0]+src[2]-0.5f)/w, (src[1]+src[3]-0.5f)/h);
	glUniform1i(p->bgra, !l->texture);
	int local = !l->texture && image != p->cpu;
	glUniform2i(p->cpu_origin, local ? bounds.x0 : 0, local ? bounds.y0 : 0);
	glUniform4iv(p->destination_pixels, 1, dst);
	glUniform4iv(p->source_pixels, 1, src);
}

static int
upload_cpu_output(struct renderer *r, GLuint output, const uint8_t *panel, int stride,
    const struct damage *damage, struct composition_update *update)
{
	struct layer_compositor *p = &r->planes;
	if (!p->packed_capacity) {
		unsigned scratch = sizeof(r->upload) / sizeof(r->upload[0]);
		unsigned capacity = p->width * p->height;
		if (capacity > 4 * scratch) capacity = 4 * scratch;
		if (capacity > scratch) p->packed_pixels = malloc((size_t)capacity * sizeof(uint32_t));
		p->packed_capacity = p->packed_pixels ? capacity : scratch;
	}
	uint32_t *packed = p->packed_pixels ? p->packed_pixels : r->upload;
	glBindTexture(GL_TEXTURE_2D, output);
	for (unsigned i = 0; i < damage->count; i++) {
		struct rect area = damage->areas[i];
		int width = area.x1 - area.x0;
		int batch = (int)p->packed_capacity / width;
		for (int y = area.y0; y < area.y1; y += batch) {
			int rows = area.y1 - y < batch ? area.y1 - y : batch;
			for (int j = 0; j < rows; j++) {
				const uint8_t *src = panel + (size_t)(y + j) * stride + area.x0 * 4;
				uint32_t *dst = packed + j * width;
				for (int x = 0; x < width; x++) {
					uint32_t bgra;
					memcpy(&bgra, src + x * 4, sizeof(bgra));
					dst[x] = 0xff000000u | (bgra & 0xff00u) | ((bgra >> 16) & 0xffu) | ((bgra & 0xffu) << 16);
				}
			}
			glTexSubImage2D(GL_TEXTURE_2D, 0, area.x0, y, width, rows, GL_RGBA, GL_UNSIGNED_BYTE, packed);
		}
		update->repainted += width * (area.y1 - area.y0);
	}
	update->uploaded = update->repainted * 4;
	return glGetError() == GL_NO_ERROR;
}

static int
split_slot(struct renderer *r, const struct hakios_apk_layer *layer, int excluded, int stable)
{
	GLuint image = plane_image(r, layer);
	if (!image || layer->width > r->output_width || layer->height > r->output_height) return -1;
	for (int slot = 0; slot < SCANOUT_BUFFERS; slot++) {
		const struct scanout_buffer *buffer = &r->outputs[slot];
		if (slot != excluded && (buffer->name == image || same_content(&buffer->cached, layer))) return slot;
	}
	if (!stable) return -1;
	struct texture *texture = texture_find(r, layer->texture);
	if (!texture || texture->format != GL_RGBA8) return -1;
	for (int slot = 0; slot < SCANOUT_BUFFERS; slot++) {
		struct scanout_buffer *buffer = &r->outputs[slot];
		if (slot == excluded || buffer->owned || output_in_use(r, buffer) || !buffer->name || buffer->name == r->visible) continue;
		buffer->cached.surface = 0;
		glBindFramebuffer(GL_READ_FRAMEBUFFER, r->read_framebuffer);
		glFramebufferTexture2D(GL_READ_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, image, 0);
		r->read_attachment = image;
		int complete = glCheckFramebufferStatus(GL_READ_FRAMEBUFFER) == GL_FRAMEBUFFER_COMPLETE;
		if (complete) {
			glActiveTexture(GL_TEXTURE0);
			glBindTexture(GL_TEXTURE_2D, buffer->name);
			glCopyTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0, 0, 0, layer->width, layer->height);
		}
		glBindFramebuffer(GL_READ_FRAMEBUFFER, 0);
		if (glGetError() != GL_NO_ERROR || !complete) return -1;
		buffer->cached = *layer;
		if (r->trace) __android_log_print(ANDROID_LOG_INFO, "HakiOSLatency", "lat: split_copy %u %u", layer->width, layer->height);
		return slot;
	}
	return -1;
}

static int
split_planes(struct renderer *r, const struct hakios_apk_scene *scene, unsigned mask, jint plan[8],
    GLuint images[HAKIOS_APKGPU_LAYERS])
{
	if (!(mask & 1) || __builtin_popcount(mask) != 2) return 0;
	const int upper = __builtin_ctz(mask & ~1u);
	const struct hakios_apk_layer *base = &scene->layers[0], *window = &scene->layers[upper];
	const int *b = base->destination, *d = window->destination, *s = window->source;
	if (!base->texture || !window->texture || b[0] || b[1] || b[2] != (int)scene->width || b[3] != (int)scene->height ||
	    base->width != scene->width || base->height != scene->height || window->width > base->width ||
	    window->height > base->height || memcmp(base->source, b, sizeof(base->source)) ||
	    s[2] != d[2] || s[3] != d[3] || d[0] < 0 || d[1] < 0 || d[0] + d[2] > b[2] || d[1] + d[3] > b[3]) return 0;
	int stable = same_content(&r->planes.presented_layers[0], base) && same_content(&r->planes.presented_layers[upper], window);
	if (!r->outputs_enabled) {
		if (stable) plan[0] = SPLIT_NEEDS_POOL;
		return 0;
	}
	if (r->output_width != base->width || r->output_height != base->height) return 0;
	int background = split_slot(r, base, -1, stable);
	if (background < 0) return 0;
	int foreground = split_slot(r, window, background, stable);
	if (foreground < 0) return 0;
	plan[0] = background;
	plan[1] = foreground;
	images[0] = r->outputs[background].name;
	images[upper] = r->outputs[foreground].name;
	memcpy(plan + 2, s, 4 * sizeof(jint));
	memcpy(plan + 6, d, 2 * sizeof(jint));
	return 1;
}

static GLuint
present_layers(JNIEnv *env, struct renderer *r, struct hakios_apk_scene *scene, jobject pixels,
    jint stride, int direct, uint64_t *direct_size, struct composition_update *update, const band_stamps bands,
    const struct rect *bounds, unsigned visible_mask, const GLuint *frozen)
{
	struct layer_compositor *p = &r->planes;
	GLuint images[HAKIOS_APKGPU_LAYERS] = {0};
	const uint8_t *cpu = NULL;
	unsigned count = 0;
	for (unsigned i = 0; i < HAKIOS_APKGPU_LAYERS; i++) {
		struct hakios_apk_layer *l = &scene->layers[i];
		if (!(visible_mask & (1u << i))) {
			l->surface = 0;
			if (scene->band_plane == i + 1) scene->band_plane = 0;
			continue;
		}
		count++;
		if (l->texture) {
			images[i] = frozen ? frozen[i] : plane_image(r, l);
			if (!images[i]) return 0;
		} else if (!cpu) {
			cpu = panel_pixels(env, pixels, stride, p);
			if (!cpu) return 0;
		}
	}
	const struct hakios_apk_layer *base = &scene->layers[0];
	const int *s = base->source, *d = base->destination;
	if (direct && count == 1 && images[0] && !s[0] && !s[1] && (unsigned)s[2] == base->width &&
	    (unsigned)s[3] == base->height && !d[0] && !d[1] && (unsigned)d[2] == p->width && (unsigned)d[3] == p->height) {
		*direct_size = ((uint64_t)base->width << 32) | base->height;
		return images[0];
	}
	glActiveTexture(GL_TEXTURE0);
	glPixelStorei(GL_UNPACK_ROW_LENGTH, 0);
	update->cpu_output = count == 1 && scene->band_plane && !p->cpu_output_failed;
	if (!update->cpu_output && !prepare_compositor(p)) return 0;
	for (unsigned i = 0; i < HAKIOS_APKGPU_LAYERS; i++) {
		if (!scene->layers[i].surface) continue;
		if (!images[i] && !update->cpu_output) {
			images[i] = upload_cpu_plane(r, i, bounds[i], cpu, stride, update, scene->band_plane == i + 1 ? bands : NULL);
			if (!images[i]) goto failed;
		}
	}
	if (r->composed_frame && r->composed_outputs_enabled) {
		for (int i = 0; i < SCANOUT_BUFFERS; i++) {
			const struct scanout_buffer *buffer = &r->outputs[SCANOUT_BUFFERS + i];
			if (!buffer->submitted || buffer->name != r->visible) continue;
			int slot = PRIVATE_OUTPUTS + i;
			if (!scene_damage(p, &p->history[slot], scene, update->cpu_revision, bands, 1).count) {
				if (glGetError() != GL_NO_ERROR) goto failed;
				update->slot = slot;
				update->reused = 1;
				return buffer->name;
			}
			break;
		}
	}
	GLuint output = composition_target(r, scene->sequence, &update->slot);
	if (!output) goto failed;
	struct damage damage = scene_damage(p, &p->history[update->slot], scene, update->cpu_revision, bands, 1);
	if (damage.count) {
		p->history[update->slot].valid = 0;
		if (update->cpu_output) {
			if (upload_cpu_output(r, output, cpu, stride, &damage, update)) return output;
			p->cpu_output_failed = 1;
			update->cpu_output = 0;
			update->repainted = update->uploaded = 0;
			if (!prepare_compositor(p)) goto failed;
			unsigned i = scene->band_plane - 1;
			images[i] = upload_cpu_plane(r, i, bounds[i], cpu, stride, update, bands);
			if (!images[i]) goto failed;
			damage = (struct damage){.areas = {{0, 0, (int)p->width, (int)p->height}}, .count = 1};
		}
		if (!bind_output_framebuffer(&p->framebuffers[update->slot], output)) goto failed;
		glDisable(GL_BLEND);
		glViewport(0, 0, p->width, p->height);
		glUseProgram(p->program);
		glUniform1i(p->nearest, !scene->linear);
		glBindVertexArray(p->vao);
		glBindSampler(0, p->sampler);
		const GLfloat black[] = {0, 0, 0, 1};
		unsigned bound_plane = HAKIOS_APKGPU_LAYERS;
		for (unsigned j = 0; j < damage.count; j++) {
			struct rect area = damage.areas[j];
			int w = area.x1 - area.x0, h = area.y1 - area.y0;
			unsigned layers = visible_mask;
			int clear = 1;
			if ((unsigned)w == p->width && (unsigned)h == p->height) glDisable(GL_SCISSOR_TEST);
			else {
				glEnable(GL_SCISSOR_TEST);
				glScissor(area.x0, area.y0, w, h);
				layers = damage_layers(area, bounds, visible_mask, &clear);
			}
			if (clear) glClearBufferfv(GL_COLOR, 0, black);
			update->repainted += w * h;
			for (unsigned i = 0; i < HAKIOS_APKGPU_LAYERS; i++) {
				if (!(layers & (1u << i))) continue;
				if (bound_plane != i) {
					bind_plane(p, &scene->layers[i], bounds[i], images[i]);
					bound_plane = i;
				}
				glDrawArrays(GL_TRIANGLE_STRIP, 0, 4);
			}
		}
		glDisable(GL_SCISSOR_TEST);
		glBindSampler(0, 0);
		glBindFramebuffer(GL_FRAMEBUFFER, 0);
	}
	if (glGetError() == GL_NO_ERROR) return output;
failed:
	if (update->slot >= PRIVATE_OUTPUTS) r->composed_outputs_enabled = 0;
	for (unsigned i = 0; i < HAKIOS_APKGPU_LAYERS; i++) p->cache[i].width = 0;
	return 0;
}

JNIEXPORT jint JNICALL
Java_com_hakios_vm_GuestGpu_flattenSplit(JNIEnv *env, jobject self, jlong handle)
{
	(void)self;
	struct renderer *r = (void *)(uintptr_t)handle;
	if (!r || !r->split_mask) return 0;
	struct hakios_apk_scene scene = r->split_scene;
	struct rect bounds[HAKIOS_APKGPU_LAYERS];
	visible_layers(&r->planes, &scene, bounds);
	struct composition_update update = {.slot = -1};
	uint64_t size = 0;
	GLuint image = present_layers(env, r, &scene, NULL, 0, 0, &size, &update, NULL, bounds,
	    r->split_mask, r->split_images);
	if (image) {
		r->visible = image;
		r->composed_frame = 1;
		r->split_mask = 0;
	}
	return image;
}

JNIEXPORT jlong JNICALL
Java_com_hakios_vm_GuestGpu_drain(JNIEnv *env, jobject self, jlong handle, jobject buffer, jobject pixels, jint stride, jintArray split_plan)
{
	(void)self;
	struct hkgpu_ctrl *ctrl = shared_ring(env, buffer);
	struct renderer *renderer = (void *)(uintptr_t)handle;
	if (ctrl == NULL || renderer == NULL) {
		return 0;
	}
	struct hkgpu_apk_queue *queue = (void *)((uint8_t *)ctrl + HKGPU_APK_QUEUE_OFFSET);
	__atomic_exchange_n(&queue->notification_armed, 0, __ATOMIC_ACQ_REL);
	if (!renderer->rebuilt) {
		if (__atomic_load_n(&queue->guest_generation, __ATOMIC_ACQUIRE) != renderer->generation) return 0;
		__atomic_store_n(&ctrl->epoch_host_ns, queue->discard_through, __ATOMIC_RELEASE);
		__atomic_store_n(&ctrl->create_status, 0, __ATOMIC_RELEASE);
		renderer->rebuilt = 1;
	}
	finish_readback(renderer, ctrl);
	uint64_t acknowledged = __atomic_load_n(&ctrl->epoch_host_ns, __ATOMIC_RELAXED);
	uint64_t consumed = renderer->decoded > acknowledged ? renderer->decoded : acknowledged;
	uint64_t decoded_before = consumed;
	struct hakios_apk_layer_channel *channel = (void *)((uint8_t *)ctrl + HAKIOS_APKGPU_LAYER_OFFSET);
	struct hakios_apk_scene scene;
	struct rect bounds[HAKIOS_APKGPU_LAYERS];
	int visible_mask = -1;
	uint32_t published = __atomic_load_n(&ctrl->create_seq, __ATOMIC_ACQUIRE);
	unsigned planned_serial = published != ctrl->create_status ? read_scene(channel, &scene, NULL) : 0;
	uint64_t ticket = __atomic_load_n(&ctrl->doorbell, __ATOMIC_ACQUIRE);
	if (planned_serial && scene.sequence == published && scene.generation == renderer->generation) {
		visible_mask = visible_layers(&renderer->planes, &scene, bounds);
		if (visible_mask >= 0) {
			track_scene_layers(&renderer->planes, &scene, 0);
			uint64_t boundary = 0;
			for (unsigned i = 0; i < HAKIOS_APKGPU_LAYERS; i++)
				if ((visible_mask & (1u << i)) && scene.layers[i].texture && scene.layers[i].ticket > boundary)
					boundary = scene.layers[i].ticket;
			if (boundary > consumed && boundary < ticket) ticket = boundary;
			else if (boundary <= consumed && ticket > consumed && !renderer->prioritized_without_commands) {
				renderer->prioritized_without_commands = 1;
				ticket = consumed;
			}
		}
	}
	renderer->decoded = consumed;
	int pending = ticket > consumed && ticket - consumed <= HKGPU_APK_QUEUE_SLOTS;
	uint64_t begin = pending ? monotonic_nanos() : 0;
	if (pending) {
		renderer->active_program = UINT32_MAX;
		renderer->active_vao = UINT32_MAX;
		renderer->active_unit = UINT32_MAX;
		memset(renderer->active_textures, 0xff, sizeof(renderer->active_textures));
		memset(renderer->viewport, 0, sizeof(renderer->viewport));
		memset(renderer->scissor, 0xff, sizeof(renderer->scissor));
		memset(renderer->blend_state, 0xff, sizeof(renderer->blend_state));
		renderer->blend_enabled = -1;
		renderer->scissor_enabled = -1;
		glBindFramebuffer(GL_FRAMEBUFFER, renderer->framebuffer);
		glPixelStorei(GL_UNPACK_ROW_LENGTH, 0);
	}
	while (ticket > consumed && ticket - consumed <= HKGPU_APK_QUEUE_SLOTS) {
		unsigned slot = consumed % HKGPU_APK_QUEUE_SLOTS;
		uint32_t end = queue->lengths[slot];
		if (end > HKGPU_APK_SLOT_BYTES || (end & 15) != 0) {
			renderer->decoded = ++consumed;
			if (!renderer->readback_fence) __atomic_store_n(&ctrl->epoch_host_ns, consumed, __ATOMIC_RELEASE);
			continue;
		}
		const uint8_t *ring = (const uint8_t *)ctrl + RING_OFFSET + slot * HKGPU_APK_SLOT_BYTES;
		if (renderer->readback_fence) {
			int needs_reply = 0;
			for (uint32_t offset = 0; end - offset >= 16;) {
				const uint32_t *header = (const void *)(ring + offset);
				uint32_t bytes = record_size(header, end - offset);
				if (!bytes || header[0] == HKGPU_READ_PIXELS || header[0] == HKGPU_READ_PIXELS_BULK ||
				    header[0] == HKGPU_APK_FINISH || header[0] == HKGPU_APK_QUERY) {
					needs_reply = 1;
					break;
				}
				offset += bytes;
			}
			if (needs_reply) break;
		}
		upload_vertices(renderer, ring, end);
		unsigned first = 0, element_offset = 0;
		for (uint32_t offset = 0; end - offset >= 16;) {
			const uint32_t *header = (const void *)(ring + offset);
			const uint32_t *data = header + 4;
			uint32_t length = record_size(header, end - offset);
			if (!length) break;
			uint32_t size = length - 16;
			if (header[0] == HKGPU_TEX_ROWS || header[0] == HKGPU_TEX || header[0] == HKGPU_TEX_RECT ||
			    header[0] == HKGPU_TEX_RGBA16F || header[0] == HKGPU_TEX_ALPHA_ROWS || header[0] == HKGPU_TEX_ALPHA_RECT) {
				texture_update(renderer, data, size, header[0]);
			} else if (header[0] == HKGPU_TEX_DELETE && size >= 4) {
				texture_delete(renderer, data[0]);
			} else if (header[0] == HKGPU_TEX_COPY || header[0] == HKGPU_TEX_BLIT) {
				texture_copy(renderer, data, size, header[0] == HKGPU_TEX_BLIT);
			} else if (header[0] == HKGPU_READ_PIXELS || header[0] == HKGPU_READ_PIXELS_BULK) {
				int bulk = header[0] == HKGPU_READ_PIXELS_BULK;
				if (!bulk || (*env)->GetDirectBufferCapacity(env, buffer) >= (jlong)HKGPU_APK_BULK_SPAN) {
					struct hkgpu_apk_readback *reply = (void *)((uint8_t *)ctrl +
					    (bulk ? HKGPU_APK_BULK_READBACK_OFFSET : HKGPU_APK_READBACK_OFFSET));
					reply->size = 0;
					if (offset + length == end) {
						start_readback(renderer, reply,
						    bulk ? HKGPU_APK_BULK_READBACK_BYTES : HKGPU_APK_READBACK_BYTES,
						    data, size, consumed + 1);
					}
				}
			} else if (header[0] == HKGPU_APK_FINISH && offset + length == end) {
				start_finish(renderer, queue, consumed + 1);
			} else if (header[0] == HKGPU_APK_QUERY && offset + length == end) {
				gles_query(renderer, queue, data, size, consumed + 1);
			} else if (header[0] == HKGPU_APK_SAMPLER || header[0] == HKGPU_APK_MIPMAP) {
				texture_options(renderer, data, size, header[0]);
			} else if (header[0] == HKGPU_APK_CONTEXT && size >= 8 && data[0] < HKGPU_APK_CONTEXTS) {
				collect_errors(renderer, queue);
				renderer->context_slot = data[0];
				renderer->context_token = data[1];
				if (data[1] && queue->contexts[data[0]].owner != data[1]) {
					__atomic_store_n(&queue->contexts[data[0]].error, 0, __ATOMIC_RELAXED);
					__atomic_store_n(&queue->contexts[data[0]].owner, data[1], __ATOMIC_RELEASE);
				}
			} else if (header[0] == HKGPU_APK_TEXTURE_UNITS && size >= sizeof(renderer->extra_units)) {
				memcpy(renderer->extra_units, data, sizeof(renderer->extra_units));
				for (unsigned i = 0; i < HKGPU_APK_SAMPLERS - 4; i++) {
					if (data[i] && i >= renderer->extra_unit_count) renderer->extra_unit_count = i + 1;
				}
			} else if ((header[0] == HKGPU_APK_DELETE_SHADER || header[0] == HKGPU_APK_DELETE_PROGRAM) && size >= 4) {
				delete_object(renderer, header[0], data[0]);
			} else if (header[0] == HKGPU_SHADER) {
				shader_create(renderer, data, size);
			} else if (header[0] == HKGPU_PIPELINE) {
				pipeline_link(renderer, data, size);
			} else if (header[0] == HKGPU_UNIFORM || header[0] == HKGPU_UNIFORM_VALUE) {
				uniform_update(renderer, data, size, header[0] == HKGPU_UNIFORM_VALUE);
			} else if (header[0] == HKGPU_TARGET) {
				target_register(renderer, data, size);
			} else if (header[0] == HKGPU_DRAW || header[0] == HKGPU_DRAW_INDEXED) {
				int indexed = header[0] == HKGPU_DRAW_INDEXED;
				uint32_t vertex_bytes = native_vertex_bytes(data, size, indexed);
				if (!indexed || vertex_bytes != 0) {
					draw(renderer, data, size, first, element_offset, indexed ? vertex_bytes : 0);
					first += vertex_bytes / 64;
					if (indexed) element_offset += data[1];
				}
			} else if (header[0] == HKGPU_FRAME_END && size >= 8 && renderer->batch_draws) {
				ctrl->completed_frame = data[0];
				if (++renderer->frames == 1 || renderer->frames % 120 == 0) {
					__android_log_print(ANDROID_LOG_INFO, "HakiOS",
					    "iOS GPU processed %u command batches, %u CoreAnimation draws, %u with guest shaders, %u indexed, %llu vertex bytes avoided",
					    renderer->frames, renderer->draws, renderer->exact_draws, renderer->indexed_draws,
					    (unsigned long long)renderer->saved_vertex_bytes);
				}
				if (renderer->trace) {
					__android_log_print(ANDROID_LOG_INFO, "HakiOSLatency", "lat: gpu_batch %u %u %u %u %llu",
					    renderer->frames, renderer->batch_draws, renderer->compiled - renderer->frame_compiled,
					    renderer->linked - renderer->frame_linked, (unsigned long long)monotonic_nanos());
				}
				renderer->frame_compiled = renderer->compiled;
				renderer->frame_linked = renderer->linked;
				renderer->batch_draws = 0;
			}
			offset += length;
		}
		collect_errors(renderer, queue);
		renderer->decoded = ++consumed;
		if (!renderer->readback_fence) __atomic_store_n(&ctrl->epoch_host_ns, consumed, __ATOMIC_RELEASE);
	}
	if (pending) {
		glBindFramebuffer(GL_FRAMEBUFFER, 0);
		glActiveTexture(GL_TEXTURE0);
		glDisable(GL_BLEND);
		glDisable(GL_SCISSOR_TEST);
	}
	if (decoded_before != consumed) renderer->prioritized_without_commands = 0;
	uint32_t scanout = __atomic_load_n(&ctrl->create_seq, __ATOMIC_ACQUIRE);
	uint64_t processing = pending ? monotonic_nanos() - begin : 0;
	if (scanout == ctrl->create_status) {
		record_scanout(renderer, scanout, 0, processing);
		return 0;
	}
	uint32_t front = __atomic_load_n(&ctrl->front_surface, __ATOMIC_RELAXED);
	const uint64_t *direct_frame = (const void *)((const uint8_t *)ctrl + HAKIOS_APKGPU_DIRECT_FRAME_OFFSET);
	int direct = __atomic_load_n(direct_frame, __ATOMIC_ACQUIRE) == (((uint64_t)scanout << 32) | front);
	GLuint visible = 0;
	int composed = 0, split = 0;
	jint plan[8] = {-1};
	GLuint split_images[HAKIOS_APKGPU_LAYERS] = {0};
	uint64_t size = 0;
	if (planned_serial || layers_active(channel)) {
		band_stamps bands;
		unsigned serial = read_scene(channel, &scene, bands);
		if (!serial || scene.sequence != scanout || scene.generation != renderer->generation) return 0;
		struct composition_update update = {.slot = -1};
		if (serial != planned_serial || scanout != published)
			visible_mask = visible_layers(&renderer->planes, &scene, bounds);
		if (visible_mask < 0) return 0;
		if (!prepare_band_stamps(&scene, bands, bounds, (unsigned)visible_mask)) scene.band_plane = 0;
		struct hakios_apk_scene drawn = scene;
		split = split_plan && (*env)->GetArrayLength(env, split_plan) >= 8 &&
		    split_planes(renderer, &scene, visible_mask, plan, split_images);
		if (split) visible = split_images[0];
		else visible = present_layers(env, renderer, &drawn, pixels, stride, direct, &size, &update, bands,
		    bounds, visible_mask, NULL);
		__atomic_thread_fence(__ATOMIC_ACQUIRE);
		if (!visible || serial != __atomic_load_n(&channel->lock, __ATOMIC_ACQUIRE)) {
			if (scene.band_plane) memset(renderer->planes.uploaded_bands, 0, sizeof(band_stamps));
			return 0;
		}
		if (update.slot >= 0) {
			composed = 1;
			if (!update.reused) {
				struct composition_history *history = &renderer->planes.history[update.slot];
				history->scene = drawn;
				if (drawn.band_plane) memcpy(history->bands, bands, sizeof(band_stamps));
				memcpy(history->cpu_revision, update.cpu_revision, sizeof(history->cpu_revision));
				history->valid = 1;
			}
			if (drawn.band_plane && !update.cpu_output) {
				unsigned rows = hakios_apk_band_height(scene.height);
				for (unsigned i = 0; i * rows < scene.height; i++)
					if (bands[i]) renderer->planes.uploaded_bands[i] = bands[i];
			}
			if (renderer->trace) __android_log_print(ANDROID_LOG_INFO, "HakiOSLatency", "lat: compose %u %u %u %u",
			    scanout, update.repainted, scene.width * scene.height, update.uploaded);
		}
		track_scene_layers(&renderer->planes, &scene, 1);
	} else {
		unsigned newest = 0;
		for (unsigned i = 0; i < TARGET_COUNT; i++) {
			const struct render_target *target = &renderer->targets[i];
			if (front == 0 || target->surface != front) continue;
			struct texture *texture = texture_find(renderer, target->id);
			if (texture != NULL && texture->completed > newest && texture->completed <= renderer->frames) {
				visible = texture_image(texture);
				size = ((uint64_t)texture->width << 32) | texture->height;
				newest = texture->completed;
			}
		}
	}
	if (visible || !front) {
		if (renderer->retired != 0) glDeleteTextures(1, &renderer->retired);
		renderer->retired = 0;
		renderer->visible = visible;
		renderer->direct_size = direct ? size : 0;
		renderer->composed_frame = composed;
		renderer->split_mask = split ? (unsigned)visible_mask : 0;
		if (split) {
			renderer->split_scene = scene;
			renderer->split_scene.band_plane = 0;
			int upper = __builtin_ctz((unsigned)visible_mask & ~1u);
			renderer->split_scene.layers[upper].width = renderer->output_width;
			renderer->split_scene.layers[upper].height = renderer->output_height;
			memcpy(renderer->split_images, split_images, sizeof(split_images));
		}
		if (split_plan && (*env)->GetArrayLength(env, split_plan) > 0)
			(*env)->SetIntArrayRegion(env, split_plan, 0, split ? 8 : 1, plan);
		__atomic_store_n(&ctrl->create_status, scanout, __ATOMIC_RELEASE);
	}
	record_scanout(renderer, scanout, visible != 0, processing);
	return visible || !front ? (jlong)(((uint64_t)scanout << 32) | visible) : 0;
}

JNIEXPORT jlong JNICALL
Java_com_hakios_vm_GuestGpu_probeFrame(JNIEnv *env, jobject self, jlong handle, jobject buffer)
{
	struct hkgpu_ctrl *ctrl = shared_ring(env, buffer);
	if (!ctrl || !handle || ctrl->doorbell || ctrl->create_seq) return 0;
	struct hkgpu_apk_queue *queue = (void *)((uint8_t *)ctrl + HKGPU_APK_QUEUE_OFFSET);
	const struct {
		struct hkgpu_rec target;
		uint32_t dimensions[4];
		struct hkgpu_rec draw;
		uint32_t fields[48];
		struct hkgpu_rec end;
		uint32_t frame[4];
	} commands = {
		.target = {HKGPU_TARGET, 16, 0},
		.dimensions = {1, 1, 4, 4},
		.draw = {HKGPU_DRAW, 192, 0},
		.fields = {[1] = 1, [8] = 4, [9] = 4, [10] = 1, [12] = 1, [36] = 0x3f800000, [39] = 0x3f800000},
		.end = {HKGPU_FRAME_END, 16, 0},
		.frame = {1, 1}
	};
	memcpy((uint8_t *)ctrl + RING_OFFSET, &commands, sizeof(commands));
	queue->lengths[0] = sizeof(commands);
	ctrl->front_surface = 1;
	ctrl->create_seq = 1;
	ctrl->doorbell = 1;
	jlong result = Java_com_hakios_vm_GuestGpu_drain(env, self, handle, buffer, NULL, 0, NULL);
	if (ctrl->create_status != 1 || ctrl->completed_frame != 1 || queue->gl_error || !(GLuint)result) return 0;
	uint64_t fetch = !!(queue->host_caps & HKGPU_APK_CAP_FRAMEBUFFER_FETCH);
	return (jlong)((fetch << 32) | (GLuint)result);
}
