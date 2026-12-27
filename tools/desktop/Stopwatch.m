#import "DesktopMetal.h"
#import <UIKit/UIKit.h>
#import <QuartzCore/QuartzCore.h>
#import <objc/runtime.h>
#import <simd/simd.h>

@protocol HKHand
- (CGFloat)width;
- (CGFloat)angle;
- (UIColor *)color;
- (BOOL)hasTail;
- (NSUInteger)anchorStyle;
- (void)setAngle:(CGFloat)value;
@end

@interface HKHandTexture : NSObject
@property(nonatomic, strong) NSArray *geometry;
@property(nonatomic, strong) UIImage *image;
@property(nonatomic, strong) CALayer *layer;
@end

@implementation HKHandTexture
@end

static char handKey;
static void (*drawHand)(UIView *, SEL, CGRect);
static void (*setAngle)(UIView *, SEL, CGFloat);
static void (*invalidate)(UIView *, SEL);
static _Thread_local void *rotating;

static void rotate(CALayer *layer, CGFloat angle)
{
    [CATransaction begin];
    [CATransaction setDisableActions:YES];
    layer.affineTransform = CGAffineTransformMakeRotation(angle);
    [CATransaction commit];
}

static void turn(UIView<HKHand> *view, SEL command, CGFloat angle)
{
    HKHandTexture *texture = objc_getAssociatedObject(view, &handKey);
    if (!texture.layer || !isfinite(angle) || !NSThread.isMainThread) {
        setAngle(view, command, angle);
        return;
    }
    void *previous = rotating;
    rotating = (__bridge void *)view;
    setAngle(view, command, angle);
    rotating = previous;
    rotate(texture.layer, view.angle);
}

static void refresh(UIView *view, SEL command)
{
    if (rotating != (__bridge void *)view) invalidate(view, command);
}

static void build(UIView<HKHand> *view, HKHandTexture *texture, vector_float4 color, NSUInteger height,
                  CGFloat scale, CGFloat width, NSUInteger style)
{
    static dispatch_once_t once;
    static dispatch_queue_t worker;
    static id<MTLCommandQueue> queue;
    static id<MTLRenderPipelineState> pipeline;
    dispatch_once(&once, ^{
        worker = dispatch_queue_create("com.hakios.stopwatch", DISPATCH_QUEUE_SERIAL);
        dispatch_async(worker, ^{
            pipeline = desktopPipeline(@"hakios_stopwatch", MTLPixelFormatBGRA8Unorm, NULL);
            queue = [pipeline.device newCommandQueue];
        });
    });
    CGFloat radius = style == 2 ? round(width * 2) : round(width * 1.5);
    NSUInteger pixels = 2 * (ceil(radius) + 2);
    CGFloat tail = view.hasTail ? height * 0.1 : 0;
    __weak UIView *weak = view;
    dispatch_async(worker, ^{
        vector_float4 uniforms[] = {color, {pixels * .5f, height * .5f, width, tail},
            {radius, style == 2 ? width : 0, 0, 0}, {0, 0, 0, 1}};
        UIImage *image = desktopImage(queue, pipeline, pixels, height, scale, uniforms, sizeof(uniforms));
        if (!image) return;
        dispatch_async(dispatch_get_main_queue(), ^{
            UIView *target = weak;
            if (!target || objc_getAssociatedObject(target, &handKey) != texture) return;
            texture.image = image;
            [target setNeedsDisplay];
        });
    });
}

static BOOL installHand(UIView<HKHand> *view)
{
    CGFloat scale = view.contentScaleFactor;
    CGFloat width = view.width * scale;
    CGFloat height = view.bounds.size.width * scale;
    NSUInteger style = view.anchorStyle;
    CGFloat r, g, b, a;
    if (!(width >= 1 && width <= 16 && height >= 64 && height <= 1536 && scale > 0) ||
        !isfinite(view.angle) || (style != 1 && style != 2) ||
        view.bounds.size.width != view.bounds.size.height ||
        ![view.color getRed:&r green:&g blue:&b alpha:&a] || a != 1) return NO;
    NSArray *geometry = @[@(height), @(width), @(scale), @(style), @(view.hasTail), view.color];
    HKHandTexture *texture = objc_getAssociatedObject(view, &handKey);
    if (![texture.geometry isEqual:geometry]) {
        [texture.layer removeFromSuperlayer];
        texture = [HKHandTexture new];
        texture.geometry = geometry;
        objc_setAssociatedObject(view, &handKey, texture, OBJC_ASSOCIATION_RETAIN_NONATOMIC);
        build(view, texture, (vector_float4){r,g,b,1}, lround(height), scale, width, style);
    }
    if (!texture.image) return NO;
    if (!texture.layer) {
        CALayer *layer = [CALayer layer];
        layer.contents = (__bridge id)texture.image.CGImage;
        layer.contentsScale = scale;
        layer.bounds = (CGRect){CGPointZero, texture.image.size};
        layer.position = CGPointMake(CGRectGetMidX(view.bounds), CGRectGetMidY(view.bounds));
        [view.layer addSublayer:layer];
        texture.layer = layer;
        static dispatch_once_t logged;
        dispatch_once(&logged, ^{
            [[NSString stringWithFormat:@"MobileTimer hakios_stopwatch %zux%zu\n",
                CGImageGetWidth(texture.image.CGImage), CGImageGetHeight(texture.image.CGImage)]
                writeToFile:@"/private/var/idroid/stopwatch.log" atomically:YES encoding:NSUTF8StringEncoding error:nil];
        });
    }
    rotate(texture.layer, view.angle);
    return YES;
}

static void renderHand(UIView<HKHand> *view, SEL selector, CGRect rect)
{
    if (NSThread.isMainThread && installHand(view)) return;
    HKHandTexture *texture = objc_getAssociatedObject(view, &handKey);
    [texture.layer removeFromSuperlayer];
    texture.layer = nil;
    drawHand(view, selector, rect);
}

__attribute__((constructor)) static void installStopwatch(void)
{
    if (strcmp(getprogname(), "MobileTimer") || !getenv("HAKIOS_INTERACTIVE_METAL")) return;
    Class hand = objc_getClass("MTAAnalogStopwatchHandView");
    if (![hand isSubclassOfClass:UIView.class]) return;
    SEL selectors[] = {@selector(angle), @selector(width), @selector(anchorStyle), @selector(color), @selector(hasTail)};
    for (unsigned i = 0; i < sizeof(selectors)/sizeof(SEL); i++)
        if (![hand instancesRespondToSelector:selectors[i]]) return;
    Method draw = class_getInstanceMethod(hand, @selector(drawRect:));
    Method angle = class_getInstanceMethod(hand, @selector(setAngle:));
    if (!angle || !draw || draw == class_getInstanceMethod(class_getSuperclass(hand), @selector(drawRect:))) return;
    SEL update = @selector(setNeedsDisplay);
    Method display = class_getInstanceMethod(hand, update);
    invalidate = (void *)method_getImplementation(display);
    if (!class_addMethod(hand, update, (IMP)refresh, method_getTypeEncoding(display))) return;
    setAngle = (void *)method_setImplementation(angle, (IMP)turn);
    drawHand = (void *)method_setImplementation(draw, (IMP)renderHand);
}
