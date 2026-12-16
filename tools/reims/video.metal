#include <metal_stdlib>
using namespace metal;

kernel void hakios_video(texture2d<float> image [[texture(0)]],
                         sampler border [[sampler(0)]],
                         device float4 *pixels [[buffer(0)]],
                         uint2 position [[thread_position_in_grid]])
{
    constexpr sampler nearest(coord::normalized, address::clamp_to_edge, filter::nearest);
    constexpr sampler edge(coord::normalized, address::clamp_to_edge, filter::linear);
    uint2 size = uint2(image.get_width(), image.get_height());
    uint index = 4 * (position.y * size.x + position.x);
    pixels[index] = image.read(position);
    pixels[index + 1] = image.sample(nearest, (float2(position) + 0.5f) / float2(size), level(0));
    int2 grid = int2(position.x * 293 + position.y * 31, position.y * 307 + position.x * 13) - int2(321, 241);
    float2 uv = (float2(grid) + float2(127.5f, 128.25f)) / (256.0f * float2(size));
    pixels[index + 2] = image.sample(edge, uv, level(0));
    pixels[index + 3] = image.sample(border, uv, level(0), int2(1, -1));
}

kernel void hakios_avc(texture2d<float> image [[texture(0)]],
                       device float4 *pixels [[buffer(0)]],
                       uint2 position [[thread_position_in_grid]])
{
    pixels[position.y * image.get_width() + position.x] = image.read(position);
}
