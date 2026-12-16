#import "avc_samples.h"

static CMVideoFormatDescriptionRef avcFormat(unsigned *slice)
{
    AvcUnit unit;
    unsigned length = avcMakeUnit(&unit, 0);
    const uint8_t *sets[2] = {unit.data + 4};
    size_t sizes[2];
    unsigned count = 0;
    for (unsigned i = 4; i + 4 < length; ++i) {
        if (memcmp(unit.data + i, "\0\0\0\1", 4)) continue;
        sizes[count] = unit.data + i - sets[count];
        if (++count == 2) {
            *slice = i + 4;
            break;
        }
        sets[count] = unit.data + i + 4;
    }
    CMVideoFormatDescriptionRef base, format = NULL;
    if (count != 2 || CMVideoFormatDescriptionCreateFromH264ParameterSets(NULL, count, sets, sizes, 2, &base))
        return NULL;
    NSMutableDictionary *attrs = [(__bridge NSDictionary *)CMFormatDescriptionGetExtensions(base) mutableCopy];
    attrs[(__bridge NSString *)kCMFormatDescriptionExtension_YCbCrMatrix] =
        (__bridge NSString *)kCVImageBufferYCbCrMatrix_ITU_R_709_2;
    CMVideoDimensions size = CMVideoFormatDescriptionGetDimensions(base);
    CFRelease(base);
    if (size.width != AvcWidth || size.height != AvcHeight ||
        CMVideoFormatDescriptionCreate(NULL, kCMVideoCodecType_H264, size.width, size.height,
                                       (__bridge CFDictionaryRef)attrs, &format)) return NULL;
    return format;
}

static CMTime avcTime(unsigned frame)
{
    return CMTimeMake(((int)frame / 2 - 1) * 1001, 30000);
}

static CMSampleBufferRef avcSample(CMVideoFormatDescriptionRef format, unsigned slice, unsigned frame, int delta)
{
    AvcUnit unit;
    unsigned offset = frame ? 4 : slice;
    unsigned bytes = avcMakeUnit(&unit, frame) - offset;
    unsigned size = bytes + delta;
    const uint8_t header[] = {0, 2, 9, 0xf0, size >> 8, size & 255};
    size_t length = bytes + sizeof(header);
    CMBlockBufferRef block;
    if (CMBlockBufferCreateEmpty(NULL, 2, 0, &block)) return NULL;
    CMSampleTimingInfo timing = {CMTimeMake(1001 + frame, 30000), avcTime(frame), CMTimeMake(frame, 30)};
    CMSampleBufferRef sample = NULL;
    if (!CMBlockBufferAppendMemoryBlock(block, NULL, 5, kCFAllocatorDefault, NULL, 0, 5, kCMBlockBufferAssureMemoryNowFlag) &&
        !CMBlockBufferAppendMemoryBlock(block, NULL, length - 5, kCFAllocatorDefault, NULL, 0, length - 5,
                                        kCMBlockBufferAssureMemoryNowFlag) &&
        !CMBlockBufferReplaceDataBytes(header, block, 0, sizeof(header)) &&
        !CMBlockBufferReplaceDataBytes(unit.data + offset, block, sizeof(header), bytes) &&
        !CMBlockBufferIsRangeContiguous(block, 0, length))
        CMSampleBufferCreateReady(NULL, block, format, 1, 1, &timing, 1, &length, &sample);
    CFRelease(block);
    return sample;
}

static BOOL avcImage(CMSampleBufferRef sample, unsigned frame)
{
    CMTime pts = CMSampleBufferGetPresentationTimeStamp(sample);
    CMTime duration = CMSampleBufferGetDuration(sample);
    CVPixelBufferRef image = CMSampleBufferGetImageBuffer(sample);
    CFTypeRef matrix = CMFormatDescriptionGetExtension(CMSampleBufferGetFormatDescription(sample),
                                                        kCMFormatDescriptionExtension_YCbCrMatrix);
    if (!matrix || !CFEqual(matrix, kCVImageBufferYCbCrMatrix_ITU_R_709_2) ||
        pts.value != avcTime(frame).value || pts.timescale != 30000 ||
        duration.value != 1001 + frame || duration.timescale != 30000 ||
        !image || !CVPixelBufferGetIOSurface(image) || CVPixelBufferGetPixelFormatType(image) != '420v' ||
        CVPixelBufferGetPlaneCount(image) != 2 || CVPixelBufferLockBaseAddress(image, kCVPixelBufferLock_ReadOnly)) {
        printf("reims: sample %u matrix=%d pts=%lld/%d duration=%lld/%d\n", frame, !!matrix,
               pts.value, pts.timescale, duration.value, duration.timescale);
        return NO;
    }
    BOOL ok = YES;
    for (unsigned p = 0; p < 2 && ok; ++p) {
        const uint8_t *row = CVPixelBufferGetBaseAddressOfPlane(image, p);
        size_t pitch = CVPixelBufferGetBytesPerRowOfPlane(image, p);
        ok = row && pitch >= AvcWidth && CVPixelBufferGetHeightOfPlane(image, p) == (AvcHeight >> p);
        for (unsigned y = 0; y < (AvcHeight >> p) && ok; ++y, row += pitch)
            for (unsigned x = 0; x < AvcWidth; ++x)
                if (row[x] != avcPixel(frame, x, y << p, p ? 1 + (x & 1) : 0)) {
                    ok = NO;
                    break;
                }
    }
    return !CVPixelBufferUnlockBaseAddress(image, kCVPixelBufferLock_ReadOnly) && ok;
}

static BOOL avcDecodeSamples(id<MTLCommandQueue> queue, id<MTLLibrary> library, id<HKAVCSampleDecoding> decoder,
                             CMVideoFormatDescriptionRef format, unsigned slice, CMSampleBufferRef *held)
{
    const struct { unsigned frame; int delta; } cases[] = {{0, -1}, {0, 1}, {1, 0}};
    for (unsigned i = 0; i < sizeof(cases) / sizeof(cases[0]); ++i) {
        CMSampleBufferRef invalid = avcSample(format, slice, cases[i].frame, cases[i].delta);
        if (!invalid) return NO;
        enum HkAvcStatus status = [decoder enqueueSampleBuffer:invalid];
        CFRelease(invalid);
        if (status != HkAvcInvalid) return NO;
    }
    id<MTLComputePipelineState> pipeline = [queue.device newComputePipelineStateWithFunction:
        [library newFunctionWithName:@"hakios_avc"] error:NULL];
    id<MTLBuffer> buffer = [queue.device newBufferWithLength:AvcWidth * AvcHeight * 4 * sizeof(float)
                                                    options:MTLResourceStorageModeShared];
    MTLTextureDescriptor *desc = [MTLTextureDescriptor texture2DDescriptorWithPixelFormat:500
                                       width:AvcWidth height:AvcHeight mipmapped:NO];
    desc.storageMode = MTLStorageModeShared;
    desc.usage = MTLTextureUsageShaderRead;
    if (!pipeline || !buffer.contents) return NO;
    unsigned sent = 0, received = 0;
    CMSampleBufferRef input = NULL;
    BOOL ok = NO;
    for (unsigned attempt = 0; attempt < 400; ++attempt) {
        if (sent <= AvcFrames) {
            if (!input && sent < AvcFrames) input = avcSample(format, slice, sent, 0);
            enum HkAvcStatus status = sent == AvcFrames ? [decoder drain] : [decoder enqueueSampleBuffer:input];
            if (status == HkAvcOK) {
                ++sent;
                if (input) CFRelease(input);
                input = NULL;
            } else if (status != HkAvcAgain) {
                printf("reims: sample send %u failed %u\n", sent, status);
                break;
            }
        }
        CMSampleBufferRef frame = NULL;
        enum HkAvcStatus status = [decoder receiveSampleBuffer:&frame];
        if (status == HkAvcAgain) continue;
        if (status == HkAvcEnd) {
            ok = sent == AvcFrames + 1 && received == AvcFrames && [decoder drain] == HkAvcInvalid;
            break;
        }
        if (status != HkAvcOK || !frame) {
            printf("reims: sample receive %u failed %u\n", received, status);
            break;
        }
        BOOL valid = received < sent && received < AvcFrames && avcImage(frame, received);
        if (valid) {
            IOSurfaceRef surface = CVPixelBufferGetIOSurface(CMSampleBufferGetImageBuffer(frame));
            id<MTLTexture> texture = [queue.device newTextureWithDescriptor:desc iosurface:surface plane:0];
            valid = texture && avcGpu(queue, pipeline, texture, buffer, received, 2);
        }
        if (!received) *held = frame;
        else CFRelease(frame);
        if (!valid) break;
        ++received;
    }
    if (input) CFRelease(input);
    return ok;
}

static BOOL checkAvcSamples(id<MTLCommandQueue> queue, id<MTLLibrary> library)
{
    unsigned slice = 0;
    CMVideoFormatDescriptionRef format = avcFormat(&slice);
    if (!format) {
        printf("reims: sample format failed\n");
        return NO;
    }
    Class<HKAVCSampleDecoding> type = NSClassFromString(@"HKAVCSampleDecoder");
    id<HKAVCSampleDecoding> decoder = [type decoderWithFormatDescription:format];
    CMSampleBufferRef held = NULL;
    BOOL ok = decoder && avcDecodeSamples(queue, library, decoder, format, slice, &held);
    [decoder close];
    CFRelease(format);
    ok = ok && held && avcImage(held, 0) && [decoder drain] == HkAvcFailed;
    if (held) CFRelease(held);
    if (ok) printf("reims: IOSurface Core Media verified 6 AVCC samples, exact PTS, retained pixels and BT.709\n");
    else printf("reims: sample test failed decoder=%d held=%d\n", !!decoder, !!held);
    return ok;
}
