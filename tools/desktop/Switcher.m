#import <UIKit/UIKit.h>
#import "SnapshotCache.h"
#import <simd/simd.h>
#import <QuartzCore/QuartzCore.h>
#import <objc/runtime.h>
#include <unistd.h>
#include <fcntl.h>

@interface HKCardOutline : NSObject
@property(nonatomic) CGRect bounds;
@property(nonatomic) CGFloat radius;
@property(nonatomic, strong) UIBezierPath *path;
@end

@implementation HKCardOutline
@end

static void (*layout)(UIView *, SEL);
static void (*parameters)(UIView *, SEL);
static void (*corners)(UIView *, SEL, CGFloat);
static void (*movePage)(UIView *, SEL, UIWindow *);

@interface HKSceneRefresh : NSObject
@property(nonatomic, weak) UIWindow *window;
@property(nonatomic, weak) UIWindowScene *scene;
@property(nonatomic, weak) CADisplayLink *link;
@end

@implementation HKSceneRefresh

- (void)tick:(CADisplayLink *)link
{
    if (self.link != link) return;
    UIWindowScene *scene = self.scene;
    if (scene && scene.activationState == UISceneActivationStateForegroundInactive) return;
    if (!scene || scene.activationState != UISceneActivationStateForegroundActive) {
        [link invalidate];
        self.link = nil;
        return;
    }
    UIWindow *window = self.window ?: scene.keyWindow;
    if (!window || window.windowScene != scene || window.hidden || window.alpha == 0 ||
        (!self.window && window.windowLevel != UIWindowLevelNormal)) return;
    UIView *root = window.rootViewController.viewIfLoaded;
    if (!root || root.window != window || CGRectIsEmpty(root.bounds)) return;
    [link invalidate];
    self.link = nil;
    [window setNeedsLayout];
    [root setNeedsLayout];
    [root setNeedsDisplay];
    static unsigned count;
    unsigned serial = ++count;
    CFTimeInterval now = CACurrentMediaTime();
    dispatch_async(dispatch_get_global_queue(QOS_CLASS_UTILITY, 0), ^{
        NSString *path = [NSString stringWithFormat:@"/private/var/idroid/refresh-%s.log", getprogname()];
        [[NSString stringWithFormat:@"%u %.6f\n", serial, now] writeToFile:path
            atomically:YES encoding:NSUTF8StringEncoding error:nil];
    });
}

@end

static void refreshAfterSwitch(UIWindowScene *scene, UIWindow *window)
{
    if (!scene || !NSThread.isMainThread) return;
    static char key;
    id owner = window ?: (id)scene;
    HKSceneRefresh *pending = objc_getAssociatedObject(owner, &key);
    if (pending.link) return;
    HKSceneRefresh *refresh = [HKSceneRefresh new];
    refresh.scene = scene;
    refresh.window = window;
    objc_setAssociatedObject(owner, &key, refresh, OBJC_ASSOCIATION_RETAIN_NONATOMIC);
    CADisplayLink *link = [CADisplayLink displayLinkWithTarget:refresh selector:@selector(tick:)];
    refresh.link = link;
    [link addToRunLoop:NSRunLoop.mainRunLoop forMode:NSRunLoopCommonModes];
    dispatch_after(dispatch_time(DISPATCH_TIME_NOW, NSEC_PER_SEC / 4), dispatch_get_main_queue(), ^{
        if (refresh.link) [refresh tick:link];
    });
    dispatch_after(dispatch_time(DISPATCH_TIME_NOW, 2 * NSEC_PER_SEC), dispatch_get_main_queue(), ^{
        if (refresh.link) {
            [refresh tick:link];
            [link invalidate];
            refresh.link = nil;
        }
    });
}

@interface HKShadowTile : NSObject
@property(nonatomic, strong) id surface;
@property(nonatomic) uint32_t identifier;
@property(nonatomic) NSUInteger side;
@property(nonatomic) CGFloat margin;
@property(nonatomic) BOOL published;
@end

@implementation HKShadowTile
@end

static dispatch_queue_t shadowWorker(void)
{
    static dispatch_once_t once;
    static dispatch_queue_t worker;
    dispatch_once(&once, ^{
        worker = dispatch_queue_create("com.hakios.card", DISPATCH_QUEUE_SERIAL);
    });
    return worker;
}

static void drawShadow(NSUInteger side, vector_float4 shape, vector_float2 phase, BOOL motion,
                       void (^finish)(id, uint32_t, NSError *))
{
    dispatch_async(shadowWorker(), ^{
        @autoreleasepool {
            static id<MTLRenderPipelineState> fixed, moving;
            static id<MTLCommandQueue> queue;
            if (motion && !moving) moving = desktopPipeline(@"hakios_card_motion", MTLPixelFormatBGRA8Unorm, NULL);
            if (!motion && !fixed) fixed = desktopPipeline(@"hakios_card_shadow", MTLPixelFormatBGRA8Unorm, NULL);
            id<MTLRenderPipelineState> pipeline = motion ? moving : fixed;
            if (!queue) queue = [pipeline.device newCommandQueue];
            vector_float4 params[] = {shape, {phase.x, phase.y, 0, 0}};
            if (!desktopSurface(queue, pipeline, side, side, params, motion ? sizeof(params) : sizeof(shape), finish))
                dispatch_async(dispatch_get_main_queue(), ^{ finish(nil, 0, nil); });
        }
    });
}

@interface HKCardMotion : NSObject
@property(nonatomic, weak) CALayer *image;
@property(nonatomic, weak) UIView *view;
@property(nonatomic, strong) HKShadowTile *tile;
@property(nonatomic) CGRect last;
@property(nonatomic) CGFloat radius;
@property(nonatomic) CGFloat sigma;
@property(nonatomic) BOOL changed;
@property(nonatomic, weak) UIImageView *snapshot;
@property(nonatomic, strong) CALayer *overlay;
@property(nonatomic, strong) id original;
@property(nonatomic, strong) id<MTLTexture> texture;
+ (void)tick:(CADisplayLink *)link;
@end

static NSHashTable<HKCardMotion *> *cards;
static CADisplayLink *motionLink;
static _Atomic(NSUInteger) generation;
static NSUInteger idleTicks, submitted, published, busyTicks;
static BOOL rendering, failed;
static CFTimeInterval lastTouch;
static char motionKey;

static void setTile(CALayer *image, id surface, NSUInteger side, CGFloat scale)
{
    CGFloat middle = 1.0 / side;
    CGFloat start = (1.0 - middle) * 0.5;
    image.contentsScale = scale;
    image.contentsCenter = CGRectMake(start, start, middle, middle);
    image.contents = surface;
}

static unsigned switchMode(void)
{
    if (getenv("HAKIOS_SWITCH_TEST")) {
        char value = 0;
        int fd = open("/private/var/idroid/switch-mode", O_RDONLY | O_CLOEXEC);
        if (fd >= 0) {
            ssize_t n = read(fd, &value, 1);
            close(fd);
            if (n == 1 && value >= '0' && value <= '7') return value - '0';
        }
    }
    if (getenv("HAKIOS_CARD_CONTENT") && !strcmp(getenv("HAKIOS_CARD_CONTENT"), "1")) return 4;
    return getenv("HAKIOS_CARD_MOTION") && !strcmp(getenv("HAKIOS_CARD_MOTION"), "1");
}

static UIImageView *snapshotView(UIView *view, BOOL snapshot, int depth)
{
    if (!view || view.hidden || view.alpha <= 0 || depth > 10) return nil;
    if (snapshot && [view isKindOfClass:UIImageView.class]) {
        UIImageView *candidate = (UIImageView *)view;
        UIImage *image = candidate.image;
        CGImageRef bitmap = image.CGImage;
        if (bitmap && image.imageOrientation == UIImageOrientationUp && candidate.layer.contents == (__bridge id)bitmap &&
            candidate.bounds.size.width >= 150 && candidate.bounds.size.height >= 300 &&
            CGRectEqualToRect(candidate.layer.contentsRect, CGRectMake(0, 0, 1, 1)) &&
            fabs((CGFloat)CGImageGetWidth(bitmap) / CGImageGetHeight(bitmap) -
                 candidate.bounds.size.width / candidate.bounds.size.height) < 0.005) return candidate;
    }
    snapshot |= [view isKindOfClass:objc_getClass("SBSwitcherSnapshotImageView")];
    for (UIView *child in view.subviews) {
        UIImageView *found = snapshotView(child, snapshot, depth + 1);
        if (found) return found;
    }
    return nil;
}

static unsigned mode;
static NSUInteger contentSubmitted, contentPublished, contentStale, contentErrors, skipped;
static NSUInteger uploads, textureHits, sharedHits, cancelled, refills, resumed;
static CFTimeInterval resumeAt, waitingTick, lastRefresh;
static NSUInteger refreshes, busyRefreshes, slowFrames;
static NSUInteger beforeTarget, afterTarget, noTarget;
static id<MTLRenderPipelineState> contentPipeline;
static id<MTLCommandQueue> contentQueue;

static void prepareSnapshot(void)
{
    if (!contentPipeline) contentPipeline = desktopPipeline(@"hakios_card_content", MTLPixelFormatBGRA8Unorm, NULL);
    if (!contentQueue) contentQueue = [contentPipeline.device newCommandQueue];
}

static void reportSnapshot(void)
{
    NSString *state = [NSString stringWithFormat:@"%d %lu %lu %lu %lu %lu %lu %lu %lu %lu %lu %lu %lu %lu %lu %lu %lu\n", getpid(),
        (unsigned long)contentSubmitted, (unsigned long)contentPublished, (unsigned long)contentStale,
        (unsigned long)contentErrors, (unsigned long)skipped, (unsigned long)uploads, (unsigned long)textureHits,
        (unsigned long)sharedHits, (unsigned long)cancelled, (unsigned long)refills, (unsigned long)resumed,
        (unsigned long)refreshes, (unsigned long)busyRefreshes, (unsigned long)beforeTarget,
        (unsigned long)afterTarget, (unsigned long)noTarget];
    dispatch_async(shadowWorker(), ^{
        [state writeToFile:@"/private/var/idroid/content.log" atomically:YES encoding:NSUTF8StringEncoding error:nil];
    });
}

static void finishRendering(void)
{
    NSUInteger token = generation;
    rendering = NO;
    CFTimeInterval stamp = waitingTick;
    waitingTick = 0;
    if (stamp <= 0 || !(mode & 4)) return;
    dispatch_async(dispatch_get_main_queue(), ^{
        if (!motionLink || token != generation || rendering || motionLink.timestamp != stamp) return;
        CFTimeInterval now = CACurrentMediaTime();
        if (now < resumeAt || now - stamp > 1.0 / 30) return;
        [HKCardMotion tick:motionLink];
        if (rendering) ++resumed;
    });
}

static void removeSnapshot(HKCardMotion *card)
{
    [card.overlay removeFromSuperlayer];
    card.overlay = nil;
    card.snapshot = nil;
    card.original = nil;
    card.texture = nil;
    card.last = CGRectZero;
}

static BOOL drawSnapshot(HKCardMotion *card, CGRect frame, CGFloat scale)
{
    UIView *page = card.view;
    while (page && ![page isKindOfClass:objc_getClass("SBAppSwitcherPageView")]) page = page.superview;
    if (!page) return NO;
    UIImageView *view = card.snapshot;
    if (!view || ![view isDescendantOfView:page] || view.layer.contents != card.original) {
        removeSnapshot(card);
        view = snapshotView(page, NO, 0);
        if (!view) return NO;
        card.snapshot = view;
        card.original = view.layer.contents;
    }
    CGRect bounds = view.bounds;
    id original = card.original;
    CGImageRef bitmap = (__bridge CGImageRef)original;
    CGFloat width = frame.size.width * scale, height = frame.size.height * scale;
    if (width < 1 || height < 1) return NO;
    size_t w = MIN(CGImageGetWidth(bitmap), (size_t)ceil(width));
    size_t h = MIN(CGImageGetHeight(bitmap), (size_t)ceil(height));
    CGFloat x = frame.origin.x * scale, y = frame.origin.y * scale;
    vector_float4 transform = {1.f / w, 1.f / h, (round(x) - x) / width, (round(y) - y) / height};
    NSUInteger token = generation;
    CFTimeInterval began = CACurrentMediaTime();
    CFTimeInterval deadline = motionLink.targetTimestamp;
    if (!(deadline > motionLink.timestamp) || !isfinite(deadline)) deadline = 0;
    id<MTLTexture> cached = card.texture;
    rendering = YES;
    dispatch_async(snapshotWorker(), ^{
        @autoreleasepool {
            if (token != generation || CACurrentMediaTime() - began > 1.0 / 30) {
                dispatch_async(dispatch_get_main_queue(), ^{
                    finishRendering();
                    ++cancelled;
                    if (!motionLink) reportSnapshot();
                });
                return;
            }
            prepareSnapshot();
            id<MTLRenderPipelineState> pipeline = contentPipeline;
            id<MTLCommandQueue> queue = contentQueue;
            BOOL reused = NO, refilled = NO;
            id<MTLTexture> source = cached ?: sourceTexture(pipeline.device, original, token, &reused, &refilled);
            BOOL expired = source && (token != generation || CACurrentMediaTime() - began > 0.05);
            void (^finish)(id, uint32_t, NSError *) = ^(id contents, uint32_t identifier, NSError *error) {
                finishRendering();
                CFTimeInterval now = CACurrentMediaTime();
                if (source && !cached && !reused) ++uploads;
                if (refilled) ++refills;
                if (expired) {
                    ++cancelled;
                    if (token == generation && card.snapshot == view && card.original == original &&
                        view.layer.contents == original && view.window) card.texture = source;
                    if (!motionLink) reportSnapshot();
                    return;
                }
                ++contentSubmitted;
                if (cached) ++textureHits;
                if (reused) ++sharedHits;
                if (!contents || error) {
                    ++contentErrors;
                    [snapshotCache() removeAllObjects];
                    resumeAt = now + 1;
                    if (!motionLink) reportSnapshot();
                    return;
                }
                if (token != generation || !view.window || view.hidden || ![view isDescendantOfView:page] ||
                    card.snapshot != view || card.original != original || view.layer.contents != original ||
                    !CGRectEqualToRect(view.bounds, bounds) || !card.image.superlayer ||
                    objc_getAssociatedObject(card.image, &motionKey) != card) {
                    ++contentStale;
                    if (!motionLink) reportSnapshot();
                    return;
                }
                card.texture = source;
                if (now - began > 0.1) {
                    ++contentStale;
                    if (++slowFrames >= 2) resumeAt = now + 0.05;
                    return;
                }
                slowFrames = 0;
                card.last = frame;
                [CATransaction begin];
                [CATransaction setDisableActions:YES];
                if (!card.overlay) {
                    card.overlay = [CALayer layer];
                    [view.layer insertSublayer:card.overlay atIndex:0];
                }
                card.overlay.frame = bounds;
                card.overlay.contents = contents;
                [CATransaction commit];
                ++contentPublished;
                if (!deadline) ++noTarget;
                else if (CACurrentMediaTime() <= deadline) ++beforeTarget;
                else ++afterTarget;
            };
            if (expired || !source || !desktopSampleSurface(queue, pipeline, source, w, h, &transform, sizeof(transform), finish))
                dispatch_async(dispatch_get_main_queue(), ^{ finish(nil, 0, nil); });
        }
    });
    return YES;
}


@implementation HKCardMotion

- (void)dealloc
{
    [_overlay removeFromSuperlayer];
}

+ (void)arm
{
    if (!cards || !NSThread.isMainThread || failed) return;
    lastTouch = CACurrentMediaTime();
    idleTicks = 0;
    if (motionLink) return;
    mode = switchMode();
    if (!(mode & 5)) return;
    if (mode & 4) {
        slowFrames = 0;
        dispatch_async(snapshotWorker(), ^{ @autoreleasepool { prepareSnapshot(); } });
    }
    motionLink = [CADisplayLink displayLinkWithTarget:self selector:@selector(tick:)];
    [motionLink addToRunLoop:NSRunLoop.mainRunLoop forMode:NSRunLoopCommonModes];
}

+ (void)stop
{
    ++generation;
    waitingTick = 0;
    [motionLink invalidate];
    motionLink = nil;
    [CATransaction begin];
    [CATransaction setDisableActions:YES];
    for (HKCardMotion *card in cards) {
        CALayer *image = card.image;
        if (card.changed && image.superlayer) setTile(image, card.tile.surface, card.tile.side, 1);
        removeSnapshot(card);
        card.changed = NO;
        card.last = CGRectZero;
    }
    [CATransaction commit];
    if (contentSubmitted || cancelled || getenv("HAKIOS_SWITCH_TEST")) reportSnapshot();
    if (submitted || getenv("HAKIOS_SWITCH_TEST")) {
        NSString *report = [NSString stringWithFormat:@"%d %lu %lu %lu\n", getpid(),
            (unsigned long)submitted, (unsigned long)published, (unsigned long)busyTicks];
        dispatch_async(shadowWorker(), ^{
            [report writeToFile:@"/private/var/idroid/motion.log" atomically:YES encoding:NSUTF8StringEncoding error:nil];
        });
    }
}

+ (void)tick:(CADisplayLink *)link
{
    if (link != motionLink) return;
    if (failed || !cards.count || idleTicks >= 9 || CACurrentMediaTime() - lastTouch > 2) {
        [self stop];
        return;
    }
    CFTimeInterval now = CACurrentMediaTime();
    if ((mode & 4) && link.timestamp > lastRefresh) {
        lastRefresh = link.timestamp;
        ++refreshes;
        if (rendering) ++busyRefreshes;
    }
    if (now < resumeAt || (link.timestamp > 0 && now - link.timestamp > 0.05)) {
        ++skipped;
        return;
    }
    if (rendering) {
        if (mode & 4) waitingTick = link.timestamp;
        ++busyTicks;
        return;
    }
    HKCardMotion *target = nil;
    CGRect sample = CGRectZero;
    CGFloat best = 0;
    for (HKCardMotion *card in cards) {
        if (card.original && (!card.snapshot.window || card.snapshot.hidden || card.snapshot.layer.contents != card.original ||
            (card.overlay && !CGRectEqualToRect(card.overlay.frame, card.snapshot.bounds)))) removeSnapshot(card);
        CALayer *parent = card.image.superlayer;
        UIWindow *window = card.view.window;
        if (!window || window.hidden || !parent || parent.hidden || parent.mask ||
            parent.cornerRadius != card.radius || parent.shadowRadius != card.sigma) continue;
        if (parent.animationKeys.count) {
            if (!(mode & 4)) continue;
            BOOL geometry = YES;
            for (NSString *key in parent.animationKeys) {
                CAAnimation *animation = [parent animationForKey:key];
                if (![animation isKindOfClass:CAPropertyAnimation.class]) { geometry = NO; break; }
                NSString *path = ((CAPropertyAnimation *)animation).keyPath;
                if (![path isEqualToString:@"position"] && ![path isEqualToString:@"transform"] &&
                    ![path hasPrefix:@"position."] && ![path hasPrefix:@"transform."]) { geometry = NO; break; }
            }
            if (!geometry) continue;
        }
        CALayer *active = parent.presentationLayer ?: parent;
        if (active.opacity <= 0 || active.hidden) continue;
        CGRect frame = [active convertRect:active.bounds toLayer:nil];
        if (CGRectIsEmpty(frame) || CGRectEqualToRect(frame, card.last)) continue;
        CGRect visible = CGRectIntersection(frame, window.bounds);
        CGFloat area = visible.size.width * visible.size.height;
        if (CGRectIsNull(visible) || !isfinite(area) || area <= best) continue;
        if ((mode & 4) && !card.snapshot) {
            UIView *page = card.view;
            while (page && ![page isKindOfClass:objc_getClass("SBAppSwitcherPageView")]) page = page.superview;
            UIImageView *view = snapshotView(page, NO, 0);
            if (!view) continue;
            card.snapshot = view;
            card.original = view.layer.contents;
        }
        best = area;
        target = card;
        sample = frame;
    }
    if (!target) {
        ++idleTicks;
        return;
    }
    CGFloat zoom = sample.size.width / target.image.superlayer.bounds.size.width;
    if (!isfinite(zoom) || zoom < 0.25 || zoom > 1.5) return;
    idleTicks = 0;
    HKShadowTile *tile = target.tile;
    NSUInteger side = 2 * ((tile.side - 1) / 8) + 1;
    CGFloat ratio = (CGFloat)(side - 1) / (tile.side - 1);
    CGFloat scale = target.view.window.screen.scale;
    if (mode & 4) {
        drawSnapshot(target, sample, scale);
        return;
    }
    CGPoint origin = sample.origin;
    vector_float2 phase = {(origin.x * scale - round(origin.x * scale)) * ratio / (scale * zoom),
                           (origin.y * scale - round(origin.y * scale)) * ratio / (scale * zoom)};
    float center = side * 0.5f;
    vector_float4 shape = {center, center - tile.margin * ratio, target.radius * ratio,
                           target.sigma * ratio / MAX(0.8, zoom)};
    NSUInteger token = generation;
    target.last = sample;
    rendering = YES;
    ++submitted;
    drawShadow(side, shape, phase, YES, ^(id contents, uint32_t identifier, NSError *error) {
        rendering = NO;
        if (!contents) failed = YES;
        CFTimeInterval completed = CACurrentMediaTime();
        if (completed - now > 0.05) {
            resumeAt = completed + 0.05;
            ++skipped;
            return;
        }
        CALayer *image = target.image;
        if (!contents || token != generation || !target.view.window || !image.superlayer ||
            objc_getAssociatedObject(image, &motionKey) != target ||
            image.superlayer.cornerRadius != target.radius || image.superlayer.shadowRadius != target.sigma) return;
        [CATransaction begin];
        [CATransaction setDisableActions:YES];
        setTile(image, contents, side, ratio);
        [CATransaction commit];
        target.changed = YES;
        ++published;
    });
}

@end

static void watchCard(UIView *view, CALayer *image, HKShadowTile *tile)
{
    if (!getenv("HAKIOS_SWITCH_TEST") && !switchMode()) return;
    if (!cards) cards = [NSHashTable weakObjectsHashTable];
    HKCardMotion *card = objc_getAssociatedObject(image, &motionKey);
    if (card.tile != tile || card.view != view) {
        card = [HKCardMotion new];
        card.view = view;
        card.image = image;
        card.tile = tile;
        card.radius = image.superlayer.cornerRadius;
        card.sigma = image.superlayer.shadowRadius;
        objc_setAssociatedObject(image, &motionKey, card, OBJC_ASSOCIATION_RETAIN_NONATOMIC);
        [cards addObject:card];
    }
    [HKCardMotion arm];
}

static void movingPage(UIView *page, SEL selector, UIWindow *window)
{
    UIWindow *previous = page.window;
    movePage(page, selector, window);
    if (window) [HKCardMotion arm];
    if (previous && !window) refreshAfterSwitch(previous.windowScene, previous);
}

static HKShadowTile *cardTile(UIView *view, CALayer *layer)
{
    static NSCache *cache;
    static NSHashTable<UIView *> *waiting;
    static BOOL disabled;
    static dispatch_once_t once;
    dispatch_once(&once, ^{
        disabled = getenv("HAKIOS_CARD_METAL") && strcmp(getenv("HAKIOS_CARD_METAL"), "1");
        cache = [NSCache new];
        cache.countLimit = 4;
        cache.totalCostLimit = 4 * 1024 * 1024;
    });
    CGFloat r = 0, g = 0, b = 0, a = 0;
    if (disabled || !layer.shadowColor || layer.masksToBounds || layer.shouldRasterize ||
        layer.compositingFilter || layer.filters.count || layer.animationKeys.count ||
        ![[UIColor colorWithCGColor:layer.shadowColor] getRed:&r green:&g blue:&b alpha:&a] ||
        r != 0 || g != 0 || b != 0 || a != 1) return nil;
    CGFloat radius = layer.cornerRadius;
    CGFloat sigma = layer.shadowRadius;
    if (!(sigma >= 1 && sigma <= 48 && radius <= 96)) return nil;
    NSUInteger margin = ceil(3.5 * sigma);
    NSUInteger half = ceil(radius) + 2 * margin;
    NSUInteger side = 2 * half + 1;
    if (side > 768 || 2 * (half - margin) + 1 > MIN(layer.bounds.size.width, layer.bounds.size.height)) return nil;
    NSArray *key = @[@(radius), @(sigma)];
    HKShadowTile *ready = [cache objectForKey:key];
    if (ready) return ready;
    if (waiting) {
        [waiting addObject:view];
        return nil;
    }
    waiting = [NSHashTable weakObjectsHashTable];
    [waiting addObject:view];
    void (^finish)(id, uint32_t, NSError *) = ^(id surface, uint32_t identifier, NSError *error) {
        NSHashTable *views = waiting;
        waiting = nil;
        if (!surface) {
            disabled = YES;
            return;
        }
        HKShadowTile *tile = [HKShadowTile new];
        tile.surface = surface;
        tile.identifier = identifier;
        tile.side = side;
        tile.margin = margin;
        [cache setObject:tile forKey:key cost:side * side * 4];
        for (UIView *target in views) [target setNeedsLayout];
    };
    float center = side * 0.5f;
    vector_float4 params = {center, center - margin, radius, sigma};
    drawShadow(side, params, (vector_float2){0, 0}, NO, finish);
    return nil;
}

static void placeShadow(CALayer *layer, HKShadowTile *tile, CALayer *image)
{
    HKCardMotion *motion = objc_getAssociatedObject(image, &motionKey);
    if (!motion.changed || motion.tile != tile) setTile(image, tile.surface, tile.side, 1);
    image.opacity = layer.shadowOpacity;
    CGRect frame = CGRectInset(layer.bounds, -tile.margin, -tile.margin);
    image.frame = CGRectOffset(frame, layer.shadowOffset.width, layer.shadowOffset.height);
    if (image.superlayer != layer) [layer insertSublayer:image atIndex:0];
    if (!tile.published && image.contents == tile.surface && image.superlayer == layer) {
        tile.published = YES;
        dispatch_async(dispatch_get_global_queue(QOS_CLASS_UTILITY, 0), ^{
            [[NSString stringWithFormat:@"SpringBoard hakios_card_shadow %lux%lu surface=%u\n",
                (unsigned long)tile.side, (unsigned long)tile.side, tile.identifier]
                writeToFile:@"/private/var/idroid/card.log" atomically:YES encoding:NSUTF8StringEncoding error:nil];
        });
    }
}

static void updateOutlines(UIView *view)
{
    if (!NSThread.isMainThread) return;
    static char key;
    static HKCardOutline *cached;
    static char imageKey;
    static UIBezierPath *empty;
    if (!empty) empty = [UIBezierPath bezierPath];
    const CACornerMask all = kCALayerMinXMinYCorner | kCALayerMaxXMinYCorner |
                             kCALayerMinXMaxYCorner | kCALayerMaxXMaxYCorner;
    for (CALayer *layer in view.layer.sublayers) {
        HKCardOutline *previous = objc_getAssociatedObject(layer, &key);
        CALayer *image = objc_getAssociatedObject(layer, &imageKey);
        CGPathRef path = layer.shadowPath;
        if (image && path && CGPathIsEmpty(path)) path = previous.path.CGPath;
        if (path && (!previous || (path != previous.path.CGPath &&
            !CGPathEqualToPath(path, previous.path.CGPath)))) {
            if (image) {
                [image removeFromSuperlayer];
                objc_setAssociatedObject(layer, &imageKey, nil, OBJC_ASSOCIATION_RETAIN_NONATOMIC);
            }
            if (previous) objc_setAssociatedObject(layer, &key, nil, OBJC_ASSOCIATION_RETAIN_NONATOMIC);
            continue;
        }
        CGRect bounds = layer.bounds;
        CGFloat radius = layer.cornerRadius;
        BOOL supported = layer.shadowOpacity > 0 && layer.shadowRadius > 0 && !layer.mask &&
            (layer.maskedCorners & all) == all &&
            !CGRectIsEmpty(bounds) && CGRectEqualToRect(bounds, view.bounds) && radius > 0;
        if (!supported && !previous) continue;
        HKShadowTile *tile = supported ? cardTile(view, layer) : nil;
        if (supported && previous && path && !image && !tile && CGRectEqualToRect(previous.bounds, bounds) &&
            previous.radius == radius) continue;
        HKCardOutline *outline = nil;
        if (supported) {
            if (!cached || cached.radius != radius || !CGRectEqualToRect(cached.bounds, bounds)) {
                cached = [HKCardOutline new];
                cached.bounds = bounds;
                cached.radius = radius;
                cached.path = [UIBezierPath bezierPathWithRoundedRect:bounds cornerRadius:radius];
            }
            outline = cached;
        }
        [CATransaction begin];
        [CATransaction setDisableActions:YES];
        if (tile) {
            if (!image) {
                image = [CALayer layer];
                objc_setAssociatedObject(layer, &imageKey, image, OBJC_ASSOCIATION_RETAIN_NONATOMIC);
            }
            placeShadow(layer, tile, image);
            watchCard(view, image, tile);
            layer.shadowPath = empty.CGPath;
        } else {
            if (image) {
                [image removeFromSuperlayer];
                objc_setAssociatedObject(layer, &imageKey, nil, OBJC_ASSOCIATION_RETAIN_NONATOMIC);
            }
            layer.shadowPath = outline.path.CGPath;
        }
        [CATransaction commit];
        objc_setAssociatedObject(layer, &key, outline, OBJC_ASSOCIATION_RETAIN_NONATOMIC);
        if (outline && layer.shadowPath) {
            static dispatch_once_t logged;
            dispatch_once(&logged, ^{
                dispatch_async(dispatch_get_global_queue(QOS_CLASS_UTILITY, 0), ^{
                    [[NSString stringWithFormat:@"SpringBoard switcher shadowPath %.0fx%.0f radius=%.1f\n",
                        bounds.size.width, bounds.size.height, radius]
                        writeToFile:@"/private/var/idroid/switcher.log" atomically:YES encoding:NSUTF8StringEncoding error:nil];
                });
            });
        }
    }
}

static void layoutShadow(UIView *view, SEL selector)
{
    layout(view, selector);
    updateOutlines(view);
}

static void roundShadow(UIView *view, SEL selector, CGFloat radius)
{
    corners(view, selector, radius);
    if (NSThread.isMainThread) [view setNeedsLayout];
}

static void refreshShadow(UIView *view, SEL selector)
{
    parameters(view, selector);
    if (NSThread.isMainThread) [view setNeedsLayout];
}

__attribute__((constructor)) static void installSwitcher(void)
{
    if (!getenv("HAKIOS_INTERACTIVE_METAL")) return;
    if (strcmp(getprogname(), "SpringBoard")) {
        if (strcmp(getprogname(), "MobileTimer") && strcmp(getprogname(), "Fitness") &&
            strcmp(getprogname(), "MobileCal")) return;
        [NSNotificationCenter.defaultCenter addObserverForName:UISceneDidActivateNotification object:nil
            queue:NSOperationQueue.mainQueue usingBlock:^(NSNotification *note) {
                if (![note.object isKindOfClass:UIWindowScene.class]) return;
                UIWindowScene *scene = note.object;
                refreshAfterSwitch(scene, nil);
            }];
        [NSNotificationCenter.defaultCenter addObserverForName:UIWindowDidBecomeKeyNotification object:nil
            queue:NSOperationQueue.mainQueue usingBlock:^(NSNotification *note) {
                if (![note.object isKindOfClass:UIWindow.class]) return;
                UIWindow *window = note.object;
                if (window.windowLevel == UIWindowLevelNormal && window.windowScene &&
                    window.windowScene.activationState == UISceneActivationStateForegroundActive)
                    refreshAfterSwitch(window.windowScene, nil);
            }];
        return;
    }
    Class page = objc_getClass("SBAppSwitcherPageView");
    SEL moving = @selector(willMoveToWindow:);
    Method changeWindow = class_getInstanceMethod(page, moving);
    if ([page isSubclassOfClass:UIView.class] && changeWindow) {
        movePage = (void *)method_getImplementation(changeWindow);
        if (!class_addMethod(page, moving, (IMP)movingPage, method_getTypeEncoding(changeWindow)))
            method_setImplementation(changeWindow, (IMP)movingPage);
    }
    unlink("/private/var/idroid/switcher.log");
    unlink("/private/var/idroid/card.log");
    unlink("/private/var/idroid/motion.log");
    unlink("/private/var/idroid/content.log");
    Class shadow = objc_getClass("SBAppSwitcherPageShadowView");
    if (![shadow isSubclassOfClass:UIView.class]) return;
    SEL selector = @selector(layoutSubviews);
    Method method = class_getInstanceMethod(shadow, selector);
    layout = (void *)method_getImplementation(method);
    if (!class_addMethod(shadow, selector, (IMP)layoutShadow, method_getTypeEncoding(method)))
        method_setImplementation(method, (IMP)layoutShadow);
    SEL radius = sel_registerName("_setContinuousCornerRadius:");
    Method round = class_getInstanceMethod(shadow, radius);
    if (round && round != class_getInstanceMethod(class_getSuperclass(shadow), radius) &&
        method_getNumberOfArguments(round) == 3 && method_getTypeEncoding(round)[0] == 'v') {
        char type[8] = {};
        method_getArgumentType(round, 2, type, sizeof(type));
        if (!strcmp(type, @encode(CGFloat)))
            corners = (void *)method_setImplementation(round, (IMP)roundShadow);
    }
    SEL update = sel_registerName("_updateShadowParameters");
    Method change = class_getInstanceMethod(shadow, update);
    if (change && change != class_getInstanceMethod(class_getSuperclass(shadow), update) &&
        method_getNumberOfArguments(change) == 2 && method_getTypeEncoding(change)[0] == 'v')
        parameters = (void *)method_setImplementation(change, (IMP)refreshShadow);
}
