#include <math.h>

enum { ColorWidth = 16, ColorHeight = 8, ColorStride = ColorWidth * ColorHeight * 8 };

typedef struct {
    uint32_t surface[2];
    unsigned view[2];
    unsigned wide, dx, dy;
} ColorLayout;

static const ColorLayout colorLayouts[] = {
    {{'420v', '420f'}, {500, 540}, 0, 2, 2},
    {{'x420', 'xf20'}, {505, 543}, 1, 2, 2},
    {{'422v', '422f'}, {502, 541}, 0, 2, 1},
    {{'x422', 'xf22'}, {506, 544}, 1, 2, 1},
    {{'444v', '444f'}, {503, 542}, 0, 1, 1},
    {{'x444', 'xf44'}, {507, 545}, 1, 1, 1}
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

static BOOL verifyColor(const float *pixels, ColorLayout layout, unsigned full, unsigned matrix, unsigned raw)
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
    int limit = layout.wide ? 1023 : 255, shift = layout.wide ? 0 : 2;
    for (int y = 0; y < ColorHeight; ++y) {
        for (int x = 0; x < ColorWidth; ++x) {
            int luma = colorCode(layout, x, y, 0);
            int cb = colorChroma(layout, x, y, 1), cr = colorChroma(layout, x, y, 2);
            float expected[] = {(float)cr / limit, (float)luma / limit, (float)cb / limit, 1};
            if (!raw) {
                int l = full ? 256 * ((32768 * luma + limit / 2) / limit) : 9576 * ((luma << shift) - 64);
                int b = (cb << shift) - 512, r = (cr << shift) - 512;
                for (int k = 0; k < 3; ++k) {
                    int v = (l + coeff[k][0] * b + coeff[k][1] * r + 2048) >> 12;
                    expected[k] = MAX(0, MIN(2048, v)) / 2048.0f;
                }
            }
            for (int i = 0; i < 8; ++i) {
                if (!(fabsf(*pixels - expected[i % 4]) <= (raw ? 0.000002f : 0.0f))) {
                    printf("reims: IOSurface %08x view %u matrix %u at %d,%d component %d expected %.8f got %.8f\n",
                           layout.surface[full], layout.view[raw], matrix, x, y, i, expected[i % 4], *pixels);
                    return NO;
                }
                ++pixels;
            }
        }
    }
    return YES;
}

static BOOL checkVideoColor(id<MTLCommandQueue> queue)
{
    CFStringRef matrices[] = {NULL, CFSTR("ITU_R_601_4"), CFSTR("ITU_R_709_2"), CFSTR("ITU_R_2020")};
    enum { Layouts = sizeof(colorLayouts) / sizeof(ColorLayout), Views = Layouts * 2 * 4 * 2 };
    NSError *error = nil;
    NSURL *url = [NSURL fileURLWithPath:@"/redwood/lib/video.metallib"];
    id<MTLLibrary> library = [queue.device newLibraryWithURL:url error:&error];
    id<MTLFunction> function = [library newFunctionWithName:@"hakios_video"];
    if (!function) {
        printf("reims: video library failed %s\n", error.description.UTF8String ?: "missing hakios_video");
        return NO;
    }
    id<MTLComputePipelineState> pipeline = [queue.device newComputePipelineStateWithFunction:function error:&error];
    id<MTLBuffer> output = [queue.device newBufferWithLength:Views * ColorStride * sizeof(float)
                                                    options:MTLResourceStorageModeShared];
    if (!pipeline || !output.contents) {
        printf("reims: video pipeline failed %s\n", error.description.UTF8String ?: "unknown");
        return NO;
    }
    memset(output.contents, 0xcd, output.length);
    id<MTLCommandBuffer> command = [queue commandBuffer];
    id<MTLComputeCommandEncoder> encoder = [command computeCommandEncoder];
    [encoder setComputePipelineState:pipeline];
    for (unsigned slot = 0; slot < Views; slot += 2) {
        ColorLayout layout = colorLayouts[slot / 16];
        unsigned full = (slot / 8) % 2, matrix = (slot / 2) % 4;
        IOSurfaceRef surface = IOSurfaceCreate((__bridge CFDictionaryRef)@{
            (__bridge NSString *)kIOSurfaceWidth: @(ColorWidth),
            (__bridge NSString *)kIOSurfaceHeight: @(ColorHeight),
            (__bridge NSString *)kIOSurfacePixelFormat: @(layout.surface[full])
        });
        if (!surface) return NO;
        if (matrix) IOSurfaceSetValue(surface, CFSTR("IOSurfaceYCbCrMatrix"), matrices[matrix]);
        BOOL valid = fillColor(surface, layout);
        for (unsigned raw = 0; raw < 2 && valid; ++raw) {
            MTLTextureDescriptor *desc = [MTLTextureDescriptor texture2DDescriptorWithPixelFormat:layout.view[raw]
                                               width:ColorWidth height:ColorHeight mipmapped:NO];
            desc.storageMode = MTLStorageModeShared;
            desc.usage = MTLTextureUsageShaderRead;
            id<MTLTexture> image = [queue.device newTextureWithDescriptor:desc iosurface:surface plane:0];
            valid = image.pixelFormat == layout.view[raw] && image.width == ColorWidth && image.height == ColorHeight;
            if (!valid) break;
            [encoder setTexture:image atIndex:0];
            [encoder setBuffer:output offset:(slot + raw) * ColorStride * sizeof(float) atIndex:0];
            [encoder dispatchThreadgroups:MTLSizeMake(ColorWidth / 8, ColorHeight / 4, 1)
                    threadsPerThreadgroup:MTLSizeMake(8, 4, 1)];
        }
        CFRelease(surface);
        if (!valid) {
            printf("reims: IOSurface %08x video setup failed at slot %u\n", layout.surface[full], slot);
            return NO;
        }
    }
    [encoder endEncoding];
    if (!finish(command)) return NO;
    for (unsigned slot = 0; slot < Views; ++slot) {
        if (!verifyColor((const float *)output.contents + slot * ColorStride, colorLayouts[slot / 16],
                         (slot / 8) % 2, (slot / 2) % 4, slot % 2)) return NO;
    }
    printf("reims: IOSurface %u YCbCr and code textures verified across %u reads and samples\n",
           Views, Views * ColorWidth * ColorHeight * 2);
    return YES;
}
