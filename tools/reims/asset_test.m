#import <AVFoundation/AVFoundation.h>
#import <Metal/Metal.h>
#include <unistd.h>
#include "avc_clip.h"

#ifdef HK_TEST_HEVC
static const CMVideoCodecType codec = kCMVideoCodecType_HEVC;
#else
static const CMVideoCodecType codec = kCMVideoCodecType_H264;
#endif

enum { Pitch = 256, Chroma = Pitch * AvcHeight, BufferSize = Chroma + Chroma / 2 };

static BOOL checkTrack(AVAsset *asset, AVAssetTrack *track)
{
    if (!track || CMTimeCompare(track.timeRange.start, kCMTimeZero) ||
        CMTimeCompare(track.timeRange.duration, CMTimeMake(AvcFrames * 1001, 30000))) return NO;
    AVAssetReader *reader = [AVAssetReader assetReaderWithAsset:asset error:NULL];
    AVAssetReaderTrackOutput *output = [AVAssetReaderTrackOutput assetReaderTrackOutputWithTrack:track
                                                                                outputSettings:nil];
    if (![reader canAddOutput:output]) return NO;
    [reader addOutput:output];
    if (![reader startReading]) return NO;
    CMSampleBufferRef sample;
#ifdef HK_TEST_REORDER
    const unsigned presentation[] = {0, 3, 1, 2, 5, 4};
#else
    const unsigned presentation[] = {0, 1, 2, 3, 4, 5};
#endif
    unsigned i = 0;
    while ((sample = [output copyNextSampleBuffer])) {
        if (!CMSampleBufferGetNumSamples(sample) && !CMSampleBufferGetDataBuffer(sample)) {
            CFRelease(sample);
            continue;
        }
        CMFormatDescriptionRef format = CMSampleBufferGetFormatDescription(sample);
        BOOL ok = i < AvcFrames && format && CMFormatDescriptionGetMediaSubType(format) == codec &&
                  CMSampleBufferGetNumSamples(sample) == 1 && CMSampleBufferGetTotalSampleSize(sample) > 0 &&
                  !CMTimeCompare(CMSampleBufferGetPresentationTimeStamp(sample), CMTimeMake(presentation[i] * 1001, 30000)) &&
                  !CMTimeCompare(CMSampleBufferGetDuration(sample), CMTimeMake(1001, 30000));
        CFRelease(sample);
        if (!ok) {
            [reader cancelReading];
            return NO;
        }
        ++i;
    }
    return i == AvcFrames && reader.status == AVAssetReaderStatusCompleted;
}

static BOOL checkFrame(id<MTLCommandQueue> queue, CVMetalTextureCacheRef cache, id<MTLBuffer> buffer,
                       CMSampleBufferRef sample, unsigned index)
{
    CVPixelBufferRef image = CMSampleBufferGetImageBuffer(sample);
    CMTime duration = CMSampleBufferGetDuration(sample);
    if (!image || !CVPixelBufferGetIOSurface(image) || CVPixelBufferGetPixelFormatType(image) != '420v' ||
        CVPixelBufferGetWidth(image) != AvcWidth || CVPixelBufferGetHeight(image) != AvcHeight ||
        CVPixelBufferGetPlaneCount(image) != 2 ||
        CMTimeCompare(CMSampleBufferGetPresentationTimeStamp(sample), CMTimeMake(index * 1001, 30000)) ||
        (CMTIME_IS_VALID(duration) && CMTimeCompare(duration, CMTimeMake(1001, 30000)))) return NO;
    CVMetalTextureRef planes[2] = {NULL, NULL};
    memset(buffer.contents, 0x5a, BufferSize);
    id<MTLCommandBuffer> command = [queue commandBuffer];
    id<MTLBlitCommandEncoder> blit = [command blitCommandEncoder];
    BOOL ok = blit != nil;
    for (unsigned p = 0; ok && p < 2; ++p) {
        MTLPixelFormat format = p ? MTLPixelFormatRG8Unorm : MTLPixelFormatR8Unorm;
        size_t width = AvcWidth >> p, height = AvcHeight >> p;
        CVReturn status = CVMetalTextureCacheCreateTextureFromImage(NULL, cache, image, NULL, format,
                                                                    width, height, p, &planes[p]);
        id<MTLTexture> texture = status || !planes[p] ? nil : CVMetalTextureGetTexture(planes[p]);
        if (!texture || texture.width != width || texture.height != height || texture.pixelFormat != format) {
            fprintf(stderr, "reims: asset texture failed plane=%u status=%d\n", p, status);
            ok = NO;
            break;
        }
        [blit copyFromTexture:texture sourceSlice:0 sourceLevel:0 sourceOrigin:MTLOriginMake(0, 0, 0)
                   sourceSize:MTLSizeMake(width, height, 1) toBuffer:buffer destinationOffset:p ? Chroma : 0
          destinationBytesPerRow:Pitch destinationBytesPerImage:Pitch * height];
    }
    [blit endEncoding];
    if (ok) {
        [command commit];
        [command waitUntilCompleted];
        ok = command.status == MTLCommandBufferStatusCompleted;
    }
    for (unsigned p = 0; p < 2; ++p) {
        if (planes[p]) CFRelease(planes[p]);
        const uint8_t *row = (const uint8_t *)buffer.contents + (p ? Chroma : 0);
        for (unsigned y = 0; ok && y < (AvcHeight >> p); ++y, row += Pitch) {
            for (unsigned x = 0; x < Pitch; ++x) {
                int expected = x < AvcWidth ? avcPixel(index, x, y << p, p ? 1 + (x & 1) : 0) : 0x5a;
                if (row[x] != expected) {
                    fprintf(stderr, "reims: asset plane=%u x=%u y=%u got=%u expected=%d\n", p, x, y, row[x], expected);
                    ok = NO;
                    break;
                }
            }
        }
    }
    return ok;
}

static BOOL readMovie(AVAsset *asset, AVAssetTrack *track, id<MTLCommandQueue> queue, CVMetalTextureCacheRef cache,
                      id<MTLBuffer> buffer, unsigned start, unsigned count)
{
    NSError *error = nil;
    AVAssetReader *reader = [AVAssetReader assetReaderWithAsset:asset error:&error];
    NSDictionary *attrs = @{
        (__bridge NSString *)kCVPixelBufferPixelFormatTypeKey: @((uint32_t)'420v'),
        (__bridge NSString *)kCVPixelBufferIOSurfacePropertiesKey: @{},
        (__bridge NSString *)kCVPixelBufferMetalCompatibilityKey: @YES
    };
    AVAssetReaderTrackOutput *output = [AVAssetReaderTrackOutput assetReaderTrackOutputWithTrack:track
                                                                                outputSettings:attrs];
    output.alwaysCopiesSampleData = NO;
    if (![reader canAddOutput:output]) {
        NSLog(@"Cannot create AVAssetReader: %@", error);
        return NO;
    }
    [reader addOutput:output];
    if (start) reader.timeRange = CMTimeRangeMake(CMTimeMake(start * 1001, 30000), CMTimeMake(count * 1001, 30000));
    if (![reader startReading]) {
        NSLog(@"Cannot read asset: %@", reader.error);
        return NO;
    }
    unsigned frames = 0;
    CMSampleBufferRef sample;
    while ((sample = [output copyNextSampleBuffer])) {
        @autoreleasepool {
            BOOL ok = frames < count && checkFrame(queue, cache, buffer, sample, start + frames);
            CFRelease(sample);
            if (!ok) {
                fprintf(stderr, "reims: asset frame %u failed\n", start + frames);
                [reader cancelReading];
                return NO;
            }
        }
        ++frames;
    }
    if (frames != count || reader.status != AVAssetReaderStatusCompleted) {
        NSLog(@"AVAssetReader stopped after %u frames: %@", frames, reader.error);
        return NO;
    }
    fprintf(stderr, "reims: asset start=%u count=%u verified MP4 timing and %u Metal planes\n", start, frames, 2 * frames);
    return YES;
}

int main(void)
{
    @autoreleasepool {
        fprintf(stderr, "reims: asset client pid=%d\n", getpid());
        NSURL *url = [NSURL fileURLWithPath:@"/redwood/bin/clip.mp4"];
        AVURLAsset *asset = [AVURLAsset URLAssetWithURL:url options:nil];
        AVAssetTrack *track = [asset tracksWithMediaType:AVMediaTypeVideo].firstObject;
        if (!checkTrack(asset, track)) return 1;
        fprintf(stderr, "reims: asset verified 6 compressed %s samples at 1001/30000\n",
                codec == kCMVideoCodecType_HEVC ? "H.265" : "H.264");
        id<MTLDevice> device = MTLCreateSystemDefaultDevice();
        id<MTLCommandQueue> queue = [device newCommandQueue];
        id<MTLBuffer> buffer = [device newBufferWithLength:BufferSize options:MTLResourceStorageModeShared];
        CVMetalTextureCacheRef cache = NULL;
        if (!queue || !buffer || CVMetalTextureCacheCreate(NULL, NULL, device, NULL, &cache)) return 2;
        BOOL ok;
        @autoreleasepool {
            ok = readMovie(asset, track, queue, cache, buffer, 0, AvcFrames);
        }
        CVMetalTextureCacheFlush(cache, 0);
        if (ok) ok = readMovie(asset, track, queue, cache, buffer, 2, 3);
        CFRelease(cache);
        if (!ok) return 3;
        fprintf(stderr, "reims: asset AVAssetReader and CVMetalTextureCache verified\n");
        return 0;
    }
}
