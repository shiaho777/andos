#include "xr_mip_test.h"
#include "xr_write_test.h"
#include "xr_transfer_test.h"

static float xrChannel(unsigned code, unsigned x, unsigned y, unsigned lane)
{
    unsigned a = x & 2 ? 4 : 1, b = y & 2 ? 3 : 2;
    float lanes[] = {x & 1, x & 32 ? 0.00106234f : 0.12477182f, x & 32 ? -0.25015828f : 1.24783979f,
                     code == 555 ? 1.0f : a / 5.0f, y & 8 ? -0.49990456f : 0.74916768f, y & 1,
                     y & 4 ? 0.49990456f : 0.01983244f, code == 555 ? 1.0f : b / 5.0f};
    float cleared[] = {1, 0.49990456f, -0.25015828f, code == 555 ? 1.0f : 0.2f,
                       0.12477182f, 0, 0.74916768f, code == 555 ? 1.0f : 0.8f};
    return (y < 2 ? cleared : lanes)[lane];
}

static BOOL checkXRReads(id<MTLCommandQueue> queue, id<MTLLibrary> library, id<MTLLibrary> xr,
                         MTLRenderPassDescriptor *pass, unsigned code)
{
    MTLRenderPipelineDescriptor *pipeline = [MTLRenderPipelineDescriptor new];
    pipeline.vertexFunction = [library newFunctionWithName:@"hakios_vertex"];
    pipeline.fragmentFunction = [xr newFunctionWithName:@"hakios_sample_xr"];
    pipeline.colorAttachments[0].pixelFormat = MTLPixelFormatR32Float;
    id<MTLFunction> reader = [xr newFunctionWithName:@"hakios_read_xr"];
    if (!pipeline.fragmentFunction || !reader) return NO;
    NSError *error = nil;
    id<MTLRenderPipelineState> state = [queue.device newRenderPipelineStateWithDescriptor:pipeline error:&error];
    id<MTLComputePipelineState> kernel = [queue.device newComputePipelineStateWithFunction:reader error:&error];
    if (!state || !kernel) {
        printf("reims: XR %u sampling pipeline failed %s\n", code, error.description.UTF8String ?: "unknown");
        return NO;
    }
    id<MTLBuffer> sampled = [queue.device newBufferWithLength:4096 options:MTLResourceStorageModeShared];
    id<MTLBuffer> direct = [queue.device newBufferWithLength:4096 options:MTLResourceStorageModeShared];
    if (!sampled.contents || !direct.contents) return NO;
    MTLRenderPassDescriptor *target = [MTLRenderPassDescriptor renderPassDescriptor];
    target.colorAttachments[0].texture = pass.colorAttachments[2].texture;
    target.colorAttachments[0].loadAction = MTLLoadActionClear;
    target.colorAttachments[0].storeAction = MTLStoreActionStore;
    id<MTLCommandBuffer> command = [queue commandBuffer];
    id<MTLRenderCommandEncoder> draw = [command renderCommandEncoderWithDescriptor:target];
    [draw setRenderPipelineState:state];
    for (unsigned i = 0; i < 2; ++i) [draw setFragmentTexture:pass.colorAttachments[i].texture atIndex:i];
    [draw drawPrimitives:MTLPrimitiveTypeTriangle vertexStart:0 vertexCount:3];
    [draw endEncoding];
    id<MTLBlitCommandEncoder> blit = [command blitCommandEncoder];
    readFrame(blit, target.colorAttachments[0].texture, sampled);
    [blit endEncoding];
    id<MTLComputeCommandEncoder> compute = [command computeCommandEncoder];
    [compute setComputePipelineState:kernel];
    for (unsigned i = 0; i < 2; ++i) [compute setTexture:pass.colorAttachments[i].texture atIndex:i];
    [compute setBuffer:direct offset:0 atIndex:0];
    [compute dispatchThreadgroups:MTLSizeMake(32, 1, 1) threadsPerThreadgroup:MTLSizeMake(32, 1, 1)];
    [compute endEncoding];
    if (!finish(command)) return NO;
    const float *samples = sampled.contents, *reads = direct.contents;
    for (unsigned i = 0; i < 1024; ++i) {
        unsigned x = i % 64, y = i / 64, lane = (i >> 2) & 7;
        unsigned right = x < 63 ? x + 1 : x, down = y < 15 ? y + 1 : y;
        float point = xrChannel(code, x, y, lane);
        float linear = (point + xrChannel(code, right, y, lane) + xrChannel(code, x, down, lane)
                        + xrChannel(code, right, down, lane)) * 0.25f;
        if (!isfinite(samples[i]) || fabsf(samples[i] - linear) > 0.00012f ||
            !isfinite(reads[i]) || fabsf(reads[i] - point) > 0.00012f) {
            printf("reims: XR %u pixel %u,%u sample %g expected %g read %g expected %g\n",
                   code, x, y, samples[i], linear, reads[i], point);
            return NO;
        }
    }
    printf("reims: XR sRGB %u linear sample and compute read verified across 1024 pixels\n", code);
    return YES;
}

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
        if (code != 550 && i < 2) desc.usage |= MTLTextureUsageShaderRead;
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
            expected = xrChannel(code, x, y, (i >> 2) & 7);
            tolerance = 0.00012f;
        }
        if (!isfinite(values[i]) || fabsf(values[i] - expected) > tolerance) {
            printf("reims: XR %u pixel %u,%u expected %g got %g\n", code, x, y, expected, values[i]);
            return NO;
        }
    }
    if (code == 550) printf("reims: five input attachments verified across 1024 pixels\n");
    else printf("reims: XR sRGB %u fetch verified across 1024 pixels\n", code);
    return code == 550 || checkXRReads(queue, library, xr, pass, code);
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
    NSURL *writeURL = [NSURL fileURLWithPath:@"/redwood/lib/xr_write.metallib"];
    id<MTLLibrary> writes = [queue.device newLibraryWithURL:writeURL error:&error];
    if (!writes) {
        printf("reims: XR write library failed %s\n", error.description.UTF8String ?: "unknown");
        return NO;
    }
    const unsigned formats[] = {550, 551, 553, 555};
    for (unsigned i = 0; i < sizeof(formats) / sizeof(formats[0]); ++i) {
        if (!checkXRFormat(queue, library, xr, formats[i])) return NO;
        if (formats[i] != 550 && !checkXRMips(queue, library, xr, formats[i], 7)) return NO;
        if (formats[i] != 550 && !checkXRWrites(queue, library, writes, formats[i])) return NO;
        if (formats[i] >= 553 && !checkXRTransfers(queue, writes, formats[i])) return NO;
    }
    return YES;
}
