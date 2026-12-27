#ifndef _SYS_ANDOS_APKGPU_H_
#define _SYS_ANDOS_APKGPU_H_

#define ANDOS_APKGPU_NOTIFY_OFFSET 0x11cu
#define ANDOS_APKGPU_KICK_SELECTOR 0x484b4701u
#define ANDOS_APKGPU_WAKE_BYTE 0x1eu

#define ANDOS_APKGPU_WAIT_SELECTOR 0x484b4702u
#define ANDOS_APKGPU_COMPLETE_BYTE 0x1du
#define ANDOS_APKGPU_REFRESH_BYTE 0x1cu
#define ANDOS_APKGPU_WAITER_OFFSET 0x400u
#define ANDOS_APKGPU_ONLINE_OFFSET 0x404u
#define ANDOS_APKGPU_DIRECT_FRAME_OFFSET 0x408u
#define ANDOS_APKGPU_REQUESTED_HZ_OFFSET 0x410u
#define ANDOS_APKGPU_APPLIED_HZ_OFFSET 0x414u
#define ANDOS_APKGPU_CONSUMED_OFFSET 48u
#define ANDOS_APKGPU_GENERATION_OFFSET 0x120u

#define ANDOS_APK_WIFI_STATE_OFFSET 0xf00u
#define ANDOS_APK_WIFI_REQUEST_OFFSET 0xf04u
#define ANDOS_APK_WIFI_TAG 0x484b5700u
#define ANDOS_APK_WIFI_TAG_MASK 0xffffff00u
#define ANDOS_APK_WIFI_MANAGE 1u

#define ANDOS_APKGPU_LAYER_OFFSET 0x420u
#define ANDOS_APKGPU_LAYER_MAGIC 0x484b4c31u
#define ANDOS_APKGPU_LAYER_CAP 8192u
#define ANDOS_APKGPU_BAND_CAP 16384u
#define ANDOS_APKGPU_BANDS 64u
#define ANDOS_APKGPU_HOST_CAPS_OFFSET 0x118u
#define ANDOS_APKGPU_SURFACE_SELECTOR 0x484b4703u
#define ANDOS_APKGPU_VSYNC_TRACE_SELECTOR 0x484b4704u

enum {
	ANDOS_VSYNC_DEADLINE = 6,
	ANDOS_VSYNC_PERIOD,
	ANDOS_VSYNC_FIRED,
	ANDOS_VSYNC_SEND,
	ANDOS_VSYNC_TRACE_ARGS
};
#define ANDOS_APKGPU_LAYERS 4u

struct andos_apk_layer {
	unsigned int surface, version, texture, width, height;
	int source[4], destination[4];
	unsigned int reserved;
	unsigned long long ticket;
};

struct andos_apk_scene {
	unsigned int sequence, generation, width, height;
	unsigned int linear, band_plane;
	struct andos_apk_layer layers[ANDOS_APKGPU_LAYERS];
};

struct andos_apk_layer_channel {
	unsigned int kernel, client, lock, reserved;
	struct andos_apk_scene scene;
	unsigned long long bands[ANDOS_APKGPU_BANDS];
};

static inline unsigned int
andos_apk_band_height(unsigned int height)
{
	return (height + ANDOS_APKGPU_BANDS - 1) / ANDOS_APKGPU_BANDS;
}

#endif
