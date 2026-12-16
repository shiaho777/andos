#include "../../xnu/files/iokit/Kernel/MiniVideo.h"
#include <cassert>
#include <cstdio>
#include <vector>

struct Plane {
    uint32_t width, height, bytesPerElement, bytesPerRow, offset, size;
    uint8_t elementWidth, elementHeight, compression, addressFormat;
};

static void bounds()
{
    Plane p = {3, 2, 4, 19, 7, 31, 1, 1, 0, 0};
    auto valid = [&](Plane plane) { return MiniVideoFrame::fits(plane, 3, 2, 4, 38); };
    assert(valid(p));
    assert(!MiniVideoFrame::fits(p, 3, 2, 4, 37));
    assert(!MiniVideoFrame::fits(p, 3, 2, 2, 38));
    assert(!MiniVideoFrame::fits(p, 4, 2, 4, 38));
    for (auto field : {&Plane::offset, &Plane::size, &Plane::bytesPerRow}) {
        Plane bad = p;
        bad.*field = UINT32_MAX;
        assert(!valid(bad));
    }
    p.bytesPerRow = 11;
    assert(!valid(p));
    p.bytesPerRow = 19;
    p.size--;
    assert(!valid(p));
    p.size++;
    p.compression = 1;
    assert(!valid(p));
}

static void verify(bool wide, bool full, bool subX, bool subY)
{
    const unsigned w = 7, h = 5, bytes = wide ? 2 : 1;
    const unsigned cw = subX ? (w + 1) / 2 : w, ch = subY ? (h + 1) / 2 : h;
    const unsigned pitch = w * bytes + 3, uvPitch = cw * 2 * bytes + 5;
    std::vector<uint8_t> y(pitch * (h - 1) + w * bytes, 0xab);
    std::vector<uint8_t> uv(uvPitch * (ch - 1) + cw * 2 * bytes, 0xbc);
    MiniVideoFrame frame = {y.data(), uv.data(), pitch, uvPitch, cw, ch, wide, full, subX, subY, 0};
    auto put = [&](uint8_t *p, unsigned code) {
        p[0] = wide ? (code << 6) | 63 : code;
        if (wide) p[1] = code >> 2;
    };
    for (unsigned row = 0; row < ch; row++)
        for (unsigned i = 0; i < cw * 2; i++) put(uv.data() + row * uvPitch + bytes * i, wide ? 512 : 128);
    for (unsigned row = 0; row < h; row++) {
        for (unsigned x = 0; x < w; x++) {
            unsigned black = full ? 0 : (wide ? 64 : 16);
            unsigned white = full ? (wide ? 1023 : 255) : (wide ? 940 : 235);
            put(y.data() + row * pitch + x * bytes, (x + row) % 2 ? black : white);
        }
    }
    for (frame.matrix = 0; frame.matrix < 3; frame.matrix++) {
        for (unsigned row = 0; row < h; row++)
            for (unsigned x = 0; x < w; x++)
                assert(frame.pixel(x, row) == ((x + row) % 2 ? 0xff000000u : 0xffffffffu));
        auto *last = uv.data() + uv.size() - bytes;
        put(last, wide ? 1023 : 255);
        assert(frame.pixel(w - 1, h - 1) != 0xffffffffu);
        assert(frame.pixel(0, 0) == 0xffffffffu);
        put(last, wide ? 512 : 128);
        for (int height : {2, 5, 19}) {
            struct {
                int32_t sy, sh, py0, py1, cx0, cx1;
            } region = {1, 4, -1, height, 2, 13};
            const uint32_t columns[] = {99, 99, 1, 1, 2, 2, 2, 2, 4, 4, 5, 6, 6};
            const int stride = 17;
            const int32_t covers[][4] = {
                {4, 1, 6, 4}, {3, -1, 9, 3}, {-5, 1, 10, height}, {8, 0, 8, height},
                {2, 0, 11, height}, {-1, -2, 17, height + 4}, {0, 0, 2, 3}, {3, height, 7, 2},
                {4, 3, 1, 1}, {5, 1, 3, height - 1}
            };
            auto verifyPanel = [&](const int32_t *cover) {
                std::vector<uint32_t> panel(height * stride, 0x12345678);
                auto draw = [&](const auto &part, int start, int end) {
                    assert(part.cx0 >= 2 && part.cx0 < part.cx1 && part.cx1 <= 13);
                    assert(start >= 0 && start < end && end <= height);
                    frame.nearestRows(part, columns, (uint8_t *)panel.data(), stride * 4, start, end);
                };
                MiniVideoFrame::visibleRows(region, cover, height / 2, height, draw);
                MiniVideoFrame::visibleRows(region, cover, 0, height / 2, draw);
                for (int v = 0; v < height; v++) {
                    unsigned source = 1 + (v + 1) * 4 / (height + 1);
                    for (int u = 0; u < stride; u++) {
                        bool hidden = cover && u >= cover[0] && u < cover[0] + cover[2] &&
                                      v >= cover[1] && v < cover[1] + cover[3];
                        auto expected = !hidden && u >= 2 && u < 13 ? frame.pixel(columns[u], source) : 0x12345678;
                        assert(panel[v * stride + u] == expected);
                    }
                }
            };
            verifyPanel(nullptr);
            for (const auto &cover : covers) verifyPanel(cover);
        }
    }
}

int main()
{
    bounds();
    for (bool wide : {true, false})
        for (bool full : {true, false})
            for (auto layout : {0, 1, 2}) verify(wide, full, layout != 0, layout == 2);
    puts("Video plane bounds, odd edges, padded strides, split row scaling, opaque occlusion and 12 sample layouts passed");
}
