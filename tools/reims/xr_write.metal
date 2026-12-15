#include <metal_stdlib>
using namespace metal;

kernel void hakios_write_xr(texture2d<float, access::write> target [[texture(0)]],
                            uint i [[thread_position_in_grid]])
{
    uint2 p = uint2(i % 64, i / 64);
    float4 color = float4(p.x & 1 ? 1.25f : -0.25f, p.x & 2 ? 0.5f : 0.125f,
                          p.y & 1 ? 1.0f : 0.0f, p.y & 2 ? 0.5f : 0.2f);
    target.write(color, p);
}

kernel void hakios_update_xr(texture2d<float, access::read_write> image [[texture(0)]],
                             uint i [[thread_position_in_grid]])
{
    uint2 p = uint2(i % 64, i / 64);
    float4 color = image.read(p);
    image.write(color.brga, p);
}

fragment float hakios_copy_xr(float4 position [[position]], texture2d<float> source [[texture(0)]],
                              texture2d<float, access::write> target [[texture(1)]])
{
    constexpr sampler point(coord::normalized, address::clamp_to_edge, filter::nearest);
    float4 color = source.sample(point, position.xy / float2(64, 16));
    target.write(color.gbra, uint2(position.xy));
    return color.g;
}

kernel void hakios_verify_xr(texture2d<float, access::read> image [[texture(0)]],
                             device float4 *values [[buffer(0)]], uint i [[thread_position_in_grid]])
{
    values[i] = image.read(uint2(i % 64, i / 64));
}
