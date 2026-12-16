#include <metal_stdlib>
using namespace metal;

vertex float4 lumaVertex(uint i [[vertex_id]])
{
    return float4(i == 1 ? 3 : -1, i == 2 ? 3 : -1, 0, 1);
}

static float ridge(float x)
{
    return 0.50f * sin(x * 9.0f) + 0.23f * sin(x * 21.0f + 1.1f) +
           0.12f * sin(x * 39.0f) + 0.05f * sin(x * 94.0f) + 0.016f * sin(x * 230.0f);
}

fragment float4 lumaLight(float4 position [[position]], constant uint &scene [[buffer(0)]])
{
    float2 uv = position.xy / float2(670, 730);
    float x = uv.x, y = uv.y;
    bool dawn = scene == 0, night = scene == 2;
    float3 sky = dawn ? float3(85, 157, 199) : night ? float3(14, 20, 60) : float3(81, 60, 148);
    float3 light = dawn ? float3(255, 228, 170) : night ? float3(103, 151, 192) : float3(255, 155, 115);
    float3 glow = dawn ? float3(255, 254, 224) : night ? float3(213, 242, 247) : float3(255, 239, 175);
    float3 shade = night ? float3(8, 15, 40) : dawn ? float3(20, 64, 84) : float3(37, 31, 79);
    float2 sun = dawn ? float2(0.31, 0.34) : night ? float2(0.50, 0.21) : float2(0.65, 0.32);
    float2 delta = (uv - sun) * float2(1.0, 730.0 / 670.0);
    float distance = length(delta);
    float3 color = mix(sky, light, smoothstep(0.0f, 0.48f, y));
    color = mix(color, glow, 0.36f * (1 - smoothstep(0.07f, 0.33f, distance)));
    float radius = night ? 0.053f : 0.095f;
    color = mix(color, glow, 1.0f - smoothstep(radius - 0.001f, radius + 0.001f, distance));
    float edge = 0.65f;
    float water = max(y - edge, 0.0f);
    float wave = sin(450 * y + 8 * sin(120 * y)) * sin(46 * y + 4 * x);
    float u = x + water * 0.085f * wave;
    float v = y - 2 * water + water * (0.12f * wave + 0.03f * sin(733 * y));
    if (v > 0.44f + 0.105f * ridge(u + 0.16f)) color = mix(light, shade, 0.28f);
    if (v > 0.505f + 0.085f * ridge(u + 0.51f)) color = mix(light, shade, 0.54f);
    if (v > 0.554f + 0.09f * ridge(u + 0.76f)) color = mix(light, shade, 0.78f);
    if (v > 0.61f + 0.05f * ridge(u + 0.01f)) color = shade;
    if (water > 0) {
        color = mix(color, mix(sky, shade, 0.35f), 0.35f + water);
        float ray = abs(x - sun.x + 0.03f * wave);
        float sparkle = smoothstep(0.48f, 0.96f, sin(y * 743 + x * 13 + wave));
        color = mix(color, glow, sparkle * (1 - smoothstep(0.0f, 0.12f - water * 0.22f, ray)));
    }
    if (y > 0.83f + x * 0.36f + 0.06f * ridge(x + 1.3f) ||
        y > 1.22f - x * 0.45f + 0.045f * ridge(x - 0.7f)) color = shade * 0.58f;
    return float4(color / 255.0f, 1);
}
