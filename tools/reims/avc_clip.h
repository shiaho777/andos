#pragma once
#include <stdint.h>
#include <string.h>

enum { AvcWidth = 176, AvcHeight = 96, AvcBlocks = AvcWidth * AvcHeight / 256, AvcFrames = 6 };

typedef struct {
    uint8_t data[32768];
    unsigned bits;
} AvcUnit;

_Static_assert(AvcBlocks * 390 + 128 <= sizeof(((AvcUnit *)0)->data), "AVC fixture size");

static void avcBits(AvcUnit *unit, unsigned value, unsigned count)
{
    while (count) {
        unit->data[unit->bits / 8] |= ((value >> --count) & 1) << (7 - unit->bits % 8);
        ++unit->bits;
    }
}

static void avcUE(AvcUnit *unit, unsigned value)
{
    unsigned width = 32 - __builtin_clz(value + 1);
    avcBits(unit, value + 1, width * 2 - 1);
}

static void avcAlign(AvcUnit *unit, int trailing)
{
    if (trailing) avcBits(unit, 1, 1);
    while (unit->bits % 8) avcBits(unit, 0, 1);
}

static unsigned avcChanged(unsigned frame)
{
    return (frame * 13 + 3) % AvcBlocks;
}

static uint8_t avcValue(unsigned frame, unsigned block, unsigned plane)
{
    while (frame && avcChanged(frame) != block) --frame;
    return 24 + (block * (17 + plane * 6) + plane * 63 + frame * 110) % 195;
}

static inline unsigned avcMakeUnit(AvcUnit *unit, unsigned frame)
{
    memset(unit, 0, sizeof(*unit));
    if (!frame) {
        avcBits(unit, 1, 32);
        avcBits(unit, 0x6742c01e, 32);
        avcUE(unit, 0);
        avcUE(unit, 0);
        avcUE(unit, 2);
        avcUE(unit, 1);
        avcBits(unit, 0, 1);
        avcUE(unit, AvcWidth / 16 - 1);
        avcUE(unit, AvcHeight / 16 - 1);
        avcBits(unit, 12, 4);
        avcAlign(unit, 1);
        avcBits(unit, 1, 32);
        avcBits(unit, 0x68, 8);
        avcBits(unit, 0b1100111000111100, 16);
        avcAlign(unit, 1);
    }
    avcBits(unit, 1, 32);
    avcBits(unit, frame ? 0x41 : 0x65, 8);
    avcUE(unit, 0);
    avcUE(unit, frame ? 0 : 2);
    avcUE(unit, 0);
    avcBits(unit, frame, 4);
    if (!frame) avcUE(unit, 0);
    avcBits(unit, 0, frame ? 3 : 2);
    avcUE(unit, 0);
    avcUE(unit, 1);
    unsigned start = frame ? avcChanged(frame) : 0;
    if (frame) avcUE(unit, start);
    for (unsigned block = start; block < (frame ? start + 1 : AvcBlocks); ++block) {
        avcUE(unit, frame ? 30 : 25);
        avcAlign(unit, 0);
        for (unsigned plane = 0; plane < 3; ++plane) {
            unsigned count = plane ? 64 : 256;
            memset(unit->data + unit->bits / 8, avcValue(frame, block, plane), count);
            unit->bits += count * 8;
        }
    }
    if (frame && start + 1 < AvcBlocks) avcUE(unit, AvcBlocks - start - 1);
    avcAlign(unit, 1);
    return unit->bits / 8;
}

static inline int avcPixel(unsigned frame, int x, int y, int plane)
{
    return avcValue(frame, (y / 16) * (AvcWidth / 16) + x / 16, plane);
}
