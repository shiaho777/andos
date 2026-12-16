#include "avc_session_test.h"
#include <unistd.h>

static BOOL checkFallback(CMVideoFormatDescriptionRef format, unsigned slice)
{
    AvcCallbacks frames = {0};
    VTDecompressionOutputCallbackRecord callback = {avcOutput, &frames};
    VTDecompressionSessionRef session = NULL;
    NSDictionary *attrs = @{
        (__bridge NSString *)kCVPixelBufferPixelFormatTypeKey: @((uint32_t)'420v'),
        (__bridge NSString *)kCVPixelBufferIOSurfacePropertiesKey: @{}
    };
    OSStatus status = VTDecompressionSessionCreate(NULL, format, NULL, (__bridge CFDictionaryRef)attrs,
                                                   &callback, &session);
    if (status || !session) return NO;
    BOOL ok = avcRunSession(&frames, format, slice, session);
    for (unsigned i = 0; i < AvcFrames; ++i) {
        if (!avcCheckImage(frames.image[i], i)) ok = NO;
        if (frames.image[i]) CVPixelBufferRelease(frames.image[i]);
    }
    if (ok) fprintf(stderr, "reims: media fallback verified 6 frames with first session open\n");
    return ok;
}

static BOOL checkSession(CMVideoFormatDescriptionRef format, unsigned slice, unsigned number)
{
    AvcCallbacks frames = {0};
    VTDecompressionOutputCallbackRecord callback = {avcOutput, &frames};
    VTDecompressionSessionRef session = NULL;
    OSStatus status = VTDecompressionSessionCreate(NULL, format, NULL, NULL, &callback, &session);
    if (status || !session) {
        fprintf(stderr, "reims: media session %u creation failed %d\n", number, (int)status);
        return NO;
    }
    BOOL fallback = number != 1 || checkFallback(format, slice);
    BOOL ok = avcRunSession(&frames, format, slice, session) && fallback;
    for (unsigned i = 0; i < AvcFrames; ++i) {
        CVPixelBufferRef image = frames.image[i];
        if (!image) {
            ok = NO;
            continue;
        }
        CFTypeRef matrix = CVBufferCopyAttachment(image, kCVImageBufferYCbCrMatrixKey, NULL);
        if (!matrix || !CFEqual(matrix, kCVImageBufferYCbCrMatrix_ITU_R_709_2) || !avcCheckImage(image, i)) {
            fprintf(stderr, "reims: media frame %u mismatch, matrix=%d\n", i, !!matrix);
            ok = NO;
        }
        if (matrix) CFRelease(matrix);
        CVPixelBufferRelease(image);
    }
    if (ok) fprintf(stderr, "reims: media session %u verified 6 frames, 152064 NV12 bytes, timing and BT.709\n", number);
    return ok;
}

int main(void)
{
    @autoreleasepool {
        fprintf(stderr, "reims: media client pid=%d\n", getpid());
        unsigned slice;
        CMVideoFormatDescriptionRef format = avcFormat(&slice);
        if (!format) return 1;
        BOOL ok = checkSession(format, slice, 1) && checkSession(format, slice, 2);
        CFRelease(format);
        if (!ok) return 2;
        fprintf(stderr, "reims: media default VideoToolbox sessions verified\n");
        return 0;
    }
}
