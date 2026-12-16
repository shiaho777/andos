#pragma once
#include <stdint.h>

#define HK_AVC_MAGIC UINT64_C(0x484b415643000001)
#define HK_AVC_MAX_UNIT (4u << 20)
#define HK_AVC_CHUNK 16384u

enum HkAvcOperation {
    HkAvcOpen = 1,
    HkAvcAppend,
    HkAvcQueue,
    HkAvcDrain,
    HkAvcReceive,
    HkAvcRead,
    HkAvcClose,
    HkAvcOpenSession,
    HkHevcOpenSession
};

enum HkAvcStatus {
    HkAvcOK,
    HkAvcAgain,
    HkAvcEnd,
    HkAvcInvalid,
    HkAvcFailed
};

static inline int hkAvcDimensions(uint64_t width, uint64_t height)
{
    return width >= 16 && height >= 16 && width <= 1920 && height <= 1920 &&
           width * height <= 1920 * 1080 && !((width | height) & 1);
}
