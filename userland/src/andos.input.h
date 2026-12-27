/*
 * /dev/andos-touch: touch samples on their way from whoever produces them to the
 * program that turns them into HID events for the window server.
 *
 * iOS expects touches from Apple's multitouch driver through IOHIDFamily; neither exists
 * here. Instead a producer -- a kernel driver for a real touch controller or for an emulated
 * pointer, or a user program replaying a script -- posts samples, and code of ours running
 * inside backboardd reads them and synthesizes the events. Both sides use the same record.
 *
 *   write(): one or more records (time is ignored; the kernel stamps them)
 *   read():  blocks until there is at least one record, returns as many whole ones as fit
 */
#ifndef _SYS_ANDOS_INPUT_H_
#define _SYS_ANDOS_INPUT_H_

#include <stdint.h>

#define ANDOS_TOUCH_DEVICE    "/dev/andos-touch"

#define ANDOS_TOUCH_DOWN      1       /* a finger has landed */
#define ANDOS_TOUCH_MOVE      2
#define ANDOS_TOUCH_UP        3       /* it has lifted (x, y: where it was last) */
#define ANDOS_BUTTON_DOWN     4       /* a hardware button; `finger` says which (ANDOS_BUTTON_*), x and y are 0 */
#define ANDOS_BUTTON_UP       5

#define ANDOS_BUTTON_LOCK     1       /* the side button */
#define ANDOS_BUTTON_VOLUME_UP 2
#define ANDOS_BUTTON_VOLUME_DOWN 3
#define ANDOS_BUTTON_HOME     4

struct andos_touch {
	uint64_t time;                  /* mach_absolute_time() when the sample was posted */
	uint32_t type;                  /* ANDOS_TOUCH_* or ANDOS_BUTTON_DOWN/UP */
	uint32_t finger;                /* which finger, from 0 (or which button) */
	uint32_t x, y;                  /* position on the display, 0 = left/top edge, 65535 = right/bottom edge */
};

#ifdef KERNEL
/* For drivers; not from interrupt context. */
void andos_touch_post(uint32_t type, uint32_t finger, uint32_t x, uint32_t y);
void andos_input_init(void);
void andos_virtio_input_init(void);   /* boot-arg virtio_input=1: QEMU's virtio pointer and keyboard */
void andos_goodix_init(void);         /* boot-arg touchscreen=1: the phone's touch screen */
void andos_cpufreq_init(void);        /* boot-arg cpufreq=1: the phone's processor at full speed */
#endif

#endif /* _SYS_ANDOS_INPUT_H_ */
