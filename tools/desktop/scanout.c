#define _GNU_SOURCE
#include <android/hardware_buffer.h>
#include <android/log.h>
#include <errno.h>
#include <fcntl.h>
#include <jni.h>
#include <poll.h>
#include <stddef.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/un.h>
#include <time.h>
#include <unistd.h>

#include "../../kernel/display_link.h"

enum { capacity = 1125 * 2436 * 4, slots = 3 };

struct Target {
    AHardwareBuffer *buffer;
    uint32_t stride, pending;
};

struct Scanout {
    int socket, visible;
    const uint8_t *source;
    struct Target targets[slots];
    uint32_t width, height, last;
    uint64_t submitted, shown, timed, bytes, copy_ns, ready_ns;
};

static int64_t nanos(void) {
    struct timespec now;
    clock_gettime(CLOCK_MONOTONIC, &now);
    return (int64_t)now.tv_sec * 1000000000 + now.tv_nsec;
}

static void dispose(struct Scanout *s) {
    if (s->socket >= 0) close(s->socket);
    if (s->source) munmap((void *)s->source, capacity * 2);
    for (int i = 0; i < slots; ++i)
        if (s->targets[i].buffer) AHardwareBuffer_release(s->targets[i].buffer);
    free(s);
}

static int feedback(struct Scanout *s, int wait_ms) {
    struct pollfd p = {s->socket, POLLIN, 0};
    int rc;
    do rc = poll(&p, 1, wait_ms); while (rc < 0 && errno == EINTR);
    if (rc <= 0) return rc;
    struct DisplayPacket reply;
    ssize_t n;
    do n = recv(s->socket, &reply, sizeof reply, MSG_DONTWAIT); while (n < 0 && errno == EINTR);
    if (n != sizeof reply) return -1;
    switch (reply.magic) {
        case kDisplayShowing:
            if (reply.c != kDisplayVersion || (!reply.a && !(reply.d & kDisplayShowingHidden))) return -1;
            s->visible = reply.a != 0;
            break;
        case kDisplayReleased:
            if (reply.b & kDisplayReleaseFence) return -1;
            for (int i = 0; i < slots; ++i)
                if (s->targets[i].pending == reply.a) s->targets[i].pending = 0;
            break;
        case kDisplayOnGlass:
            ++s->shown;
            break;
        case kDisplaySlack:
            s->ready_ns += reply.d;
            ++s->timed;
            break;
    }
    return 1;
}

static int transmit(int fd, struct DisplayPacket packet) {
    ssize_t n;
    do n = send(fd, &packet, sizeof packet, MSG_NOSIGNAL); while (n < 0 && errno == EINTR);
    return n == sizeof packet;
}

static int setup(struct Scanout *s, int fd) {
    struct stat info;
    const int seals = F_SEAL_GROW | F_SEAL_SHRINK;
    int flags = fcntl(fd, F_GET_SEALS);
    if (flags < 0 || (flags & seals) != seals || fstat(fd, &info) || info.st_size != capacity * 2) return 0;
    void *pixels = mmap(NULL, capacity * 2, PROT_READ, MAP_SHARED, fd, 0);
    if (pixels == MAP_FAILED) return 0;
    s->source = pixels;
    s->socket = socket(AF_UNIX, SOCK_SEQPACKET | SOCK_CLOEXEC, 0);
    if (s->socket < 0) return 0;
    struct sockaddr_un addr = {.sun_family = AF_UNIX};
    memcpy(addr.sun_path + 1, IDROID_DISPLAY_LINK_NAME, sizeof(IDROID_DISPLAY_LINK_NAME) - 1);
    struct timeval limit = {.tv_usec = 250000};
    if (setsockopt(s->socket, SOL_SOCKET, SO_SNDTIMEO, &limit, sizeof limit) ||
        connect(s->socket, (struct sockaddr *)&addr, offsetof(struct sockaddr_un, sun_path) + sizeof(IDROID_DISPLAY_LINK_NAME)))
        return 0;
    struct ucred peer;
    socklen_t size = sizeof peer;
    if (getsockopt(s->socket, SOL_SOCKET, SO_PEERCRED, &peer, &size) || peer.pid != getpid()) return 0;
    s->visible = -1;
    return feedback(s, 350) == 1 && s->visible >= 0;
}

static int allocate(struct Scanout *s, int i) {
    struct Target *t = &s->targets[i];
    AHardwareBuffer_Desc d = {
        .width = s->width, .height = s->height, .layers = 1,
        .format = AHARDWAREBUFFER_FORMAT_R8G8B8A8_UNORM,
        .usage = AHARDWAREBUFFER_USAGE_CPU_WRITE_OFTEN | AHARDWAREBUFFER_USAGE_GPU_SAMPLED_IMAGE |
                 AHARDWAREBUFFER_USAGE_COMPOSER_OVERLAY
    };
    if (AHardwareBuffer_allocate(&d, &t->buffer)) return 0;
    AHardwareBuffer_describe(t->buffer, &d);
    t->stride = d.stride;
    return d.stride >= s->width &&
           transmit(s->socket, (struct DisplayPacket){kDisplayBuffer, i + 1, 0, s->width, s->height}) &&
           !AHardwareBuffer_sendHandleToUnixSocket(t->buffer, s->socket);
}

static int target(struct Scanout *s) {
    int64_t deadline = nanos() + 250000000;
    for (;;) {
        int rc;
        while ((rc = feedback(s, 0)) > 0)
            if (nanos() >= deadline) return -1;
        if (rc < 0) return -1;
        if (!s->visible) return slots;
        for (int i = 0; i < slots; ++i)
            if (!s->targets[i].pending) return i;
        int64_t left = deadline - nanos();
        if (left <= 0 || feedback(s, (int)((left + 999999) / 1000000)) <= 0) return -1;
    }
}

static void report(struct Scanout *s) {
    __android_log_print(ANDROID_LOG_INFO, "AndOSScanout",
        "submitted=%llu displayed=%llu shared_bytes=%llu copy_us=%llu ready_to_present_us=%llu timed=%llu",
        (unsigned long long)s->submitted, (unsigned long long)s->shown, (unsigned long long)s->bytes,
        (unsigned long long)(s->submitted ? s->copy_ns / s->submitted / 1000 : 0),
        (unsigned long long)(s->timed ? s->ready_ns / s->timed / 1000 : 0), (unsigned long long)s->timed);
}

JNIEXPORT jlong JNICALL Java_dev_idroid_panel_SharedScanout_attach(JNIEnv *env, jclass cls, jint fd) {
    (void)env;
    (void)cls;
    struct Scanout *s = calloc(1, sizeof *s);
    if (!s) return 0;
    s->socket = -1;
    if (!setup(s, fd)) {
        dispose(s);
        return 0;
    }
    return (jlong)(uintptr_t)s;
}

JNIEXPORT jboolean JNICALL Java_dev_idroid_panel_SharedScanout_present(
        JNIEnv *env, jclass cls, jlong handle, jint width, jint height, jint sequence) {
    (void)env;
    (void)cls;
    struct Scanout *s = (struct Scanout *)(uintptr_t)handle;
    uint32_t seq = (uint32_t)sequence;
    if (!s || !seq || seq == s->last || width <= 0 || height <= 0 || width > capacity / 4 / height) return JNI_FALSE;
    if (s->width && (s->width != (uint32_t)width || s->height != (uint32_t)height)) return JNI_FALSE;
    s->width = width;
    s->height = height;
    s->last = seq;
    int i = target(s);
    if (i == slots) return JNI_TRUE;
    if (i < 0) return JNI_FALSE;
    struct Target *t = &s->targets[i];
    if (!t->buffer && !allocate(s, i)) return JNI_FALSE;
    int64_t start = nanos();
    void *mapped = NULL;
    if (AHardwareBuffer_lock(t->buffer, AHARDWAREBUFFER_USAGE_CPU_WRITE_OFTEN, -1, NULL, &mapped)) return JNI_FALSE;
    if (!mapped) {
        AHardwareBuffer_unlock(t->buffer, NULL);
        return JNI_FALSE;
    }
    const uint8_t *src = s->source + (seq & 1) * capacity;
    const size_t row = s->width * 4;
    if (t->stride == s->width) memcpy(mapped, src, row * height);
    else for (int y = 0; y < height; ++y)
        memcpy((uint8_t *)mapped + (size_t)y * t->stride * 4, src + y * row, row);
    if (AHardwareBuffer_unlock(t->buffer, NULL)) return JNI_FALSE;
    s->copy_ns += nanos() - start;
    if (!transmit(s->socket, (struct DisplayPacket){kDisplayFrame, i + 1, 0, seq,
            kDisplayGlassTime | kDisplayMeasure})) return JNI_FALSE;
    t->pending = seq;
    s->bytes += row * height;
    ++s->submitted;
    if (s->submitted == 1 || s->submitted % 120 == 0) report(s);
    return JNI_TRUE;
}

JNIEXPORT void JNICALL Java_dev_idroid_panel_SharedScanout_detach(JNIEnv *env, jclass cls, jlong handle) {
    (void)env;
    (void)cls;
    struct Scanout *s = (struct Scanout *)(uintptr_t)handle;
    if (s) {
        report(s);
        dispose(s);
    }
}
