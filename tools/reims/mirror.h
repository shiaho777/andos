#pragma once
#include <errno.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>
#include "../../xnu/files/bsd/sys/hakios.reims.h"

struct HkMirrorBlock {
	uint64_t offset;
	uint64_t size;
	uint8_t *live;
	uint8_t *sent;
};

struct HkMirror {
	uint64_t limit;
	uint64_t mapped;
	struct HkMirrorBlock blocks[HK_REIMS_MAX_BLOCKS];
};

struct HkMirrorRange {
	uint64_t offset;
	uint32_t length;
	uint32_t publish;
};

static inline int
hk_transfer(int fd, void *bytes, size_t length, int sending)
{
	uint8_t *p = (uint8_t *)bytes;
	while (length) {
		ssize_t n = sending ? write(fd, p, length) : read(fd, p, length);
		if (n < 0 && errno == EINTR) continue;
		if (n <= 0) return 0;
		length -= n;
		p += n;
	}
	return 1;
}

static inline struct HkMirrorBlock *
hk_find(struct HkMirror *mirror, uint64_t offset, uint64_t size)
{
	for (unsigned i = 0; i < HK_REIMS_MAX_BLOCKS; i++) {
		struct HkMirrorBlock *b = &mirror->blocks[i];
		if (b->live && offset >= b->offset && size <= b->size && offset - b->offset <= b->size - size)
			return b;
	}
	return NULL;
}

static inline int
hk_add(struct HkMirror *mirror, uint64_t offset, uint64_t size, uint8_t *live)
{
	if (!live || !size || size > HK_REIMS_MAX_BYTES - mirror->mapped || size > mirror->limit ||
	    offset < HK_REIMS_FIRST_BLOCK || offset > mirror->limit - size ||
	    ((offset | size) & (HK_REIMS_PAGE - 1))) return 0;
	struct HkMirrorBlock *slot = NULL;
	for (unsigned i = 0; i < HK_REIMS_MAX_BLOCKS; i++) {
		struct HkMirrorBlock *b = &mirror->blocks[i];
		if (!b->live) slot = b;
		else if (offset < b->offset + b->size && b->offset < offset + size) return 0;
	}
	if (!slot) return 0;
	slot->sent = (uint8_t *)calloc(1, size);
	if (!slot->sent) return 0;
	slot->offset = offset;
	slot->size = size;
	slot->live = live;
	mirror->mapped += size;
	memset(live, 0, size);
	return 1;
}

static inline void
hk_drop(struct HkMirror *mirror, struct HkMirrorBlock *b)
{
	mirror->mapped -= b->size;
	free(b->sent);
	memset(b, 0, sizeof(*b));
}

static inline int
hk_send_range(int fd, struct HkMirrorBlock *b, uint64_t start, uint32_t length, int publish)
{
	struct HkMirrorRange range = {b->offset + start, length, (uint32_t)publish};
	memcpy(b->sent + start, b->live + start, length);
	return hk_transfer(fd, &range, sizeof(range), 1) && hk_transfer(fd, b->sent + start, length, 1);
}

struct HkMirrorPublication {
	uint64_t offset;
	uint64_t header[8];
};

static inline int
hk_is_producer(const struct HkMirrorPublication *items, size_t count, uint64_t offset)
{
	for (size_t i = 0; i < count; ++i)
		if (items[i].offset == offset) return 1;
	return 0;
}

static inline int
hk_send_batch(int fd, struct HkMirror *mirror, const struct HkMirrorPublication *items, size_t count)
{
	struct HkMirrorRange end = {0, 0, 0};
	for (unsigned i = 0; i < HK_REIMS_MAX_BLOCKS; i++) {
		struct HkMirrorBlock *b = &mirror->blocks[i];
		for (uint64_t pos = 0; pos < b->size;) {
			if (!(pos % HK_REIMS_PAGE) && !memcmp(b->sent + pos, b->live + pos, HK_REIMS_PAGE)) {
				pos += HK_REIMS_PAGE;
				continue;
			}
			uint64_t start = pos;
			while (pos < b->size && pos - start < HK_REIMS_PAGE && memcmp(b->sent + pos, b->live + pos, 64) &&
			    !hk_is_producer(items, count, pos + b->offset)) pos += 64;
			if (pos == start) pos += 64;
			else if (!hk_send_range(fd, b, start, (uint32_t)(pos - start), 0)) return 0;
		}
	}
	for (size_t i = 0; i < count; ++i) {
		uint64_t offset = items[i].offset;
		struct HkMirrorBlock *b = hk_find(mirror, offset, 64);
		if (!b || (offset & 63)) return 0;
		uint8_t *header = b->sent + (offset - b->offset);
		if (!memcmp(header, items[i].header, 64)) continue;
		struct HkMirrorRange range = {offset, 64, 1};
		memcpy(header, items[i].header, 64);
		if (!hk_transfer(fd, &range, sizeof(range), 1) || !hk_transfer(fd, header, 64, 1)) return 0;
	}
	return hk_transfer(fd, &end, sizeof(end), 1);
}

static inline int
hk_send_changes(int fd, struct HkMirror *mirror, uint64_t producer)
{
	if (!producer) return hk_send_batch(fd, mirror, NULL, 0);
	struct HkMirrorBlock *b = hk_find(mirror, producer, 64);
	if (!b || (producer & 63)) return 0;
	struct HkMirrorPublication item;
	item.offset = producer;
	const uint8_t *header = b->live + (producer - b->offset);
	item.header[0] = __atomic_load_n((const uint64_t *)header, __ATOMIC_ACQUIRE);
	memcpy(item.header + 1, header + 8, 56);
	return hk_send_batch(fd, mirror, &item, 1);
}

static inline int
hk_receive_batch(int fd, struct HkMirror *mirror, int multiple)
{
	uint64_t left = mirror->mapped;
	uint64_t published = 0;
	for (;;) {
		struct HkMirrorRange range;
		if (!hk_transfer(fd, &range, sizeof(range), 0)) return 0;
		if (!range.length) return !range.offset && !range.publish;
		if ((published && (!multiple || !range.publish || range.offset <= published)) ||
		    range.publish > 1 || range.length > HK_REIMS_PAGE || range.length > left || ((range.offset | range.length) & 63) ||
		    (range.publish && range.length != 64)) return 0;
		struct HkMirrorBlock *b = hk_find(mirror, range.offset, range.length);
		if (!b) return 0;
		left -= range.length;
		uint64_t pos = range.offset - b->offset;
		uint8_t *src = b->sent + pos;
		uint8_t *dst = b->live + pos;
		if (!hk_transfer(fd, src, range.length, 0)) return 0;
		if (range.publish) {
			published = range.offset;
			memcpy(dst + 8, src + 8, 56);
			uint64_t producer;
			memcpy(&producer, src, 8);
			__atomic_store_n((uint64_t *)dst, producer, __ATOMIC_RELEASE);
		} else {
			memcpy(dst, src, range.length);
		}
	}
}

static inline int
hk_receive_changes(int fd, struct HkMirror *mirror)
{
	return hk_receive_batch(fd, mirror, 0);
}
