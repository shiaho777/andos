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
