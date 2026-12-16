#import <Metal/Metal.h>

static id<MTLRenderPipelineState> lumaPipeline(id<MTLLibrary> library, MTLPixelFormat format)
{
    MTLRenderPipelineDescriptor *desc = [MTLRenderPipelineDescriptor new];
    desc.vertexFunction = [library newFunctionWithName:@"lumaVertex"];
    desc.fragmentFunction = [library newFunctionWithName:@"lumaLight"];
    desc.colorAttachments[0].pixelFormat = format;
    if (!desc.vertexFunction || !desc.fragmentFunction) return nil;
    return [library.device newRenderPipelineStateWithDescriptor:desc error:NULL];
}

static BOOL drawLuma(id<MTLCommandBuffer> buffer, id<MTLRenderPipelineState> pipeline,
                     id<MTLTexture> texture, uint32_t scene)
{
    MTLRenderPassDescriptor *pass = [MTLRenderPassDescriptor renderPassDescriptor];
    pass.colorAttachments[0].texture = texture;
    pass.colorAttachments[0].loadAction = MTLLoadActionDontCare;
    pass.colorAttachments[0].storeAction = MTLStoreActionStore;
    id<MTLRenderCommandEncoder> encoder = [buffer renderCommandEncoderWithDescriptor:pass];
    if (!encoder) return NO;
    [encoder setRenderPipelineState:pipeline];
    [encoder setFragmentBytes:&scene length:sizeof(scene) atIndex:0];
    [encoder drawPrimitives:MTLPrimitiveTypeTriangle vertexStart:0 vertexCount:3];
    [encoder endEncoding];
    return YES;
}
