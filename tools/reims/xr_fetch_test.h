static BOOL checkXRFetch(id<MTLCommandQueue> queue, id<MTLLibrary> library)
{
    MTLRenderPipelineDescriptor *pipeline = [MTLRenderPipelineDescriptor new];
    MTLRenderPassDescriptor *pass = [MTLRenderPassDescriptor renderPassDescriptor];
    for (unsigned i = 0; i < 3; ++i) {
        MTLPixelFormat format = i == 2 ? MTLPixelFormatR32Float : (MTLPixelFormat)550;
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
    pipeline.vertexFunction = [library newFunctionWithName:@"hakios_vertex"];
    NSError *error = nil;
    NSURL *url = [NSURL fileURLWithPath:@"/redwood/lib/xr_fetch.metallib"];
    id<MTLLibrary> xr = [queue.device newLibraryWithURL:url error:&error];
    if (!xr) {
        printf("reims: XR library failed %s\n", error.description.UTF8String ?: "unknown");
        return NO;
    }
    id<MTLRenderPipelineState> states[2];
    for (unsigned i = 0; i < 2; ++i) {
        NSString *name = i ? @"hakios_fetch_xr" : @"hakios_paint_xr";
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
        if (values[i] != expected) {
            printf("reims: XR pixel %u,%u expected %.0f got %g\n", x, y, expected, values[i]);
            return NO;
        }
    }
    printf("reims: five input attachments verified across 1024 pixels\n");
    return YES;
}
