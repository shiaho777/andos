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
    if (ok) fprintf(stderr, "reims: media fallback verified 6 frames with both sessions open\n");
    return ok;
}

static VTDecompressionSessionRef openSession(CMVideoFormatDescriptionRef format, AvcCallbacks *frames)
{
    VTDecompressionOutputCallbackRecord callback = {avcOutput, frames};
    VTDecompressionSessionRef session = NULL;
    OSStatus status = VTDecompressionSessionCreate(NULL, format, NULL, NULL, &callback, &session);
    if (status) fprintf(stderr, "reims: media session creation failed %d\n", (int)status);
    return session;
}

static BOOL checkSession(AvcCallbacks *frames, unsigned number, BOOL ok)
{
    for (unsigned i = 0; i < AvcFrames; ++i) {
        CVPixelBufferRef image = frames->image[i];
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

static BOOL checkPair(CMVideoFormatDescriptionRef format, unsigned slice)
{
    AvcCallbacks first = {0}, peer = {0};
    VTDecompressionSessionRef a = openSession(format, &first);
    if (!a) return NO;
    VTDecompressionSessionRef b = openSession(format, &peer);
    BOOL ok = b && VTDecompressionSessionCanAcceptFormatDescription(a, format) &&
              VTDecompressionSessionCanAcceptFormatDescription(b, format);
    for (unsigned i = 0; ok && i < AvcFrames; ++i) {
        if (i == 2 && !checkFallback(format, slice)) ok = NO;
        if (ok) ok = avcSubmitFrame(&peer, format, slice, b, i);
        if (ok && i + 1 < AvcFrames) ok = avcSubmitFrame(&first, format, slice, a, i);
    }
    if (b) ok = checkSession(&peer, 2, avcFinishSession(&peer, b, ok));
    if (ok) ok = avcSubmitFrame(&first, format, slice, a, AvcFrames - 1);
    return checkSession(&first, 1, avcFinishSession(&first, a, ok));
}

int main(void)
{
    @autoreleasepool {
        fprintf(stderr, "reims: media client pid=%d\n", getpid());
        unsigned slice;
        CMVideoFormatDescriptionRef format = avcFormat(&slice);
        if (!format) return 1;
        AvcCallbacks reopened = {0};
        VTDecompressionSessionRef session = checkPair(format, slice) ? openSession(format, &reopened) : NULL;
        BOOL ok = session && checkSession(&reopened, 3, avcRunSession(&reopened, format, slice, session));
        CFRelease(format);
        if (!ok) return 2;
        fprintf(stderr, "reims: media default VideoToolbox sessions verified\n");
        return 0;
    }
}
