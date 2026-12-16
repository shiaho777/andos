typedef struct {
    id<MTLTexture> planes[4][2];
} VideoFrames;

static const struct {
    uint32_t format;
    unsigned wide;
    unsigned target;
    uint16_t red;
    uint16_t green;
} videoCases[] = {
    {'420v', 0, 1, 85, 170},
    {'x420', 1, 0, 640 << 6, 0},
    {'420f', 0, 0, 96, 0},
    {'xf20', 1, 1, 256 << 6, 768 << 6}
};

static BOOL videoLayout(IOSurfaceRef surface, unsigned index)
{
    unsigned wide = videoCases[index].wide;
    if (!surface || IOSurfaceGetPixelFormat(surface) != videoCases[index].format ||
        IOSurfaceGetPlaneCount(surface) != 2) return NO;
    for (unsigned plane = 0; plane < 2; ++plane) {
        if (IOSurfaceGetWidthOfPlane(surface, plane) != (54u >> plane) ||
            IOSurfaceGetHeightOfPlane(surface, plane) != (18u >> plane) ||
            IOSurfaceGetBytesPerElementOfPlane(surface, plane) != (1u << (wide + plane)) ||
            IOSurfaceGetBytesPerRowOfPlane(surface, plane) != (64u << wide) ||
            !IOSurfaceGetBaseAddressOfPlane(surface, plane)) return NO;
    }
    return YES;
}

static uint8_t videoByte(unsigned index, unsigned plane, unsigned x, unsigned y, BOOL rendered)
{
    unsigned wide = videoCases[index].wide;
    unsigned sample = x >> wide;
    unsigned code = 16 + (sample + y * 7 + plane * 37) % 200;
    uint16_t word = wide ? code << 8 : code;
    if (rendered && plane == videoCases[index].target)
        word = plane && sample % 2 ? videoCases[index].green : videoCases[index].red;
    return word >> ((wide && (x & 1)) ? 8 : 0);
}

static BOOL videoPixels(unsigned index, unsigned plane, const uint8_t *data, size_t pitch,
                        uint8_t padding, BOOL rendered)
{
    unsigned wide = videoCases[index].wide;
    for (unsigned y = 0; y < (18u >> plane); ++y) {
        for (unsigned x = 0; x < pitch; ++x) {
            uint8_t expected = x < (54u << wide) ? videoByte(index, plane, x, y, rendered) : padding;
            if (data[y * pitch + x] != expected) {
                printf("reims: IOSurface %08x plane %u at byte %u row %u pitch %zu expected %02x got %02x\n",
                       videoCases[index].format, plane, x, y, pitch, expected, data[y * pitch + x]);
                return NO;
            }
        }
    }
    return YES;
}

static BOOL videoShared(IOSurfaceRef surface, unsigned index, BOOL update, BOOL rendered)
{
    unsigned wide = videoCases[index].wide;
    IOSurfaceLockOptions options = update ? 0 : kIOSurfaceLockReadOnly;
    if (!videoLayout(surface, index) || IOSurfaceLock(surface, options, NULL)) return NO;
    BOOL valid = YES;
    for (unsigned plane = 0; plane < 2 && valid; ++plane) {
        uint8_t *data = IOSurfaceGetBaseAddressOfPlane(surface, plane);
        size_t pitch = IOSurfaceGetBytesPerRowOfPlane(surface, plane);
        if (update) {
            memset(data, 0xb7, pitch * (18u >> plane));
            for (unsigned y = 0; y < (18u >> plane); ++y)
                for (unsigned x = 0; x < (54u << wide); ++x)
                    data[y * pitch + x] = videoByte(index, plane, x, y, NO);
        }
        valid = videoPixels(index, plane, data, pitch, 0xb7, rendered);
    }
    return !IOSurfaceUnlock(surface, options, NULL) && valid;
}

static BOOL writeVideoFrames(unsigned first)
{
    for (unsigned i = 0; i < 2; ++i) {
        IOSurfaceRef surface = inheritedSurface(i);
        if (!surface) return NO;
        BOOL valid = videoShared(surface, first + i, YES, NO);
        CFRelease(surface);
        if (!valid) return NO;
    }
    return YES;
}

static BOOL updateVideoFrames(VideoFrames *frames, unsigned first)
{
    task_t task = mach_task_self();
    mach_port_t ports[2];
    for (unsigned i = 0; i < 2; ++i)
        ports[i] = IOSurfaceCreateMachPort(frames->planes[first + i][0].iosurface);
    BOOL registered = MACH_PORT_VALID(ports[0]) && MACH_PORT_VALID(ports[1]) &&
                      !mach_ports_register(task, ports, 2);
    for (unsigned i = 0; i < 2; ++i)
        if (MACH_PORT_VALID(ports[i])) mach_port_deallocate(task, ports[i]);
    if (!registered) return NO;
    BOOL success = runChild(first ? "video-full" : "video");
    if (mach_ports_register(task, NULL, 0) || !success) return NO;
    for (unsigned i = 0; i < 2; ++i)
        if (!videoShared(frames->planes[first + i][0].iosurface, first + i, NO, NO)) return NO;
    return YES;
}

static BOOL encodeVideoFrames(id<MTLCommandBuffer> command, VideoFrames *frames)
{
    const MTLPixelFormat formats[2][2] = {
        {MTLPixelFormatR8Unorm, MTLPixelFormatRG8Unorm},
        {MTLPixelFormatR16Unorm, MTLPixelFormatRG16Unorm}
    };
    for (unsigned index = 0; index < 4; ++index) {
        unsigned wide = videoCases[index].wide;
        IOSurfaceRef surface = IOSurfaceCreate((__bridge CFDictionaryRef)@{
            (__bridge NSString *)kIOSurfaceWidth: @54, (__bridge NSString *)kIOSurfaceHeight: @18,
            (__bridge NSString *)kIOSurfacePixelFormat: @(videoCases[index].format)
        });
        if (!surface) return NO;
        BOOL valid = videoLayout(surface, index);
        for (unsigned plane = 0; plane < 2 && valid; ++plane) {
            MTLTextureDescriptor *desc = [MTLTextureDescriptor texture2DDescriptorWithPixelFormat:formats[wide][plane]
                            width:54u >> plane height:18u >> plane mipmapped:NO];
            desc.storageMode = MTLStorageModeShared;
            desc.usage = MTLTextureUsageShaderRead | MTLTextureUsageRenderTarget;
            id<MTLTexture> image = [command.device newTextureWithDescriptor:desc iosurface:surface plane:plane];
            frames->planes[index][plane] = image;
            valid = image && image.iosurface == surface && image.iosurfacePlane == plane;
        }
        CFRelease(surface);
        if (!valid) {
            printf("reims: IOSurface video layout or texture creation failed for format %08x\n", videoCases[index].format);
            return NO;
        }
        MTLRenderPassDescriptor *pass = [MTLRenderPassDescriptor renderPassDescriptor];
        pass.colorAttachments[0].texture = frames->planes[index][videoCases[index].target];
        pass.colorAttachments[0].loadAction = MTLLoadActionClear;
        pass.colorAttachments[0].storeAction = MTLStoreActionStore;
        double scale = wide ? 65535.0 : 255.0;
        pass.colorAttachments[0].clearColor = MTLClearColorMake(videoCases[index].red / scale,
                                                               videoCases[index].green / scale, 0, 1);
        id<MTLRenderCommandEncoder> encoder = [command renderCommandEncoderWithDescriptor:pass];
        if (!encoder) return NO;
        [encoder endEncoding];
    }
    return YES;
}

static BOOL replaceVideoRegion(id<MTLTexture> texture, unsigned index)
{
    IOSurfaceRef surface = texture.iosurface;
    unsigned plane = videoCases[index].target;
    if (IOSurfaceLock(surface, 0, NULL)) return NO;
    uint8_t *other = IOSurfaceGetBaseAddressOfPlane(surface, 1 - plane);
    uint8_t *target = IOSurfaceGetBaseAddressOfPlane(surface, plane);
    size_t pitch = IOSurfaceGetBytesPerRowOfPlane(surface, plane);
    size_t element = IOSurfaceGetBytesPerElementOfPlane(surface, plane);
    MTLRegion area = MTLRegionMake2D(2, 1, 3, 1);
    uint8_t span[12] = {0};
    [texture getBytes:span bytesPerRow:sizeof(span) fromRegion:area mipmapLevel:0];
    other[0] = 0x80;
    target[pitch - 1] = 0x63;
    for (size_t i = 0; i < 3 * element; ++i) span[i] ^= 0x40;
    [texture replaceRegion:area mipmapLevel:0 withBytes:span bytesPerRow:sizeof(span)];
    BOOL valid = other[0] == 0x80 && target[pitch - 1] == 0x63 &&
                 !memcmp(target + pitch + 2 * element, span, 3 * element);
    if (!valid) printf("reims: IOSurface %08x replaceRegion peer=%02x padding=%02x\n",
                       videoCases[index].format, other[0], target[pitch - 1]);
    if (IOSurfaceUnlock(surface, 0, NULL) || !valid) return NO;
    uint8_t refreshed[12] = {0};
    [texture getBytes:refreshed bytesPerRow:sizeof(refreshed) fromRegion:area mipmapLevel:0];
    return !memcmp(refreshed, span, 3 * element);
}

static BOOL checkVideoFrames(id<MTLCommandQueue> queue, VideoFrames *frames)
{
    for (unsigned i = 0; i < 4; ++i)
        if (!videoShared(frames->planes[i][0].iosurface, i, NO, YES)) return NO;
    const NSUInteger slot = 18 * 256;
    id<MTLBuffer> output = [queue.device newBufferWithLength:8 * slot options:MTLResourceStorageModeShared];
    if (!output.contents) return NO;
    memset(output.contents, 0xc3, output.length);
    id<MTLCommandBuffer> read = [queue commandBuffer];
    id<MTLBlitCommandEncoder> blit = [read blitCommandEncoder];
    for (unsigned index = 0; index < 4; ++index) {
        for (unsigned plane = 0; plane < 2; ++plane) {
            id<MTLTexture> image = frames->planes[index][plane];
            [blit copyFromTexture:image sourceSlice:0 sourceLevel:0 sourceOrigin:MTLOriginMake(0, 0, 0)
                       sourceSize:MTLSizeMake(image.width, image.height, 1) toBuffer:output
                destinationOffset:(index * 2 + plane) * slot destinationBytesPerRow:256 destinationBytesPerImage:slot];
        }
    }
    [blit endEncoding];
    if (!finish(read)) return NO;
    for (unsigned index = 0; index < 4; ++index) {
        for (unsigned plane = 0; plane < 2; ++plane) {
            const uint8_t *bytes = (const uint8_t *)output.contents + (index * 2 + plane) * slot;
            if (!videoPixels(index, plane, bytes, 256, 0xc3, YES)) return NO;
            for (NSUInteger i = 256 * (18u >> plane); i < slot; ++i)
                if (bytes[i] != 0xc3) return NO;
        }
        if (!replaceVideoRegion(frames->planes[index][videoCases[index].target], index)) return NO;
    }
    printf("reims: IOSurface NV12 and P010 luma, chroma and peer data verified across 8 planes\n");
    return YES;
}
