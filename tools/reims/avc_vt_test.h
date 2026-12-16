#import "avc_vt.h"

typedef struct {
    CVImageBufferRef image[AvcFrames];
    unsigned count;
    BOOL failed;
} AvcCallbacks;

static void avcOutput(void *context, void *reference, OSStatus status, VTDecodeInfoFlags flags,
                      CVImageBufferRef image, CMTime pts, CMTime duration)
{
    AvcCallbacks *frames = context;
    unsigned frame = frames->count++;
    if (status || (flags & kVTDecodeInfo_FrameDropped) || !image || frame >= AvcFrames ||
        reference != &frames->image[frame] || pts.value != avcTime(frame).value || pts.timescale != 30000 ||
        duration.value != 1001 + frame || duration.timescale != 30000) {
        printf("reims: VT callback %u status=%d flags=%u pts=%lld/%d duration=%lld/%d\n", frame, (int)status,
               (unsigned)flags, pts.value, pts.timescale, duration.value, duration.timescale);
        frames->failed = YES;
        return;
    }
    frames->image[frame] = CVPixelBufferRetain(image);
}

static BOOL avcSession(AvcCallbacks *frames, CMVideoFormatDescriptionRef format, unsigned slice)
{
    Class<HKAVCVideoToolbox> cls = NSClassFromString(@"HKAVCVideoDecoder");
    VTDecompressionOutputCallbackRecord callback = {avcOutput, frames};
    VTDecompressionSessionRef session = NULL;
    if (!cls || [cls createSessionWithFormatDescription:NULL callback:&callback session:&session] != kVTParameterErr ||
        session) return NO;
    OSStatus result = [cls createSessionWithFormatDescription:format callback:&callback session:&session];
    if (result || !session) {
        printf("reims: VT session creation failed %d\n", (int)result);
        return NO;
    }
    BOOL ok = VTDecompressionSessionCanAcceptFormatDescription(session, format);
    for (unsigned i = 0; ok && i < AvcFrames; ++i) {
        CMSampleBufferRef input = avcSample(format, slice, i, 0);
        if (!input) {
            ok = NO;
            break;
        }
        VTDecodeInfoFlags info = 0;
        result = VTDecompressionSessionDecodeFrame(session, input,
            kVTDecodeFrame_EnableAsynchronousDecompression | kVTDecodeFrame_EnableTemporalProcessing,
            &frames->image[i], &info);
        CFRelease(input);
        if (result || (info & kVTDecodeInfo_FrameDropped)) {
            printf("reims: VT decode %u failed %d info=%u\n", i, (int)result, (unsigned)info);
            ok = NO;
        }
    }
    if (ok) result = VTDecompressionSessionFinishDelayedFrames(session);
    if (ok && !result) result = VTDecompressionSessionWaitForAsynchronousFrames(session);
    VTDecompressionSessionInvalidate(session);
    CFRelease(session);
    if (!ok || result || frames->failed || frames->count != AvcFrames) {
        printf("reims: VT got %u callbacks status=%d\n", frames->count, (int)result);
        return NO;
    }
    return YES;
}

static BOOL avcHandlers(CMVideoFormatDescriptionRef format, unsigned slice)
{
    Class<HKAVCVideoToolbox> cls = NSClassFromString(@"HKAVCVideoDecoder");
    VTDecompressionSessionRef session = NULL;
    OSStatus result = [cls createSessionWithFormatDescription:format callback:NULL session:&session];
    if (result || !session) return NO;
    __block unsigned calls = 0;
    __block BOOL valid = YES;
    for (unsigned i = 0; i < 2; ++i) {
        CMSampleBufferRef input = avcSample(format, slice, i, 0);
        if (!input) {
            valid = NO;
            break;
        }
        VTDecodeInfoFlags info = 0;
        result = VTDecompressionSessionDecodeFrameWithOutputHandler(session, input,
            i ? kVTDecodeFrame_DoNotOutputFrame : 0, &info,
            ^(OSStatus status, VTDecodeInfoFlags flags, CVImageBufferRef image, CMTime pts, CMTime duration) {
                ++calls;
                BOOL dropped = (flags & kVTDecodeInfo_FrameDropped) != 0;
                if (status || dropped != (i == 1) || (i ? image != NULL : !image || !CVPixelBufferGetIOSurface(image)) ||
                    pts.value != avcTime(i).value || pts.timescale != 30000 ||
                    duration.value != 1001 + i || duration.timescale != 30000) valid = NO;
            });
        CFRelease(input);
        if (!valid || result || calls != i + 1 || (info & kVTDecodeInfo_Asynchronous)) {
            printf("reims: VT block %u failed %d calls=%u info=%u\n", i, (int)result, calls, (unsigned)info);
            valid = NO;
            break;
        }
    }
    VTDecompressionSessionInvalidate(session);
    CFRelease(session);
    return valid && calls == 2;
}

static BOOL checkAvcVT(id<MTLCommandQueue> queue, id<MTLLibrary> library)
{
    unsigned slice;
    CMVideoFormatDescriptionRef format = avcFormat(&slice);
    if (!format) return NO;
    AvcCallbacks frames = {0};
    BOOL ok = avcSession(&frames, format, slice) && avcHandlers(format, slice);
    CFRelease(format);
    id<MTLComputePipelineState> pipeline = [queue.device newComputePipelineStateWithFunction:
        [library newFunctionWithName:@"hakios_avc"] error:NULL];
    id<MTLBuffer> buffer = [queue.device newBufferWithLength:AvcWidth * AvcHeight * 4 * sizeof(float)
                                                    options:MTLResourceStorageModeShared];
    MTLTextureDescriptor *desc = [MTLTextureDescriptor texture2DDescriptorWithPixelFormat:500
                                       width:AvcWidth height:AvcHeight mipmapped:NO];
    desc.storageMode = MTLStorageModeShared;
    desc.usage = MTLTextureUsageShaderRead;
    for (unsigned i = 0; i < AvcFrames; ++i) {
        CVPixelBufferRef image = frames.image[i];
        if (ok) {
            IOSurfaceRef surface = image ? CVPixelBufferGetIOSurface(image) : NULL;
            id<MTLTexture> texture = surface ? [queue.device newTextureWithDescriptor:desc iosurface:surface plane:0] : nil;
            ok = texture && buffer.contents && pipeline && avcGpu(queue, pipeline, texture, buffer, i, 2);
        }
        if (image) CVPixelBufferRelease(image);
    }
    if (ok) printf("reims: IOSurface VideoToolbox verified 6 retained frames, 2 synchronous handlers and suppressed output\n");
    return ok;
}
