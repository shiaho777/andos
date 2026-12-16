#import <AVFoundation/AVFoundation.h>
#include "avc_fixture.h"
#include <unistd.h>

static BOOL writeSamples(AVAssetWriterInput *input, CMVideoFormatDescriptionRef format, unsigned slice, int step)
{
    for (unsigned i = 0; i < AvcFrames; ++i) {
        for (unsigned tries = 0; !input.readyForMoreMediaData; ++tries) {
            if (tries >= 5000) return NO;
            usleep(1000);
        }
        CMSampleTimingInfo time = {CMTimeMake(step, 30000), CMTimeMake(i * step, 30000), kCMTimeInvalid};
        CMSampleBufferRef sample = avcTimedSample(format, slice, i, 0, time);
        if (!sample) return NO;
        if (i) {
            NSArray *attachments = (__bridge NSArray *)CMSampleBufferGetSampleAttachmentsArray(sample, true);
            [attachments.firstObject setObject:@YES forKey:(__bridge NSString *)kCMSampleAttachmentKey_NotSync];
        }
        BOOL ok = [input appendSampleBuffer:sample];
        CFRelease(sample);
        if (!ok) return NO;
    }
    return YES;
}

static BOOL writeMovie(AVAssetWriter *writer, int step)
{
    unsigned slice;
    CMVideoFormatDescriptionRef format = avcFormat(&slice);
    if (!format) return NO;
    AVAssetWriterInput *input = [AVAssetWriterInput assetWriterInputWithMediaType:AVMediaTypeVideo
                                                                outputSettings:nil sourceFormatHint:format];
    writer.movieTimeScale = 30000;
    input.mediaTimeScale = 30000;
    BOOL ok = [writer canAddInput:input];
    if (ok) {
        [writer addInput:input];
        ok = [writer startWriting];
    }
    if (ok) {
        [writer startSessionAtSourceTime:kCMTimeZero];
        ok = writeSamples(input, format, slice, step);
    }
    CFRelease(format);
    if (!ok) return NO;
    [input markAsFinished];
    dispatch_semaphore_t done = dispatch_semaphore_create(0);
    [writer finishWritingWithCompletionHandler:^{ dispatch_semaphore_signal(done); }];
    return !dispatch_semaphore_wait(done, dispatch_time(DISPATCH_TIME_NOW, 10 * NSEC_PER_SEC)) &&
           writer.status == AVAssetWriterStatusCompleted;
}

int main(int argc, char **argv)
{
    @autoreleasepool {
        int step = 1001;
        if (argc == 3 && !strcmp(argv[2], "--player")) step = 5000;
        else if (argc == 3 && !strcmp(argv[2], "--prism")) step = 15000;
        else if (argc != 2) return 1;
        NSError *error = nil;
        NSURL *url = [NSURL fileURLWithPath:@(argv[1])];
        AVAssetWriter *writer = [AVAssetWriter assetWriterWithURL:url fileType:AVFileTypeMPEG4 error:&error];
        if (!writer || !writeMovie(writer, step)) {
            NSLog(@"MP4 fixture failed: %@", error ?: writer.error);
            return 1;
        }
        return 0;
    }
}
