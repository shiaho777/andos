/*
 * Virtio input devices as a source of touches and buttons (see sys/hakios.input.h).
 *
 * Under QEMU's "virt" machine a "virtio-tablet-device" stands for the touch screen (the pointer
 * with its button held is a finger) and a "virtio-keyboard-device" for the phone's buttons. They
 * sit on the machine's virtio-mmio bus, which must be the current one, not "legacy"
 * (-global virtio-mmio.force-legacy=false). Only with boot-arg virtio_input=1: the bus address
 * is QEMU's and means nothing on the phone.
 *
 * No interrupt is used; the event queues are looked at 125 times a second.
 *
 * The keyboard is also a way to tell the kernel something from the host while the system runs:
 * F12, a process name, Enter prints where every thread of that process is (ustacks_now(); the
 * host side is "qemu/touch.py stacks NAME"). F11 is five fingers on the screen for as long as it
 * is held, which is how the way out in hakios.input.c is tried ("qemu/touch.py key fivefingers 2000").
 */
#include <kern/clock.h>
#include <kern/thread_call.h>
#include <kern/sched_prim.h>
#include <sys/hakios.apkgpu.h>
#include <libkern/libkern.h>
#include <mach/mach_types.h>
#include <mach/vm_param.h>
#include <pexpert/pexpert.h>
#include <sys/hakios.apktouch.h>
#include <sys/hakios.input.h>
#include <sys/hakios.virtio_blk.h>
#include <sys/sysctl.h>
#include <sys/systm.h>
#include <vm/vm_kern.h>
#include <vm/memory_types.h>

extern vm_offset_t ml_io_map(vm_offset_t phys_addr, vm_size_t size);
extern vm_offset_t ml_io_map_unmappable(vm_offset_t phys_addr, vm_size_t size, unsigned int flags);
extern uint64_t kvtophys(vm_offset_t va);       /* pmap_paddr_t */
extern void hakios_tl(const char *format, ...) __printflike(1, 2);
extern void hakios_apk_apply_refresh(uint32_t hz);
extern void thread_runnable_and_run_self(uint64_t *runnable, uint64_t *run);
extern kern_return_t gic_v3_spi_attach(uint32_t intid, bool edge, void (*handler)(void *, uint32_t), void *context);

static uint32_t apk_latency;
static uint8_t *apk_wifi_page;

static int
apk_android_wifi SYSCTL_HANDLER_ARGS
{
	uint8_t *page = __atomic_load_n(&apk_wifi_page, __ATOMIC_ACQUIRE);
	if (!page) return ENOTSUP;
	uint32_t status = __atomic_load_n((uint32_t *)(page + HAKIOS_APK_WIFI_STATE_OFFSET), __ATOMIC_ACQUIRE);
	if ((status & HAKIOS_APK_WIFI_TAG_MASK) != HAKIOS_APK_WIFI_TAG) status = 0;
	int error = SYSCTL_OUT(req, &status, sizeof(status));
	if (error || !req->newptr) return error;
	uint32_t action;
	if (req->newlen != sizeof(action)) return EINVAL;
	error = SYSCTL_IN(req, &action, sizeof(action));
	if (error) return error;
	if (action != HAKIOS_APK_WIFI_MANAGE) return EINVAL;
	if (!status) return EAGAIN;
	__atomic_store_n((uint32_t *)(page + HAKIOS_APK_WIFI_REQUEST_OFFSET), action, __ATOMIC_RELEASE);
	return 0;
}

SYSCTL_PROC(_kern, OID_AUTO, hakios_android_wifi, CTLTYPE_INT | CTLFLAG_RW | CTLFLAG_LOCKED | CTLFLAG_ANYBODY,
    NULL, 0, apk_android_wifi, "I", "Android Wi-Fi state and settings request");


static uint64_t
apk_micros(uint64_t ticks)
{
	uint64_t ns;
	absolutetime_to_nanoseconds(ticks, &ns);
	return ns / 1000;
}

static int
apk_thread_times SYSCTL_HANDLER_ARGS
{
	if (!apk_latency) return ENOTSUP;
	uint64_t runnable, run;
	thread_runnable_and_run_self(&runnable, &run);
	uint64_t times[] = { apk_micros(runnable), apk_micros(run) };
	return SYSCTL_OUT(req, times, sizeof(times));
}

SYSCTL_PROC(_kern, OID_AUTO, hakios_apk_thread_times, CTLTYPE_OPAQUE | CTLFLAG_RD | CTLFLAG_LOCKED,
    NULL, 0, apk_thread_times, "S", "");

#define VIRTIO_BUS              0x0a000000UL    /* QEMU virt: 32 transports of 0x200 bytes */
#define VIRTIO_SLOTS            32
#define VIRTIO_SLOT_SIZE        0x200

#define VIRTIO_MAGIC            0x000           /* "virt" */
#define VIRTIO_VERSION          0x004
#define VIRTIO_DEVICE_ID        0x008
#define VIRTIO_DRIVER_FEATURES  0x020
#define VIRTIO_DRIVER_FEATURES_SEL 0x024
#define VIRTIO_QUEUE_SEL        0x030
#define VIRTIO_QUEUE_NUM_MAX    0x034
#define VIRTIO_QUEUE_NUM        0x038
#define VIRTIO_QUEUE_READY      0x044
#define VIRTIO_QUEUE_NOTIFY     0x050
#define VIRTIO_STATUS           0x070
#define VIRTIO_QUEUE_DESC       0x080
#define VIRTIO_QUEUE_DRIVER     0x090
#define VIRTIO_QUEUE_DEVICE     0x0a0

#define VIRTIO_ID_INPUT         18
#define STATUS_ACKNOWLEDGE      1
#define STATUS_DRIVER           2
#define STATUS_DRIVER_OK        4
#define STATUS_FEATURES_OK      8

#define QUEUE_SIZE              64
#define DESC_F_WRITE            2
#define AVAIL_F_NO_INTERRUPT    1

struct vq_desc {
	uint64_t addr;
	uint32_t len;
	uint16_t flags;
	uint16_t next;
};
struct vq_avail {
	uint16_t flags;
	uint16_t idx;
	uint16_t ring[QUEUE_SIZE];
};
struct vq_used {
	uint16_t flags;
	uint16_t idx;
	struct {
		uint32_t id;
		uint32_t len;
	} ring[QUEUE_SIZE];
};
struct input_event {
	uint16_t type;
	uint16_t code;
	uint32_t value;
};

/* everything the device reads and writes is in one page */
#define OFFSET_DESC             0x0000
#define OFFSET_AVAIL            0x0400
#define OFFSET_USED             0x0800
#define OFFSET_EVENTS           0x1000

/* Linux input event numbers, which is what virtio input speaks */
#define EV_SYN                  0
#define EV_KEY                  1
#define EV_ABS                  3
#define ABS_X                   0
#define ABS_Y                   1
#define ABS_RANGE               0x7fff          /* QEMU's tablet: 0..0x7fff across the screen */
#define BTN_LEFT                0x110
#define BTN_TOUCH               0x14a

struct input_device {
	vm_offset_t             regs;
	struct vq_avail *       avail;
	struct vq_used *        used;
	struct input_event *    events;
	uint16_t                seen;           /* how far the used ring has been read */
	/* the pointer */
	uint32_t                x, y;
	bool                    pressed, touching, moved;
};

#define MAX_DEVICES     4
static struct input_device devices[MAX_DEVICES];
static int device_count;
static thread_call_t poll_call;
static thread_call_t apk_touch_call;
static thread_call_t apk_refresh_call;
static volatile uint32_t *apk_touch_uart;
static struct hakios_apk_touch_queue *apk_touch_queue;
static uint32_t *apk_refresh_request, *apk_refresh_applied;
static struct hakios_apk_touch_frame apk_touch_previous;
static uint32_t apk_touch_first_event_ms;
static uint64_t apk_touch_first_guest_tick, apk_touch_last_guest_tick;

static uint64_t
apk_touch_time(uint32_t event_ms, uint32_t newest_queued_ms, bool first, uint64_t now)
{
	uint64_t ticks;
	if (first) {
		uint32_t age_ms = newest_queued_ms - event_ms;
		if (age_ms > INT32_MAX) age_ms = 0;
		nanoseconds_to_absolutetime((uint64_t)age_ms * NSEC_PER_MSEC, &ticks);
		apk_touch_first_event_ms = event_ms;
		apk_touch_first_guest_tick = ticks < now ? now - ticks : now;
	}

	uint32_t elapsed_ms = event_ms - apk_touch_first_event_ms;
	if (elapsed_ms > INT32_MAX) elapsed_ms = 0;
	nanoseconds_to_absolutetime((uint64_t)elapsed_ms * NSEC_PER_MSEC, &ticks);
	uint64_t time = apk_touch_first_guest_tick + MIN(ticks, now - apk_touch_first_guest_tick);
	apk_touch_last_guest_tick = MAX(time, apk_touch_last_guest_tick);
	return apk_touch_last_guest_tick;
}

static void
apk_touch_dispatch(const struct hakios_apk_touch_frame *frame, uint64_t time)
{
	for (uint32_t finger = 0; finger < HAKIOS_APK_TOUCH_CONTACTS; finger++) {
		uint32_t mask = 1u << finger;
		bool before = (apk_touch_previous.active & mask) != 0;
		bool after = (frame->active & mask) != 0;
		uint32_t position = frame->positions[finger];
		if (before != after) {
			hakios_touch_post_apk(after ? HAKIOS_TOUCH_DOWN : HAKIOS_TOUCH_UP, finger,
			    position & 0xffff, position >> 16, time);
		} else if (after && position != apk_touch_previous.positions[finger]) {
			hakios_touch_post_apk(HAKIOS_TOUCH_MOVE, finger, position & 0xffff, position >> 16, time);
		}
	}
	apk_touch_previous = *frame;
}

static void
apk_touch_poll(void)
{
	struct hakios_apk_touch_queue *queue = apk_touch_queue;
	if (queue == NULL) return;
	__atomic_exchange_n(&queue->notify_armed, 0, __ATOMIC_ACQ_REL);
	if (apk_latency) {
		uint32_t request = __atomic_load_n(&queue->clock_request, __ATOMIC_ACQUIRE);
		if (request != __atomic_load_n(&queue->clock_reply, __ATOMIC_RELAXED)) {
			__atomic_store_n(&queue->clock_guest_us, apk_micros(mach_absolute_time()), __ATOMIC_RELAXED);
			__atomic_store_n(&queue->clock_reply, request, __ATOMIC_RELEASE);
		}
	}
	uint32_t read = __atomic_load_n(&queue->read, __ATOMIC_RELAXED);
	uint32_t write = __atomic_load_n(&queue->write, __ATOMIC_ACQUIRE);
	if (__atomic_load_n(&queue->cancel, __ATOMIC_ACQUIRE) != 0 || write - read > HAKIOS_APK_TOUCH_FRAMES) {
		struct hakios_apk_touch_frame cancelled = apk_touch_previous;
		cancelled.active = 0;
		apk_touch_last_guest_tick = mach_absolute_time();
		apk_touch_dispatch(&cancelled, apk_touch_last_guest_tick);
		write = __atomic_load_n(&queue->write, __ATOMIC_ACQUIRE);
		__atomic_store_n(&queue->read, write, __ATOMIC_RELEASE);
		__atomic_store_n(&queue->cancel, 0, __ATOMIC_RELEASE);
		return;
	}
	if (read == write) return;
	const struct hakios_apk_touch_frame *newest = &queue->frames[(write - 1) % HAKIOS_APK_TOUCH_FRAMES];
	uint32_t newest_queued_ms = __atomic_load_n(&newest->queued_ms, __ATOMIC_RELAXED);
	uint64_t now = mach_absolute_time();
	while (read != write) {
		const struct hakios_apk_touch_frame *shared = &queue->frames[read % HAKIOS_APK_TOUCH_FRAMES];
		struct hakios_apk_touch_frame frame = {0};
		frame.active = __atomic_load_n(&shared->active, __ATOMIC_RELAXED);
		frame.event_ms = __atomic_load_n(&shared->event_ms, __ATOMIC_RELAXED);
		for (uint32_t finger = 0; finger < HAKIOS_APK_TOUCH_CONTACTS; finger++) {
			frame.positions[finger] = __atomic_load_n(&shared->positions[finger], __ATOMIC_RELAXED);
		}
		if (frame.active != 0 || apk_touch_previous.active != 0) {
			if (apk_latency) hakios_tl("tl: apk_input %llu %llu\n", (uint64_t)read + 1, apk_micros(mach_absolute_time()));
			uint64_t time = apk_touch_time(frame.event_ms, newest_queued_ms, apk_touch_previous.active == 0, now);
			apk_touch_dispatch(&frame, time);
		}
		__atomic_store_n(&queue->read, ++read, __ATOMIC_RELEASE);
	}
}

#define APK_TOUCH_UART_PA   0x09040000u
#define APK_TOUCH_UART_IRQ  40u
#define UART_FLAGS          (0x18u / 4u)
#define UART_CONTROL        (0x30u / 4u)
#define UART_IMASK          (0x38u / 4u)
#define UART_ICLEAR         (0x44u / 4u)
#define UART_RX_EMPTY       (1u << 4)
#define UART_RX_INTR        (1u << 4)
#define UART_RX_TIMEOUT     (1u << 6)

static uint8_t *apk_gpu_page;

int
hakios_apkgpu_wait(uint64_t ticket, uint32_t generation)
{
	uint8_t *page = __atomic_load_n(&apk_gpu_page, __ATOMIC_ACQUIRE);
	if (!page) return 0;
	uint32_t *armed = (void *)(page + HAKIOS_APKGPU_WAITER_OFFSET);
	uint64_t *consumed = (void *)(page + HAKIOS_APKGPU_CONSUMED_OFFSET);
	uint32_t *current = (void *)(page + HAKIOS_APKGPU_GENERATION_OFFSET);
	uint64_t deadline;
	clock_interval_to_deadline(8, NSEC_PER_MSEC, &deadline);
	if (assert_wait_deadline((event_t)&apk_gpu_page, THREAD_UNINT, deadline) == THREAD_WAITING) {
		__atomic_store_n(armed, 1, __ATOMIC_SEQ_CST);
		__atomic_thread_fence(__ATOMIC_SEQ_CST);
		if (__atomic_load_n(consumed, __ATOMIC_ACQUIRE) < ticket &&
		    __atomic_load_n(current, __ATOMIC_ACQUIRE) == generation) {
			thread_block(THREAD_CONTINUE_NULL);
		} else {
			clear_wait(current_thread(), THREAD_AWAKENED);
		}
	}
	return 1;
}

static void
apk_touch_work(__unused thread_call_param_t p0, __unused thread_call_param_t p1)
{
	apk_touch_poll();
}

static uint32_t
apk_pending_refresh(void)
{
	if (!apk_refresh_request) return 0;
	uint32_t hz = __atomic_load_n(apk_refresh_request, __ATOMIC_ACQUIRE);
	uint32_t applied = __atomic_load_n(apk_refresh_applied, __ATOMIC_ACQUIRE);
	return applied && hz >= 1 && hz <= 240 && hz != applied ? hz : 0;
}

static void
apk_refresh_work(__unused thread_call_param_t p0, __unused thread_call_param_t p1)
{
	uint32_t hz = apk_pending_refresh();
	if (hz) hakios_apk_apply_refresh(hz);
}

static void
apk_touch_irq(__unused void *context, __unused uint32_t irq)
{
	bool input = false, refresh = false;
	for (unsigned i = 0; i < 16 && !(apk_touch_uart[UART_FLAGS] & UART_RX_EMPTY); i++) {
		uint8_t byte = *apk_touch_uart & 0xff;
		if (byte == HAKIOS_APKGPU_COMPLETE_BYTE)
			thread_wakeup((event_t)&apk_gpu_page);
		else if (byte == HAKIOS_APKGPU_REFRESH_BYTE) refresh = true;
		else input = true;
	}
	apk_touch_uart[UART_ICLEAR] = UART_RX_TIMEOUT;
	if (input) thread_call_enter(apk_touch_call);
	if (refresh && apk_refresh_call) thread_call_enter(apk_refresh_call);
}

static void
apk_touch_attach(void)
{
	uint64_t address = 0;
	if (!PE_parse_boot_argn("apk_draw_pa", &address, sizeof(address)) ||
	    address < 0x40000000 || address > 0x48000000 - 0x110000 || (address & 0x3fff) != 0) return;
	vm_offset_t page = ml_io_map_unmappable(address, PAGE_SIZE, VM_WIMG_COPYBACK);
	if (page == 0) return;
	uint32_t wifi_panel = 0;
	if (PE_parse_boot_argn("apk_wifi_panel", &wifi_panel, sizeof(wifi_panel)) && wifi_panel == 1)
		__atomic_store_n(&apk_wifi_page, (uint8_t *)page, __ATOMIC_RELEASE);
	apk_refresh_request = (uint32_t *)(page + HAKIOS_APKGPU_REQUESTED_HZ_OFFSET);
	apk_refresh_applied = (uint32_t *)(page + HAKIOS_APKGPU_APPLIED_HZ_OFFSET);
	apk_touch_queue = (struct hakios_apk_touch_queue *)(page + HAKIOS_APK_TOUCH_OFFSET);
	PE_parse_boot_argn("apk_latency", &apk_latency, sizeof(apk_latency));
	memset(apk_touch_queue, 0, sizeof(*apk_touch_queue));
	uint32_t events = 0;
	if (PE_parse_boot_argn("apk_gpu_events", &events, sizeof(events)) && events) {
		apk_touch_uart = (volatile uint32_t *)ml_io_map(APK_TOUCH_UART_PA, PAGE_SIZE);
		if (apk_touch_uart) {
			apk_touch_call = thread_call_allocate_with_options(apk_touch_work, NULL, THREAD_CALL_PRIORITY_USER, THREAD_CALL_OPTIONS_ONCE);
			apk_refresh_call = thread_call_allocate_with_options(apk_refresh_work, NULL, THREAD_CALL_PRIORITY_USER, THREAD_CALL_OPTIONS_ONCE);
			if (apk_touch_call && gic_v3_spi_attach(APK_TOUCH_UART_IRQ, false, apk_touch_irq, NULL) == KERN_SUCCESS) {
				apk_touch_uart[UART_CONTROL] = 0x301;
				apk_touch_uart[UART_IMASK] = UART_RX_INTR | UART_RX_TIMEOUT;
				__atomic_store_n(&apk_gpu_page, (uint8_t *)page, __ATOMIC_RELEASE);
				__atomic_store_n(&apk_touch_queue->notify_ready,
				    HAKIOS_APK_NOTIFY_TOUCH | (apk_refresh_call ? HAKIOS_APK_NOTIFY_REFRESH : 0), __ATOMIC_RELEASE);
				printf("apk-touch: UART receive interrupt enabled\n");
			} else {
				if (apk_refresh_call) thread_call_free(apk_refresh_call);
				if (apk_touch_call) thread_call_free(apk_touch_call);
				apk_refresh_call = NULL;
				apk_touch_call = NULL;
			}
		}
	}
	__atomic_store_n(&apk_touch_queue->magic, HAKIOS_APK_TOUCH_MAGIC, __ATOMIC_RELEASE);
}

static inline uint32_t
reg_read(struct input_device *d, uint32_t reg)
{
	return *(volatile uint32_t *)(d->regs + reg);
}

static inline void
reg_write(struct input_device *d, uint32_t reg, uint32_t value)
{
	*(volatile uint32_t *)(d->regs + reg) = value;
}

static inline void
reg_write64(struct input_device *d, uint32_t reg, uint64_t value)
{
	reg_write(d, reg, (uint32_t)value);
	reg_write(d, reg + 4, (uint32_t)(value >> 32));
}

extern void ustacks_now(const char *name);
extern void apfs_stats_print(void);
extern void loader_log_dump_timing(void);

#define KEY_ENTER               28
#define KEY_LEFTSHIFT           42
#define KEY_RIGHTSHIFT          54
#define KEY_F11                 87
#define KEY_F12                 88

/* F12 NAME Enter: the keys in between spell a process name. Returns true if the key was taken. */
static bool
command_key(uint16_t key, uint32_t value)
{
	static const char plain[] =
	    "\0\0001234567890-=\0\0qwertyuiop[]\0\0asdfghjkl;'`\0\\zxcvbnm,./\0\0\0 ";
	static char name[32];
	static unsigned length;
	static bool active, shift;

	if (key == KEY_F12) {
		if (value == 1) {
			active = true;
			length = 0;
		}
		return true;
	}
	if (!active) {
		return false;
	}
	if (key == KEY_LEFTSHIFT || key == KEY_RIGHTSHIFT) {
		shift = value != 0;
	} else if (value != 1) {
		/* a release or a repeat */
	} else if (key == KEY_ENTER) {
		active = false;
		name[length] = 0;
		if (length) {
			if (strcmp(name, "apfs") == 0) {
				apfs_stats_print();
				hakios_virtio_blk_stats();
			} else if (strcmp(name, "timing") == 0) {
				loader_log_dump_timing();
			} else {
				printf("virtio-input: stacks of \"%s\" asked for\n", name);
				ustacks_now(name);
			}
		}
	} else if (key < sizeof(plain) - 1 && plain[key] != 0 && length < sizeof(name) - 1) {
		char c = plain[key];

		if (shift && c >= 'a' && c <= 'z') {
			c -= 'a' - 'A';
		} else if (shift && c == '-') {
			c = '_';
		}
		name[length++] = c;
	}
	return true;
}

/* Which of the phone's buttons a key stands for; 0 = none. */
static uint32_t
button_for_key(uint16_t key)
{
	switch (key) {
	case 116: /* KEY_POWER */
	case 38:  /* KEY_L */
		return HAKIOS_BUTTON_LOCK;
	case 115: /* KEY_VOLUMEUP */
	case 103: /* KEY_UP */
		return HAKIOS_BUTTON_VOLUME_UP;
	case 114: /* KEY_VOLUMEDOWN */
	case 108: /* KEY_DOWN */
		return HAKIOS_BUTTON_VOLUME_DOWN;
	case 102: /* KEY_HOME */
	case 35:  /* KEY_H */
		return HAKIOS_BUTTON_HOME;
	}
	return 0;
}

static void
input_event(struct input_device *d, const struct input_event *e)
{
	uint32_t button;

	switch (e->type) {
	case EV_ABS:
		if (e->code == ABS_X) {
			d->x = e->value * 65535 / ABS_RANGE;
			d->moved = true;
		} else if (e->code == ABS_Y) {
			d->y = e->value * 65535 / ABS_RANGE;
			d->moved = true;
		}
		break;
	case EV_KEY:
		if (e->code == BTN_LEFT || e->code == BTN_TOUCH) {
			d->pressed = e->value != 0;
		} else if (command_key(e->code, e->value)) {
			break;
		} else if (e->code == KEY_F11 && e->value < 2) {
			/* five more fingers, for as long as the key is held: the way out of hakios.input.c */
			for (uint32_t i = 0; i < 5; i++) {
				hakios_touch_post(e->value ? HAKIOS_TOUCH_DOWN : HAKIOS_TOUCH_UP, 5 + i, 13107 + 9830 * i, 32768);
			}
		} else if ((button = button_for_key(e->code)) != 0 && e->value < 2) {   /* 2 = key repeat */
			hakios_touch_post(e->value ? HAKIOS_BUTTON_DOWN : HAKIOS_BUTTON_UP, button, 0, 0);
		}
		break;
	case EV_SYN:
		if (d->pressed && !d->touching) {
			hakios_touch_post(HAKIOS_TOUCH_DOWN, 0, d->x, d->y);
		} else if (d->pressed && d->moved) {
			hakios_touch_post(HAKIOS_TOUCH_MOVE, 0, d->x, d->y);
		} else if (!d->pressed && d->touching) {
			hakios_touch_post(HAKIOS_TOUCH_UP, 0, d->x, d->y);
		}
		d->touching = d->pressed;
		d->moved = false;
		break;
	}
}

static void
input_poll(__unused thread_call_param_t p0, __unused thread_call_param_t p1)
{
	uint64_t deadline;

	if (apk_touch_call) {
		if (__atomic_load_n(&apk_touch_queue->write, __ATOMIC_ACQUIRE) !=
		    __atomic_load_n(&apk_touch_queue->read, __ATOMIC_RELAXED) ||
		    __atomic_load_n(&apk_touch_queue->cancel, __ATOMIC_ACQUIRE) ||
		    __atomic_load_n(&apk_touch_queue->clock_request, __ATOMIC_ACQUIRE) !=
		    __atomic_load_n(&apk_touch_queue->clock_reply, __ATOMIC_RELAXED)) thread_call_enter(apk_touch_call);
	} else {
		apk_touch_poll();
	}
	uint32_t hz = apk_pending_refresh();
	if (hz) {
		if (apk_refresh_call) thread_call_enter(apk_refresh_call);
		else hakios_apk_apply_refresh(hz);
	}
	for (int i = 0; i < device_count; i++) {
		struct input_device *d = &devices[i];
		bool returned = false;

		while (d->seen != *(volatile uint16_t *)&d->used->idx) {
			uint32_t id = d->used->ring[d->seen++ % QUEUE_SIZE].id % QUEUE_SIZE;

			input_event(d, &d->events[id]);
			/* give the buffer back */
			d->avail->ring[d->avail->idx % QUEUE_SIZE] = (uint16_t)id;
			__builtin_arm_dmb(0xb);         /* ISH */
			d->avail->idx++;
			returned = true;
		}
		if (returned) {
			__builtin_arm_dmb(0xb);
			reg_write(d, VIRTIO_QUEUE_NOTIFY, 0);
		}
	}
	clock_interval_to_deadline(8, NSEC_PER_MSEC, &deadline);
	thread_call_enter_delayed(poll_call, deadline);
}

static bool
input_attach(struct input_device *d, int slot)
{
	vm_offset_t page = 0;
	struct vq_desc *desc;
	uint64_t phys;

	if (kmem_alloc(kernel_map, &page, PAGE_SIZE, KMA_KOBJECT | KMA_ZERO | KMA_DATA, VM_KERN_MEMORY_IOKIT) != KERN_SUCCESS) {
		return false;
	}
	phys = kvtophys(page);
	desc = (struct vq_desc *)(page + OFFSET_DESC);
	d->avail = (struct vq_avail *)(page + OFFSET_AVAIL);
	d->used = (struct vq_used *)(page + OFFSET_USED);
	d->events = (struct input_event *)(page + OFFSET_EVENTS);

	reg_write(d, VIRTIO_STATUS, 0);         /* reset */
	reg_write(d, VIRTIO_STATUS, STATUS_ACKNOWLEDGE);
	reg_write(d, VIRTIO_STATUS, STATUS_ACKNOWLEDGE | STATUS_DRIVER);
	reg_write(d, VIRTIO_DRIVER_FEATURES_SEL, 0);
	reg_write(d, VIRTIO_DRIVER_FEATURES, 0);
	reg_write(d, VIRTIO_DRIVER_FEATURES_SEL, 1);
	reg_write(d, VIRTIO_DRIVER_FEATURES, 1);        /* bit 32: VIRTIO_F_VERSION_1 */
	reg_write(d, VIRTIO_STATUS, STATUS_ACKNOWLEDGE | STATUS_DRIVER | STATUS_FEATURES_OK);
	if (!(reg_read(d, VIRTIO_STATUS) & STATUS_FEATURES_OK)) {
		printf("virtio-input: slot %d: features refused\n", slot);
		return false;
	}

	/* queue 0 brings the events: hand the device all the buffers */
	reg_write(d, VIRTIO_QUEUE_SEL, 0);
	if (reg_read(d, VIRTIO_QUEUE_NUM_MAX) < QUEUE_SIZE) {
		printf("virtio-input: slot %d: event queue of %u\n", slot, reg_read(d, VIRTIO_QUEUE_NUM_MAX));
		return false;
	}
	for (int i = 0; i < QUEUE_SIZE; i++) {
		desc[i].addr = phys + OFFSET_EVENTS + (uint64_t)i * sizeof(struct input_event);
		desc[i].len = sizeof(struct input_event);
		desc[i].flags = DESC_F_WRITE;
		d->avail->ring[i] = (uint16_t)i;
	}
	d->avail->flags = AVAIL_F_NO_INTERRUPT;
	d->avail->idx = QUEUE_SIZE;
	reg_write(d, VIRTIO_QUEUE_NUM, QUEUE_SIZE);
	reg_write64(d, VIRTIO_QUEUE_DESC, phys + OFFSET_DESC);
	reg_write64(d, VIRTIO_QUEUE_DRIVER, phys + OFFSET_AVAIL);
	reg_write64(d, VIRTIO_QUEUE_DEVICE, phys + OFFSET_USED);
	__builtin_arm_dmb(0xb);
	reg_write(d, VIRTIO_QUEUE_READY, 1);
	reg_write(d, VIRTIO_STATUS, STATUS_ACKNOWLEDGE | STATUS_DRIVER | STATUS_FEATURES_OK | STATUS_DRIVER_OK);
	reg_write(d, VIRTIO_QUEUE_NOTIFY, 0);
	return true;
}

void
hakios_virtio_input_init(void)
{
	uint32_t enabled = 0;
	vm_offset_t bus;

	if (!PE_parse_boot_argn("virtio_input", &enabled, sizeof(enabled)) || !enabled) {
		return;
	}
	bus = ml_io_map(VIRTIO_BUS, VIRTIO_SLOTS * VIRTIO_SLOT_SIZE);
	for (int slot = 0; slot < VIRTIO_SLOTS && device_count < MAX_DEVICES; slot++) {
		struct input_device *d = &devices[device_count];

		d->regs = bus + (vm_offset_t)slot * VIRTIO_SLOT_SIZE;
		if (reg_read(d, VIRTIO_MAGIC) != 0x74726976 || reg_read(d, VIRTIO_DEVICE_ID) != VIRTIO_ID_INPUT) {
			continue;
		}
		if (reg_read(d, VIRTIO_VERSION) != 2) {
			printf("virtio-input: slot %d is a legacy transport; start QEMU with -global virtio-mmio.force-legacy=false\n", slot);
			continue;
		}
		if (input_attach(d, slot)) {
			printf("virtio-input: device in slot %d\n", slot);
			device_count++;
		}
	}
	apk_touch_attach();
	if (device_count || apk_touch_queue != NULL) {
		poll_call = thread_call_allocate(input_poll, NULL);
		input_poll(NULL, NULL);
	} else {
		printf("virtio-input: no input devices\n");
	}
}
