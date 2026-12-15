#include <math.h>

static BOOL checkXRWrites(id<MTLCommandQueue> queue, id<MTLLibrary> library, id<MTLLibrary> shaders, unsigned code)
{
    MTLTextureDescriptor *desc = [MTLTextureDescriptor texture2DDescriptorWithPixelFormat:(MTLPixelFormat)code
                                                                                 width:64 height:16 mipmapped:NO];
    desc.storageMode = MTLStorageModePrivate;
    desc.usage = MTLTextureUsageShaderRead | MTLTextureUsageShaderWrite;
    id<MTLTexture> image = [queue.device newTextureWithDescriptor:desc];
    desc.usage |= MTLTextureUsageRenderTarget;
    id<MTLTexture> target = [queue.device newTextureWithDescriptor:desc];
    desc.pixelFormat = MTLPixelFormatR32Float;
    desc.usage = MTLTextureUsageRenderTarget;
    id<MTLTexture> frame = [queue.device newTextureWithDescriptor:desc];
    id<MTLBuffer> output = [queue.device newBufferWithLength:53248 options:MTLResourceStorageModeShared];
    if (!image || !target || !frame || !output.contents) {
        printf("reims: XR %u write resources unavailable\n", code);
        return NO;
    }
    NSError *error = nil;
    NSString *names[] = {@"hakios_write_xr", @"hakios_update_xr", @"hakios_verify_xr"};
    id<MTLComputePipelineState> states[3];
    for (unsigned i = 0; i < 3; ++i) {
        id<MTLFunction> function = [shaders newFunctionWithName:names[i]];
        if (!function) return NO;
        states[i] = [queue.device newComputePipelineStateWithFunction:function error:&error];
        if (!states[i]) {
            printf("reims: %s failed %s\n", names[i].UTF8String, error.description.UTF8String ?: "unknown");
            return NO;
        }
    }
    MTLRenderPipelineDescriptor *pipeline = [MTLRenderPipelineDescriptor new];
    pipeline.vertexFunction = [library newFunctionWithName:@"hakios_vertex"];
    pipeline.fragmentFunction = [shaders newFunctionWithName:@"hakios_copy_xr"];
    if (!pipeline.fragmentFunction) return NO;
    pipeline.colorAttachments[0].pixelFormat = frame.pixelFormat;
    id<MTLRenderPipelineState> state = [queue.device newRenderPipelineStateWithDescriptor:pipeline error:&error];
    if (!state) {
        printf("reims: XR %u fragment write failed %s\n", code, error.description.UTF8String ?: "unknown");
        return NO;
    }
    id<MTLCommandBuffer> command = [queue commandBuffer];
    for (unsigned stage = 0; stage < 3; ++stage) {
        if (stage < 2) {
            id<MTLComputeCommandEncoder> write = [command computeCommandEncoder];
            [write setComputePipelineState:states[stage]];
            [write setTexture:image atIndex:0];
            [write dispatchThreadgroups:MTLSizeMake(32, 1, 1) threadsPerThreadgroup:MTLSizeMake(32, 1, 1)];
            [write endEncoding];
        } else {
            MTLRenderPassDescriptor *pass = [MTLRenderPassDescriptor renderPassDescriptor];
            pass.colorAttachments[0].texture = frame;
            pass.colorAttachments[0].loadAction = MTLLoadActionDontCare;
            pass.colorAttachments[0].storeAction = MTLStoreActionStore;
            id<MTLRenderCommandEncoder> draw = [command renderCommandEncoderWithDescriptor:pass];
            [draw setRenderPipelineState:state];
            [draw setFragmentTexture:image atIndex:0];
            [draw setFragmentTexture:target atIndex:1];
            [draw drawPrimitives:MTLPrimitiveTypeTriangle vertexStart:0 vertexCount:3];
            [draw endEncoding];
        }
        id<MTLComputeCommandEncoder> read = [command computeCommandEncoder];
        [read setComputePipelineState:states[2]];
        [read setTexture:stage == 2 ? target : image atIndex:0];
        [read setBuffer:output offset:stage * 16384 atIndex:0];
        [read dispatchThreadgroups:MTLSizeMake(32, 1, 1) threadsPerThreadgroup:MTLSizeMake(32, 1, 1)];
        [read endEncoding];
    }
    id<MTLBlitCommandEncoder> blit = [command blitCommandEncoder];
    [blit copyFromTexture:frame sourceSlice:0 sourceLevel:0 sourceOrigin:MTLOriginMake(0, 0, 0)
               sourceSize:MTLSizeMake(64, 16, 1) toBuffer:output destinationOffset:49152
   destinationBytesPerRow:256 destinationBytesPerImage:4096];
    [blit endEncoding];
    if (!finish(command)) return NO;
    const float *values = output.contents;
    for (unsigned i = 0; i < 1024; ++i) {
        unsigned x = i % 64, y = i / 64;
        float halfAlpha = code == 551 ? 128.0f / 255.0f : 0.5f;
        float rgba[] = {x & 1 ? 1.24783979f : -0.25015828f, x & 2 ? 0.49990456f : 0.12477182f,
                        y & 1 ? 1.0f : 0.0f, code == 555 ? 1.0f : (y & 2 ? halfAlpha : 0.2f)};
        for (unsigned stage = 0; stage < 3; ++stage) {
            for (unsigned c = 0; c < 4; ++c) {
                unsigned lane = stage == 1 && c < 3 ? (c + 2) % 3 : c;
                float got = values[stage * 4096 + 4 * i + c];
                if (!isfinite(got) || fabsf(got - rgba[lane]) > 0.00012f) {
                    printf("reims: XR %u write %u pixel %u,%u lane %u expected %g got %g\n",
                           code, stage, x, y, c, rgba[lane], got);
                    return NO;
                }
            }
        }
        float pixel = values[12288 + i];
        if (!isfinite(pixel) || fabsf(pixel - rgba[0]) > 0.00012f) {
            printf("reims: XR %u fragment output %u,%u expected %g got %g\n", code, x, y, rgba[0], pixel);
            return NO;
        }
    }
    printf("reims: XR sRGB %u compute write, in-place update and fragment write verified across 1024 pixels\n", code);
    return YES;
}
