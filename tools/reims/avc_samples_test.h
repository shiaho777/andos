#import "avc_samples.h"

#include "avc_session_test.h"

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
        !avcCheckImage(image, frame)) {
        printf("reims: sample %u matrix=%d pts=%lld/%d duration=%lld/%d\n", frame, !!matrix,
               pts.value, pts.timescale, duration.value, duration.timescale);
        return NO;
    }
    return YES;
}

static BOOL avcDecodeSamples(id<MTLCommandQueue> queue, id<MTLLibrary> library, id<HKAVCSampleDecoding> decoder,
                             CMVideoFormatDescriptionRef format, unsigned slice, CMSampleBufferRef *held,
                             IOSurfaceRef overlay)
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
            if (valid && overlay) valid = playSample(surface, overlay, received);
        }
        if (!received) *held = frame;
        else CFRelease(frame);
        if (!valid) break;
        ++received;
    }
    if (input) CFRelease(input);
    return ok;
}

static BOOL checkAvcSamples(id<MTLCommandQueue> queue, id<MTLLibrary> library, IOSurfaceRef overlay)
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
    BOOL ok = decoder && avcDecodeSamples(queue, library, decoder, format, slice, &held, overlay);
    [decoder close];
    CFRelease(format);
    ok = ok && held && avcImage(held, 0) && [decoder drain] == HkAvcFailed;
    if (held) CFRelease(held);
    if (ok) printf("reims: IOSurface Core Media verified 6 AVCC samples, exact PTS, retained pixels and BT.709\n");
    else printf("reims: sample test failed decoder=%d held=%d\n", !!decoder, !!held);
    return ok;
}
