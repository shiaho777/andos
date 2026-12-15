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
    return {float4(x & 1, 0, 0, (x & 2) ? 0.8f : 0.2f),
            float4(0, y & 1, 0, (y & 2) ? 0.6f : 0.4f),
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
