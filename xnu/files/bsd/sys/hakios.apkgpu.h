#ifndef _SYS_HAKIOS_APKGPU_H_
#define _SYS_HAKIOS_APKGPU_H_

#define HAKIOS_APKGPU_NOTIFY_OFFSET 0x11cu
#define HAKIOS_APKGPU_KICK_SELECTOR 0x484b4701u
#define HAKIOS_APKGPU_WAKE_BYTE 0x1eu

#define HAKIOS_APKGPU_WAIT_SELECTOR 0x484b4702u
#define HAKIOS_APKGPU_COMPLETE_BYTE 0x1du
#define HAKIOS_APKGPU_REFRESH_BYTE 0x1cu
#define HAKIOS_APKGPU_WAITER_OFFSET 0x400u
#define HAKIOS_APKGPU_ONLINE_OFFSET 0x404u
#define HAKIOS_APKGPU_DIRECT_FRAME_OFFSET 0x408u
#define HAKIOS_APKGPU_REQUESTED_HZ_OFFSET 0x410u
#define HAKIOS_APKGPU_APPLIED_HZ_OFFSET 0x414u
#define HAKIOS_APKGPU_CONSUMED_OFFSET 48u
#define HAKIOS_APKGPU_GENERATION_OFFSET 0x120u

#define HAKIOS_APK_WIFI_STATE_OFFSET 0xf00u
#define HAKIOS_APK_WIFI_REQUEST_OFFSET 0xf04u
#define HAKIOS_APK_WIFI_TAG 0x484b5700u
#define HAKIOS_APK_WIFI_TAG_MASK 0xffffff00u
#define HAKIOS_APK_WIFI_MANAGE 1u

#define HAKIOS_APKGPU_LAYER_OFFSET 0x420u
#define HAKIOS_APKGPU_LAYER_MAGIC 0x484b4c31u
#define HAKIOS_APKGPU_LAYER_CAP 8192u
#define HAKIOS_APKGPU_BAND_CAP 16384u
#define HAKIOS_APKGPU_BANDS 64u
#define HAKIOS_APKGPU_HOST_CAPS_OFFSET 0x118u
#define HAKIOS_APKGPU_SURFACE_SELECTOR 0x484b4703u
#define HAKIOS_APKGPU_VSYNC_TRACE_SELECTOR 0x484b4704u

enum {
	HAKIOS_VSYNC_DEADLINE = 6,
	HAKIOS_VSYNC_PERIOD,
	HAKIOS_VSYNC_FIRED,
	HAKIOS_VSYNC_SEND,
	HAKIOS_VSYNC_TRACE_ARGS
};
#define HAKIOS_APKGPU_LAYERS 4u

struct hakios_apk_layer {
	unsigned int surface, version, texture, width, height;
	int source[4], destination[4];
	unsigned int reserved;
	unsigned long long ticket;
};

struct hakios_apk_scene {
	unsigned int sequence, generation, width, height;
	unsigned int linear, band_plane;
	struct hakios_apk_layer layers[HAKIOS_APKGPU_LAYERS];
};

struct hakios_apk_layer_channel {
	unsigned int kernel, client, lock, reserved;
	struct hakios_apk_scene scene;
	unsigned long long bands[HAKIOS_APKGPU_BANDS];
};

static inline unsigned int
hakios_apk_band_height(unsigned int height)
{
	return (height + HAKIOS_APKGPU_BANDS - 1) / HAKIOS_APKGPU_BANDS;
}

#endif
