#import "DesktopMetal.h"
#import "Markers.h"
#import <objc/runtime.h>
#import <simd/simd.h>

static NSCache *markers;
static id<MTLCommandQueue> queue;
static id<MTLRenderPipelineState> pipeline;

UIImage *desktopMarker(UIColor *tint, CGSize size, CGFloat scale, CGFloat radius, CGFloat inset)
{
    CGFloat r, g, b, a;
    if (![tint getRed:&r green:&g blue:&b alpha:&a] || a != 1 ||
        !(scale > 0 && size.width * scale >= 8 && size.width * scale <= 256 &&
          size.height * scale >= 8 && size.height * scale <= 256)) return nil;
    NSUInteger w = lround(size.width * scale), h = lround(size.height * scale);
    NSArray *key = @[@(w), @(h), @(r), @(g), @(b), @(scale), @(radius), @(inset)];
    static dispatch_once_t once;
    dispatch_once(&once, ^{
        pipeline = desktopPipeline(!strcmp(getprogname(), "SpringBoard") ? @"hakios_page_indicator" : @"hakios_calendar", MTLPixelFormatBGRA8Unorm, NULL);
        queue = [pipeline.device newCommandQueue];
        markers = [NSCache new];
        markers.countLimit = 12;
        markers.totalCostLimit = 512 * 1024;
    });
    if (!queue) return nil;
    UIImage *image = [markers objectForKey:key];
    if (image) return image;
    vector_float4 values[] = {{r, g, b, 1}, {w * 0.5f, h * 0.5f, radius * scale, inset}};
    image = desktopImage(queue, pipeline, w, h, scale, values, sizeof(values));
    if (image) [markers setObject:image forKey:key cost:w * h * 4];
    return image;
}

static void (*didMove)(UIPageControl *, SEL);

static void preparePages(UIPageControl *control, SEL selector)
{
    didMove(control, selector);
    if (!control.window || control.preferredCurrentPageIndicatorImage) return;
    __weak UIPageControl *weakControl = control;
    dispatch_async(dispatch_get_main_queue(), ^{
        UIPageControl *pages = weakControl;
        UIImage *symbol = pages.preferredIndicatorImage;
        if (!pages.window || pages.preferredCurrentPageIndicatorImage ||
            (symbol && (!symbol.isSymbolImage || symbol.size.width > 11 || symbol.size.height > 10))) return;
        CGFloat scale = pages.window.screen.scale;
        dispatch_async(dispatch_get_global_queue(QOS_CLASS_USER_INITIATED, 0), ^{
            UIImage *dot = desktopMarker(UIColor.whiteColor, CGSizeMake(8, 8), scale, 0, scale * 0.75);
            if (!dot) return;
            dispatch_async(dispatch_get_main_queue(), ^{
                UIPageControl *target = weakControl;
                if (!target.window || target.preferredCurrentPageIndicatorImage ||
                    target.preferredIndicatorImage != symbol || target.window.screen.scale != scale) return;
                target.preferredCurrentPageIndicatorImage = [dot imageWithRenderingMode:UIImageRenderingModeAlwaysTemplate];
                [[NSString stringWithFormat:@"SpringBoard hakios_page_indicator %zux%zu\n",
                    CGImageGetWidth(dot.CGImage), CGImageGetHeight(dot.CGImage)]
                    writeToFile:@"/private/var/idroid/pages.log" atomically:YES encoding:NSUTF8StringEncoding error:nil];
            });
        });
    });
}

__attribute__((constructor)) static void installPageTransition(void)
{
    if (strcmp(getprogname(), "SpringBoard") || !getenv("HAKIOS_INTERACTIVE_METAL")) return;
    Class pages = objc_getClass("SBIconListPageControl");
    if (![pages isSubclassOfClass:UIPageControl.class]) return;
    SEL selector = @selector(didMoveToWindow);
    Method method = class_getInstanceMethod(pages, selector);
    if (!method) return;
    didMove = (void *)method_getImplementation(method);
    if (!class_addMethod(pages, selector, (IMP)preparePages, method_getTypeEncoding(method)))
        method_setImplementation(method, (IMP)preparePages);
}
