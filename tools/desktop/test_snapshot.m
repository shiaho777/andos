#import <Foundation/Foundation.h>
#import <ImageIO/ImageIO.h>
#import <IOSurface/IOSurface.h>
#import <QuartzCore/QuartzCore.h>
#import "SnapshotCache.h"
#import <simd/simd.h>

static const size_t width = 787, height = 1705;
static id<MTLRenderPipelineState> pipeline;
static id<MTLCommandQueue> queue;
static id<MTLTexture> texture;
static CGImageRef images[2];
static NSMutableData *pixels[2];
static double start;
static unsigned slots, rendered, uploads, missed;
static unsigned hits, refills;
static BOOL cacheEnabled;

static CGImageRef load(const char *file)
{
    NSURL *url = [NSURL fileURLWithPath:@(file)];
    CGImageSourceRef src = CGImageSourceCreateWithURL((__bridge CFURLRef)url, NULL);
    if (!src) return NULL;
    CGImageRef original = CGImageSourceCreateImageAtIndex(src, 0, NULL);
    CFRelease(src);
    if (!original) return NULL;
    CGColorSpaceRef space = CGColorSpaceCreateWithName(kCGColorSpaceSRGB);
    CGContextRef ctx = CGBitmapContextCreate(NULL, width, height, 8, 0, space,
        kCGBitmapByteOrder32Little | kCGImageAlphaPremultipliedFirst);
    CGColorSpaceRelease(space);
    if (!ctx) exit(2);
    CGContextDrawImage(ctx, CGRectMake(0, 0, width, height), original);
    CGImageRef image = CGBitmapContextCreateImage(ctx);
    CGContextRelease(ctx);
    CGImageRelease(original);
    return image;
}

static void verify(IOSurfaceRef surface, unsigned image, float shift)
{
    if (!surface || IOSurfaceGetWidth(surface) != width || IOSurfaceGetHeight(surface) != height ||
        IOSurfaceLock(surface, kIOSurfaceLockReadOnly, NULL) != 0) exit(3);
    size_t stride = IOSurfaceGetBytesPerRow(surface);
    const uint8_t *actual = IOSurfaceGetBaseAddress(surface), *input = pixels[image].bytes;
    if (!actual || stride < width * 4) exit(4);
    for (int y = 11; y < height; y += 97) {
        for (int x = 6; x + 1 < width; x += 41) {
            for (int c = 0; c < 4; ++c) {
                int i = (y * width + x) * 4 + c;
                int j = shift >= 0 ? i + 4 : i - 4;
                float expected = input[i] + fabsf(shift) * (input[j] - input[i]);
                if (fabsf(actual[y * stride + x * 4 + c] - expected) > 2) {
                    fprintf(stderr, "Mismatch on frame %u at %d,%d,%d\n", rendered, x, y, c);
                    exit(5);
                }
            }
        }
    }
    if (IOSurfaceUnlock(surface, kIOSurfaceLockReadOnly, NULL) != 0) exit(6);
}

static void draw(unsigned slot)
{
    @autoreleasepool {
        unsigned current = (unsigned)((CACurrentMediaTime() - start) * 60);
        if (current > slot) {
            missed += MIN(current, slots) - slot;
            slot = current;
        }
        if (slot >= slots) {
            fprintf(stderr, "slots=%u rendered=%u missed=%u uploads=%u elapsed=%.3f\n",
                    slots, rendered, missed, uploads, CACurrentMediaTime() - start);
            if (cacheEnabled) fprintf(stderr, "cache_hits=%u refills=%u\n", hits, refills);
            exit(rendered && uploads >= 2 && rendered + missed == slots && (!cacheEnabled || hits) ? 0 : 7);
        }
        double began = CACurrentMediaTime();
        unsigned image = (slot / 30) % 2;
        static int previous = -1;
        if (previous != (int)image) {
            if (cacheEnabled) {
                dispatch_sync(snapshotWorker(), ^{
                    BOOL reused = NO, refilled = NO;
                    texture = sourceTexture(queue.device, (__bridge id)images[image], slot / 30, &reused, &refilled);
                    if (!texture || (reused && refilled)) exit(8);
                    if (reused) ++hits;
                    else ++uploads;
                    if (refilled) ++refills;
                });
            } else {
                id<MTLTexture> filled = desktopSnapshotTexture(queue.device, images[image], texture);
                if (!filled || (texture && filled != texture)) exit(8);
                texture = filled;
                ++uploads;
            }
            previous = image;
            if (!pixels[image]) {
                pixels[image] = [NSMutableData dataWithLength:width * height * 4];
                [texture getBytes:pixels[image].mutableBytes bytesPerRow:width * 4
                       fromRegion:MTLRegionMake2D(0, 0, width, height) mipmapLevel:0];
                if ([pixels[0] isEqualToData:pixels[1]]) exit(9);
            }
        }
        float shift = (int)(slot % 9) * 0.125f - 0.5f;
        vector_float4 transform = {1.f / width, 1.f / height, shift / width, 0};
        BOOL ok = desktopSampleSurface(queue, pipeline, texture, width, height, &transform, sizeof(transform),
            ^(id contents, uint32_t identifier, NSError *error) {
                double done = CACurrentMediaTime();
                if (error || !contents || !identifier) exit(10);
                verify((__bridge IOSurfaceRef)contents, image, shift);
                ++rendered;
                printf("%u,%.3f,%.3f,%u\n", slot, (done - start) * 1000, (done - began) * 1000, identifier);
                if (!(rendered % 60)) fflush(stdout);
                double wait = start + (slot + 1) / 60.0 - CACurrentMediaTime();
                dispatch_after(dispatch_time(DISPATCH_TIME_NOW, (int64_t)(MAX(0, wait) * NSEC_PER_SEC)),
                               dispatch_get_main_queue(), ^{ draw(slot + 1); });
            });
        if (!ok) exit(11);
    }
}

int main(int argc, char **argv)
{
    @autoreleasepool {
        cacheEnabled = argc == 5 && !strcmp(argv[4], "--cache");
        if ((!cacheEnabled && argc != 4) || atoi(argv[3]) < (cacheEnabled ? 2 : 1) || atoi(argv[3]) > 3600) return 1;
        slots = atoi(argv[3]) * 60;
        NSError *error = nil;
        pipeline = desktopPipeline(@"hakios_card_content", MTLPixelFormatBGRA8Unorm, &error);
        queue = [pipeline.device newCommandQueue];
        images[0] = load(argv[1]);
        images[1] = load(argv[2]);
        if (!queue || !images[0] || !images[1]) {
            NSLog(@"Snapshot setup failed %@", error);
            return 2;
        }
        fprintf(stderr, "%s\n", queue.device.name.UTF8String);
        start = CACurrentMediaTime();
        draw(0);
        dispatch_main();
    }
}
