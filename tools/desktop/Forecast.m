#import <UIKit/UIKit.h>
#import "DesktopMetal.h"
#import <simd/simd.h>

static id<MTLCommandQueue> queue;
static id<MTLRenderPipelineState> pipeline;

static void record(NSString *message)
{
    NSString *file = [NSString stringWithFormat:@"/private/var/idroid/%s-forecast.log", getprogname()];
    [message writeToFile:file atomically:YES encoding:NSUTF8StringEncoding error:nil];
}

static void prepareForecast(void)
{
    NSError *error = nil;
    pipeline = desktopPipeline(@"hakios_forecast", MTLPixelFormatBGRA8Unorm, &error);
    id<MTLDevice> device = pipeline.device;
    if (pipeline) queue = [device newCommandQueue];
    if (!queue) record([NSString stringWithFormat:@"forecast pipeline unavailable %@\n", error]);
}

static vector_float4 color(UIColor *value)
{
    CGFloat r = 0, g = 0, b = 0, a = 0;
    [value getRed:&r green:&g blue:&b alpha:&a];
    return (vector_float4){r, g, b, a};
}

static void render(CGSize size, CGFloat scale, vector_float4 top, vector_float4 bottom,
                   CGFloat y, CGFloat step, BOOL (^publish)(id))
{
    if (!queue) return;
    size_t w = ceil(size.width * scale), h = ceil(size.height * scale);
    vector_float4 uniforms[] = {top, bottom,
        {size.width / w, size.height / h, size.width, size.height}, {y, step, 0, 0}};
    if (!desktopSurface(queue, pipeline, w, h, uniforms, sizeof(uniforms), ^(id contents, uint32_t identifier, NSError *error) {
        if (!contents) record([NSString stringWithFormat:@"forecast command failed %@\n", error]);
        else if (publish(contents))
            record([NSString stringWithFormat:@"%s hakios_forecast %zux%zu surface=%u\n",
                    getprogname(), w, h, identifier]);
    })) record(@"forecast texture unavailable\n");
}

void drawForecast(CGSize size, CGFloat scale, UIColor *top, UIColor *bottom, CGFloat y, CGFloat step,
                  BOOL (^publish)(id))
{
    if (!(size.width > 0 && size.height > 0 && scale > 0 &&
          size.width * scale <= 4096 && size.height * scale <= 4096)) return;
    static dispatch_once_t once;
    static dispatch_queue_t worker;
    dispatch_once(&once, ^{
        worker = dispatch_queue_create("com.hakios.forecast", DISPATCH_QUEUE_SERIAL);
        dispatch_async(worker, ^{ @autoreleasepool { prepareForecast(); } });
    });
    vector_float4 start = color(top), end = color(bottom);
    dispatch_async(worker, ^{
        @autoreleasepool { render(size, scale, start, end, y, step, publish); }
    });
}
