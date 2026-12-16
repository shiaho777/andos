#include <metal_stdlib>
using namespace metal;

kernel void hakios_video(texture2d<float> image [[texture(0)]],
                         sampler border [[sampler(0)]],
                         sampler magnifyLinear [[sampler(1)]],
                         sampler magnifyNearest [[sampler(2)]],
                         sampler wideLinear [[sampler(3)]],
                         sampler wideNearest [[sampler(4)]],
                         device float4 *pixels [[buffer(0)]],
                         uint2 position [[thread_position_in_grid]])
{
    constexpr sampler nearest(coord::normalized, address::clamp_to_edge, filter::nearest);
    constexpr sampler edge(coord::normalized, address::clamp_to_edge, filter::linear);
    uint2 size = uint2(image.get_width(), image.get_height());
    uint index = 18 * (position.y * size.x + position.x);
    pixels[index] = image.read(position);
    pixels[index + 1] = image.sample(nearest, (float2(position) + 0.5f) / float2(size), level(0));
    int2 grid = int2(position.x * 293 + position.y * 31, position.y * 307 + position.x * 13) - int2(321, 241);
    float2 uv = (float2(grid) + float2(127.5f, 128.25f)) / (256.0f * float2(size));
    pixels[index + 2] = image.sample(edge, uv, level(0));
    pixels[index + 3] = image.sample(border, uv, level(0), int2(1, -1));
    constexpr sampler smooth(coord::normalized, address::clamp_to_edge, min_filter::nearest,
                             mag_filter::linear, mip_filter::nearest);
    constexpr sampler point(coord::normalized, address::clamp_to_edge, min_filter::linear,
                            mag_filter::nearest, mip_filter::linear);
    float2 quarter = (float2(position) + 0.75f) / float2(size);
    pixels[index + 4] = image.sample(smooth, uv, level(3));
    pixels[index + 5] = image.sample(point, quarter, level(-1));
    pixels[index + 6] = image.sample(magnifyLinear, uv, level(-1), int2(1, -1));
    pixels[index + 7] = image.sample(magnifyNearest, quarter, level(3));
    constexpr sampler wide(coord::normalized, address::clamp_to_edge, filter::linear,
                           mip_filter::linear, max_anisotropy(8));
    constexpr sampler narrow(coord::normalized, address::clamp_to_edge, min_filter::linear,
                             mag_filter::nearest, mip_filter::nearest, max_anisotropy(2));
    float2 dx = float2(4, 0) / float2(size);
    float2 dy = float2(0, 1) / float2(size);
    pixels[index + 8] = image.sample(wide, uv, gradient2d(dx, dy));
    pixels[index + 9] = image.sample(narrow, quarter, level(3));
    pixels[index + 10] = image.sample(wideLinear, uv, level(0), int2(1, -1));
    pixels[index + 11] = image.sample(wideNearest, quarter, gradient2d(dx, dy));
    constexpr sampler cubic(coord::normalized, address::clamp_to_edge, filter::bicubic);
    constexpr sampler tiled(coord::normalized, s_address::repeat, t_address::clamp_to_zero, filter::bicubic);
    pixels[index + 12] = image.sample(cubic, uv, level(0));
    pixels[index + 13] = image.sample(tiled, uv, level(2), int2(1, -1));
    constexpr sampler wrap(coord::normalized, s_address::repeat, t_address::clamp_to_zero, filter::nearest);
    float2 phase = float2(position & 3u) + 1019.0f;
    float2 at = (float2(position) + phase / 2048.0f) / float2(size);
    pixels[index + 14] = image.gather(edge, at, int2(0), component::x);
    pixels[index + 15] = image.gather(border, at, int2(1, -1), component::y);
    pixels[index + 16] = image.gather(wrap, at, int2(-1, 1), component::z);
    pixels[index + 17] = image.gather(border, at, int2(-1, -1), component::w);
}

kernel void hakios_avc(texture2d<float> image [[texture(0)]],
                       device float4 *pixels [[buffer(0)]],
                       uint2 position [[thread_position_in_grid]])
{
    pixels[position.y * image.get_width() + position.x] = image.read(position);
}

struct HkVideoArguments {
    texture2d<float> image [[id(0)]];
    texture2d<float> other [[id(1)]];
    texture2d<float> third [[id(2)]];
};

kernel void hakios_indirect(constant HkVideoArguments &args [[buffer(1)]],
                            device float4 *pixels [[buffer(0)]],
                            uint2 position [[thread_position_in_grid]])
{
    auto image = args.image;
    uint2 size = uint2(image.get_width(), image.get_height());
    uint index = 13 * (position.y * size.x + position.x);
    int2 grid = int2(position.x * 293 + position.y * 31, position.y * 307 + position.x * 13) - int2(321, 241);
    float2 uv = (float2(grid) + float2(127.5f, 128.25f)) / (256.0f * float2(size));
    constexpr sampler cubic(coord::normalized, address::clamp_to_edge, filter::bicubic);
    constexpr sampler tiled(coord::normalized, s_address::repeat, t_address::clamp_to_zero, filter::bicubic);
    pixels[index] = image.sample(cubic, uv, level(0));
    pixels[index + 1] = image.sample(tiled, uv, level(2), int2(1, -1));
    constexpr sampler border(coord::normalized, address::clamp_to_zero, filter::bicubic);
    float2 phase = float2(position & 3u) + 1019.0f;
    float2 at = (float2(position) + phase / 2048.0f) / float2(size);
    pixels[index + 2] = image.gather(cubic, at, int2(0), component::x);
    pixels[index + 3] = image.gather(border, at, int2(1, -1), component::y);
    pixels[index + 4] = image.gather(tiled, at, int2(-1, 1), component::z);
    pixels[index + 5] = image.gather(border, at, int2(-1, -1), component::w);
    auto selected = ((position.x + position.y) & 1u) ? image : args.other;
    pixels[index + 6] = selected.sample(cubic, uv, level(0));
    pixels[index + 7] = selected.sample(tiled, uv, level(2), int2(1, -1));
    pixels[index + 8] = selected.gather(cubic, at, int2(0), component::x);
    auto merged = selected;
    if (((position.x ^ (position.y >> 1)) & 2u) != 0) {
        merged = args.third;
        pixels[index + 9] = merged.gather(tiled, at, int2(-1, 1), component::z);
    } else {
        pixels[index + 9] = selected.gather(border, at, int2(1, -1), component::y);
    }
    pixels[index + 10] = merged.sample(cubic, uv, level(0));
    pixels[index + 11] = merged.sample(tiled, uv, level(2), int2(1, -1));
    pixels[index + 12] = merged.gather(cubic, at, int2(0), component::x);
}

static inline void mirrorGather(texture2d<float> image, device float4 *pixels, uint2 position)
{
    uint2 size = uint2(image.get_width(), image.get_height());
    uint index = 3 * (position.y * size.x + position.x);
    float2 phase = float2(position & 3u) + 1019.0f;
    constexpr sampler reflect(coord::normalized, address::mirrored_repeat, filter::bicubic);
    constexpr sampler reflectX(coord::normalized, s_address::mirrored_repeat, t_address::repeat, filter::bicubic);
    constexpr sampler reflectY(coord::normalized, s_address::clamp_to_edge, t_address::mirrored_repeat, filter::bicubic);
    float2 across = (float2(position * 5u) - float2(31, 13) + phase / 2048.0f) / float2(size);
    pixels[index] = image.gather(reflect, across, int2(0), component::x);
    pixels[index + 1] = image.gather(reflectX, across, int2(1, -1), component::y);
    pixels[index + 2] = image.gather(reflectY, across, int2(-1, 1), component::z);
}

kernel void hakios_mirror(texture2d<float> image [[texture(0)]],
                          device float4 *pixels [[buffer(0)]],
                          uint2 position [[thread_position_in_grid]])
{
    mirrorGather(image, pixels, position);
}

kernel void hakios_mirror_indirect(constant HkVideoArguments &args [[buffer(1)]],
                                   device float4 *pixels [[buffer(0)]],
                                   uint2 position [[thread_position_in_grid]])
{
    mirrorGather(args.image, pixels, position);
}
