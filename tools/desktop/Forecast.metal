#include <metal_stdlib>
using namespace metal;

struct Forecast {
    float4 top;
    float4 bottom;
    float4 layout;
    float4 rows;
};

fragment float4 hakios_forecast(float4 position [[position]], constant Forecast &f [[buffer(0)]])
{
    float2 p = position.xy * f.layout.xy;
    float3 sky = mix(f.top.rgb, f.bottom.rgb, p.y / f.layout.w);
    if (f.rows.y > 0.0f) {
        float2 halfSize = float2(f.layout.z - 36.0f, f.rows.y * 7.0f + 45.0f) * 0.5f;
        float2 delta = abs(p - float2(18.0f, f.rows.x) - halfSize) - halfSize + 18.0f;
        float edge = length(max(delta, 0.0f)) - 18.0f;
        sky = mix(sky, float3(0.1f), 0.17f * saturate(0.5f - edge / f.layout.x));
        float line = p.y - f.rows.x - 36.25f;
        float row = clamp(round(line / f.rows.y), 0.0f, 6.0f);
        float coverage = saturate(0.5f + (0.25f - abs(line - row * f.rows.y)) / f.layout.y);
        if (p.x >= 34.0f && p.x < f.layout.z - 34.0f)
            sky = mix(sky, float3(1.0f), 0.22f * coverage);
    }
    return float4(sky, 1.0f);
}

static float4 marker(float4 position, constant float4 *values)
{
    float2 halfSize = values[1].xy;
    float2 delta = abs(position.xy - halfSize);
    float2 extent = halfSize - values[1].w;
    float radius = min(values[1].z, min(extent.x, extent.y));
    float2 q = delta - extent + radius;
    float distance = radius > 0.0f
        ? length(max(q, 0.0f)) + min(max(q.x, q.y), 0.0f) - radius
        : (length(delta / extent) - 1.0f) * min(extent.x, extent.y);
    float coverage = saturate(0.5f - distance);
    return values[0] * coverage;
}

fragment float4 hakios_calendar(float4 position [[position]], constant float4 *values [[buffer(0)]])
{
    return marker(position, values);
}

fragment float4 hakios_page_indicator(float4 position [[position]], constant float4 *values [[buffer(0)]])
{
    return marker(position, values);
}

fragment float4 hakios_stopwatch(float4 position [[position]], constant float4 *params [[buffer(0)]])
{
    float2 p = position.xy - params[1].xy;
    float edge = max(abs(p.x) - params[1].z * 0.5f, p.y - params[1].w);
    float distance = length(p);
    if (params[2].x > 0) edge = min(edge, distance - params[2].x);
    float4 ink = params[0] * saturate(0.5f - edge);
    return params[2].y > 0 ? mix(ink, params[3], saturate(0.5f + params[2].y - distance)) : ink;
}

static float shadowCDF(float x)
{
    float t = abs(x);
    float p = 1.0f + t * (0.278393f + t * (0.230389f + t * (0.000972f + 0.078108f * t)));
    float q = 1.0f / (p * p);
    return x < 0.0f ? 0.5f * q * q : 1.0f - 0.5f * q * q;
}

static float4 cardShadow(float2 position, float4 params)
{
    float2 p = abs(position - params.x);
    float extent = params.y;
    float radius = params.z;
    float sigma = params.w;
    float lo = max(-3.5f, (-extent - p.y) / sigma);
    float hi = min(3.5f, (extent - p.y) / sigma);
    float step = max(0.0f, hi - lo) / 12.0f;
    float sum = 0.0f;
    for (int i = 0; i < 12; ++i) {
        float t = lo + (float(i) + 0.5f) * step;
        float y = max(0.0f, abs(p.y + t * sigma) - (extent - radius));
        float w = extent - radius + sqrt(max(radius * radius - y * y, 0.0f));
        sum += exp(-0.5f * t * t) * shadowCDF((w - p.x) * 0.70710678f / sigma);
    }
    return float4(0.0f, 0.0f, 0.0f, saturate(sum * step * 0.39894228f));
}

fragment float4 hakios_card_shadow(float4 position [[position]], constant float4 &params [[buffer(0)]])
{
    return cardShadow(position.xy, params);
}

fragment float4 hakios_card_motion(float4 position [[position]], constant float4 *params [[buffer(0)]])
{
    return cardShadow(position.xy - params[1].xy, params[0]);
}

fragment float4 hakios_card_content(float4 position [[position]], texture2d<float> card [[texture(0)]],
                                    constant float4 &transform [[buffer(0)]])
{
    constexpr sampler linearSampler(coord::normalized, address::clamp_to_edge, filter::linear);
    return card.sample(linearSampler, position.xy * transform.xy + transform.zw);
}
