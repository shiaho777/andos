#pragma once
#include "avc_clip.h"

static inline int
hk_prism_visible(const uint8_t *fb, unsigned stride, unsigned frame)
{
    if (frame >= AvcFrames) return 0;
    for (unsigned i = 0; i < AvcBlocks; ++i) {
        unsigned x = 112 + 90 * (i % 11), y = 801 + 90 * (i / 11);
        const uint8_t *pixel = fb + y * stride + 4 * x;
        int luma = 1164 * (avcValue(frame, i, 0) - 16);
        int cb = avcValue(frame, i, 1) - 128, cr = avcValue(frame, i, 2) - 128;
        int bgr[] = {luma + 2112 * cb, luma - 213 * cb - 533 * cr, luma + 1793 * cr};
        for (int c = 0; c < 3; ++c) {
            int expected = bgr[c] < 0 ? 0 : bgr[c] > 255000 ? 255 : (bgr[c] + 500) / 1000;
            if (pixel[c] + 3 < expected || pixel[c] > expected + 3) return 0;
        }
    }
    return 1;
}
