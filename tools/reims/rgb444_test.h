static BOOL checkPlanes(IOSurfaceRef surface, unsigned pass)
{
    if (IOSurfaceLock(surface, kIOSurfaceLockReadOnly, NULL)) return NO;
    const uint8_t *luma = IOSurfaceGetBaseAddressOfPlane(surface, 0);
    const uint8_t *chroma = IOSurfaceGetBaseAddressOfPlane(surface, 1);
    size_t yStride = IOSurfaceGetBytesPerRowOfPlane(surface, 0);
    size_t cStride = IOSurfaceGetBytesPerRowOfPlane(surface, 1);
    BOOL valid = luma && chroma && yStride >= 64 && cStride >= 128;
    for (unsigned y = 0; valid && y < 16; ++y) {
        for (unsigned x = 0; x < 64; ++x) {
            const uint8_t *c = chroma + y * cStride + 2 * x;
            uint8_t green = luma[y * yStride + x];
            uint8_t wantG = pass == 1 && x < 32 ? 255 : 0;
            uint8_t wantB = (x < 32) == (pass == 0) ? 255 : 0;
            uint8_t wantR = pass == 0 && x >= 32 ? 255 : 0;
            if (green != wantG || c[0] != wantB || c[1] != wantR) {
                printf("reims: RGB444 pass %u pixel %u,%u expected %u,%u,%u got %u,%u,%u\n",
                       pass, x, y, wantR, wantG, wantB, c[1], green, c[0]);
                valid = NO;
                break;
            }
        }
    }
    return !IOSurfaceUnlock(surface, kIOSurfaceLockReadOnly, NULL) && valid;
}

static BOOL checkRGB444(id<MTLCommandQueue> queue, id<MTLLibrary> library)
{
    IOSurfaceRef surface = IOSurfaceCreate((__bridge CFDictionaryRef)@{
        (__bridge NSString *)kIOSurfaceWidth: @64, (__bridge NSString *)kIOSurfaceHeight: @16,
        (__bridge NSString *)kIOSurfacePixelFormat: @((uint32_t)'444f'),
        (__bridge NSString *)kIOSurfacePlaneInfo: @[
            @{(__bridge NSString *)kIOSurfacePlaneWidth: @64, (__bridge NSString *)kIOSurfacePlaneHeight: @16,
              (__bridge NSString *)kIOSurfacePlaneBytesPerElement: @1, (__bridge NSString *)kIOSurfacePlaneBytesPerRow: @256},
            @{(__bridge NSString *)kIOSurfacePlaneWidth: @64, (__bridge NSString *)kIOSurfacePlaneHeight: @16,
              (__bridge NSString *)kIOSurfacePlaneBytesPerElement: @2, (__bridge NSString *)kIOSurfacePlaneBytesPerRow: @256}
        ]
    });
    if (!surface) return NO;
    MTLPixelFormat format = (MTLPixelFormat)542;
    MTLTextureDescriptor *desc = [MTLTextureDescriptor texture2DDescriptorWithPixelFormat:format
                                                                                 width:64 height:16 mipmapped:NO];
    desc.storageMode = MTLStorageModeShared;
    desc.usage = MTLTextureUsageShaderRead | MTLTextureUsageRenderTarget;
    id<MTLTexture> texture = [queue.device newTextureWithDescriptor:desc iosurface:surface plane:0];
    CFRelease(surface);
    if (!texture || texture.iosurface != surface || IOSurfaceGetPlaneCount(surface) != 2) return NO;
    MTLRenderPipelineDescriptor *pipeline = [MTLRenderPipelineDescriptor new];
    pipeline.vertexFunction = [library newFunctionWithName:@"hakios_vertex"];
    pipeline.fragmentFunction = [library newFunctionWithName:@"hakios_fragment"];
    pipeline.colorAttachments[0].pixelFormat = format;
    NSError *error = nil;
    id<MTLRenderPipelineState> paint = [queue.device newRenderPipelineStateWithDescriptor:pipeline error:&error];
    pipeline.fragmentFunction = [library newFunctionWithName:@"hakios_fetch"];
    if (!paint || !pipeline.fragmentFunction) return NO;
    id<MTLRenderPipelineState> fetch = [queue.device newRenderPipelineStateWithDescriptor:pipeline error:&error];
    if (!fetch) {
        printf("reims: RGB444 fetch failed %s\n", error.description.UTF8String ?: "unknown");
        return NO;
    }
    for (unsigned i = 0; i < 2; ++i) {
        id<MTLCommandBuffer> command = [queue commandBuffer];
        MTLRenderPassDescriptor *pass = [MTLRenderPassDescriptor renderPassDescriptor];
        pass.colorAttachments[0].texture = texture;
        pass.colorAttachments[0].loadAction = i ? MTLLoadActionLoad : MTLLoadActionClear;
        pass.colorAttachments[0].storeAction = MTLStoreActionStore;
        id<MTLRenderCommandEncoder> draw = [command renderCommandEncoderWithDescriptor:pass];
        if (!i) {
            [draw setRenderPipelineState:paint];
            [draw drawPrimitives:MTLPrimitiveTypeTriangle vertexStart:0 vertexCount:3];
        }
        [draw setRenderPipelineState:fetch];
        [draw drawPrimitives:MTLPrimitiveTypeTriangle vertexStart:0 vertexCount:3];
        [draw endEncoding];
        if (!finish(command) || !checkPlanes(texture.iosurface, i)) return NO;
    }
    printf("reims: RGB444 fetch and reload verified across 2048 pixels\n");
    return YES;
}
