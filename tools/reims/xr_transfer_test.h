#include <math.h>
#include <string.h>

static void packXR(uint8_t *target, unsigned code, unsigned r, unsigned g, unsigned b, unsigned a)
{
    if (code == 553) {
        uint16_t lanes[] = {b << 6, g << 6, r << 6, a << 6};
        memcpy(target, lanes, sizeof(lanes));
    } else {
        uint32_t word = b | g << 10 | r << 20 | 0xc0000000u;
        memcpy(target, &word, sizeof(word));
    }
}

static BOOL matchXRBytes(unsigned code, const char *stage, const uint8_t *expected, const uint8_t *actual, size_t size)
{
    for (size_t i = 0; i < size; ++i) {
        if (expected[i] != actual[i]) {
            printf("reims: XR %u %s byte %zu expected %02x got %02x\n", code, stage, i, expected[i], actual[i]);
            return NO;
        }
    }
    return YES;
}

static BOOL checkXRTransfers(id<MTLCommandQueue> queue, id<MTLLibrary> library, unsigned code)
{
    enum { pitch = 768, offset = 256, length = offset + pitch * 16 };
    unsigned bytes = code == 553 ? 8 : 4;
    MTLTextureDescriptor *desc = [MTLTextureDescriptor texture2DDescriptorWithPixelFormat:(MTLPixelFormat)code
                                                                                 width:128 height:32 mipmapped:YES];
    desc.storageMode = MTLStorageModeShared;
    desc.usage = MTLTextureUsageShaderRead;
    id<MTLTexture> source = [queue.device newTextureWithDescriptor:desc];
    desc.width = 64;
    desc.height = 16;
    desc.mipmapLevelCount = 1;
    desc.storageMode = MTLStorageModePrivate;
    id<MTLTexture> sampled = [queue.device newTextureWithDescriptor:desc];
    desc.storageMode = MTLStorageModeShared;
    desc.usage |= MTLTextureUsageShaderWrite;
    id<MTLTexture> updated = [queue.device newTextureWithDescriptor:desc];
    id<MTLBuffer> raw = [queue.device newBufferWithLength:length options:MTLResourceStorageModeShared];
    id<MTLBuffer> output = [queue.device newBufferWithLength:16384 options:MTLResourceStorageModeShared];
    if (!source || !sampled || !updated || !raw.contents || !output.contents) {
        printf("reims: XR %u transfer resources unavailable\n", code);
        return NO;
    }
    uint8_t expected[length], actual[length];
    memset(expected, 0xa5, length);
    memset(actual, 0xa5, length);
    memset(raw.contents, 0xa5, length);
    MTLRegion full = MTLRegionMake2D(0, 0, 64, 16);
    MTLRegion patch = MTLRegionMake2D(5, 3, 37, 9);
    for (unsigned y = 0; y < 16; ++y) {
        for (unsigned x = 0; x < 64; ++x) {
            packXR(expected + offset + y * pitch + x * bytes, code, 110, 894, 384, 639);
        }
    }
    [source replaceRegion:full mipmapLevel:1 withBytes:expected + offset bytesPerRow:pitch];
    for (unsigned y = 3; y < 12; ++y) {
        for (unsigned x = 5; x < 42; ++x) {
            packXR(expected + offset + y * pitch + x * bytes, code, x & 1 ? 894 : 384,
                   y & 1 ? 384 : 894, 946, 486);
        }
    }
    [source replaceRegion:patch mipmapLevel:1 withBytes:expected + offset + 3 * pitch + 5 * bytes bytesPerRow:pitch];
    [source getBytes:actual + offset bytesPerRow:pitch fromRegion:full mipmapLevel:1];
    if (!matchXRBytes(code, "upload", expected, actual, length)) return NO;
    id<MTLCommandBuffer> command = [queue commandBuffer];
    id<MTLBlitCommandEncoder> blit = [command blitCommandEncoder];
    [blit copyFromTexture:source sourceSlice:0 sourceLevel:1 sourceOrigin:full.origin sourceSize:full.size
                toTexture:sampled destinationSlice:0 destinationLevel:0 destinationOrigin:full.origin];
    [blit copyFromTexture:sampled sourceSlice:0 sourceLevel:0 sourceOrigin:full.origin sourceSize:full.size
                 toBuffer:raw destinationOffset:offset destinationBytesPerRow:pitch destinationBytesPerImage:pitch * 16];
    [blit copyFromBuffer:raw sourceOffset:offset sourceBytesPerRow:pitch sourceBytesPerImage:pitch * 16
              sourceSize:full.size toTexture:updated destinationSlice:0 destinationLevel:0 destinationOrigin:full.origin];
    [blit endEncoding];
    NSString *names[] = {@"hakios_verify_xr", @"hakios_update_xr"};
    for (unsigned stage = 0; stage < 2; ++stage) {
        id<MTLFunction> function = [library newFunctionWithName:names[stage]];
        if (!function) return NO;
        NSError *error = nil;
        id<MTLComputePipelineState> state = [queue.device newComputePipelineStateWithFunction:function error:&error];
        if (!state) {
            printf("reims: XR %u transfer pipeline failed %s\n", code, error.description.UTF8String ?: "unknown");
            return NO;
        }
        id<MTLComputeCommandEncoder> compute = [command computeCommandEncoder];
        [compute setComputePipelineState:state];
        [compute setTexture:stage ? updated : sampled atIndex:0];
        if (!stage) [compute setBuffer:output offset:0 atIndex:0];
        [compute dispatchThreadgroups:MTLSizeMake(32, 1, 1) threadsPerThreadgroup:MTLSizeMake(32, 1, 1)];
        [compute endEncoding];
    }
    if (!finish(command) || !matchXRBytes(code, "blit", expected, raw.contents, length)) return NO;
    const float *values = output.contents;
    for (unsigned i = 0; i < 1024; ++i) {
        unsigned x = i % 64, y = i / 64;
        BOOL inside = x >= 5 && x < 42 && y >= 3 && y < 12;
        float rgba[] = {inside ? (float)(x & 1) : -0.25012207f, !inside || !(y & 1),
                        inside ? 1.24780273f : 0.0f, code == 555 ? 1.0f : (inside ? 0.2f : 0.5f)};
        for (unsigned c = 0; c < 4; ++c) {
            float got = values[4 * i + c];
            if (!isfinite(got) || fabsf(got - rgba[c]) > 0.00012f) {
                printf("reims: XR %u transfer pixel %u,%u lane %u expected %g got %g\n", code, x, y, c, rgba[c], got);
                return NO;
            }
        }
        packXR(expected + offset + y * pitch + x * bytes, code, inside ? 946 : 384,
               inside ? (x & 1 ? 894 : 384) : 110, rgba[1] ? 894 : 384, inside ? 486 : 639);
    }
    memset(actual, 0xa5, length);
    [updated getBytes:actual + offset bytesPerRow:pitch fromRegion:full mipmapLevel:0];
    if (!matchXRBytes(code, "writeback", expected, actual, length)) return NO;
    printf("reims: XR sRGB %u mip upload, padded blits and GPU writeback verified across 1024 pixels\n", code);
    return YES;
}
