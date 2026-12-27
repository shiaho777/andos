#include <metal_stdlib>
using namespace metal;

fragment float hakios_icon_shadow(float4 position [[position]],
                                  texture2d<float, access::read> mask [[texture(0)]])
{
    uint coverage = uint(mask.read(uint2(position.xy)).r * 255.0f + 0.5f);
    return float((coverage * 77u + 254u) / 255u) / 255.0f;
}

fragment float hakios_legibility(float4 position [[position]], texture2d<float, access::read> mask [[texture(0)]],
                                 constant uint &opacity [[buffer(0)]])
{
    uint coverage = uint(mask.read(uint2(position.xy)).r * 255.0f + 0.5f);
    return float((coverage * opacity + 254u) / 255u) / 255.0f;
}
