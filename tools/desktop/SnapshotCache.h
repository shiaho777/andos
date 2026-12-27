#pragma once
#import <TargetConditionals.h>
#import <QuartzCore/QuartzCore.h>
#if !TARGET_OS_OSX
#import <UIKit/UIKit.h>
#endif
#import "DesktopMetal.h"

static dispatch_queue_t snapshotWorker(void)
{
    static dispatch_queue_t worker;
    static dispatch_once_t once;
    dispatch_once(&once, ^{
        dispatch_queue_attr_t attr = dispatch_queue_attr_make_with_qos_class(DISPATCH_QUEUE_SERIAL,
                                                                             QOS_CLASS_USER_INITIATED, 0);
        worker = dispatch_queue_create("com.hakios.snapshot", attr);
    });
    return worker;
}

@interface HKSnapshotSource : NSObject
@property(nonatomic, strong) id image;
@property(nonatomic, strong) id<MTLTexture> texture;
@property(nonatomic) NSUInteger generation;
@property(nonatomic) CFTimeInterval lastUse;
@end

@implementation HKSnapshotSource
@end

static NSCache<NSNumber *, HKSnapshotSource *> *snapshotCache(void)
{
    static NSCache *cache;
    static dispatch_once_t once;
    dispatch_once(&once, ^{
        cache = [NSCache new];
        cache.countLimit = 2;
        cache.totalCostLimit = 12 * 1024 * 1024;
#if !TARGET_OS_OSX
        [NSNotificationCenter.defaultCenter addObserverForName:UIApplicationDidReceiveMemoryWarningNotification
            object:nil queue:nil usingBlock:^(NSNotification *note) { [cache removeAllObjects]; }];
#endif
    });
    return cache;
}

static void expireSnapshot(NSNumber *key, HKSnapshotSource *entry, CFTimeInterval delay)
{
    __weak HKSnapshotSource *weakEntry = entry;
    dispatch_after(dispatch_time(DISPATCH_TIME_NOW, (int64_t)(delay * NSEC_PER_SEC)), snapshotWorker(), ^{
        HKSnapshotSource *current = weakEntry;
        if (!current || [snapshotCache() objectForKey:key] != current) return;
        CFTimeInterval remaining = current.lastUse + 10 - CACurrentMediaTime();
        if (remaining > 0) expireSnapshot(key, current, remaining);
        else [snapshotCache() removeObjectForKey:key];
    });
}

static id<MTLTexture> sourceTexture(id<MTLDevice> device, id image, NSUInteger token, BOOL *reused, BOOL *refilled)
{
    CGImageRef bitmap = (__bridge CGImageRef)image;
    size_t w = CGImageGetWidth(bitmap), h = CGImageGetHeight(bitmap);
    NSCache *cache = snapshotCache();
    NSNumber *key = nil;
    HKSnapshotSource *entry = nil;
    for (NSNumber *slot in @[@0, @1]) {
        HKSnapshotSource *candidate = [cache objectForKey:slot];
        if (candidate && candidate.texture.device == device && candidate.image == image &&
            candidate.texture.width == w && candidate.texture.height == h) {
            candidate.generation = token;
            candidate.lastUse = CACurrentMediaTime();
            *reused = YES;
            return candidate.texture;
        }
        if (!key || (entry && (!candidate || candidate.lastUse < entry.lastUse))) {
            entry = candidate;
            key = slot;
        }
    }
    id<MTLTexture> idle = entry && entry.generation != token && entry.texture.device == device &&
        entry.texture.width == w && entry.texture.height == h ? entry.texture : nil;
    if (entry) [cache removeObjectForKey:key];
    id<MTLTexture> texture = desktopSnapshotTexture(device, bitmap, idle);
    *refilled = texture && texture == idle;
    if (texture && texture.width * texture.height <= 1536 * 1024) {
        entry = [HKSnapshotSource new];
        entry.image = image;
        entry.texture = texture;
        entry.generation = token;
        entry.lastUse = CACurrentMediaTime();
        [cache setObject:entry forKey:key cost:texture.width * texture.height * 4];
        expireSnapshot(key, entry, 10);
    }
    return texture;
}
