#include <metal_stdlib>
using namespace metal;

kernel void hakios_video(texture2d<float> image [[texture(0)]],
                         device float4 *pixels [[buffer(0)]],
                         uint2 position [[thread_position_in_grid]])
{
    constexpr sampler nearest(coord::normalized, address::clamp_to_edge, filter::nearest);
    uint2 size = uint2(image.get_width(), image.get_height());
    uint index = 2 * (position.y * size.x + position.x);
    pixels[index] = image.read(position);
    pixels[index + 1] = image.sample(nearest, (float2(position) + 0.5f) / float2(size), level(0));
}
