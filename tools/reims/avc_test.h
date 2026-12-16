#include "avc_clip.h"
#import "avc_guest.h"

static int avcPixel(unsigned frame, int x, int y, int plane)
{
    return avcValue(frame, (y / 16) * (AvcWidth / 16) + x / 16, plane);
}

static int avcChroma(unsigned frame, int x, int y, int plane)
{
    int u = colorNeighbor(x, 2, AvcWidth) * 2, v = colorNeighbor(y, 2, AvcHeight) * 2;
    return (9 * avcPixel(frame, x, y, plane) + 3 * avcPixel(frame, u, y, plane) +
            3 * avcPixel(frame, x, v, plane) + avcPixel(frame, u, v, plane) + 8) >> 4;
}

static BOOL avcPlanes(IOSurfaceRef surface, unsigned frame, BOOL initialize)
{
    IOSurfaceLockOptions options = initialize ? 0 : kIOSurfaceLockReadOnly;
    if (IOSurfaceLock(surface, options, NULL)) return NO;
    BOOL valid = YES;
    for (int p = 0; p < 2 && valid; ++p) {
        uint8_t *out = IOSurfaceGetBaseAddressOfPlane(surface, p);
        size_t pitch = IOSurfaceGetBytesPerRowOfPlane(surface, p);
        if (!out || pitch <= AvcWidth || IOSurfaceGetHeightOfPlane(surface, p) != (AvcHeight >> p)) {
            valid = NO;
            break;
        }
        for (int y = 0; y < (AvcHeight >> p) && valid; ++y) {
            uint8_t *row = out + pitch * y;
            if (initialize) {
                memset(row, 0xb7, pitch);
                continue;
            }
            for (size_t x = 0; x < pitch; ++x) {
                uint8_t value = x < AvcWidth ? avcPixel(frame, x, y << p, p ? 1 + (x & 1) : 0) : 0xb7;
                if (row[x] != value) {
                    printf("reims: AVC plane %d frame %u at %zu,%d expected %u got %u\n", p, frame, x, y, value, row[x]);
                    valid = NO;
                    break;
                }
            }
        }
    }
    return !IOSurfaceUnlock(surface, options, NULL) && valid;
}

static BOOL avcGpu(id<MTLCommandQueue> queue, id<MTLComputePipelineState> pipeline,
                   id<MTLTexture> texture, id<MTLBuffer> output, unsigned frame, unsigned matrix)
{
    memset(output.contents, 0xcd, output.length);
    id<MTLCommandBuffer> command = [queue commandBuffer];
    id<MTLComputeCommandEncoder> encoder = [command computeCommandEncoder];
    [encoder setComputePipelineState:pipeline];
    [encoder setTexture:texture atIndex:0];
    [encoder setBuffer:output offset:0 atIndex:0];
    [encoder dispatchThreadgroups:MTLSizeMake(AvcWidth / 8, AvcHeight / 4, 1)
            threadsPerThreadgroup:MTLSizeMake(8, 4, 1)];
    [encoder endEncoding];
    if (!finish(command)) return NO;
    const float *data = output.contents;
    for (int y = 0; y < AvcHeight; ++y) {
        for (int x = 0; x < AvcWidth; ++x) {
            int rgb[4] = {0, 0, 0, 2048};
            colorConvert(0, 0, matrix, 0, avcPixel(frame, x, y, 0),
                         avcChroma(frame, x, y, 1), avcChroma(frame, x, y, 2), rgb);
            for (int c = 0; c < 4; ++c) {
                if (*data != rgb[c] / 2048.0f) {
                    printf("reims: AVC GPU frame %u at %d,%d channel %d expected %d got %.8f\n",
                           frame, x, y, c, rgb[c], *data);
                    return NO;
                }
                ++data;
            }
        }
    }
    return YES;
}

static BOOL avcRoundTrip(id<MTLCommandQueue> queue, id<MTLLibrary> library, IOSurfaceRef surface)
{
    Class<HKAVCDecoding> type = NSClassFromString(@"HKAVCDecoder");
    if (!type || [type decoderWithWidth:175 height:96]) return NO;
    id<HKAVCDecoding> decoder = [type decoderWithWidth:AvcWidth height:AvcHeight];
    if (!decoder || [type decoderWithWidth:AvcWidth height:AvcHeight] ||
        [decoder enqueueAnnexB:[NSData data] presentationTimeUs:0] != HkAvcInvalid) {
        printf("reims: AVC decoder setup failed\n");
        return NO;
    }
    id<MTLFunction> function = [library newFunctionWithName:@"hakios_avc"];
    if (!function || !avcPlanes(surface, 0, YES)) return NO;
    id<MTLComputePipelineState> pipeline = [queue.device newComputePipelineStateWithFunction:function error:NULL];
    id<MTLBuffer> output = [queue.device newBufferWithLength:AvcWidth * AvcHeight * 4 * sizeof(float)
                                                    options:MTLResourceStorageModeShared];
    MTLTextureDescriptor *desc = [MTLTextureDescriptor texture2DDescriptorWithPixelFormat:500
                                       width:AvcWidth height:AvcHeight mipmapped:NO];
    desc.storageMode = MTLStorageModeShared;
    desc.usage = MTLTextureUsageShaderRead;
    id<MTLTexture> texture = [queue.device newTextureWithDescriptor:desc iosurface:surface plane:0];
    if (!pipeline || !output.contents || !texture) return NO;
    unsigned sent = 0, received = 0;
    NSData *unit = nil;
    for (int attempt = 0; attempt < 400; ++attempt) {
        if (sent <= AvcFrames) {
            if (!unit && sent < AvcFrames) {
                AvcUnit clip;
                unsigned bytes = avcMakeUnit(&clip, sent);
                unit = [NSData dataWithBytes:clip.data length:bytes];
            }
            enum HkAvcStatus status = sent == AvcFrames ? [decoder drain] :
                [decoder enqueueAnnexB:unit presentationTimeUs:1234 + sent * 40000];
            if (status == HkAvcOK) {
                ++sent;
                unit = nil;
            } else if (status != HkAvcAgain) {
                printf("reims: AVC send %u failed %u\n", sent, status);
                return NO;
            }
        }
        int64_t pts = -1;
        enum HkAvcStatus status = [decoder receiveInto:surface presentationTimeUs:&pts];
        if (status == HkAvcAgain) continue;
        if (status == HkAvcEnd) {
            BOOL ok = sent == AvcFrames + 1 && received == AvcFrames && [decoder drain] == HkAvcInvalid;
            [decoder close];
            return ok && [decoder drain] == HkAvcFailed;
        }
        if (status != HkAvcOK || received >= sent || received >= AvcFrames || pts != 1234 + received * 40000) {
            printf("reims: AVC receive %u failed %u pts=%lld\n", received, status, pts);
            return NO;
        }
        if (!avcPlanes(surface, received, NO) || !avcGpu(queue, pipeline, texture, output, received, 0)) return NO;
        ++received;
    }
    printf("reims: AVC timeout sent=%u received=%u\n", sent, received);
    return NO;
}

static BOOL checkAvc(id<MTLCommandQueue> queue, id<MTLLibrary> library)
{
    IOSurfaceRef surface = IOSurfaceCreate((__bridge CFDictionaryRef)@{
        (__bridge NSString *)kIOSurfaceWidth: @(AvcWidth), (__bridge NSString *)kIOSurfaceHeight: @(AvcHeight),
        (__bridge NSString *)kIOSurfacePixelFormat: @((uint32_t)'420v')
    });
    if (!surface) return NO;
    BOOL ok = avcRoundTrip(queue, library, surface);
    CFRelease(surface);
    if (ok) printf("reims: IOSurface AVC verified %u timestamps, %u NV12 bytes and %u Metal pixels\n",
                   AvcFrames, AvcWidth * AvcHeight * AvcFrames * 3 / 2, AvcWidth * AvcHeight * AvcFrames);
    return ok;
}
