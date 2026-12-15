#import <UIKit/UIKit.h>
#import <QuartzCore/QuartzCore.h>
#import <objc/runtime.h>
#include <errno.h>
#include <poll.h>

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

static BOOL publish(UIWindow *window, unsigned frame)
{
    CFRunLoopRunInMode(kCFRunLoopDefaultMode, 0.005, false);
    if (window.hidden || !window.rootViewController ||
        !CGSizeEqualToSize(window.bounds.size, viewport)) return NO;
    [window layoutIfNeeded];
    UIGraphicsBeginImageContextWithOptions(viewport, YES, 2);
    [window.layer renderInContext:UIGraphicsGetCurrentContext()];
    UIImage *image = UIGraphicsGetImageFromCurrentImageContext();
    UIGraphicsEndImageContext();
    NSString *path = [NSString stringWithFormat:@"/private/var/tmp/frame-%u.png", frame];
    if (![UIImagePNGRepresentation(image) writeToFile:path atomically:YES]) return NO;
    printf("UIKit frame %u OK\n", frame);
    fflush(stdout);
    return YES;
}

static int runWindow(UIWindow *window)
{
    struct pollfd input = {STDIN_FILENO, POLLIN, 0};
    setvbuf(stdin, NULL, _IONBF, 0);
    for (unsigned frame = 0; ; frame++) {
        @autoreleasepool {
            if (!publish(window, frame)) return 21;
        }
        for (;;) {
            int result = poll(&input, 1, 0);
            if (result > 0) break;
            if (result < 0 && errno != EINTR) return 22;
            @autoreleasepool {
                CFRunLoopRunInMode(kCFRunLoopDefaultMode, 0.03, true);
            }
        }
        @autoreleasepool {
            int x, y;
            if (scanf("%d %d", &x, &y) != 2) return feof(stdin) ? 0 : 23;
            CGPoint point = CGPointMake(x * 0.5, y * 0.5);
            if (!CGRectContainsPoint(window.bounds, point)) return 24;
            UIView *hit = [window hitTest:point withEvent:nil];
            while (hit && ![hit isKindOfClass:UIControl.class]) hit = hit.superview;
            UIControl *control = (UIControl *)hit;
            if (control.enabled) [control sendActionsForControlEvents:UIControlEventTouchUpInside];
        }
    }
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
