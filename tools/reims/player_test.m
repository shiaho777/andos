#import <AVFoundation/AVFoundation.h>
#import <QuartzCore/QuartzCore.h>
#include <unistd.h>
#include "avc_image_test.h"

static void pump(double seconds)
{
    [[NSRunLoop currentRunLoop] runUntilDate:[NSDate dateWithTimeIntervalSinceNow:seconds]];
}

static BOOL seek(AVPlayer *player)
{
    CMTime target = CMTimeMake(2, 6);
    __block int result = 0;
    [player seekToTime:target toleranceBefore:kCMTimeZero toleranceAfter:kCMTimeZero completionHandler:^(BOOL ok) {
        dispatch_async(dispatch_get_main_queue(), ^{ result = ok ? 1 : -1; });
    }];
    double deadline = CACurrentMediaTime() + 5;
    while (!result && CACurrentMediaTime() < deadline) pump(0.005);
    if (result != 1 || CMTimeCompare(player.currentTime, target)) return NO;
    fprintf(stderr, "reims: player seek verified 2/6\n");
    return YES;
}

static BOOL pausePlayback(AVPlayer *player)
{
    [player pause];
    pump(0.05);
    CMTime paused = player.currentTime;
    pump(0.2);
    if (player.rate != 0 || player.timeControlStatus != AVPlayerTimeControlStatusPaused ||
        !CMTIME_IS_NUMERIC(paused) || CMTimeCompare(paused, player.currentTime)) return NO;
    fprintf(stderr, "reims: player clock paused\n");
    [player play];
    return YES;
}

static BOOL play(AVPlayerLayer *layer, AVPlayerItemVideoOutput *output, unsigned start)
{
    AVPlayer *player = layer.player;
    AVPlayerItem *item = player.currentItem;
    __block BOOL ended = NO;
    NSNotificationCenter *center = NSNotificationCenter.defaultCenter;
    id observer = [center addObserverForName:AVPlayerItemDidPlayToEndTimeNotification object:item
                                      queue:NSOperationQueue.mainQueue usingBlock:^(NSNotification *note) {
        ended = YES;
    }];
    unsigned next = start;
    BOOL ok = YES, playing = NO;
    double deadline = CACurrentMediaTime() + 10;
    [player play];
    while (ok && !ended && CACurrentMediaTime() < deadline) {
        @autoreleasepool {
            pump(0.003);
            if (item.status == AVPlayerItemStatusFailed || player.status == AVPlayerStatusFailed) {
                NSLog(@"AVPlayer error: %@", item.error ?: player.error);
                ok = NO;
                break;
            }
            if (item.status != AVPlayerItemStatusReadyToPlay) continue;
            if (player.timeControlStatus == AVPlayerTimeControlStatusPlaying && player.rate == 1) playing = YES;
            CMTime time = item.currentTime;
            if (![output hasNewPixelBufferForItemTime:time]) continue;
            CMTime pts = kCMTimeInvalid;
            CVPixelBufferRef image = [output copyPixelBufferForItemTime:time itemTimeForDisplay:&pts];
            if (!image) continue;
            ok = next < AvcFrames && !CMTimeCompare(pts, CMTimeMake(next, 6)) && avcCheckImage(image, next);
            CFRelease(image);
            if (!ok) {
                fprintf(stderr, "reims: player expected frame %u, got %lld/%d\n", next, pts.value, pts.timescale);
                break;
            }
            fprintf(stderr, "reims: player frame %u verified\n", next);
            ++next;
            if (!start && next == 2) ok = pausePlayback(player);
        }
    }
    [center removeObserver:observer];
    [player pause];
    CMTime duration = CMTimeMake(AvcFrames, 6);
    if (!ok || !ended || !playing || !layer.readyForDisplay || next != AvcFrames ||
        CMTimeCompare(item.duration, duration) || CMTimeCompare(item.currentTime, duration)) {
        fprintf(stderr, "reims: player stopped next=%u ended=%d playing=%d layer=%d time=%.6f\n",
                next, ended, playing, layer.readyForDisplay, CMTimeGetSeconds(item.currentTime));
        return NO;
    }
    fprintf(stderr, "reims: player end start=%u layer ready at 1s\n", start);
    return YES;
}

static BOOL exercisePlayer(void)
{
    AVPlayerItem *item = [AVPlayerItem playerItemWithURL:[NSURL fileURLWithPath:@"/redwood/bin/clip.mp4"]];
    NSDictionary *attrs = @{
        (__bridge NSString *)kCVPixelBufferPixelFormatTypeKey: @((uint32_t)'420v'),
        (__bridge NSString *)kCVPixelBufferIOSurfacePropertiesKey: @{},
        (__bridge NSString *)kCVPixelBufferMetalCompatibilityKey: @YES
    };
    AVPlayerItemVideoOutput *output = [[AVPlayerItemVideoOutput alloc] initWithPixelBufferAttributes:attrs];
    if (!item || !output) return NO;
    [item addOutput:output];
    AVPlayer *player = [AVPlayer playerWithPlayerItem:item];
    player.muted = YES;
    AVPlayerLayer *layer = [AVPlayerLayer playerLayerWithPlayer:player];
    layer.frame = CGRectMake(0, 0, AvcWidth, AvcHeight);
    BOOL ok = play(layer, output, 0) && seek(player) && play(layer, output, 2);
    [player replaceCurrentItemWithPlayerItem:nil];
    [item removeOutput:output];
    layer.player = nil;
    return ok;
}

int main(void)
{
    fprintf(stderr, "reims: player client pid=%d\n", getpid());
    BOOL ok;
    @autoreleasepool {
        ok = exercisePlayer();
    }
    fprintf(stderr, "reims: player %s\n", ok ? "playback verified" : "failed");
    return ok ? 0 : 1;
}
