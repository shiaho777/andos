#pragma once
#include <stddef.h>
#include <stdint.h>

struct MiniVideoFrame {
	const uint8_t *luma;
	const uint8_t *chroma;
	uint32_t yStride, uvStride, uvWidth, uvHeight;
	bool wide, full, subX, subY;
	unsigned matrix;

	template <class Plane>
	static bool fits(const Plane &p, uint32_t width, uint32_t height, unsigned bytes, uint32_t available)
	{
		if (!width || !height || p.width != width || p.height != height || p.bytesPerElement != bytes ||
		    p.elementWidth != 1 || p.elementHeight != 1 || p.compression || p.addressFormat ||
		    p.offset > available || p.size > available - p.offset) return false;
		uint64_t row = (uint64_t)width * bytes;
		return row <= p.bytesPerRow && row + (uint64_t)(height - 1) * p.bytesPerRow <= p.size;
	}

	int code(const uint8_t *row, uint32_t index) const
	{
		if (!wide) return row[index];
		return (row[2 * index] >> 6) | (row[2 * index + 1] << 2);
	}

	static uint32_t neighbor(uint32_t at, uint32_t count)
	{
		uint32_t i = at >> 1;
		return (at & 1) ? (i + 1 < count ? i + 1 : i) : (i ? i - 1 : 0);
	}

	static unsigned channel(int value)
	{
		if (value <= 0) return 0;
		if (value >= 8388608) return 255;
		return ((((value + 2048) >> 12) * 255) + 1024) >> 11;
	}

	template <class Region, class Draw>
	static void visibleRows(const Region &region, const int32_t *cover, int32_t first, int32_t end, Draw draw)
	{
		if (first >= end) return;
		if (!cover || cover[0] >= region.cx1 || cover[1] >= end ||
		    cover[0] + cover[2] <= region.cx0 || cover[1] + cover[3] <= first) {
			draw(region, first, end);
			return;
		}
		int32_t top = cover[1] > first ? cover[1] : first;
		int32_t bottom = cover[1] + cover[3] < end ? cover[1] + cover[3] : end;
		if (first < top) draw(region, first, top);
		if (region.cx0 < cover[0]) {
			auto left = region;
			left.cx1 = cover[0];
			draw(left, top, bottom);
		}
		if (region.cx1 > cover[0] + cover[2]) {
			auto right = region;
			right.cx0 = cover[0] + cover[2];
			draw(right, top, bottom);
		}
		if (bottom < end) draw(region, bottom, end);
	}

	template <class Region>
	void nearestRows(const Region &region, const uint32_t *columns, uint8_t *base, size_t stride,
	    int32_t first, int32_t end) const
	{
		uint32_t previous = UINT32_MAX;
		for (int32_t y = first; y < end; ++y) {
			uint32_t row = region.sy + (int64_t)(y - region.py0) * region.sh / (region.py1 - region.py0);
			auto *out = (uint32_t *)(base + (size_t)y * stride);
			if (row == previous) {
				auto *start = (uint8_t *)(out + region.cx0);
				__builtin_memcpy(start, start - stride, (size_t)(region.cx1 - region.cx0) * 4);
				continue;
			}
			previous = row;
			for (int32_t x = region.cx0; x < region.cx1;) {
				uint32_t column = columns[x], color = pixel(column, row);
				do {
					out[x++] = color;
				} while (x < region.cx1 && columns[x] == column);
			}
		}
	}

	uint32_t pixel(uint32_t x, uint32_t y) const
	{
		static const int16_t factors[2][3][6] = {
			{{-9, 13123, -3218, -6686, 16591, 9}, {-1, 14743, -1753, -4383, 17373, 1},
			 {0, 13806, -1540, -5349, 17614, -1}},
			{{-8, 11483, -2816, -5850, 14518, 8}, {-1, 12900, -1534, -3835, 15201, 1},
			 {0, 12080, -1348, -4680, 15412, -1}}
		};
		uint32_t a = subX ? x / 2 : x, b = subY ? y / 2 : y;
		uint32_t c = subX ? neighbor(x, uvWidth) : a, d = subY ? neighbor(y, uvHeight) : b;
		const auto *top = chroma + (size_t)b * uvStride;
		const auto *bottom = chroma + (size_t)d * uvStride;
		const int shift = wide ? 0 : 2;
		auto sample = [&](unsigned component) {
			int v = code(top, 2 * a + component);
			if (a != c || b != d) {
				v = (9 * v + 3 * code(top, 2 * c + component) + 3 * code(bottom, 2 * a + component) +
				    code(bottom, 2 * c + component) + 8) >> 4;
			}
			return (v << shift) - 512;
		};
		int u = sample(0), v = sample(1);
		int raw = code(luma + (size_t)y * yStride, x);
		int limit = wide ? 1023 : 255;
		int l = full ? 256 * ((32768 * raw + limit / 2) / limit) : 9576 * ((raw << shift) - 64);
		const int16_t *k = factors[full][matrix];
		return 0xff000000u | channel(l + k[0] * u + k[1] * v) << 16 |
		    channel(l + k[2] * u + k[3] * v) << 8 | channel(l + k[4] * u + k[5] * v);
	}
};
