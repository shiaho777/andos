#define HAKIOS_APK_GPU 1
#include "../../userland/src/vulkan_gl.c"
#include <assert.h>

static void
submit_batch(void)
{
	ring_doorbell();
	ctrl->epoch_host_ns = ctrl->doorbell;
}

static unsigned
records(unsigned op)
{
	unsigned slot = (ctrl->doorbell - 1) % HKGPU_APK_QUEUE_SLOTS, count = 0;
	const uint8_t *batch = ring + slot * HKGPU_APK_SLOT_BYTES;
	for (unsigned offset = 0; offset < apk_queue->lengths[slot];) {
		const struct hkgpu_rec *entry = (const void *)(batch + offset);
		count += entry->op == op;
		offset += sizeof(*entry) + entry->bytes;
	}
	return count;
}

static GLuint
compile_stage(GLenum stage)
{
	GLuint shader = glCreateShader(stage);
	const char *source = "void main() {}";
	assert(shader && glIsShader(shader));
	glShaderSource(shader, 1, &source, NULL);
	glCompileShader(shader);
	return shader;
}

static void
test_lifetime(void)
{
	for (unsigned i = 0; i < 1100; i++) {
		GLuint vertex = compile_stage(GL_VERTEX_SHADER);
		GLuint fragment = compile_stage(GL_FRAGMENT_SHADER);
		GLuint program = glCreateProgram();
		glAttachShader(program, vertex);
		glAttachShader(program, fragment);
		glLinkProgram(program);
		glUseProgram(program);
		glDeleteShader(vertex);
		glDeleteShader(fragment);
		GLint pending;
		glGetShaderiv(vertex, GL_DELETE_STATUS, &pending);
		assert(pending && glIsShader(vertex));
		glDetachShader(program, vertex);
		assert(!glIsShader(vertex) && glIsShader(fragment));
		assert(glGetUniformLocation(program, "value") == 0);
		glDeleteProgram(program);
		assert(glIsProgram(program));
		glUseProgram(0);
		assert(!glIsProgram(program) && !glIsShader(fragment));
		submit_batch();
		assert(records(HKGPU_APK_DELETE_SHADER) == 2 && records(HKGPU_APK_DELETE_PROGRAM) == 1);
	}
	GLuint live[MAX_SHADER];
	for (unsigned i = 0; i < MAX_SHADER; i++) assert((live[i] = glCreateProgram()) != 0);
	assert(glCreateProgram() == 0 && glGetError() == GL_OUT_OF_MEMORY);
	for (unsigned i = 0; i < MAX_SHADER; i++) glDeleteProgram(live[i]);
}

static void
test_contexts(void)
{
	struct hakios_gl *a = hakios_gl_create(3), *b = hakios_gl_create(3);
	assert(a && b && a->slot != b->slot);
	hakios_gl_make_current(a);
	glViewport(1, 2, 100, 200);
	glEnable(GL_BLEND);
	glActiveTexture(0x84c8);
	glBindTexture(GL_TEXTURE_2D, 41);
	glBindFramebuffer(GL_FRAMEBUFFER, 7);
	glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, 41, 0);
	glActiveTexture(0x84d0);
	hakios_gl_make_current(b);
	GLint values[4];
	glGetIntegerv(GL_VIEWPORT, values);
	assert(!values[2] && !glIsEnabled(GL_BLEND) && !glGetError());
	glViewport(3, 4, 300, 400);
	glBindFramebuffer(GL_FRAMEBUFFER, 7);
	glGetFramebufferAttachmentParameteriv(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_FRAMEBUFFER_ATTACHMENT_OBJECT_NAME, values);
	assert(values[0] == 0);
	hakios_gl_make_current(a);
	glGetIntegerv(GL_VIEWPORT, values);
	assert(values[0] == 1 && values[1] == 2 && values[2] == 100 && values[3] == 200);
	assert(glIsEnabled(GL_BLEND) && glGetError() == GL_INVALID_ENUM);
	glGetIntegerv(GL_TEXTURE_BINDING_2D, values);
	assert(values[0] == 41);
	glGetFramebufferAttachmentParameteriv(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_FRAMEBUFFER_ATTACHMENT_OBJECT_NAME, values);
	assert(values[0] == 41);
	GLuint vertex = compile_stage(GL_VERTEX_SHADER), fragment = compile_stage(GL_FRAGMENT_SHADER);
	GLuint program = glCreateProgram();
	glAttachShader(program, vertex);
	glAttachShader(program, fragment);
	glLinkProgram(program);
	glUseProgram(program);
	glDetachShader(program, vertex);
	glDeleteShader(vertex);
	GLint location = glGetUniformLocation(program, "value");
	submit_batch();
	uint64_t before = ctrl->doorbell;
	for (unsigned i = 0; i < 32; i++) glUniform1f(location, (float)i);
	submit_batch();
	assert(ctrl->doorbell == before + 1 && records(HKGPU_UNIFORM) + records(HKGPU_UNIFORM_VALUE) == 32);
	apk_queue->host_generation++;
	assert(apk_ensure_generation());
	assert(records(HKGPU_SHADER) == 2 && records(HKGPU_PIPELINE) == 1 && records(HKGPU_UNIFORM) == 1);
	hakios_gl_make_current(b);
	glUseProgram(program);
	glDeleteProgram(program);
	hakios_gl_destroy(a);
	assert(glIsProgram(program));
	glUseProgram(0);
	assert(!glIsProgram(program));
	hakios_gl_destroy(b);
}

int
main(void)
{
	static _Alignas(16) uint8_t memory[HKGPU_APK_LEGACY_SPAN];
	ctrl = (void *)memory;
	apk_queue = (void *)(memory + HKGPU_APK_QUEUE_OFFSET);
	ring = memory + (HKGPU_GL_RING_PA - HKGPU_GL_CTRL_PA);
	ctrl->features = 0x484b474c;
	apk_queue->host_generation = 1;
	apk_queue->host_caps = HKGPU_APK_CAP_RESOURCE_DELETE | HKGPU_APK_CAP_COMPACT_UNIFORM |
	    HKGPU_APK_CAP_TEXTURE_UNITS | HKGPU_APK_CAP_CONTEXT_ERRORS;
	assert(apk_ensure_generation());
	test_lifetime();
	test_contexts();
	puts("1100 object lifetimes, pool exhaustion, context switches, batched uniforms and detached shader replay passed");
	return 0;
}
