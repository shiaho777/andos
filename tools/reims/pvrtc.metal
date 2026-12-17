#include <metal_stdlib>
using namespace metal;

struct PVGrid {
    uint width, height, columns, rows;
    uint span, alpha, base, stride;
    uint linearBase, reverse, firstRow;
};

static uint spreadBits(uint v) {
    v = (v | (v << 8)) & 0x00ff00ffu;
    v = (v | (v << 4)) & 0x0f0f0f0fu;
    v = (v | (v << 2)) & 0x33333333u;
    return (v | (v << 1)) & 0x55555555u;
}

static uint addressOf(uint x, uint y, constant PVGrid &grid) {
    x &= grid.columns - 1;
    y &= grid.rows - 1;
    uint side = min(grid.columns, grid.rows);
    uint mask = side - 1;
    uint tile = ((x | y) & ~mask) * side;
    return grid.base + tile + spreadBits(y & mask) + 2 * spreadBits(x & mask);
}

kernel void hkPVLayout(device const uint2 *src [[buffer(0)]],
                       device uint2 *dst [[buffer(1)]],
                       constant PVGrid &grid [[buffer(2)]],
                       uint2 pos [[thread_position_in_grid]]) {
    if (pos.x >= grid.columns || pos.y >= grid.rows) return;
    uint raw = addressOf(pos.x, pos.y, grid);
    uint row = grid.linearBase + pos.y * grid.stride + pos.x;
    dst[grid.reverse ? row : raw] = src[grid.reverse ? raw : row];
}

static uint4 endpoint(uint word, bool high) {
    uint v = high ? word >> 16 : word & 65535u;
    if (v & 32768u) {
        uint blue = high ? v & 31u : (v & 30u) | ((v >> 4) & 1u);
        return uint4((v >> 10) & 31u, (v >> 5) & 31u, blue, 15u);
    }
    uint3 rgb = uint3(v >> 8, v >> 4, v) & 15u;
    rgb = (rgb << 1) | (rgb >> 3);
    if (!high) rgb.z = ((v & 14u) << 1) | ((v >> 2) & 3u);
    return uint4(rgb, (v >> 11) & 14u);
}

static uint4 blendEndpoints(uint4 colors, uint dx, uint dy, uint span, bool high) {
    uint4 upper = endpoint(colors.x, high) * (span - dx) + endpoint(colors.y, high) * dx;
    uint4 lower = endpoint(colors.z, high) * (span - dx) + endpoint(colors.w, high) * dx;
    uint4 value = upper * (4u - dy) + lower * dy;
    if (span == 8u)
        return uint4((value.xyz >> 7) + (value.xyz >> 2), (value.w >> 5) + (value.w >> 1));
    return uint4((value.xyz >> 6) + (value.xyz >> 1), (value.w >> 4) + value.w);
}

static uint weightOf(uint code) {
    return (code * 8u + 1u) / 3u;
}

static uint sampleWeight(uint2 block, uint x, uint y) {
    uint offset = (y & 3u) * 8u + (x & 7u);
    if (!(block.y & 1u)) return ((block.x >> offset) & 1u) * 8u;
    offset &= 30u;
    uint code = (block.x >> offset) & 3u;
    if (offset == 0u || (offset == 20u && (block.x & 1u))) code = (code >> 1) * 3u;
    return weightOf(code);
}

static uint neighborWeight(device const uint2 *raw, constant PVGrid &grid, uint x, uint y) {
    return sampleWeight(raw[addressOf(x >> 3, y >> 2, grid)], x, y);
}

kernel void hkPVDecode(device const uint2 *raw [[buffer(0)]],
                       device uint *rgba [[buffer(1)]],
                       constant PVGrid &grid [[buffer(2)]],
                       uint2 pos [[thread_position_in_grid]]) {
    uint x = pos.x, y = pos.y + grid.firstRow;
    if (x >= grid.width || y >= grid.height) return;
    uint span = grid.span;
    uint px = x + grid.columns * span - span / 2u;
    uint py = y + grid.rows * 4u - 2u;
    uint bx = px / span, by = py / 4u;
    uint4 colors = uint4(raw[addressOf(bx, by, grid)].y,
                         raw[addressOf(bx + 1u, by, grid)].y,
                         raw[addressOf(bx, by + 1u, grid)].y,
                         raw[addressOf(bx + 1u, by + 1u, grid)].y);
    uint4 a = blendEndpoints(colors, px % span, py % 4u, span, false);
    uint4 b = blendEndpoints(colors, px % span, py % 4u, span, true);
    uint2 block = raw[addressOf(x / span, y / 4u, grid)];
    uint weight;
    bool transparent = false;
    if (span == 4u) {
        uint code = (block.x >> (2u * ((y & 3u) * 4u + (x & 3u)))) & 3u;
        bool punch = (block.y & 1u) != 0u;
        transparent = punch && code == 2u;
        weight = punch ? (code == 3u ? 8u : (code == 0u ? 0u : 4u)) : weightOf(code);
    } else if (!(block.y & 1u) || !((x ^ y) & 1u)) {
        weight = sampleWeight(block, x, y);
    } else {
        uint horizontal = neighborWeight(raw, grid, x - 1u, y) + neighborWeight(raw, grid, x + 1u, y);
        uint vertical = neighborWeight(raw, grid, x, y - 1u) + neighborWeight(raw, grid, x, y + 1u);
        if (block.x & 1u) weight = (((block.x & (1u << 20)) ? vertical : horizontal) + 1u) >> 1;
        else weight = (horizontal + vertical + 2u) >> 2;
    }
    uint4 pixel = (a * (8u - weight) + b * weight) >> 3;
    uint alpha = grid.alpha ? (transparent ? 0u : pixel.w) : 255u;
    rgba[pos.y * grid.width + x] = pixel.x | (pixel.y << 8) | (pixel.z << 16) | (alpha << 24);
}
