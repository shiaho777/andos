#import "UIKitEditor.h"
#import "UIKitLifecycle.h"
#import "UIKitControls.h"
#import "UIKitScroll.h"
#import "UIKitPointer.h"
#import "UIKitDisplay.h"
#import <QuartzCore/QuartzCore.h>
#import <objc/runtime.h>
#include <errno.h>
#include <poll.h>
#include <fcntl.h>
#include <sys/mman.h>
#include <sys/stat.h>
#include <unistd.h>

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
    uint32_t selectionStart;
    uint32_t selectionEnd;
    uint32_t firstRow;
    uint32_t rowCount;
    uint8_t pixels[];
} WindowBuffer;

static BOOL publish(HakiOSLifecycle *lifecycle, CGContextRef context, WindowBuffer *buffer, uint32_t frame,
                    HakiOSEditor *editor, BOOL exitRequested)
{
    CFRunLoopRunInMode(kCFRunLoopDefaultMode, 0.003, false);
    if (![lifecycle render:context]) return NO;
    CGContextFlush(context);
    size_t stride = CGBitmapContextGetBytesPerRow(context);
    size_t size = stride * CGBitmapContextGetHeight(context);
    const uint8_t *bytes = CGBitmapContextGetData(context);
    uint32_t first = 0, end = buffer->height;
    if (frame) {
        while (first < end && !memcmp(buffer->pixels + first * stride, bytes + first * stride, stride)) first++;
        while (end > first && !memcmp(buffer->pixels + (end - 1) * stride, bytes + (end - 1) * stride, stride)) end--;
    }
    buffer->rowCount = end - first;
    buffer->firstRow = end > first ? first : 0;
    if (end > first) {
        memcpy(buffer->pixels + first * stride, bytes + first * stride, (end - first) * stride);
        buffer->revision++;
    }
    buffer->session = [editor publish:buffer->pixels + size length:&buffer->textLength];
    NSRange selection = editor.selection;
    buffer->selectionStart = selection.location;
    buffer->selectionEnd = NSMaxRange(selection);
    if (HakiOSDisplayRunning()) buffer->textLength |= 1u << 25;
    if (exitRequested) buffer->textLength |= 1u << 31;
    __atomic_store_n(&buffer->sequence, frame + 1, __ATOMIC_RELEASE);
    if (frame < 4) {
        printf("UIKit frame %u OK\n", frame);
        fflush(stdout);
    }
    return YES;
}

static int driveWindow(HakiOSLifecycle *lifecycle, CGContextRef context, WindowBuffer *buffer)
{
    struct pollfd input = {STDIN_FILENO, POLLIN, 0};
    HakiOSEditor *editor = HakiOSEditor.sharedEditor;
    HakiOSScroll *scroll = [HakiOSScroll new];
    HakiOSControls *controls = [HakiOSControls new];
    HakiOSZoom *zoom = [HakiOSZoom new];
    HakiOSPointer *pointer = [HakiOSPointer new];
    __weak UIWindow *zoomWindow = nil;
    BOOL suppressTap = NO;
    BOOL exitRequested = NO;
    setvbuf(stdin, NULL, _IONBF, 0);
    for (unsigned frame = 0; ; frame++) {
        @autoreleasepool {
            if (lifecycle.active) {
                if (!publish(lifecycle, context, buffer, frame, editor, exitRequested)) return 21;
            } else {
                size_t size = (size_t)buffer->stride * buffer->height;
                memset(buffer->pixels + size, 0, HakiOSEditCapacity);
                buffer->session = 0;
                buffer->textLength = 0;
                buffer->firstRow = buffer->rowCount = 0;
                buffer->selectionStart = buffer->selectionEnd = 0;
                __atomic_store_n(&buffer->sequence, frame + 1, __ATOMIC_RELEASE);
            }
        }
        for (;;) {
            int result = poll(&input, 1, lifecycle.active ? 0 : -1);
            if (result > 0) break;
            if (result < 0 && errno != EINTR) return 22;
            if (!lifecycle.active) continue;
            @autoreleasepool {
                CFRunLoopRunInMode(kCFRunLoopDefaultMode, 0.008, true);
            }
        }
        @autoreleasepool {
            char line[4160];
            if (!fgets(line, sizeof(line), stdin)) {
                [pointer cancel];
                zoomWindow = nil;
                [zoom finish];
                [controls cancel];
                [scroll stop];
                [editor resign];
                return feof(stdin) ? 0 : 23;
            }
            if (strcmp(line, "background\n") == 0) {
                suppressTap = NO;
                [pointer cancel];
                zoomWindow = nil;
                [zoom finish];
                [controls cancel];
                [scroll stop];
                [editor resign];
                [lifecycle suspend];
                if (!HakiOSSavePreferences()) {
                    fputs("HakiOS preferences unavailable\n", stderr);
                    return 34;
                }
                continue;
            }
            if (strcmp(line, "foreground\n") == 0) {
                [lifecycle resume];
                continue;
            }
            if (!lifecycle.active || exitRequested) return 23;
            if (strcmp(line, "back\n") == 0) {
                [pointer cancel];
                zoomWindow = nil;
                [zoom finish];
                [controls cancel];
                [scroll stop];
                suppressTap = NO;
                if (buffer->session) [editor focus:nil];
                else exitRequested = ![lifecycle navigateBack];
                continue;
            }
            if (strcmp(line, "refresh\n") == 0) {
                [pointer advance];
                [scroll advance];
                continue;
            }
            if (strcmp(line, "down\n") == 0) {
                [pointer cancel];
                zoomWindow = nil;
                [zoom finish];
                [controls cancel];
                suppressTap = [scroll stop];
                continue;
            }
            if (strcmp(line, "cancel\n") == 0) {
                [pointer cancel];
                zoomWindow = nil;
                [zoom finish];
                [controls cancel];
                [scroll stop];
                suppressTap = NO;
                continue;
            }
            if (strncmp(line, "input ", 6) == 0 || strncmp(line, "edit ", 5) == 0 || strncmp(line, "done ", 5) == 0) {
                if (![editor handle:line]) return 23;
                continue;
            }
            UIWindow *window;
            int x, y, sx, sy, vx = 0, vy = 0;
            unsigned identifier, scale;
            char extra;
            if (sscanf(line, "press %d %d %c", &x, &y, &extra) == 2) {
                CGPoint point = CGPointMake(x * 0.5, y * 0.5);
                if (!CGRectContainsPoint(UIScreen.mainScreen.bounds, point)) return 24;
                [pointer cancel];
                zoomWindow = nil;
                [zoom finish];
                [controls cancel];
                suppressTap = [scroll stop];
                window = [lifecycle windowAt:point];
                if (window && !suppressTap) [pointer begin:[lifecycle convert:point toWindow:window] inWindow:window];
                continue;
            }
            if (sscanf(line, "motion %d %d %c", &x, &y, &extra) == 2) {
                CGPoint point = CGPointMake(x * 0.5, y * 0.5);
                if (!CGRectContainsPoint(UIScreen.mainScreen.bounds, point)) return 24;
                window = pointer.window;
                if (window && !window.hidden) [pointer move:[lifecycle convert:point toWindow:window] end:NO tap:YES];
                else [pointer cancel];
                continue;
            }
            if (sscanf(line, "lift %d %d %c", &x, &y, &extra) == 2) {
                CGPoint point = CGPointMake(x * 0.5, y * 0.5);
                if (!CGRectContainsPoint(UIScreen.mainScreen.bounds, point)) return 24;
                if (pointer.window) [pointer move:[lifecycle convert:point toWindow:pointer.window] end:YES tap:NO];
                else [pointer cancel];
                suppressTap = NO;
                continue;
            }
            BOOL zoomEnd = sscanf(line, "zoomend %u %d %d %d %d %u %c",
                                  &identifier, &sx, &sy, &x, &y, &scale, &extra) == 6;
            if (zoomEnd || sscanf(line, "zoom %u %d %d %d %d %u %c",
                                  &identifier, &sx, &sy, &x, &y, &scale, &extra) == 6) {
                CGPoint start = CGPointMake(sx * 0.5, sy * 0.5);
                CGPoint point = CGPointMake(x * 0.5, y * 0.5);
                if (!identifier || !scale || scale > 100000 || !CGRectContainsPoint(UIScreen.mainScreen.bounds, start) ||
                    !CGRectContainsPoint(UIScreen.mainScreen.bounds, point)) return 24;
                [scroll stop];
                [controls cancel];
                if (!zoomWindow) zoomWindow = [lifecycle windowAt:start];
                window = zoomWindow;
                if (window && !window.hidden) {
                    CGPoint center = [lifecycle convert:point toWindow:window];
                    if (![pointer pinch:center inWindow:window scale:scale / 1000.0 end:zoomEnd])
                        [zoom zoom:identifier in:window from:[lifecycle convert:start toWindow:window]
                             to:center scale:scale / 1000.0];
                } else {
                    [pointer cancel];
                    [zoom finish];
                }
                if (zoomEnd) {
                    [zoom finish];
                    zoomWindow = nil;
                }
                continue;
            }
            BOOL released = sscanf(line, "end %u %d %d %d %d %d %d %c",
                                   &identifier, &sx, &sy, &x, &y, &vx, &vy, &extra) == 7;
            if (released || sscanf(line, "drag %u %d %d %d %d %c", &identifier, &sx, &sy, &x, &y, &extra) == 5) {
                CGPoint start = CGPointMake(sx * 0.5, sy * 0.5);
                CGPoint point = CGPointMake(x * 0.5, y * 0.5);
                if (!identifier || !CGRectContainsPoint(UIScreen.mainScreen.bounds, start) ||
                    !CGRectContainsPoint(UIScreen.mainScreen.bounds, point) ||
                    vx < -12000 || vx > 12000 || vy < -12000 || vy > 12000) return 24;
                suppressTap = NO;
                window = pointer.window ?: [lifecycle windowAt:start];
                if (!window || window.hidden) {
                    [pointer cancel];
                    [controls cancel];
                    [scroll stop];
                    continue;
                }
                CGPoint velocity = CGPointMake(vx * 0.5, vy * 0.5);
                CGPoint origin = [lifecycle convert:CGPointZero toWindow:window];
                CGPoint end = [lifecycle convert:velocity toWindow:window];
                start = [lifecycle convert:start toWindow:window];
                point = [lifecycle convert:point toWindow:window];
                if ([pointer move:point end:released tap:NO]) {
                    [controls cancel];
                    [scroll stop];
                    continue;
                }
                if ([controls drag:identifier in:window from:start to:point end:released]) continue;
                [scroll drag:identifier in:window from:start to:point];
                if (released) [scroll releaseWithVelocity:CGPointMake(end.x - origin.x, end.y - origin.y)];
                continue;
            }
            if (sscanf(line, "%d %d %c", &x, &y, &extra) != 2) return 23;
            if (suppressTap) {
                suppressTap = NO;
                continue;
            }
            CGPoint point = CGPointMake(x * 0.5, y * 0.5);
            if (!CGRectContainsPoint(UIScreen.mainScreen.bounds, point)) return 24;
            window = pointer.window ?: [lifecycle windowAt:point];
            if (!window || window.hidden) {
                [pointer cancel];
                continue;
            }
            point = [lifecycle convert:point toWindow:window];
            UIView *hit = [window hitTest:point withEvent:nil];
            if ([pointer move:point end:YES tap:YES] || !hit || hit.window != window) continue;
            for (UIView *view = hit; view; view = view.superview) {
                if ([view isKindOfClass:UITextField.class] || [view isKindOfClass:UITextView.class]) {
                    hit = view;
                    break;
                }
            }
            if ([hit isKindOfClass:UITextField.class] || [hit isKindOfClass:UITextView.class]) {
                if ([editor focus:hit]) [editor placeCaret:point inWindow:window];
                continue;
            }
            if (![editor focus:nil]) continue;
            [controls tap:hit at:point];
        }
    }
}

static int runWindow(HakiOSLifecycle *lifecycle)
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
    buffer->magic = 0x484b5732;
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
        result = driveWindow(lifecycle, context, buffer);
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
        HakiOSLifecycle *lifecycle = [HakiOSLifecycle new];
        HakiOSInstallDisplay();
        [HakiOSPointer install];
        [HakiOSEditor sharedEditor];
        int launched = [lifecycle launch:app delegate:delegate];
        if (launched) return launched;
        printf("UIKit window %s %s OK %s\n", NSBundle.mainBundle.bundleIdentifier.UTF8String,
               getenv("HAKIOS_VIEWPORT"), argv[1]);
        int result = runWindow(lifecycle);
        [lifecycle terminate];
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
