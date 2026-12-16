#pragma once
#include <stdint.h>

enum { LumaFrames = 6 };

static inline uint32_t lumaScene(uint32_t finalScene, uint32_t remaining)
{
    return (finalScene + remaining - 1) % 3;
}

static inline uint32_t lumaStarX(uint32_t remaining)
{
    return 56 + (remaining - 1) * 40;
}
