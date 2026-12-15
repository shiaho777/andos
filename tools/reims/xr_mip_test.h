#include <math.h>

static float xrChecker(float uv, unsigned mip)
{
    unsigned side = 64 >> mip;
    float p = uv * side - 0.5f;
    if (p <= 0) return 0;
    if (p >= side - 1) return (side - 1) & 1;
    unsigned left = (unsigned)p;
    return left & 1 ? 1 - (p - left) : p - left;
}

static BOOL checkXRMips(id<MTLCommandQueue> queue, id<MTLLibrary> library, id<MTLLibrary> xr,
                       unsigned code, unsigned levels)
{
    MTLTextureDescriptor *desc = [MTLTextureDescriptor texture2DDescriptorWithPixelFormat:(MTLPixelFormat)code
                                                                                 width:64 height:64 mipmapped:levels > 1];
    desc.usage = MTLTextureUsageRenderTarget | MTLTextureUsageShaderRead;
    desc.storageMode = MTLStorageModePrivate;
    id<MTLTexture> image = [queue.device newTextureWithDescriptor:desc];
    if (image.mipmapLevelCount != levels) {
        printf("reims: XR %u mip count %lu\n", code, (unsigned long)image.mipmapLevelCount);
        return NO;
    }
    MTLRenderPipelineDescriptor *pipeline = [MTLRenderPipelineDescriptor new];
    pipeline.vertexFunction = [library newFunctionWithName:@"hakios_vertex"];
    pipeline.fragmentFunction = [xr newFunctionWithName:@"hakios_paint_mip"];
    pipeline.colorAttachments[0].pixelFormat = image.pixelFormat;
    id<MTLFunction> reader = [xr newFunctionWithName:@"hakios_sample_mip"];
    if (!pipeline.fragmentFunction || !reader) return NO;
    NSError *error = nil;
    id<MTLRenderPipelineState> state = [queue.device newRenderPipelineStateWithDescriptor:pipeline error:&error];
    id<MTLComputePipelineState> kernel = [queue.device newComputePipelineStateWithFunction:reader error:&error];
    pipeline.fragmentFunction = [xr newFunctionWithName:@"hakios_draw_mip"];
    pipeline.colorAttachments[0].pixelFormat = MTLPixelFormatR32Float;
    if (!pipeline.fragmentFunction) return NO;
    id<MTLRenderPipelineState> sample = [queue.device newRenderPipelineStateWithDescriptor:pipeline error:&error];
    if (!state || !kernel || !sample) {
        printf("reims: XR %u mip pipeline failed %s\n", code, error.description.UTF8String ?: "unknown");
        return NO;
    }
    MTLSamplerDescriptor *sampler = [MTLSamplerDescriptor new];
    sampler.minFilter = MTLSamplerMinMagFilterLinear;
    sampler.magFilter = MTLSamplerMinMagFilterLinear;
    sampler.mipFilter = MTLSamplerMipFilterLinear;
    sampler.sAddressMode = MTLSamplerAddressModeClampToEdge;
    sampler.tAddressMode = MTLSamplerAddressModeClampToEdge;
    sampler.lodMinClamp = 0.75f;
    sampler.lodMaxClamp = 4.25f;
    id<MTLSamplerState> bound = [queue.device newSamplerStateWithDescriptor:sampler];
    if (!bound) return NO;
    MTLTextureDescriptor *result = [MTLTextureDescriptor texture2DDescriptorWithPixelFormat:MTLPixelFormatR32Float
                                                                                    width:64 height:32 mipmapped:NO];
    result.usage = MTLTextureUsageRenderTarget;
    result.storageMode = MTLStorageModePrivate;
    id<MTLTexture> frame = [queue.device newTextureWithDescriptor:result];
    id<MTLBuffer> output = [queue.device newBufferWithLength:73728 options:MTLResourceStorageModeShared];
    if (!frame || !output.contents) return NO;
    id<MTLCommandBuffer> command = [queue commandBuffer];
    for (unsigned mip = 0; mip < levels; ++mip) {
        MTLRenderPassDescriptor *pass = [MTLRenderPassDescriptor renderPassDescriptor];
        pass.colorAttachments[0].texture = image;
        pass.colorAttachments[0].level = mip;
        pass.colorAttachments[0].loadAction = MTLLoadActionDontCare;
        pass.colorAttachments[0].storeAction = MTLStoreActionStore;
        id<MTLRenderCommandEncoder> draw = [command renderCommandEncoderWithDescriptor:pass];
        [draw setRenderPipelineState:state];
        [draw setFragmentBytes:&mip length:sizeof(mip) atIndex:0];
        [draw drawPrimitives:MTLPrimitiveTypeTriangle vertexStart:0 vertexCount:3];
        [draw endEncoding];
    }
    id<MTLComputeCommandEncoder> compute = [command computeCommandEncoder];
    [compute setComputePipelineState:kernel];
    [compute setTexture:image atIndex:0];
    [compute setSamplerState:bound atIndex:0];
    [compute setBuffer:output offset:0 atIndex:0];
    [compute dispatchThreadgroups:MTLSizeMake(64, 1, 1) threadsPerThreadgroup:MTLSizeMake(32, 1, 1)];
    [compute endEncoding];
    MTLRenderPassDescriptor *target = [MTLRenderPassDescriptor renderPassDescriptor];
    target.colorAttachments[0].texture = frame;
    target.colorAttachments[0].loadAction = MTLLoadActionDontCare;
    target.colorAttachments[0].storeAction = MTLStoreActionStore;
    id<MTLRenderCommandEncoder> draw = [command renderCommandEncoderWithDescriptor:target];
    [draw setRenderPipelineState:sample];
    [draw setFragmentTexture:image atIndex:0];
    [draw setFragmentSamplerState:bound atIndex:0];
    [draw drawPrimitives:MTLPrimitiveTypeTriangle vertexStart:0 vertexCount:3];
    [draw endEncoding];
    id<MTLBlitCommandEncoder> blit = [command blitCommandEncoder];
    [blit copyFromTexture:frame sourceSlice:0 sourceLevel:0 sourceOrigin:MTLOriginMake(0, 0, 0)
               sourceSize:MTLSizeMake(64, 32, 1) toBuffer:output destinationOffset:65536
   destinationBytesPerRow:256 destinationBytesPerImage:8192];
    [blit endEncoding];
    if (!finish(command)) return NO;
    const float *values = output.contents;
    for (unsigned index = 0; index < 4096; ++index) {
        unsigned i = index % 2048;
        float u = (i % 17) / 16.0f, v = ((i * 7) % 17) / 16.0f;
        float level = (i % 1024) / 128.0f - 1 - (i >= 1024 ? 0x1p-12f : 0);
        float lod = (float)(_Float16)level;
        if (index >= 2048) lod = fminf(4.25f, fmaxf(0.75f, lod));
        lod = fminf(levels - 1, fmaxf(0, lod));
        unsigned a = (unsigned)lod, b = a + 1 == levels ? a : a + 1;
        float weight = floorf((lod - a) * 64) / 64;
        float first[] = {xrChecker(u, a), xrChecker(v, a), a & 1, code == 555 ? 1 : (a >> 1) & 1};
        float second[] = {xrChecker(u, b), xrChecker(v, b), b & 1, code == 555 ? 1 : (b >> 1) & 1};
        for (unsigned c = 0; c < 4; ++c) {
            float expected = first[c] + weight * (second[c] - first[c]);
            float got = values[4 * index + c];
            if (!isfinite(got) || fabsf(got - expected) > 0.000125f) {
                printf("reims: XR %u mip sample %u channel %u expected %g got %g\n", code, index, c, expected, got);
                return NO;
            }
            if (index >= 2048 && c == (i & 3)) {
                float pixel = values[16384 + i];
                if (!isfinite(pixel) || fabsf(pixel - expected) > 0.000125f) {
                    printf("reims: XR %u mip pixel %u expected %g got %g\n", code, i, expected, pixel);
                    return NO;
                }
            }
        }
    }
    printf("reims: XR sRGB %u mip count %u verified 4096 compute and 2048 fragment samples\n", code, levels);
    return YES;
}
