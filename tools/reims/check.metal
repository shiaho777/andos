#include <metal_stdlib>
using namespace metal;

kernel void hakios_check(device uint *values [[buffer(0)]], uint index [[thread_position_in_grid]])
{
    values[index] = (values[index] ^ (index * 0x9e3779b9u)) + 0x484b4750u;
}

vertex float4 hakios_vertex(uint id [[vertex_id]])
{
    return float4(id == 1 ? 3.0f : -1.0f, id == 2 ? 3.0f : -1.0f, 0, 1);
}

fragment float4 hakios_fragment(float4 position [[position]])
{
    return position.x < 32.0f ? float4(1, 0, 0, 1) : float4(0, 1, 0, 1);
}

fragment float4 hakios_overlay(float4 position [[position]])
{
    if (position.y >= 4 && position.y < 8) return float4(0);
    if (position.y >= 8 && position.y < 12) return float4(0, 0, 128.0f / 255, 128.0f / 255);
    return position.x < 32 ? float4(1, 0, 0, 1) : float4(0, 1, 0, 1);
}

fragment half4 hakios_fetch(half4 previous [[color(0)]])
{
    return previous.gbra;
}
