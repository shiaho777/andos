#include <metal_stdlib>
using namespace metal;

struct HakiOSAttachments {
    float4 first [[color(0)]];
    float4 second [[color(1)]];
    float value [[color(2)]];
};

fragment HakiOSAttachments hakios_paint_xr(float4 position [[position]])
{
    uint x = uint(position.x);
    uint y = uint(position.y);
    return {float4(x & 1, (x & 32) ? 0.001f : 0.125f, (x & 32) ? -0.25f : 1.25f, (x & 2) ? 0.8f : 0.2f),
            float4((y & 8) ? -0.5f : 0.75f, y & 1, (y & 4) ? 0.5f : 0.02f, (y & 2) ? 0.6f : 0.4f),
            float(32 + x + 64 * y)};
}

struct HakiOSReadback {
    float value [[color(2)]];
};

fragment HakiOSReadback hakios_fetch_xr(float4 first [[color(0)]], float4 second [[color(1)]],
                                       float value [[color(2)]])
{
    float a = round(first.a * 5.0f);
    float b = round(second.a * 5.0f);
    return {value + 2048.0f * (round(first.r) + 2.0f * round(second.g) + 4.0f * a + 32.0f * b)};
}

fragment HakiOSReadback hakios_fetch_xr_srgb(float4 first [[color(0)]], float4 second [[color(1)]],
                                            float4 position [[position]])
{
    uint lane = (uint(position.x) >> 2) & 7;
    float4 color = lane < 4 ? first : second;
    return {color[lane & 3]};
}

fragment float hakios_sample_xr(float4 position [[position]], texture2d<float> first [[texture(0)]],
                                texture2d<float> second [[texture(1)]])
{
    constexpr sampler linear(coord::normalized, address::clamp_to_edge, filter::linear);
    uint lane = (uint(position.x) >> 2) & 7;
    float2 uv = (position.xy + 0.5f) / float2(64, 16);
    float4 color = lane < 4 ? first.sample(linear, uv) : second.sample(linear, uv);
    return color[lane & 3];
}

kernel void hakios_read_xr(texture2d<float, access::read> first [[texture(0)]],
                           texture2d<float, access::read> second [[texture(1)]],
                           device float *values [[buffer(0)]], uint index [[thread_position_in_grid]])
{
    uint lane = (index >> 2) & 7;
    uint2 p = uint2(index % 64, index / 64);
    float4 color = lane < 4 ? first.read(p) : second.read(p);
    values[index] = color[lane & 3];
}

fragment float4 hakios_paint_mip(float4 position [[position]], constant uint &mip [[buffer(0)]])
{
    return float4(uint(position.x) & 1, uint(position.y) & 1, mip & 1, (mip >> 1) & 1);
}

static float2 mipCoord(uint i)
{
    return float2(i % 17, (i * 7) % 17) / 16.0f;
}

static float mipLod(uint i)
{
    return float(i % 1024) / 128.0f - 1.0f - (i >= 1024 ? 0x1p-12f : 0.0f);
}

kernel void hakios_sample_mip(texture2d<float> image [[texture(0)]], sampler bound [[sampler(0)]],
                             device float4 *values [[buffer(0)]], uint i [[thread_position_in_grid]])
{
    constexpr sampler trilinear(coord::normalized, address::clamp_to_edge, filter::linear, mip_filter::linear);
    values[i] = image.sample(trilinear, mipCoord(i), level(mipLod(i)));
    values[i + 2048] = image.sample(bound, mipCoord(i), level(mipLod(i)));
}

fragment float hakios_draw_mip(float4 position [[position]], texture2d<float> image [[texture(0)]],
                               sampler bound [[sampler(0)]])
{
    uint i = uint(position.x) + 64 * uint(position.y);
    return image.sample(bound, mipCoord(i), level(mipLod(i)))[i & 3];
}
