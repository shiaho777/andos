#pragma once
#include "mirror.h"

enum {
	HK_RING_EMPTY = 1,
	HK_RING_FILL = 2,
	HK_RINGS_READY = HK_RING_EMPTY | HK_RING_FILL
};

static inline int
hk_widget_queue_reply(const struct HkReimsMessage *message)
{
	return !message->result && (message->selector == kReimsQueueCreate || message->selector == kReimsDoorbell);
}

static inline int
hk_receive_rings(int fd, uint8_t *progress)
{
	uint8_t next;
	if (!hk_transfer(fd, &next, sizeof(next), 0) || (next & ~HK_RINGS_READY)) return 0;
	uint8_t previous = __atomic_load_n(progress, __ATOMIC_RELAXED);
	if ((next & previous) != previous) return 0;
	__atomic_store_n(progress, next, __ATOMIC_RELEASE);
	return 1;
}

static inline int
hk_panel_ready(unsigned frames, int widgets, uint8_t rings)
{
	return frames >= 3 && (!widgets || rings == HK_RINGS_READY);
}
