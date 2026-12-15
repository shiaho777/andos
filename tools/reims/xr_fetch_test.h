#include <math.h>

static BOOL checkXRFormat(id<MTLCommandQueue> queue, id<MTLLibrary> library, id<MTLLibrary> xr, unsigned code)
{
    MTLRenderPipelineDescriptor *pipeline = [MTLRenderPipelineDescriptor new];
    MTLRenderPassDescriptor *pass = [MTLRenderPassDescriptor renderPassDescriptor];
    for (unsigned i = 0; i < 3; ++i) {
        MTLPixelFormat format = i == 2 ? MTLPixelFormatR32Float : (MTLPixelFormat)code;
        MTLTextureDescriptor *desc = [MTLTextureDescriptor texture2DDescriptorWithPixelFormat:format
                                                                                     width:64 height:16 mipmapped:NO];
        desc.storageMode = MTLStorageModePrivate;
        desc.usage = MTLTextureUsageRenderTarget;
        id<MTLTexture> texture = [queue.device newTextureWithDescriptor:desc];
        if (!texture) {
            printf("reims: could not create XR test attachment %u\n", i);
            return NO;
        }
        pipeline.colorAttachments[i].pixelFormat = format;
        pass.colorAttachments[i].texture = texture;
        pass.colorAttachments[i].loadAction = MTLLoadActionClear;
        pass.colorAttachments[i].storeAction = MTLStoreActionStore;
    }
    if (code != 550) {
        pass.colorAttachments[0].clearColor = MTLClearColorMake(1, 0.5, -0.25, 0.2);
        pass.colorAttachments[1].clearColor = MTLClearColorMake(0.125, 0, 0.75, 0.8);
    }
    pipeline.vertexFunction = [library newFunctionWithName:@"hakios_vertex"];
    NSError *error = nil;
    NSString *fetch = code == 550 ? @"hakios_fetch_xr" : @"hakios_fetch_xr_srgb";
    id<MTLRenderPipelineState> states[2];
    for (unsigned i = 0; i < 2; ++i) {
        NSString *name = i ? fetch : @"hakios_paint_xr";
        pipeline.fragmentFunction = [xr newFunctionWithName:name];
        if (!pipeline.fragmentFunction) return NO;
        states[i] = [queue.device newRenderPipelineStateWithDescriptor:pipeline error:&error];
        if (!states[i]) {
            printf("reims: %s failed %s\n", name.UTF8String, error.description.UTF8String ?: "unknown");
            return NO;
        }
    }
    id<MTLBuffer> output = [queue.device newBufferWithLength:4096 options:MTLResourceStorageModeShared];
    if (!output.contents) return NO;
    id<MTLCommandBuffer> command = [queue commandBuffer];
    id<MTLRenderCommandEncoder> draw = [command renderCommandEncoderWithDescriptor:pass];
    for (unsigned i = 0; i < 2; ++i) {
        if (code != 550) {
            NSUInteger top = i ? 0 : 2;
            [draw setScissorRect:(MTLScissorRect){0, top, 64, 16 - top}];
        }
        [draw setRenderPipelineState:states[i]];
        [draw drawPrimitives:MTLPrimitiveTypeTriangle vertexStart:0 vertexCount:3];
    }
    [draw endEncoding];
    id<MTLBlitCommandEncoder> blit = [command blitCommandEncoder];
    readFrame(blit, pass.colorAttachments[2].texture, output);
    [blit endEncoding];
    if (!finish(command)) return NO;
    const float *values = output.contents;
    for (unsigned i = 0; i < 1024; ++i) {
        unsigned x = i % 64, y = i / 64;
        unsigned a = x & 2 ? 4 : 1, b = y & 2 ? 3 : 2;
        float expected = 32 + i + 2048 * ((x & 1) + 2 * (y & 1) + 4 * a + 32 * b);
        float tolerance = 0;
        if (code != 550) {
            float lanes[] = {x & 1, x & 32 ? 0.00106234f : 0.12477182f, x & 32 ? -0.25015828f : 1.24783979f,
                             code == 555 ? 1.0f : a / 5.0f, y & 8 ? -0.49990456f : 0.74916768f, y & 1,
                             y & 4 ? 0.49990456f : 0.01983244f, code == 555 ? 1.0f : b / 5.0f};
            float cleared[] = {1, 0.49990456f, -0.25015828f, code == 555 ? 1.0f : 0.2f,
                               0.12477182f, 0, 0.74916768f, code == 555 ? 1.0f : 0.8f};
            expected = (y < 2 ? cleared : lanes)[(i >> 2) & 7];
            tolerance = 0.00012f;
        }
        if (!isfinite(values[i]) || fabsf(values[i] - expected) > tolerance) {
            printf("reims: XR %u pixel %u,%u expected %g got %g\n", code, x, y, expected, values[i]);
            return NO;
        }
    }
    if (code == 550) printf("reims: five input attachments verified across 1024 pixels\n");
    else printf("reims: XR sRGB %u fetch verified across 1024 pixels\n", code);
    return YES;
}

static BOOL checkXRFetch(id<MTLCommandQueue> queue, id<MTLLibrary> library)
{
    NSError *error = nil;
    NSURL *url = [NSURL fileURLWithPath:@"/redwood/lib/xr_fetch.metallib"];
    id<MTLLibrary> xr = [queue.device newLibraryWithURL:url error:&error];
    if (!xr) {
        printf("reims: XR library failed %s\n", error.description.UTF8String ?: "unknown");
        return NO;
    }
    const unsigned formats[] = {550, 551, 553, 555};
    for (unsigned i = 0; i < sizeof(formats) / sizeof(formats[0]); ++i) {
        if (!checkXRFormat(queue, library, xr, formats[i])) return NO;
    }
    return YES;
}
