#pragma once
#include <stdint.h>

enum {
	kFBMethodSwapBegin = 4,
	kFBMethodSwapEnd = 5,
	kFBMethodSwapWait = 6,
	kFBMethodGetDisplaySize = 8,
};

struct HkPanelRect {
	int32_t x, y, width, height;
};

struct HkPanelSwap {
	uint8_t prefix[0x50];
	uint32_t id;
	uint32_t surface[4];
	struct HkPanelRect source[4];
	uint32_t enabled[4];
	uint8_t reserved[16];
	struct HkPanelRect destination[4];
	uint32_t set, cleared;
	uint8_t suffix[0x46c - 0x10c];
};
