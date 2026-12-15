#import "UIKitEditor.h"
#import <QuartzCore/QuartzCore.h>
#import <objc/runtime.h>
#include <errno.h>
#include <poll.h>
#include <fcntl.h>
#include <sys/mman.h>
#include <sys/stat.h>
#include <unistd.h>
#include "ScrollMotion.h"

extern void UIApplicationInstantiateSingleton(Class principal);
extern BOOL HakiOSSavePreferences(void);

static CGSize viewport;

@interface HakiOSScreen : UIScreen
@end

@implementation HakiOSScreen
- (CGRect)bounds { return (CGRect){CGPointZero, viewport}; }
- (CGRect)nativeBounds { return CGRectMake(0, 0, viewport.width * 2, viewport.height * 2); }
- (CGFloat)scale { return 2; }
- (CGFloat)nativeScale { return 2; }
@end

static BOOL configureScreen(void)
{
    const char *size = getenv("HAKIOS_VIEWPORT");
    int width, height;
    char extra;
    if (!size || sscanf(size, "%dx%d%c", &width, &height, &extra) != 2 ||
        width < 1 || width > 1024 || height < 1 || height > 1024) return NO;
    viewport = CGSizeMake(width, height);
    UIScreen *screen = UIScreen.mainScreen;
    if (CGRectIsEmpty(screen.bounds)) {
        if (object_getClass(screen) != UIScreen.class ||
            class_getInstanceSize(UIScreen.class) != class_getInstanceSize(HakiOSScreen.class)) return NO;
        object_setClass(screen, HakiOSScreen.class);
    }
    return CGSizeEqualToSize(screen.bounds.size, viewport);
}

typedef struct {
    uint32_t sequence;
    uint32_t magic;
    uint32_t width;
    uint32_t height;
    uint32_t stride;
    uint32_t revision;
    uint32_t session;
    uint32_t textLength;
    uint8_t pixels[];
} WindowBuffer;

static BOOL publish(UIWindow *window, CGContextRef context, WindowBuffer *buffer, uint32_t frame, HakiOSEditor *editor)
{
    CFRunLoopRunInMode(kCFRunLoopDefaultMode, 0.003, false);
    if (window.hidden || !window.rootViewController ||
        !CGSizeEqualToSize(window.bounds.size, viewport)) return NO;
    [window layoutIfNeeded];
    CGContextSaveGState(context);
    CGContextClearRect(context, window.bounds);
    UIGraphicsPushContext(context);
    [window.layer renderInContext:context];
    UIGraphicsPopContext();
    CGContextRestoreGState(context);
    CGContextFlush(context);
    size_t size = CGBitmapContextGetBytesPerRow(context) * CGBitmapContextGetHeight(context);
    const void *bytes = CGBitmapContextGetData(context);
    if (!frame || memcmp(buffer->pixels, bytes, size) != 0) {
        memcpy(buffer->pixels, bytes, size);
        buffer->revision++;
    }
    buffer->session = [editor publish:buffer->pixels + size length:&buffer->textLength];
    __atomic_store_n(&buffer->sequence, frame + 1, __ATOMIC_RELEASE);
    if (frame < 4) {
        printf("UIKit frame %u OK\n", frame);
        fflush(stdout);
    }
    return YES;
}

static ScrollRange scrollRange(UIScrollView *view, BOOL vertical)
{
    UIEdgeInsets inset = view.adjustedContentInset;
    double length = vertical ? view.bounds.size.height : view.bounds.size.width;
    double content = vertical ? view.contentSize.height : view.contentSize.width;
    double lower = vertical ? -inset.top : -inset.left;
    double upper = MAX(lower, content - length + (vertical ? inset.bottom : inset.right));
    BOOL always = vertical ? view.alwaysBounceVertical : view.alwaysBounceHorizontal;
    return (ScrollRange){lower, upper, length, view.bounces && (upper > lower || always)};
}

static UIScrollView *scrollTarget(UIWindow *window, CGPoint start, CGPoint point)
{
    BOOL vertical = fabs(point.y - start.y) >= fabs(point.x - start.x);
    for (UIView *hit = [window hitTest:start withEvent:nil]; hit; hit = hit.superview) {
        if (![hit isKindOfClass:UIScrollView.class]) continue;
        UIScrollView *view = (UIScrollView *)hit;
        if (!view.scrollEnabled) continue;
        ScrollRange range = scrollRange(view, vertical);
        if (range.maximum > range.minimum || range.elastic) return view;
    }
    return nil;
}

@interface HakiOSScroll : NSObject {
    __weak UIScrollView *_target;
    unsigned _identifier;
    CGPoint _initialOffset;
    ScrollAxis _x, _y;
    CFTimeInterval _last;
    BOOL _running;
}
@end

@implementation HakiOSScroll
- (BOOL)stop
{
    UIScrollView *view = _target;
    BOOL interrupted = _running;
    if (view && view.window) {
        CGPoint position = view.contentOffset;
        CGPoint clamped = CGPointMake(scrollLimit(scrollRange(view, NO), position.x),
                                      scrollLimit(scrollRange(view, YES), position.y));
        if (!CGPointEqualToPoint(position, clamped)) [view setContentOffset:clamped animated:NO];
    }
    _running = NO;
    _target = nil;
    _identifier = 0;
    return interrupted;
}

- (void)drag:(unsigned)identifier in:(UIWindow *)window from:(CGPoint)start to:(CGPoint)point
{
    if (_identifier != identifier) {
        _identifier = identifier;
        _target = scrollTarget(window, start, point);
        _initialOffset = _target.contentOffset;
    }
    UIScrollView *view = _target;
    if (!view.scrollEnabled || view.window != window) return;
    CGPoint before = [view convertPoint:start fromView:window];
    CGPoint after = [view convertPoint:point fromView:window];
    CGPoint position = CGPointMake(scrollDrag(scrollRange(view, NO), _initialOffset.x + before.x - after.x),
                                   scrollDrag(scrollRange(view, YES), _initialOffset.y + before.y - after.y));
    [view setContentOffset:position animated:NO];
}

- (void)releaseWithVelocity:(CGPoint)velocity
{
    UIScrollView *view = _target;
    if (!view.scrollEnabled || !view.window) return;
    CGPoint origin = [view convertPoint:CGPointZero fromView:view.window];
    CGPoint end = [view convertPoint:velocity fromView:view.window];
    ScrollRange horizontal = scrollRange(view, NO), vertical = scrollRange(view, YES);
    _x = scrollRelease(horizontal, view.contentOffset.x, origin.x - end.x);
    _y = scrollRelease(vertical, view.contentOffset.y, origin.y - end.y);
    _last = CACurrentMediaTime();
    _running = _x.velocity != 0 || _y.velocity != 0 ||
        _x.position != scrollLimit(horizontal, _x.position) || _y.position != scrollLimit(vertical, _y.position);
    if (!_running) _target = nil;
}

- (void)advance
{
    if (!_running) return;
    UIScrollView *view = _target;
    if (!view.scrollEnabled || !view.window) {
        [self stop];
        return;
    }
    CFTimeInterval now = CACurrentMediaTime();
    double seconds = MAX(0, now - _last);
    _last = now;
    double decay = scrollDecay(view.decelerationRate);
    BOOL horizontal = scrollAdvance(&_x, scrollRange(view, NO), seconds, decay);
    BOOL vertical = scrollAdvance(&_y, scrollRange(view, YES), seconds, decay);
    [view setContentOffset:CGPointMake(_x.position, _y.position) animated:NO];
    _running = horizontal || vertical;
    if (!_running) _target = nil;
}
@end

static int driveWindow(UIWindow *window, CGContextRef context, WindowBuffer *buffer)
{
    struct pollfd input = {STDIN_FILENO, POLLIN, 0};
    HakiOSEditor *editor = [HakiOSEditor new];
    HakiOSScroll *scroll = [HakiOSScroll new];
    BOOL suppressTap = NO;
    setvbuf(stdin, NULL, _IONBF, 0);
    for (unsigned frame = 0; ; frame++) {
        @autoreleasepool {
            if (!publish(window, context, buffer, frame, editor)) return 21;
        }
        for (;;) {
            int result = poll(&input, 1, 0);
            if (result > 0) break;
            if (result < 0 && errno != EINTR) return 22;
            @autoreleasepool {
                CFRunLoopRunInMode(kCFRunLoopDefaultMode, 0.008, true);
            }
        }
        @autoreleasepool {
            char line[4160];
            if (!fgets(line, sizeof(line), stdin)) return feof(stdin) ? 0 : 23;
            if (strcmp(line, "refresh\n") == 0) {
                [scroll advance];
                continue;
            }
            if (strcmp(line, "down\n") == 0) {
                suppressTap = [scroll stop];
                continue;
            }
            if (strcmp(line, "cancel\n") == 0) {
                [scroll releaseWithVelocity:CGPointZero];
                suppressTap = NO;
                continue;
            }
            if (strncmp(line, "edit ", 5) == 0 || strncmp(line, "done ", 5) == 0) {
                if (![editor handle:line]) return 23;
                continue;
            }
            int x, y, sx, sy, vx = 0, vy = 0;
            unsigned identifier;
            char extra;
            BOOL released = sscanf(line, "end %u %d %d %d %d %d %d %c",
                                   &identifier, &sx, &sy, &x, &y, &vx, &vy, &extra) == 7;
            if (released || sscanf(line, "drag %u %d %d %d %d %c", &identifier, &sx, &sy, &x, &y, &extra) == 5) {
                CGPoint start = CGPointMake(sx * 0.5, sy * 0.5);
                CGPoint point = CGPointMake(x * 0.5, y * 0.5);
                if (!identifier || !CGRectContainsPoint(window.bounds, start) ||
                    !CGRectContainsPoint(window.bounds, point) ||
                    vx < -12000 || vx > 12000 || vy < -12000 || vy > 12000) return 24;
                suppressTap = NO;
                [scroll drag:identifier in:window from:start to:point];
                if (released) [scroll releaseWithVelocity:CGPointMake(vx * 0.5, vy * 0.5)];
                continue;
            }
            if (sscanf(line, "%d %d %c", &x, &y, &extra) != 2) return 23;
            if (suppressTap) {
                suppressTap = NO;
                continue;
            }
            CGPoint point = CGPointMake(x * 0.5, y * 0.5);
            if (!CGRectContainsPoint(window.bounds, point)) return 24;
            UIView *hit = [window hitTest:point withEvent:nil];
            for (UIView *view = hit; view; view = view.superview) {
                if ([view isKindOfClass:UITextField.class]) {
                    hit = view;
                    break;
                }
            }
            if ([hit isKindOfClass:UITextField.class]) {
                [editor focus:(UITextField *)hit];
                continue;
            }
            if (![editor focus:nil]) continue;
            while (hit && ![hit isKindOfClass:UIControl.class]) hit = hit.superview;
            UIControl *control = (UIControl *)hit;
            if (control.enabled) [control sendActionsForControlEvents:UIControlEventTouchUpInside];
        }
    }
}

static int runWindow(UIWindow *window)
{
    size_t width = viewport.width * 2, height = viewport.height * 2;
    size_t length = sizeof(WindowBuffer) + width * height * 4 + HakiOSEditCapacity;
    int fd = open("/private/var/tmp/window.rgba", O_RDWR);
    if (fd < 0) return 30;
    struct stat info;
    if (fstat(fd, &info) || info.st_size != (off_t)length) {
        close(fd);
        return 31;
    }
    WindowBuffer *buffer = mmap(NULL, length, PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0);
    close(fd);
    if (buffer == MAP_FAILED) return 32;
    buffer->magic = 0x484b5731;
    buffer->width = width;
    buffer->height = height;
    buffer->stride = width * 4;
    buffer->revision = 0;
    CGColorSpaceRef space = CGColorSpaceCreateWithName(kCGColorSpaceSRGB);
    CGContextRef context = CGBitmapContextCreate(NULL, width, height, 8, width * 4, space,
                                                kCGBitmapByteOrder32Big | kCGImageAlphaPremultipliedLast);
    CGColorSpaceRelease(space);
    int result = 33;
    if (context) {
        CGContextTranslateCTM(context, 0, height);
        CGContextScaleCTM(context, 2, -2);
        result = driveWindow(window, context, buffer);
        CGContextRelease(context);
    }
    printf("UIKit stream %u frames, %u changes\n", buffer->sequence, buffer->revision);
    munmap(buffer, length);
    return result;
}

static int HakiOSWindowMain(int argc, char **argv, NSString *principalName, NSString *delegateName)
{
    @autoreleasepool {
        if (!HakiOSSavePreferences()) {
            fputs("HakiOS preferences unavailable\n", stderr);
            return 34;
        }
        Class principal = principalName ? NSClassFromString(principalName) : UIApplication.class;
        Class handler = NSClassFromString(delegateName);
        if (argc != 2 || ![principal isSubclassOfClass:UIApplication.class] ||
            ![handler conformsToProtocol:@protocol(UIApplicationDelegate)] || !configureScreen()) return 25;
        UIApplicationInstantiateSingleton(principal);
        UIApplication *app = UIApplication.sharedApplication;
        id<UIApplicationDelegate> delegate = [handler new];
        app.delegate = delegate;
        if (!app || app.delegate != delegate || ![delegate respondsToSelector:@selector(window)]) return 26;
        if ([delegate respondsToSelector:@selector(application:willFinishLaunchingWithOptions:)] &&
            ![delegate application:app willFinishLaunchingWithOptions:nil]) return 27;
        if (![delegate respondsToSelector:@selector(application:didFinishLaunchingWithOptions:)] ||
            ![delegate application:app didFinishLaunchingWithOptions:nil]) return 28;
        UIWindow *window = delegate.window;
        if (!window || window.hidden || !window.rootViewController) return 29;
        window.frame = (CGRect){CGPointZero, viewport};
        if ([delegate respondsToSelector:@selector(applicationDidBecomeActive:)])
            [delegate applicationDidBecomeActive:app];
        printf("UIKit window %s %s OK %s\n", NSBundle.mainBundle.bundleIdentifier.UTF8String,
               getenv("HAKIOS_VIEWPORT"), argv[1]);
        int result = runWindow(window);
        if ([delegate respondsToSelector:@selector(applicationWillResignActive:)])
            [delegate applicationWillResignActive:app];
        if ([delegate respondsToSelector:@selector(applicationDidEnterBackground:)])
            [delegate applicationDidEnterBackground:app];
        if ([delegate respondsToSelector:@selector(applicationWillTerminate:)])
            [delegate applicationWillTerminate:app];
        app.delegate = nil;
        if (!HakiOSSavePreferences()) {
            fputs("HakiOS preferences unavailable\n", stderr);
            return 34;
        }
        printf("UIKit shutdown OK %s\n", argv[1]);
        return result;
    }
}

__attribute__((used, section("__DATA,__interpose")))
static const struct { void *window; void *system; } launch = { HakiOSWindowMain, UIApplicationMain };
