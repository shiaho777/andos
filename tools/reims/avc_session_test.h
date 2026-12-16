#pragma once
#import <Foundation/Foundation.h>
#import <VideoToolbox/VideoToolbox.h>
#include "avc_clip.h"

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
