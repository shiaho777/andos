#import <UIKit/UIKit.h>
#import <QuartzCore/QuartzCore.h>
#import <objc/runtime.h>
#include <errno.h>
#include <poll.h>
#include <fcntl.h>
#include <sys/mman.h>
#include <sys/stat.h>
#include <unistd.h>

extern void UIApplicationInstantiateSingleton(Class principal);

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
    uint32_t reserved[2];
    uint8_t pixels[];
} WindowBuffer;

static BOOL publish(UIWindow *window, CGContextRef context, WindowBuffer *buffer, uint32_t frame)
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
    __atomic_store_n(&buffer->sequence, frame + 1, __ATOMIC_RELEASE);
    if (frame < 4) {
        printf("UIKit frame %u OK\n", frame);
        fflush(stdout);
    }
    return YES;
}

static UIScrollView *scrollTarget(UIWindow *window, CGPoint start, CGPoint point)
{
    BOOL vertical = fabs(point.y - start.y) >= fabs(point.x - start.x);
    for (UIView *hit = [window hitTest:start withEvent:nil]; hit; hit = hit.superview) {
        if (![hit isKindOfClass:UIScrollView.class]) continue;
        UIScrollView *view = (UIScrollView *)hit;
        if (!view.scrollEnabled) continue;
        UIEdgeInsets inset = view.adjustedContentInset;
        if (vertical ? view.contentSize.height + inset.top + inset.bottom > view.bounds.size.height
                     : view.contentSize.width + inset.left + inset.right > view.bounds.size.width) return view;
    }
    return nil;
}

static void scrollWindow(UIWindow *window, UIScrollView *view, CGPoint start, CGPoint point, CGPoint offset)
{
    if (!view.scrollEnabled || view.window != window) return;
    CGPoint before = [view convertPoint:start fromView:window];
    CGPoint after = [view convertPoint:point fromView:window];
    UIEdgeInsets inset = view.adjustedContentInset;
    CGFloat right = view.contentSize.width + inset.right - view.bounds.size.width;
    CGFloat bottom = view.contentSize.height + inset.bottom - view.bounds.size.height;
    offset.x = MAX(-inset.left, MIN(right, offset.x + before.x - after.x));
    offset.y = MAX(-inset.top, MIN(bottom, offset.y + before.y - after.y));
    [view setContentOffset:offset animated:NO];
}

static int driveWindow(UIWindow *window, CGContextRef context, WindowBuffer *buffer)
{
    struct pollfd input = {STDIN_FILENO, POLLIN, 0};
    __weak UIScrollView *target = nil;
    unsigned drag = 0;
    CGPoint initialOffset = CGPointZero;
    setvbuf(stdin, NULL, _IONBF, 0);
    for (unsigned frame = 0; ; frame++) {
        @autoreleasepool {
            if (!publish(window, context, buffer, frame)) return 21;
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
            char line[64];
            if (!fgets(line, sizeof(line), stdin)) return feof(stdin) ? 0 : 23;
            if (strcmp(line, "refresh\n") == 0) continue;
            int x, y, sx, sy;
            unsigned identifier;
            char extra;
            if (sscanf(line, "drag %u %d %d %d %d %c", &identifier, &sx, &sy, &x, &y, &extra) == 5) {
                CGPoint start = CGPointMake(sx * 0.5, sy * 0.5);
                CGPoint point = CGPointMake(x * 0.5, y * 0.5);
                if (!identifier || !CGRectContainsPoint(window.bounds, start) ||
                    !CGRectContainsPoint(window.bounds, point)) return 24;
                if (identifier != drag) {
                    drag = identifier;
                    target = scrollTarget(window, start, point);
                    initialOffset = target.contentOffset;
                }
                scrollWindow(window, target, start, point, initialOffset);
                continue;
            }
            if (sscanf(line, "%d %d %c", &x, &y, &extra) != 2) return 23;
            CGPoint point = CGPointMake(x * 0.5, y * 0.5);
            if (!CGRectContainsPoint(window.bounds, point)) return 24;
            UIView *hit = [window hitTest:point withEvent:nil];
            while (hit && ![hit isKindOfClass:UIControl.class]) hit = hit.superview;
            UIControl *control = (UIControl *)hit;
            if (control.enabled) [control sendActionsForControlEvents:UIControlEventTouchUpInside];
        }
    }
}

static int runWindow(UIWindow *window)
{
    size_t width = viewport.width * 2, height = viewport.height * 2;
    size_t length = sizeof(WindowBuffer) + width * height * 4;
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
        printf("UIKit shutdown OK %s\n", argv[1]);
        return result;
    }
}

__attribute__((used, section("__DATA,__interpose")))
static const struct { void *window; void *system; } launch = { HakiOSWindowMain, UIApplicationMain };
