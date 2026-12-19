#import "UIKitDisplay.h"
#import <QuartzCore/QuartzCore.h>
#import <objc/runtime.h>

static char clockKey;
static _Atomic(BOOL) enabled;
static NSHashTable *clocks;

@interface HakiOSClock : NSObject
@property(nonatomic, weak) CADisplayLink *link;
@property(nonatomic, weak) id receiver;
@property(nonatomic) SEL callback;
@property(nonatomic, strong) NSRunLoop *loop;
@property(nonatomic, strong) NSMutableSet<NSRunLoopMode> *modes;
@property(nonatomic, strong) NSTimer *timer;
@property(nonatomic) CFTimeInterval last;
@property(nonatomic) CFTimeInterval next;
@property(nonatomic) BOOL invalid;
- (void)schedule;
@end

@implementation HakiOSClock
- (void)schedule
{
    [self.timer invalidate];
    self.timer = nil;
    if (!self.modes.count || !self.loop || self.invalid) return;
    CADisplayLink *link = self.link;
    if (!link) return;
    self.next = 0;
    NSTimer *timer = [NSTimer timerWithTimeInterval:1.0 / 60 repeats:YES block:^(__unused NSTimer *source) {
        HakiOSClock *clock = objc_getAssociatedObject(link, &clockKey);
        id receiver = clock.receiver;
        if (!enabled || !receiver || clock.invalid || link.paused) return;
        CFTimeInterval now = CACurrentMediaTime();
        if (now + 0.002 < clock.next) return;
        CAFrameRateRange range = link.preferredFrameRateRange;
        double fps = range.preferred > 0 ? range.preferred : link.preferredFramesPerSecond;
        if (fps <= 0) fps = range.maximum > 0 ? range.maximum : 60;
        fps = MIN(60, MAX(1, fps));
        clock.last = now;
        clock.next = now + 1 / fps;
        SEL callback = clock.callback;
        if (![receiver respondsToSelector:callback]) return;
        IMP implementation = [receiver methodForSelector:callback];
        ((void (*)(id, SEL, CADisplayLink *))implementation)(receiver, callback, link);
    }];
    self.timer = timer;
    for (NSRunLoopMode mode in self.modes) [self.loop addTimer:timer forMode:mode];
}
@end

@implementation CADisplayLink (HakiOSDisplay)
+ (CADisplayLink *)hakiosDisplayLinkWithTarget:(id)target selector:(SEL)selector
{
    CADisplayLink *link = [self hakiosDisplayLinkWithTarget:target selector:selector];
    if (!link || !target) return link;
    NSString *path = [NSBundle bundleForClass:[target class]].bundlePath;
    NSString *root = NSBundle.mainBundle.bundlePath;
    if (![path isEqual:root] && ![path hasPrefix:[root stringByAppendingString:@"/"]]) return link;
    HakiOSClock *clock = [HakiOSClock new];
    clock.link = link;
    clock.receiver = target;
    clock.callback = selector;
    clock.modes = [NSMutableSet set];
    objc_setAssociatedObject(link, &clockKey, clock, OBJC_ASSOCIATION_RETAIN_NONATOMIC);
    @synchronized (clocks) { [clocks addObject:clock]; }
    return link;
}
- (void)hakiosAddToRunLoop:(NSRunLoop *)loop forMode:(NSRunLoopMode)mode
{
    HakiOSClock *clock = objc_getAssociatedObject(self, &clockKey);
    if (!clock) {
        [self hakiosAddToRunLoop:loop forMode:mode];
        return;
    }
    if (clock.invalid || (clock.loop && clock.loop != loop) || [clock.modes containsObject:mode]) return;
    clock.loop = loop;
    [clock.modes addObject:mode];
    [clock schedule];
}
- (void)hakiosRemoveFromRunLoop:(NSRunLoop *)loop forMode:(NSRunLoopMode)mode
{
    HakiOSClock *clock = objc_getAssociatedObject(self, &clockKey);
    if (!clock) {
        [self hakiosRemoveFromRunLoop:loop forMode:mode];
        return;
    }
    if (clock.loop != loop || ![clock.modes containsObject:mode]) return;
    [clock.modes removeObject:mode];
    if (!clock.modes.count) clock.loop = nil;
    [clock schedule];
}
- (void)hakiosInvalidate
{
    HakiOSClock *clock = objc_getAssociatedObject(self, &clockKey);
    if (clock) {
        clock.invalid = YES;
        [clock.timer invalidate];
        clock.timer = nil;
        clock.loop = nil;
        [clock.modes removeAllObjects];
        clock.receiver = nil;
    }
    [self hakiosInvalidate];
}
- (CFTimeInterval)hakiosTimestamp
{
    HakiOSClock *clock = objc_getAssociatedObject(self, &clockKey);
    return clock ? clock.last : [self hakiosTimestamp];
}
- (CFTimeInterval)hakiosTargetTimestamp
{
    HakiOSClock *clock = objc_getAssociatedObject(self, &clockKey);
    return clock ? clock.next : [self hakiosTargetTimestamp];
}
- (CFTimeInterval)hakiosDuration
{
    return objc_getAssociatedObject(self, &clockKey) ? 1.0 / 60 : [self hakiosDuration];
}
@end

static void exchange(SEL original, SEL replacement)
{
    Class cls = CADisplayLink.class;
    method_exchangeImplementations(class_getInstanceMethod(cls, original), class_getInstanceMethod(cls, replacement));
}

void HakiOSInstallDisplay(void)
{
    clocks = [NSHashTable weakObjectsHashTable];
    Class cls = CADisplayLink.class;
    method_exchangeImplementations(class_getClassMethod(cls, @selector(displayLinkWithTarget:selector:)),
                                   class_getClassMethod(cls, @selector(hakiosDisplayLinkWithTarget:selector:)));
    exchange(@selector(addToRunLoop:forMode:), @selector(hakiosAddToRunLoop:forMode:));
    exchange(@selector(removeFromRunLoop:forMode:), @selector(hakiosRemoveFromRunLoop:forMode:));
    exchange(@selector(invalidate), @selector(hakiosInvalidate));
    exchange(@selector(timestamp), @selector(hakiosTimestamp));
    exchange(@selector(targetTimestamp), @selector(hakiosTargetTimestamp));
    exchange(@selector(duration), @selector(hakiosDuration));
}

void HakiOSDisplayActive(BOOL active)
{
    enabled = active;
}

BOOL HakiOSDisplayRunning(void)
{
    if (!enabled) return NO;
    @synchronized (clocks) {
        for (HakiOSClock *clock in clocks.allObjects) {
            if (clock.timer.valid && !clock.link.paused) return YES;
        }
    }
    return NO;
}
