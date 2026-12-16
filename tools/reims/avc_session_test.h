#pragma once
#import <Foundation/Foundation.h>
#import <VideoToolbox/VideoToolbox.h>
#include "avc_fixture.h"

static CMTime avcTime(unsigned frame)
{
    return CMTimeMake(((int)frame / 2 - 1) * 1001, 30000);
}

static CMSampleBufferRef avcSample(CMVideoFormatDescriptionRef format, unsigned slice, unsigned frame, int delta)
{
    CMSampleTimingInfo timing = {CMTimeMake(1001 + frame, 30000), avcTime(frame), CMTimeMake(frame, 30)};
    return avcTimedSample(format, slice, frame, delta, timing);
}

static BOOL avcCheckImage(CVPixelBufferRef image, unsigned frame)
{
    if (!image || !CVPixelBufferGetIOSurface(image) || CVPixelBufferGetPixelFormatType(image) != '420v' ||
        CVPixelBufferGetWidth(image) != AvcWidth || CVPixelBufferGetHeight(image) != AvcHeight ||
        CVPixelBufferGetPlaneCount(image) != 2 || CVPixelBufferLockBaseAddress(image, kCVPixelBufferLock_ReadOnly))
        return NO;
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

static BOOL avcRunSession(AvcCallbacks *frames, CMVideoFormatDescriptionRef format, unsigned slice,
                          VTDecompressionSessionRef session)
{
    OSStatus result = noErr;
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
