#include <EGL/egl.h>
#include <EGL/eglext.h>
#include <jni.h>
#include <android/bitmap.h>
#include <errno.h>
#include <fcntl.h>
#include <linux/kvm.h>
#include <stdint.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/socket.h>
#include <unistd.h>
#include "hakios.apktouch.h"
#include "hkgpu.h"
#include "hakios.apkgpu.h"

_Static_assert(offsetof(struct hkgpu_ctrl, epoch_host_ns) == HAKIOS_APKGPU_CONSUMED_OFFSET &&
    HKGPU_APK_QUEUE_OFFSET + offsetof(struct hkgpu_apk_queue, host_generation) == HAKIOS_APKGPU_GENERATION_OFFSET &&
    HKGPU_APK_QUEUE_OFFSET + sizeof(struct hkgpu_apk_queue) <= HAKIOS_APKGPU_WAITER_OFFSET &&
    HAKIOS_APKGPU_WAITER_OFFSET + 4 <= HAKIOS_APKGPU_ONLINE_OFFSET &&
    HAKIOS_APKGPU_ONLINE_OFFSET + 4 <= HAKIOS_APKGPU_DIRECT_FRAME_OFFSET &&
    HAKIOS_APKGPU_DIRECT_FRAME_OFFSET + 8 <= HAKIOS_APK_TOUCH_OFFSET, "GPU completion layout");

_Static_assert(HAKIOS_APKGPU_DIRECT_FRAME_OFFSET + 8 <= HAKIOS_APKGPU_REQUESTED_HZ_OFFSET &&
    HAKIOS_APKGPU_REQUESTED_HZ_OFFSET + 4 == HAKIOS_APKGPU_APPLIED_HZ_OFFSET &&
    HAKIOS_APKGPU_APPLIED_HZ_OFFSET + 4 <= HAKIOS_APKGPU_LAYER_OFFSET, "refresh layout");

_Static_assert(HAKIOS_APKGPU_LAYER_OFFSET + sizeof(struct hakios_apk_layer_channel) <= HAKIOS_APK_WIFI_STATE_OFFSET &&
    HAKIOS_APK_WIFI_STATE_OFFSET + 4 == HAKIOS_APK_WIFI_REQUEST_OFFSET &&
    HAKIOS_APK_WIFI_REQUEST_OFFSET + 4 <= HAKIOS_APK_TOUCH_OFFSET, "Wi-Fi channel layout");

static uint32_t *
wifi_words(JNIEnv *env, jobject buffer)
{
	uint8_t *base = (*env)->GetDirectBufferAddress(env, buffer);
	if (!base || ((uintptr_t)base & 3) ||
	    (*env)->GetDirectBufferCapacity(env, buffer) < HAKIOS_APK_WIFI_REQUEST_OFFSET + 4) return NULL;
	return (uint32_t *)(base + HAKIOS_APK_WIFI_STATE_OFFSET);
}

JNIEXPORT void JNICALL
Java_com_hakios_vm_SharedScanout_writeWifiState(JNIEnv *env, jobject self, jobject buffer, jint state)
{
	(void)self;
	uint32_t *words = wifi_words(env, buffer);
	if (words && state >= 0 && state <= 255)
		__atomic_store_n(words, HAKIOS_APK_WIFI_TAG | (uint32_t)state, __ATOMIC_RELEASE);
}

JNIEXPORT jboolean JNICALL
Java_com_hakios_vm_SharedScanout_takeWifiPanelRequest(JNIEnv *env, jobject self, jobject buffer)
{
	(void)self;
	uint32_t *words = wifi_words(env, buffer);
	if (!words || !__atomic_load_n(words + 1, __ATOMIC_ACQUIRE)) return JNI_FALSE;
	return __atomic_exchange_n(words + 1, 0, __ATOMIC_ACQ_REL) == HAKIOS_APK_WIFI_MANAGE;
}

JNIEXPORT void JNICALL
Java_com_hakios_vm_SharedScanout_signalCompletion(JNIEnv *env, jobject self, jobject buffer, jint fd)
{
	(void)self;
	if (fd < 0 || (*env)->GetDirectBufferCapacity(env, buffer) < HAKIOS_APKGPU_WAITER_OFFSET + 4) return;
	uint8_t *base = (*env)->GetDirectBufferAddress(env, buffer);
	uint32_t *armed = (void *)(base + HAKIOS_APKGPU_WAITER_OFFSET);
	__atomic_thread_fence(__ATOMIC_SEQ_CST);
	if (!__atomic_load_n(armed, __ATOMIC_ACQUIRE) || !__atomic_exchange_n(armed, 0, __ATOMIC_ACQ_REL)) return;
	const uint8_t wake = HAKIOS_APKGPU_COMPLETE_BYTE;
	if (send(fd, &wake, 1, MSG_DONTWAIT | MSG_NOSIGNAL) != 1) __atomic_store_n(armed, 1, __ATOMIC_RELEASE);
}

_Static_assert(HAKIOS_APK_TOUCH_OFFSET >= HKGPU_APK_QUEUE_OFFSET + sizeof(struct hkgpu_apk_queue) &&
    HAKIOS_APK_TOUCH_OFFSET + sizeof(struct hakios_apk_touch_queue) <= HKGPU_APK_READBACK_OFFSET,
    "APK input and GPU queues overlap");

JNIEXPORT jint JNICALL
Java_com_hakios_vm_QemuLauncher_probeKvm(JNIEnv *env, jobject self)
{
	(void)env;
	(void)self;
	int device = open("/dev/kvm", O_RDWR | O_CLOEXEC);
	if (device < 0) return errno == ENOENT ? 1 : errno == EACCES || errno == EPERM ? 2 : 3;
	if (ioctl(device, KVM_GET_API_VERSION, 0) != KVM_API_VERSION) {
		close(device);
		return 4;
	}
	int vm = ioctl(device, KVM_CREATE_VM, 0);
	close(device);
	if (vm < 0) return 5;
	close(vm);
	return 0;
}

JNIEXPORT jint JNICALL
Java_com_hakios_vm_SharedScanout_readSequence(JNIEnv *env, jobject self, jobject pixels, jint offset)
{
	(void)self;
	uint8_t *base = (*env)->GetDirectBufferAddress(env, pixels);
	jlong length = (*env)->GetDirectBufferCapacity(env, pixels);
	if (base == NULL || offset < 0 || offset > length - 8 || ((uintptr_t)(base + offset) & 3) != 0) {
		return 0;
	}
	const uint32_t *words = (const uint32_t *)(base + offset);
	__atomic_thread_fence(__ATOMIC_ACQ_REL);
	if (__atomic_load_n(words, __ATOMIC_RELAXED) != 0x484b5343) {
		return 0;
	}
	return (jint)__atomic_load_n(words + 1, __ATOMIC_ACQUIRE);
}

JNIEXPORT jboolean JNICALL
Java_com_hakios_vm_SharedScanout_copyPanel(JNIEnv *env, jobject self, jobject pixels, jint stride,
    jobject bitmap, jint expected)
{
	AndroidBitmapInfo info;
	if (AndroidBitmap_getInfo(env, bitmap, &info) != ANDROID_BITMAP_RESULT_SUCCESS ||
	    info.format != ANDROID_BITMAP_FORMAT_RGBA_8888 || !info.width || !info.height ||
	    info.width > 4096 || info.height > 4096 || info.stride < info.width * 4 || (info.stride & 3) ||
	    stride < (jint)info.width * 4 + 8 || (stride & 3) || !expected || (expected & 1)) return JNI_FALSE;
	const uint8_t *base = (*env)->GetDirectBufferAddress(env, pixels);
	if (!base || ((uintptr_t)base & 3) ||
	    (*env)->GetDirectBufferCapacity(env, pixels) < (jlong)stride * info.height) return JNI_FALSE;
	if (Java_com_hakios_vm_SharedScanout_readSequence(env, self, pixels, info.width * 4) != expected)
		return JNI_FALSE;
	void *dst;
	if (AndroidBitmap_lockPixels(env, bitmap, &dst) != ANDROID_BITMAP_RESULT_SUCCESS) return JNI_FALSE;
	for (unsigned y = 0; y < info.height; ++y) {
		const uint32_t *src = (const uint32_t *)(base + (size_t)y * stride);
		uint32_t *row = (uint32_t *)((uint8_t *)dst + (size_t)y * info.stride);
		for (unsigned x = 0; x < info.width; ++x) {
			uint32_t color = src[x];
			row[x] = 0xff000000u | ((color & 0xffu) << 16) | (color & 0xff00u) | ((color >> 16) & 0xffu);
		}
	}
	if (AndroidBitmap_unlockPixels(env, bitmap) != ANDROID_BITMAP_RESULT_SUCCESS) return JNI_FALSE;
	return Java_com_hakios_vm_SharedScanout_readSequence(env, self, pixels, info.width * 4) == expected;
}

static struct hakios_apk_touch_queue *
touch_queue(JNIEnv *env, jobject buffer)
{
	uint8_t *base = (*env)->GetDirectBufferAddress(env, buffer);
	jlong length = (*env)->GetDirectBufferCapacity(env, buffer);
	if (base == NULL || length < (jlong)(HAKIOS_APK_TOUCH_OFFSET + sizeof(struct hakios_apk_touch_queue)) ||
	    ((uintptr_t)base & 3) != 0) return NULL;
	struct hakios_apk_touch_queue *queue = (void *)(base + HAKIOS_APK_TOUCH_OFFSET);
	return __atomic_load_n(&queue->magic, __ATOMIC_ACQUIRE) == HAKIOS_APK_TOUCH_MAGIC ? queue : NULL;
}

JNIEXPORT jboolean JNICALL
Java_com_hakios_vm_SharedScanout_touchAvailable(JNIEnv *env, jobject self, jobject buffer)
{
	(void)self;
	return touch_queue(env, buffer) != NULL;
}

static void
touch_wake(int fd, struct hakios_apk_touch_queue *queue)
{
	if (fd < 0 || !(__atomic_load_n(&queue->notify_ready, __ATOMIC_ACQUIRE) & HAKIOS_APK_NOTIFY_TOUCH) ||
	    __atomic_exchange_n(&queue->notify_armed, 1, __ATOMIC_ACQ_REL)) return;
	const uint8_t wake = 0x1f;
	if (send(fd, &wake, sizeof(wake), MSG_DONTWAIT | MSG_NOSIGNAL) != sizeof(wake)) {
		__atomic_store_n(&queue->notify_armed, 0, __ATOMIC_RELEASE);
	}
}

static void
refresh_wake(int fd, const struct hakios_apk_touch_queue *queue)
{
	if (!queue || !(__atomic_load_n(&queue->notify_ready, __ATOMIC_ACQUIRE) & HAKIOS_APK_NOTIFY_REFRESH)) return;
	const uint8_t wake = HAKIOS_APKGPU_REFRESH_BYTE;
	send(fd, &wake, sizeof(wake), MSG_DONTWAIT | MSG_NOSIGNAL);
}

JNIEXPORT void JNICALL
Java_com_hakios_vm_SharedScanout_writeRefreshRate(JNIEnv *env, jobject self, jobject buffer, jint fd, jint hz)
{
	(void)self;
	jlong length = (*env)->GetDirectBufferCapacity(env, buffer);
	if (hz < 1 || hz > 240 || length < HAKIOS_APKGPU_REQUESTED_HZ_OFFSET + 4) return;
	uint8_t *base = (*env)->GetDirectBufferAddress(env, buffer);
	if (!base || ((uintptr_t)base & 3)) return;
	uint32_t previous = __atomic_exchange_n((uint32_t *)(base + HAKIOS_APKGPU_REQUESTED_HZ_OFFSET), (uint32_t)hz, __ATOMIC_ACQ_REL);
	if (fd < 0 || previous == (uint32_t)hz || length < HAKIOS_APKGPU_APPLIED_HZ_OFFSET + 4) return;
	uint32_t applied = __atomic_load_n((uint32_t *)(base + HAKIOS_APKGPU_APPLIED_HZ_OFFSET), __ATOMIC_ACQUIRE);
	if (!applied || (!previous && applied == (uint32_t)hz)) return;
	refresh_wake(fd, touch_queue(env, buffer));
}

JNIEXPORT void JNICALL
Java_com_hakios_vm_SharedScanout_setNotificationSocket(JNIEnv *env, jobject self, jobject buffer, jint fd)
{
	(void)self;
	if ((*env)->GetDirectBufferCapacity(env, buffer) < HAKIOS_APKGPU_ONLINE_OFFSET + 4) return;
	uint8_t *base = (*env)->GetDirectBufferAddress(env, buffer);
	if (!base || ((uintptr_t)base & 3)) return;
	__atomic_store_n((uint32_t *)(base + HAKIOS_APKGPU_ONLINE_OFFSET), fd >= 0, __ATOMIC_RELEASE);
	if (fd < 0) return;
	struct hakios_apk_touch_queue *queue = touch_queue(env, buffer);
	if (!queue) return;
	uint32_t hz = __atomic_load_n((uint32_t *)(base + HAKIOS_APKGPU_REQUESTED_HZ_OFFSET), __ATOMIC_ACQUIRE);
	uint32_t applied = __atomic_load_n((uint32_t *)(base + HAKIOS_APKGPU_APPLIED_HZ_OFFSET), __ATOMIC_ACQUIRE);
	if (applied && hz >= 1 && hz <= 240 && hz != applied) refresh_wake(fd, queue);
	__atomic_store_n(&queue->notify_armed, 0, __ATOMIC_RELEASE);
	if (__atomic_load_n(&queue->write, __ATOMIC_ACQUIRE) != __atomic_load_n(&queue->read, __ATOMIC_ACQUIRE) ||
	    __atomic_load_n(&queue->cancel, __ATOMIC_ACQUIRE) ||
	    __atomic_load_n(&queue->clock_request, __ATOMIC_ACQUIRE) != __atomic_load_n(&queue->clock_reply, __ATOMIC_ACQUIRE))
		touch_wake(fd, queue);
}

JNIEXPORT jlong JNICALL
Java_com_hakios_vm_SharedScanout_writeTouches(JNIEnv *env, jobject self, jobject buffer, jint socket,
    jint active, jintArray positions, jlong event_ms, jlong queued_ms)
{
	(void)self;
	struct hakios_apk_touch_queue *queue = touch_queue(env, buffer);
	if (queue == NULL || positions == NULL || (*env)->GetArrayLength(env, positions) != HAKIOS_APK_TOUCH_CONTACTS ||
	    __atomic_load_n(&queue->cancel, __ATOMIC_ACQUIRE) != 0) return 0;
	uint32_t write = __atomic_load_n(&queue->write, __ATOMIC_RELAXED);
	if (write - __atomic_load_n(&queue->read, __ATOMIC_ACQUIRE) >= HAKIOS_APK_TOUCH_FRAMES) {
		__atomic_store_n(&queue->cancel, 1, __ATOMIC_RELEASE);
		touch_wake(socket, queue);
		return 0;
	}
	struct hakios_apk_touch_frame *frame = &queue->frames[write % HAKIOS_APK_TOUCH_FRAMES];
	jint coordinates[HAKIOS_APK_TOUCH_CONTACTS];
	(*env)->GetIntArrayRegion(env, positions, 0, HAKIOS_APK_TOUCH_CONTACTS, coordinates);
	if ((*env)->ExceptionCheck(env)) return 0;
	for (unsigned finger = 0; finger < HAKIOS_APK_TOUCH_CONTACTS; finger++) {
		frame->positions[finger] = (uint32_t)coordinates[finger];
	}
	frame->active = (uint32_t)active & ((1u << HAKIOS_APK_TOUCH_CONTACTS) - 1);
	frame->event_ms = (uint32_t)event_ms;
	frame->queued_ms = (uint32_t)queued_ms;
	__atomic_store_n(&queue->write, write + 1, __ATOMIC_RELEASE);
	touch_wake(socket, queue);
	return (jlong)write + 1;
}

JNIEXPORT jboolean JNICALL
Java_com_hakios_vm_SharedScanout_requestClock(JNIEnv *env, jobject self, jobject buffer, jint socket, jint request)
{
	(void)self;
	struct hakios_apk_touch_queue *queue = touch_queue(env, buffer);
	if (queue == NULL) return JNI_FALSE;
	__atomic_store_n(&queue->clock_request, (uint32_t)request, __ATOMIC_RELEASE);
	touch_wake(socket, queue);
	return JNI_TRUE;
}

JNIEXPORT jlong JNICALL
Java_com_hakios_vm_SharedScanout_readClock(JNIEnv *env, jobject self, jobject buffer, jint request)
{
	(void)self;
	struct hakios_apk_touch_queue *queue = touch_queue(env, buffer);
	if (queue == NULL || __atomic_load_n(&queue->clock_reply, __ATOMIC_ACQUIRE) != (uint32_t)request) return -1;
	return (jlong)__atomic_load_n(&queue->clock_guest_us, __ATOMIC_RELAXED);
}

JNIEXPORT jint JNICALL
Java_com_hakios_vm_ApkFrameTrace_enableTimestamps(JNIEnv *env, jobject self)
{
	(void)env;
	(void)self;
	EGLDisplay display = eglGetCurrentDisplay();
	EGLSurface surface = eglGetCurrentSurface(EGL_DRAW);
	if (display == EGL_NO_DISPLAY || surface == EGL_NO_SURFACE) return 0;
	const char *extensions = eglQueryString(display, EGL_EXTENSIONS);
	if (extensions == NULL || strstr(extensions, "EGL_ANDROID_get_frame_timestamps") == NULL) return 0;
	PFNEGLGETFRAMETIMESTAMPSUPPORTEDANDROIDPROC supported =
	    (PFNEGLGETFRAMETIMESTAMPSUPPORTEDANDROIDPROC)eglGetProcAddress("eglGetFrameTimestampSupportedANDROID");
	if (supported == NULL || !eglSurfaceAttrib(display, surface, EGL_TIMESTAMPS_ANDROID, EGL_TRUE)) return 0;
	return (supported(display, surface, EGL_RENDERING_COMPLETE_TIME_ANDROID) ? 1 : 0) |
	    (supported(display, surface, EGL_DISPLAY_PRESENT_TIME_ANDROID) ? 2 : 0);
}

JNIEXPORT jlong JNICALL
Java_com_hakios_vm_ApkFrameTrace_nextFrameId(JNIEnv *env, jobject self)
{
	(void)env;
	(void)self;
	PFNEGLGETNEXTFRAMEIDANDROIDPROC next =
	    (PFNEGLGETNEXTFRAMEIDANDROIDPROC)eglGetProcAddress("eglGetNextFrameIdANDROID");
	EGLuint64KHR id;
	return next != NULL && next(eglGetCurrentDisplay(), eglGetCurrentSurface(EGL_DRAW), &id) ? (jlong)id : -1;
}

JNIEXPORT jboolean JNICALL
Java_com_hakios_vm_ApkFrameTrace_readTimestamps(JNIEnv *env, jobject self, jlong frame, jint capabilities, jlongArray output)
{
	(void)self;
	PFNEGLGETFRAMETIMESTAMPSANDROIDPROC read =
	    (PFNEGLGETFRAMETIMESTAMPSANDROIDPROC)eglGetProcAddress("eglGetFrameTimestampsANDROID");
	EGLint names[2];
	EGLnsecsANDROID values[2];
	jlong timestamps[2] = { EGL_TIMESTAMP_INVALID_ANDROID, EGL_TIMESTAMP_INVALID_ANDROID };
	EGLint count = 0;
	if (capabilities & 1) names[count++] = EGL_RENDERING_COMPLETE_TIME_ANDROID;
	if (capabilities & 2) names[count++] = EGL_DISPLAY_PRESENT_TIME_ANDROID;
	if (read == NULL || count == 0 ||
	    !read(eglGetCurrentDisplay(), eglGetCurrentSurface(EGL_DRAW), (EGLuint64KHR)frame, count, names, values)) {
		return JNI_FALSE;
	}
	if (capabilities & 1) timestamps[0] = values[0];
	if (capabilities & 2) timestamps[1] = values[count - 1];
	(*env)->SetLongArrayRegion(env, output, 0, 2, timestamps);
	return JNI_TRUE;
}
