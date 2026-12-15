#ifndef _SYS_HAKIOS_APKTOUCH_H_
#define _SYS_HAKIOS_APKTOUCH_H_

#include <stdint.h>

#define HAKIOS_APK_TOUCH_OFFSET 0x1000u
#define HAKIOS_APK_TOUCH_MAGIC 0x484b5432u
#define HAKIOS_APK_TOUCH_CONTACTS 10u
#define HAKIOS_APK_TOUCH_FRAMES 64u
#define HAKIOS_APK_NOTIFY_TOUCH 1u
#define HAKIOS_APK_NOTIFY_REFRESH 2u

struct hakios_apk_touch_frame {
	uint32_t active;
	uint32_t positions[HAKIOS_APK_TOUCH_CONTACTS];
	uint32_t event_ms;
	uint32_t queued_ms;
};

struct hakios_apk_touch_queue {
	uint32_t magic;
	uint32_t read;
	uint32_t write;
	uint32_t cancel;
	struct hakios_apk_touch_frame frames[HAKIOS_APK_TOUCH_FRAMES];
	uint64_t clock_guest_us;
	uint32_t clock_request;
	uint32_t clock_reply;
	uint32_t notify_ready;
	uint32_t notify_armed;
};

_Static_assert(sizeof(struct hakios_apk_touch_queue) <= 0x1000u, "APK touch queue is too large");

#endif
