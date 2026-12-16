#include <math.h>

enum { ColorRGB, ColorCodes, ColorSRGB, ColorViews };

enum { ColorWidth = 16, ColorHeight = 8, ColorStride = ColorWidth * ColorHeight * 72, IndirectLanes = 52 };

typedef struct {
    uint32_t surface[2];
    unsigned formats[ColorViews];
    unsigned wide, dx, dy;
} ColorLayout;

static const ColorLayout colorLayouts[] = {
    {{'420v', '420f'}, {500, 540, 520}, 0, 2, 2},
    {{'x420', 'xf20'}, {505, 543, 525}, 1, 2, 2},
    {{'422v', '422f'}, {502, 541, 522}, 0, 2, 1},
    {{'x422', 'xf22'}, {506, 544, 526}, 1, 2, 1},
    {{'444v', '444f'}, {503, 542, 523}, 0, 1, 1},
    {{'x444', 'xf44'}, {507, 545, 527}, 1, 1, 1}
};

static int colorCode(ColorLayout layout, int x, int y, int channel)
{
    return (x * 117 + y * 179 + channel * 313 + x * y * 31) & (layout.wide ? 1023 : 255);
}

static BOOL fillColor(IOSurfaceRef surface, ColorLayout layout)
{
    if (IOSurfaceGetPlaneCount(surface) != 2 || IOSurfaceLock(surface, 0, NULL)) return NO;
    BOOL valid = YES;
    for (unsigned plane = 0; plane < 2; ++plane) {
        unsigned width = plane ? ColorWidth / layout.dx : ColorWidth;
        unsigned height = plane ? ColorHeight / layout.dy : ColorHeight;
        unsigned bytes = 1u << (layout.wide + plane);
        size_t pitch = IOSurfaceGetBytesPerRowOfPlane(surface, plane);
        uint8_t *data = IOSurfaceGetBaseAddressOfPlane(surface, plane);
        if (!data || IOSurfaceGetWidthOfPlane(surface, plane) != width ||
            IOSurfaceGetHeightOfPlane(surface, plane) != height || pitch < width * bytes ||
            IOSurfaceGetBytesPerElementOfPlane(surface, plane) != bytes) {
            valid = NO;
            break;
        }
        for (unsigned y = 0; y < height; ++y) {
            uint8_t *row = data + pitch * y;
            memset(row, 0xd3, pitch);
            for (unsigned i = 0; i < (width << plane); ++i) {
                int code = colorCode(layout, i >> plane, y, plane ? 1 + (i & 1) : 0);
                if (layout.wide) ((uint16_t *)row)[i] = code << 6;
                else row[i] = code;
            }
        }
    }
    return !IOSurfaceUnlock(surface, 0, NULL) && valid;
}

static int colorNeighbor(int coordinate, int step, int size)
{
    if (step == 1) return coordinate;
    int neighbor = coordinate / 2 + ((coordinate & 1) ? 1 : -1);
    return MAX(0, MIN(size / 2 - 1, neighbor));
}

static int colorChroma(ColorLayout layout, int x, int y, int channel)
{
    int a = x / layout.dx, b = y / layout.dy;
    int c = colorNeighbor(x, layout.dx, ColorWidth), d = colorNeighbor(y, layout.dy, ColorHeight);
    return (9 * colorCode(layout, a, b, channel) + 3 * colorCode(layout, c, b, channel) +
            3 * colorCode(layout, a, d, channel) + colorCode(layout, c, d, channel) + 8) >> 4;
}

static int colorKnot(int index)
{
    double value = index / 512.0;
    double linear = value <= 0.04045 ? value / 12.92 : pow((value + 0.055) / 1.055, 2.4);
    return (int)lround(linear * 8192);
}

static int colorSrgb(int sum)
{
    int q = MAX(0, MIN(8192, (sum + 512) >> 10));
    int left = MIN(511, q >> 4);
    int f = q - 16 * left;
    int n = (16 - f) * colorKnot(left) + f * colorKnot(left + 1);
    return (int)nearbyint(n / 16.0);
}

static void colorConvert(unsigned wide, unsigned full, unsigned matrix, unsigned view,
                         int luma, int cb, int cr, int *rgb)
{
    static const int factors[2][3][3][2] = {
        {{{-9, 13123}, {-3218, -6686}, {16591, 9}},
         {{-1, 14743}, {-1753, -4383}, {17373, 1}},
         {{0, 13806}, {-1540, -5349}, {17614, -1}}},
        {{{-8, 11483}, {-2816, -5850}, {14518, 8}},
         {{-1, 12900}, {-1534, -3835}, {15201, 1}},
         {{0, 12080}, {-1348, -4680}, {15412, -1}}}
    };
    const int (*coeff)[2] = factors[full][matrix ? matrix - 1 : 0];
    int limit = wide ? 1023 : 255, shift = wide ? 0 : 2;
    if (view == ColorCodes) {
        rgb[0] = cr;
        rgb[1] = luma;
        rgb[2] = cb;
        return;
    }
    int l = full ? 256 * ((32768 * luma + limit / 2) / limit) : 9576 * ((luma << shift) - 64);
    int b = (cb << shift) - 512, r = (cr << shift) - 512;
    for (int k = 0; k < 3; ++k) {
        int sum = l + coeff[k][0] * b + coeff[k][1] * r;
        int v = (sum + 2048) >> 12;
        rgb[k] = view == ColorSRGB ? colorSrgb(sum) : MAX(0, MIN(2048, v));
    }
}

static void colorTexel(ColorLayout layout, unsigned full, unsigned matrix, unsigned view, int x, int y, int *rgb)
{
    int luma = colorCode(layout, x, y, 0);
    int cb = colorChroma(layout, x, y, 1), cr = colorChroma(layout, x, y, 2);
    colorConvert(layout.wide, full, matrix, view, luma, cb, cr, rgb);
}

static int colorScale(ColorLayout layout, unsigned view)
{
    if (view == ColorCodes) return layout.wide ? 1023 : 255;
    return view == ColorSRGB ? 8192 : 2048;
}

static void colorLinear(ColorLayout layout, unsigned full, unsigned matrix, unsigned view,
                        int x, int y, BOOL border, float *expected)
{
    int s = x * 293 + y * 31 - 321 + (border ? 256 : 0);
    int t = y * 307 + x * 13 - 241 - (border ? 256 : 0);
    int left = s >> 8, top = t >> 8;
    int fx = s & 255, fy = t & 255;
    if (!border || view == ColorCodes) {
        if (left < 0 || left >= ColorWidth - 1) fx = 0;
        if (top < 0 || top >= ColorHeight - 1) fy = 0;
    }
    int sum[3] = {};
    int shift = view == ColorCodes ? (layout.wide ? 2 : 0) : 7;
    int scale = colorScale(layout, view);
    for (int i = 0; i < 4; ++i) {
        int u = left + (i & 1), v = top + (i >> 1);
        if (border && view != ColorCodes && (u < 0 || u >= ColorWidth || v < 0 || v >= ColorHeight)) continue;
        int weight = ((i & 1) ? fx : 256 - fx) * ((i & 2) ? fy : 256 - fy);
        int rgb[3];
        colorTexel(layout, full, matrix, view, MAX(0, MIN(ColorWidth - 1, u)), MAX(0, MIN(ColorHeight - 1, v)), rgb);
        for (int k = 0; k < 3; ++k) sum[k] += (rgb[k] * weight) >> shift;
    }
    int divisor = view == ColorCodes ? 4096 : 512;
    int steps = view == ColorCodes ? (layout.wide ? 4 : 16) : 1;
    for (int k = 0; k < 3; ++k)
        expected[k] = (float)((sum[k] + divisor / 2) / divisor) / (scale * steps);
    expected[3] = 1;
}

static void colorWeights(int coordinate, float *weights)
{
    float f = (coordinate & 255) / 256.0f;
    weights[0] = -0.5f * f * (1 - f) * (1 - f);
    weights[1] = 1 - f * f * (2.5f - 1.5f * f);
    weights[2] = 0.5f * f * (1 + f * (4 - 3 * f));
    weights[3] = -0.5f * f * f * (1 - f);
}

static void colorCubic(ColorLayout layout, unsigned full, unsigned matrix, unsigned view,
                       int x, int y, BOOL tiled, float *expected)
{
    int s = x * 293 + y * 31 - 321 + (tiled ? 256 : 0);
    int t = y * 307 + x * 13 - 241 - (tiled ? 256 : 0);
    float wx[4], wy[4], sum[3] = {};
    colorWeights(s, wx);
    colorWeights(t, wy);
    for (int j = 0; j < 4; ++j) {
        int v = (t >> 8) + j - 1;
        if (tiled && view != ColorCodes && (v < 0 || v >= ColorHeight)) continue;
        v = MAX(0, MIN(ColorHeight - 1, v));
        for (int i = 0; i < 4; ++i) {
            int u = (s >> 8) + i - 1;
            if (tiled && layout.dx == 1 && layout.dy == 1) u = (u + ColorWidth) % ColorWidth;
            else u = MAX(0, MIN(ColorWidth - 1, u));
            int rgb[3];
            colorTexel(layout, full, matrix, view, u, v, rgb);
            for (int k = 0; k < 3; ++k) sum[k] += wx[i] * wy[j] * rgb[k];
        }
    }
    for (int k = 0; k < 3; ++k) expected[k] = fmaxf(0, fminf(1, sum[k] / colorScale(layout, view)));
    expected[3] = 1;
}

static void colorGather(ColorLayout layout, unsigned full, unsigned matrix, unsigned view,
                        int x, int y, float *expected)
{
    const int dx[] = {0, 1, 1, 0}, dy[] = {1, 1, 0, 0};
    const int offsetX[] = {0, 1, -1}, offsetY[] = {0, -1, 1};
    int left = x - ((x & 3) == 0);
    int top = y - ((y & 3) == 0);
    for (int tap = 0; tap < 4; ++tap) {
        for (int channel = 0; channel < 3; ++channel) {
            int u = left + dx[tap] + offsetX[channel];
            int v = top + dy[tap] + offsetY[channel];
            BOOL outside = (channel == 1 && (u < 0 || u >= ColorWidth)) ||
                           (channel != 0 && (v < 0 || v >= ColorHeight));
            if (channel == 2 && layout.dx == 1 && layout.dy == 1) u = (u + ColorWidth) % ColorWidth;
            int rgb[3];
            colorTexel(layout, full, matrix, view, MAX(0, MIN(ColorWidth - 1, u)),
                       MAX(0, MIN(ColorHeight - 1, v)), rgb);
            expected[channel * 4 + tap] = outside && view != ColorCodes ? 0 :
                                         (float)rgb[channel] / colorScale(layout, view);
        }
        expected[12 + tap] = 1;
    }
}

static BOOL verifyColor(const float *pixels, ColorLayout layout, unsigned full, unsigned matrix, unsigned view)
{
    int scale = colorScale(layout, view);
    for (int y = 0; y < ColorHeight; ++y) {
        for (int x = 0; x < ColorWidth; ++x) {
            int rgb[3];
            colorTexel(layout, full, matrix, view, x, y, rgb);
            float expected[72];
            for (int i = 0; i < 8; ++i) expected[i] = i % 4 == 3 ? 1 : (float)rgb[i % 4] / scale;
            colorLinear(layout, full, matrix, view, x, y, NO, expected + 8);
            colorLinear(layout, full, matrix, view, x, y, YES, expected + 12);
            for (int i = 0; i < 4; ++i) {
                expected[16 + i] = expected[8 + i];
                expected[20 + i] = expected[i];
                expected[24 + i] = expected[12 + i];
                expected[28 + i] = expected[i];
            }
            for (int i = 0; i < 16; ++i) expected[32 + i] = expected[16 + i];
            colorCubic(layout, full, matrix, view, x, y, NO, expected + 48);
            colorCubic(layout, full, matrix, view, x, y, YES, expected + 52);
            colorGather(layout, full, matrix, view, x, y, expected + 56);
            for (int i = 0; i < 72; ++i) {
                float tolerance = i >= 48 && i < 56 ? 1.0f / 2048 : (view == ColorCodes ? 0.000002f : 0.0f);
                if (!(fabsf(*pixels - expected[i]) <= tolerance)) {
                    printf("reims: IOSurface %08x view %u matrix %u at %d,%d component %d expected %.8f got %.8f\n",
                           layout.surface[full], layout.formats[view], matrix, x, y, i, expected[i], *pixels);
                    return NO;
                }
                ++pixels;
            }
        }
    }
    return YES;
}

static float srgbTap(uint8_t code, unsigned channel)
{
    float n = code / 255.0f;
    if (channel == 3) return n;
    return n <= 0.04045f ? n / 12.92f : powf((n + 0.055f) / 1.055f, 2.4f);
}

static void srgbPattern(uint8_t *bytes, unsigned bank)
{
    for (unsigned i = 0; i < ColorWidth * ColorHeight; ++i) {
        unsigned n = bank * ColorWidth * ColorHeight + i;
        for (unsigned k = 0; k < 4; ++k) bytes[4 * i + k] = (uint8_t)(n * (89 + 18 * k) + k * 71);
    }
}

static BOOL verifySrgbCubic(const float *direct, const float *indirect, MTLPixelFormat format, unsigned bank)
{
    uint8_t bytes[ColorWidth * ColorHeight * 4];
    srgbPattern(bytes, bank);
    for (int y = 0; y < ColorHeight; ++y) for (int x = 0; x < ColorWidth; ++x) {
        for (int tiled = 0; tiled < 2; ++tiled) {
            int s = x * 293 + y * 31 - 321 + (tiled ? 256 : 0);
            int t = y * 307 + x * 13 - 241 - (tiled ? 256 : 0);
            float wx[4], wy[4], sum[4] = {};
            colorWeights(s, wx);
            colorWeights(t, wy);
            for (int j = 0; j < 4; ++j) {
                int v = (t >> 8) + j - 1;
                if (tiled && (v < 0 || v >= ColorHeight)) continue;
                v = MAX(0, MIN(ColorHeight - 1, v));
                for (int i = 0; i < 4; ++i) {
                    int u = (s >> 8) + i - 1;
                    u = tiled ? (u + ColorWidth) % ColorWidth : MAX(0, MIN(ColorWidth - 1, u));
                    for (unsigned k = 0; k < 4; ++k) {
                        unsigned c = format == MTLPixelFormatBGRA8Unorm_sRGB && k < 3 ? 2 - k : k;
                        sum[k] += wx[i] * wy[j] * srgbTap(bytes[4 * (v * ColorWidth + u) + c], k);
                    }
                }
            }
            for (unsigned k = 0; k < 4; ++k) {
                float expected = fmaxf(0, fminf(1, sum[k]));
                unsigned lane = tiled * 4 + k;
                float a = direct[48 + lane], b = indirect[lane];
                float da = fabsf(a - expected), db = fabsf(b - expected);
                if (!(da <= 1.0f / 512 && db <= 1.0f / 512)) {
                    printf("reims: sRGB %u bank %u pixel %d,%d lane %u got %.8g and %.8g expected %.8g\n",
                           (unsigned)format, bank, x, y, lane, a, b, expected);
                    return NO;
                }
            }
        }
        direct += 72;
        indirect += IndirectLanes;
    }
    return YES;
}

static int reflectTexel(int n, int size)
{
    int period = 2 * size;
    int t = (n % period + period) % period;
    return t < size ? t : period - 1 - t;
}

static BOOL verifyMirror(const float *reads, const float *direct, const float *indirect, unsigned slot, BOOL subsampled)
{
    const int dx[] = {0, 1, 1, 0}, dy[] = {1, 1, 0, 0};
    const int offset[] = {0, 1, -1};
    for (int y = 0; y < ColorHeight; ++y) for (int x = 0; x < ColorWidth; ++x) {
        int pixel = y * ColorWidth + x;
        for (int channel = 0; channel < 3; ++channel) for (int tap = 0; tap < 4; ++tap) {
            int u = 5 * x - 31 - ((x & 3) == 0) + dx[tap] + offset[channel];
            int v = 5 * y - 13 - ((y & 3) == 0) + dy[tap] - offset[channel];
            int edge = MAX(0, MIN(ColorWidth - 1, u));
            u = subsampled || channel == 2 ? edge : reflectTexel(u, ColorWidth);
            if (subsampled) v = MAX(0, MIN(ColorHeight - 1, v));
            else if (channel == 1) v = (v % ColorHeight + ColorHeight) % ColorHeight;
            else v = reflectTexel(v, ColorHeight);
            int lane = 4 * channel + tap;
            float expected = reads[(v * ColorWidth + u) * 72 + channel];
            float a = direct[pixel * 12 + lane];
            float b = indirect[pixel * 12 + lane];
            if (!(fabsf(a - expected) <= 1.0f / 2048 && fabsf(b - expected) <= 1.0f / 2048)) {
                printf("reims: mirror texture %u at %d,%d lane %d got %.8g and %.8g expected %.8g\n",
                       slot, x, y, lane, a, b, expected);
                return NO;
            }
        }
    }
    return YES;
}

static BOOL verifyGather(const float *reads, const float *indirect, MTLPixelFormat format)
{
    const int dx[] = {0, 1, 1, 0}, dy[] = {1, 1, 0, 0};
    const int ox[] = {0, 1, -1, -1}, oy[] = {0, -1, 1, -1};
    BOOL hasAlpha = format == MTLPixelFormatRGBA8Unorm || format == MTLPixelFormatRGBA8Unorm_sRGB ||
                    format == MTLPixelFormatBGRA8Unorm_sRGB;
    for (int y = 0; y < ColorHeight; ++y) for (int x = 0; x < ColorWidth; ++x) {
        for (int channel = 0; channel < 4; ++channel) for (int tap = 0; tap < 4; ++tap) {
            int u = x - ((x & 3) == 0) + dx[tap] + ox[channel];
            int v = y - ((y & 3) == 0) + dy[tap] + oy[channel];
            if (channel == 2) u = (u + ColorWidth) % ColorWidth;
            BOOL outside = channel && (u < 0 || u >= ColorWidth || v < 0 || v >= ColorHeight);
            u = MAX(0, MIN(ColorWidth - 1, u));
            v = MAX(0, MIN(ColorHeight - 1, v));
            float expected = outside ? (channel == 3 && !hasAlpha) : reads[(v * ColorWidth + u) * 72 + channel];
            float actual = indirect[8 + 4 * channel + tap];
            if (!(fabsf(actual - expected) <= 1.0f / 2048)) {
                printf("reims: gather %u pixel %d,%d channel %d tap %d got %.8g expected %.8g\n",
                       (unsigned)format, x, y, channel, tap, actual, expected);
                return NO;
            }
        }
        indirect += IndirectLanes;
    }
    return YES;
}

static BOOL checkVideoColor(id<MTLCommandQueue> queue, id<MTLLibrary> library)
{
    CFStringRef matrices[] = {NULL, CFSTR("ITU_R_601_4"), CFSTR("ITU_R_709_2"), CFSTR("ITU_R_2020")};
    enum { Layouts = sizeof(colorLayouts) / sizeof(ColorLayout), Views = Layouts * 2 * 4 * ColorViews };
    const MTLPixelFormat formats[] = {MTLPixelFormatR8Unorm, MTLPixelFormatRGBA8Unorm,
                                      MTLPixelFormatRG8Snorm, MTLPixelFormatR16Unorm,
                                      MTLPixelFormatRGBA8Unorm_sRGB, MTLPixelFormatRGBA8Unorm_sRGB,
                                      MTLPixelFormatBGRA8Unorm_sRGB, MTLPixelFormatBGRA8Unorm_sRGB};
    enum { Textures = Views + sizeof(formats) / sizeof(formats[0]), IndirectStride = ColorWidth * ColorHeight * IndirectLanes };
    enum { SrgbStart = Textures - 4 };
    NSError *error = nil;
    id<MTLFunction> function = [library newFunctionWithName:@"hakios_video"];
    if (!function) {
        printf("reims: missing hakios_video\n");
        return NO;
    }
    id<MTLComputePipelineState> pipeline = [queue.device newComputePipelineStateWithFunction:function error:&error];
    id<MTLFunction> indirect = [library newFunctionWithName:@"hakios_indirect"];
    if (!indirect || !pipeline) {
        printf("reims: video kernel setup failed %s\n", error.description.UTF8String ?: "unknown");
        return NO;
    }
    id<MTLComputePipelineState> sampling = [queue.device newComputePipelineStateWithFunction:indirect error:&error];
    if (!sampling) {
        printf("reims: indirect pipeline failed %s\n", error.description.UTF8String ?: "unknown");
        return NO;
    }
    NSString *names[] = {@"hakios_mirror", @"hakios_mirror_indirect"};
    id<MTLComputePipelineState> mirrors[2];
    for (unsigned path = 0; path < 2; ++path) {
        id<MTLFunction> gather = [library newFunctionWithName:names[path]];
        if (!gather || !(mirrors[path] = [queue.device newComputePipelineStateWithFunction:gather error:&error])) {
            printf("reims: %s pipeline failed %s\n", names[path].UTF8String, error.description.UTF8String ?: "unknown");
            return NO;
        }
    }
    id<MTLArgumentEncoder> args = [indirect newArgumentEncoderWithBufferIndex:1];
    if (!args.encodedLength) {
        printf("reims: missing texture argument encoder\n");
        return NO;
    }
    NSUInteger stride = (args.encodedLength + 255) & ~(NSUInteger)255;
    id<MTLBuffer> arguments = [queue.device newBufferWithLength:Textures * stride options:MTLResourceStorageModeShared];
    NSMutableArray<id<MTLTexture>> *images = [NSMutableArray arrayWithCapacity:Textures];
    enum { MirrorStride = ColorWidth * ColorHeight * 12, MirrorBlock = Textures * MirrorStride };
    id<MTLBuffer> reflected = [queue.device newBufferWithLength:2 * MirrorBlock * sizeof(float)
                                                       options:MTLResourceStorageModeShared];
    if (!reflected) return NO;
    id<MTLBuffer> output = [queue.device newBufferWithLength:Textures * (ColorStride + IndirectStride) * sizeof(float)
                                                    options:MTLResourceStorageModeShared];
    MTLSamplerDescriptor *sampler = [MTLSamplerDescriptor new];
    sampler.minFilter = sampler.magFilter = MTLSamplerMinMagFilterLinear;
    sampler.sAddressMode = sampler.tAddressMode = MTLSamplerAddressModeClampToZero;
    id<MTLSamplerState> border = [queue.device newSamplerStateWithDescriptor:sampler];
    sampler.minFilter = MTLSamplerMinMagFilterNearest;
    sampler.mipFilter = MTLSamplerMipFilterLinear;
    id<MTLSamplerState> smooth = [queue.device newSamplerStateWithDescriptor:sampler];
    sampler.minFilter = MTLSamplerMinMagFilterLinear;
    sampler.magFilter = MTLSamplerMinMagFilterNearest;
    sampler.mipFilter = MTLSamplerMipFilterNotMipmapped;
    id<MTLSamplerState> point = [queue.device newSamplerStateWithDescriptor:sampler];
    sampler.mipFilter = MTLSamplerMipFilterLinear;
    sampler.maxAnisotropy = 4;
    id<MTLSamplerState> wideNearest = [queue.device newSamplerStateWithDescriptor:sampler];
    sampler.magFilter = MTLSamplerMinMagFilterLinear;
    sampler.maxAnisotropy = 16;
    id<MTLSamplerState> wideLinear = [queue.device newSamplerStateWithDescriptor:sampler];
    if (!arguments.contents || !output.contents || !border || !smooth || !point || !wideNearest || !wideLinear) {
        printf("reims: video pipeline failed %s\n", error.description.UTF8String ?: "unknown");
        return NO;
    }
    memset(output.contents, 0xff, output.length);
    id<MTLCommandBuffer> command = [queue commandBuffer];
    id<MTLComputeCommandEncoder> encoder = [command computeCommandEncoder];
    [encoder setComputePipelineState:pipeline];
    [encoder setSamplerState:border atIndex:0];
    [encoder setSamplerState:smooth atIndex:1];
    [encoder setSamplerState:point atIndex:2];
    [encoder setSamplerState:wideLinear atIndex:3];
    [encoder setSamplerState:wideNearest atIndex:4];
    for (unsigned slot = 0; slot < Views; slot += ColorViews) {
        ColorLayout layout = colorLayouts[slot / (8 * ColorViews)];
        unsigned full = (slot / (4 * ColorViews)) % 2, matrix = (slot / ColorViews) % 4;
        IOSurfaceRef surface = IOSurfaceCreate((__bridge CFDictionaryRef)@{
#if TARGET_OS_OSX
            (__bridge NSString *)kIOSurfacePlaneInfo: @[
                @{@"IOSurfacePlaneWidth": @(ColorWidth), @"IOSurfacePlaneHeight": @(ColorHeight),
                  @"IOSurfacePlaneBytesPerElement": @(1u << layout.wide), @"IOSurfacePlaneBytesPerRow": @64,
                  @"IOSurfacePlaneOffset": @0, @"IOSurfacePlaneSize": @(64 * ColorHeight)},
                @{@"IOSurfacePlaneWidth": @(ColorWidth / layout.dx), @"IOSurfacePlaneHeight": @(ColorHeight / layout.dy),
                  @"IOSurfacePlaneBytesPerElement": @(2u << layout.wide), @"IOSurfacePlaneBytesPerRow": @64,
                  @"IOSurfacePlaneOffset": @(64 * ColorHeight), @"IOSurfacePlaneSize": @(64 * ColorHeight / layout.dy)}
            ],
#endif
            (__bridge NSString *)kIOSurfaceWidth: @(ColorWidth),
            (__bridge NSString *)kIOSurfaceHeight: @(ColorHeight),
            (__bridge NSString *)kIOSurfacePixelFormat: @(layout.surface[full])
        });
        if (!surface) {
            [encoder endEncoding];
            return NO;
        }
        if (matrix) IOSurfaceSetValue(surface, CFSTR("IOSurfaceYCbCrMatrix"), matrices[matrix]);
        BOOL valid = fillColor(surface, layout);
        for (unsigned view = 0; view < ColorViews && valid; ++view) {
            MTLTextureDescriptor *desc = [MTLTextureDescriptor texture2DDescriptorWithPixelFormat:layout.formats[view]
                                               width:ColorWidth height:ColorHeight mipmapped:NO];
            desc.storageMode = MTLStorageModeShared;
            desc.usage = MTLTextureUsageShaderRead;
            id<MTLTexture> image = [queue.device newTextureWithDescriptor:desc iosurface:surface plane:0];
            valid = image.pixelFormat == layout.formats[view] && image.width == ColorWidth && image.height == ColorHeight;
            if (!valid) break;
            [images addObject:image];
        }
        CFRelease(surface);
        if (!valid) {
            [encoder endEncoding];
            printf("reims: IOSurface %08x video setup failed at slot %u\n", layout.surface[full], slot);
            return NO;
        }
    }
    uint8_t bytes[ColorHeight * ColorWidth * 4];
    for (unsigned i = 0; i < sizeof(bytes); ++i) bytes[i] = (uint8_t)(i * 79 + (i >> 2) * 17);
    for (unsigned i = 0; i < Textures - Views; ++i) {
        MTLTextureDescriptor *desc = [MTLTextureDescriptor texture2DDescriptorWithPixelFormat:formats[i]
            width:ColorWidth height:ColorHeight mipmapped:NO];
        desc.storageMode = MTLStorageModeShared;
        id<MTLTexture> image = [queue.device newTextureWithDescriptor:desc];
        if (!image) {
            [encoder endEncoding];
            printf("reims: ordinary texture setup failed at %u\n", i);
            return NO;
        }
        if (i + Views >= SrgbStart) srgbPattern(bytes, (i + Views - SrgbStart) % 2);
        [image replaceRegion:MTLRegionMake2D(0, 0, ColorWidth, ColorHeight) mipmapLevel:0
                   withBytes:bytes bytesPerRow:ColorWidth * 4];
        [images addObject:image];
    }
    for (unsigned slot = 0; slot < Textures; ++slot) {
        [args setArgumentBuffer:arguments offset:slot * stride];
        [args setTexture:images[slot] atIndex:0];
        [args setTexture:images[(slot + 37) % Textures] atIndex:2];
        [args setTexture:images[(slot + Textures / 2) % Textures] atIndex:1];
        [encoder setTexture:images[slot] atIndex:0];
        [encoder setBuffer:output offset:slot * ColorStride * sizeof(float) atIndex:0];
        [encoder dispatchThreadgroups:MTLSizeMake(ColorWidth / 8, ColorHeight / 4, 1)
                threadsPerThreadgroup:MTLSizeMake(8, 4, 1)];
    }
    [encoder setComputePipelineState:sampling];
    for (unsigned slot = 0; slot < Textures; ++slot) {
        [encoder useResource:images[slot] usage:MTLResourceUsageRead];
        [encoder useResource:images[(slot + 37) % Textures] usage:MTLResourceUsageRead];
        [encoder useResource:images[(slot + Textures / 2) % Textures] usage:MTLResourceUsageRead];
        [encoder setBuffer:arguments offset:slot * stride atIndex:1];
        [encoder setBuffer:output offset:(Textures * ColorStride + slot * IndirectStride) * sizeof(float) atIndex:0];
        [encoder dispatchThreadgroups:MTLSizeMake(ColorWidth / 8, ColorHeight / 4, 1)
                threadsPerThreadgroup:MTLSizeMake(8, 4, 1)];
    }
    for (unsigned path = 0; path < 2; ++path) {
        [encoder setComputePipelineState:mirrors[path]];
        for (unsigned slot = 0; slot < Textures; ++slot) {
            if (path) {
                [encoder useResource:images[slot] usage:MTLResourceUsageRead];
                [encoder setBuffer:arguments offset:slot * stride atIndex:1];
            } else {
                [encoder setTexture:images[slot] atIndex:0];
            }
            NSUInteger offset = (path * MirrorBlock + slot * MirrorStride) * sizeof(float);
            [encoder setBuffer:reflected offset:offset atIndex:0];
            [encoder dispatchThreadgroups:MTLSizeMake(ColorWidth / 8, ColorHeight / 4, 1)
                    threadsPerThreadgroup:MTLSizeMake(8, 4, 1)];
        }
    }
    [encoder endEncoding];
    if (!finish(command)) return NO;
    for (unsigned slot = 0; slot < Views; ++slot) {
        if (!verifyColor((const float *)output.contents + slot * ColorStride, colorLayouts[slot / (8 * ColorViews)],
                         (slot / (4 * ColorViews)) % 2, (slot / ColorViews) % 4, slot % ColorViews)) return NO;
    }
    for (unsigned slot = 0; slot < Textures; ++slot) {
        const float *direct = (const float *)output.contents + slot * ColorStride;
        const float *actual = (const float *)output.contents + Textures * ColorStride + slot * IndirectStride;
        const float *values = (const float *)reflected.contents + slot * MirrorStride;
        BOOL subsampled = slot < Views && colorLayouts[slot / (8 * ColorViews)].dx > 1;
        if (!verifyMirror(direct, values, values + MirrorBlock, slot, subsampled)) return NO;
        if (slot >= Views && !verifyGather(direct, actual, formats[slot - Views])) return NO;
        if (slot >= SrgbStart && !verifySrgbCubic(direct, actual, formats[slot - Views], (slot - SrgbStart) % 2)) return NO;
        for (unsigned i = 0; i < IndirectStride; ++i) {
            unsigned pixel = i / IndirectLanes, lane = i % IndirectLanes;
            unsigned source = slot;
            if (lane >= 24 && ((pixel % ColorWidth + pixel / ColorWidth) & 1) == 0)
                source = (slot + Textures / 2) % Textures;
            unsigned channel = lane % 24;
            if (lane >= 36) {
                BOOL third = ((pixel % ColorWidth ^ ((pixel / ColorWidth) >> 1)) & 2) != 0;
                if (third) source = (slot + 37) % Textures;
                channel = lane < 40 ? (third ? 16 : 12) + lane % 4 : lane - 40;
            }
            const float *reference = (const float *)output.contents + source * ColorStride;
            float expected = reference[pixel * 72 + 48 + channel];
            if (!(fabsf(actual[i] - expected) <= 1.0f / 2048)) {
                printf("reims: indirect texture %u pixel %u lane %u got %.8g expected %.8g\n",
                       slot, pixel, lane, actual[i], expected);
                return NO;
            }
        }
    }
    printf("reims: %u RGBA8 and BGRA8 sRGB bicubic samples verified against linear-light reference\n",
           (unsigned)((Textures - SrgbStart) * ColorWidth * ColorHeight * 2 * 2));
    printf("reims: %u argument buffer bicubic samples matched %u direct textures\n",
           (unsigned)(Textures * ColorWidth * ColorHeight * 2), (unsigned)Textures);
    printf("reims: %u argument buffer bicubic gathers matched %u direct textures\n",
           (unsigned)(Textures * ColorWidth * ColorHeight * 4), (unsigned)Textures);
    printf("reims: %u argument buffer bicubic selections matched %u direct textures\n",
           (unsigned)(Textures * ColorWidth * ColorHeight * 3), (unsigned)Textures);
    printf("reims: %u argument buffer texture branch results matched %u direct textures\n",
           (unsigned)(Textures * ColorWidth * ColorHeight * 4), (unsigned)Textures);
    printf("reims: %u mirrored bicubic gathers verified across %u direct and indirect textures\n",
           (unsigned)(Textures * ColorWidth * ColorHeight * 6), (unsigned)Textures);
    unsigned count = Views * ColorWidth * ColorHeight;
    printf("reims: IOSurface %u YCbCr, code and sRGB textures verified across %u reads, %u nearest, %u linear, %u mixed, %u anisotropic, %u bicubic samples and %u gathers\n",
           Views, count, count, count * 2, count * 4, count * 4, count * 2, count * 4);
    return YES;
}
