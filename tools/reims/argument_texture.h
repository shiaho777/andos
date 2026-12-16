#pragma once
#include <stdint.h>

static inline uint32_t hkTextureChannels(uint32_t format)
{
    switch (format) {
        case 1:
            return 0x0800;
        case 10: case 11: case 12: case 13: case 14:
        case 20: case 22: case 23: case 24: case 25: case 26:
        case 53: case 54: case 55: case 140: case 141:
        case 170: case 172: case 576: case 577:
            return 0x1e04;
        case 30: case 31: case 32: case 33: case 34:
        case 60: case 62: case 63: case 64: case 65: case 66:
        case 103: case 104: case 105: case 142: case 143:
        case 174: case 176: case 578: case 579:
            return 0x1e24;
        case 40: case 92: case 93: case 150: case 151:
        case 160: case 161: case 162: case 163: case 180: case 181:
        case 240: case 241: case 250: case 252: case 253: case 255:
        case 260: case 261: case 262: case 554: case 555:
            return 0x1f24;
        case 84:
            return 0x09a4;
        default:
            if ((format >= 300 && format <= 325) || (format >= 500 && format <= 545))
                return 0x1f24;
            return 0x0d24;
    }
}

static inline uint32_t hkTextureWord(uint32_t format, uint32_t swizzle)
{
    uint32_t channels = hkTextureChannels(format);
    uint32_t word = (format << 16) | (channels & 0x1000);
    for (unsigned i = 0; i < 4; ++i) {
        uint32_t source = (swizzle >> (8 * i)) & 255;
        uint32_t bits = source == 1 ? 7 : 0;
        if (source >= 2 && source <= 5)
            bits = (channels >> (3 * (source - 2))) & 7;
        word |= bits << (3 * i);
    }
    return word;
}
