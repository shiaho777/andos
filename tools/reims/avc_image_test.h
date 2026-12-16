#pragma once
#import <CoreVideo/CoreVideo.h>
#include "avc_clip.h"

static BOOL avcCheckImage(CVPixelBufferRef image, unsigned frame)
{
    if (!image || !CVPixelBufferGetIOSurface(image) || CVPixelBufferGetPixelFormatType(image) != '420v' ||
        CVPixelBufferGetWidth(image) != AvcWidth || CVPixelBufferGetHeight(image) != AvcHeight ||
        CVPixelBufferGetPlaneCount(image) != 2 || CVPixelBufferLockBaseAddress(image, kCVPixelBufferLock_ReadOnly))
        return NO;
    BOOL ok = YES;
    for (unsigned p = 0; p < 2 && ok; ++p) {
        const uint8_t *row = CVPixelBufferGetBaseAddressOfPlane(image, p);
        size_t pitch = CVPixelBufferGetBytesPerRowOfPlane(image, p);
        ok = row && pitch >= AvcWidth && CVPixelBufferGetHeightOfPlane(image, p) == (AvcHeight >> p);
        for (unsigned y = 0; y < (AvcHeight >> p) && ok; ++y, row += pitch)
            for (unsigned x = 0; x < AvcWidth; ++x)
                if (row[x] != avcPixel(frame, x, y << p, p ? 1 + (x & 1) : 0)) {
                    ok = NO;
                    break;
                }
    }
    return !CVPixelBufferUnlockBaseAddress(image, kCVPixelBufferLock_ReadOnly) && ok;
}
