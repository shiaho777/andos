#include <unistd.h>
#import <UIKit/UIKit.h>
#import "DesktopMetal.h"
#import <objc/runtime.h>

static BOOL (*updateShadow)(id, SEL);
static UIImage *(*strikeImage)(UIImage *, SEL, id, double, CGSize, long, id);
static Class iconLabel;
static _Thread_local Class drawingLabel;
static id<MTLCommandQueue> queue;
static id<MTLRenderPipelineState> pipeline, legibility;
static id<MTLTexture> source, target;
static NSCache<NSArray *, UIImage *> *shadows;
static BOOL disabled;

typedef struct {
    CGFloat decode[2];
    BOOL hasDecode, interpolate, verified, rejected;
} MaskStyle;

static MaskStyle styles[256];

static void report(NSString *message)
{
    [message writeToFile:@"/private/var/idroid/icon-shadow.log" atomically:YES
                encoding:NSUTF8StringEncoding error:nil];
}

static BOOL prepare(void)
{
    NSError *error = nil;
    pipeline = desktopPipeline(@"hakios_icon_shadow", MTLPixelFormatR8Unorm, &error);
    id<MTLDevice> device = pipeline.device;
    if (!pipeline) {
        report([NSString stringWithFormat:@"pipeline unavailable %@\n", error]);
        return NO;
    }
    queue = [device newCommandQueue];
    shadows = [NSCache new];
    shadows.totalCostLimit = 2 * 1024 * 1024;
    shadows.countLimit = 32;
    return queue != nil;
}

static BOOL resizeMasks(size_t w, size_t h)
{
    if (source.width >= w && source.height >= h) return YES;
    size_t width = MAX(source.width, (w + 63) & ~(size_t)63);
    size_t height = MAX(source.height, (h + 31) & ~(size_t)31);
    MTLTextureDescriptor *texture = [MTLTextureDescriptor texture2DDescriptorWithPixelFormat:MTLPixelFormatR8Unorm
                                                                                      width:width height:height mipmapped:NO];
    texture.storageMode = MTLStorageModeShared;
    texture.usage = MTLTextureUsageShaderRead;
    id<MTLTexture> input = [queue.device newTextureWithDescriptor:texture];
    texture.usage = MTLTextureUsageRenderTarget;
    id<MTLTexture> output = [queue.device newTextureWithDescriptor:texture];
    if (!input || !output) return NO;
    source = input;
    target = output;
    return YES;
}

static NSData *pixels(CGImageRef mask, size_t w, size_t h)
{
    if (!mask || !CGImageIsMask(mask) || CGImageGetBitsPerPixel(mask) != 8 ||
        CGImageGetWidth(mask) != w || CGImageGetHeight(mask) != h) return nil;
    size_t stride = CGImageGetBytesPerRow(mask);
    if (stride < w || stride > 4096) return nil;
    CGDataProviderRef provider = CGImageGetDataProvider(mask);
    if (!provider) return nil;
    NSData *data = CFBridgingRelease(CGDataProviderCopyData(provider));
    return data.length >= (h - 1) * stride + w ? data : nil;
}

static NSData *drawMask(CGImageRef mask, size_t w, size_t h, uint32_t opacity)
{
    NSData *bytes = pixels(mask, w, h);
    if (!bytes) return nil;
    if (!queue && !prepare()) {
        disabled = YES;
        return nil;
    }
    if (opacity && !legibility) {
        legibility = desktopPipeline(@"hakios_legibility", MTLPixelFormatR8Unorm, NULL);
        if (!legibility) {
            styles[opacity].rejected = YES;
            return nil;
        }
    }
    if (!resizeMasks(w, h)) return nil;
    MTLRegion region = MTLRegionMake2D(0, 0, w, h);
    [source replaceRegion:region mipmapLevel:0 withBytes:bytes.bytes bytesPerRow:CGImageGetBytesPerRow(mask)];
    MTLRenderPassDescriptor *pass = [MTLRenderPassDescriptor renderPassDescriptor];
    pass.colorAttachments[0].texture = target;
    pass.colorAttachments[0].loadAction = MTLLoadActionDontCare;
    pass.colorAttachments[0].storeAction = MTLStoreActionStore;
    id<MTLCommandBuffer> command = [queue commandBuffer];
    id<MTLRenderCommandEncoder> encoder = [command renderCommandEncoderWithDescriptor:pass];
    if (!encoder) return nil;
    [encoder setRenderPipelineState:opacity ? legibility : pipeline];
    if (opacity) [encoder setFragmentBytes:&opacity length:sizeof(opacity) atIndex:0];
    [encoder setScissorRect:(MTLScissorRect){0, 0, w, h}];
    [encoder setFragmentTexture:source atIndex:0];
    [encoder drawPrimitives:MTLPrimitiveTypeTriangle vertexStart:0 vertexCount:3];
    [encoder endEncoding];
    [command commit];
    [command waitUntilCompleted];
    if (command.status != MTLCommandBufferStatusCompleted) {
        disabled = YES;
        report([NSString stringWithFormat:@"command failed %@\n", command.error]);
        return nil;
    }
    NSMutableData *result = [NSMutableData dataWithLength:w * h];
    [target getBytes:result.mutableBytes bytesPerRow:w fromRegion:region mipmapLevel:0];
    return result;
}

static BOOL compareMask(CGImageRef mask, NSData *rendered, size_t w, size_t h, MaskStyle *style)
{
    NSData *native = pixels(mask, w, h);
    if (!native) return NO;
    const uint8_t *expected = native.bytes, *actual = rendered.bytes;
    size_t ink = 0;
    size_t stride = CGImageGetBytesPerRow(mask);
    for (size_t y = 0; y < h; y++) {
        for (size_t x = 0; x < w; x++) {
            uint8_t value = actual[y * w + x];
            if (expected[y * stride + x] != value) return NO;
            if (value) ink++;
        }
    }
    if (!ink || ink == w * h) return NO;
    style->hasDecode = CGImageGetDecode(mask) != NULL;
    if (style->hasDecode) memcpy(style->decode, CGImageGetDecode(mask), sizeof(style->decode));
    style->interpolate = CGImageGetShouldInterpolate(mask);
    return YES;
}

static UIImage *render(UIImage *image, SEL selector, id settings, double strength, CGSize size, long type, id pool)
{
    if (!drawingLabel || disabled || type != 4 || !isfinite(strength) || strength <= 0 ||
        image.imageOrientation != UIImageOrientationUp || !CGSizeEqualToSize(size, image.size))
        return strikeImage(image, selector, settings, strength, size, type, pool);
    CGImageRef mask = image.CGImage;
    size_t w = mask ? CGImageGetWidth(mask) : 0, h = mask ? CGImageGetHeight(mask) : 0;
    SEL shadow = sel_registerName("shadowSettings");
    NSMethodSignature *sig = [settings methodSignatureForSelector:shadow];
    BOOL interactive = getenv("HAKIOS_INTERACTIVE_METAL") != NULL;
    if (!w || !h || w > (interactive ? 1125 : 512) || h > (interactive ? 512 : 256) ||
        !sig || strcmp(sig.methodReturnType, "{?=dddq}"))
        return strikeImage(image, selector, settings, strength, size, type, pool);
    NSInvocation *call = [NSInvocation invocationWithMethodSignature:sig];
    call.selector = shadow;
    [call invokeWithTarget:settings];
    struct { double radius, opacity, size; long mode; } value;
    [call getReturnValue:&value];
    double amount = value.opacity * strength;
    if (!(amount > 0 && amount <= 1)) return strikeImage(image, selector, settings, strength, size, type, pool);
    BOOL icon = drawingLabel == iconLabel && fabs(amount - 0.3) <= 1e-7;
    uint32_t opacity = icon ? 0 : (uint32_t)lround(amount * 255);
    if (!icon && (!opacity || !interactive))
        return strikeImage(image, selector, settings, strength, size, type, pool);
    MaskStyle *style = &styles[opacity];
    if (style->rejected) return strikeImage(image, selector, settings, strength, size, type, pool);
    NSArray *key = @[image, @(opacity)];
    UIImage *cached = [shadows objectForKey:key];
    if (cached) return cached;
    NSData *data = drawMask(mask, w, h, opacity);
    if (!data) return strikeImage(image, selector, settings, strength, size, type, pool);
    UIImage *reference = nil;
    if (!style->verified) {
        reference = strikeImage(image, selector, settings, strength, size, type, pool);
        if (!compareMask(reference.CGImage, data, w, h, style)) {
            style->rejected = YES;
            if (icon) report(@"native mask mismatch\n");
            return reference;
        }
    }
    CGDataProviderRef provider = CGDataProviderCreateWithCFData((__bridge CFDataRef)data);
    CGImageRef output = provider ? CGImageMaskCreate(w, h, 8, 8, w, provider, style->hasDecode ? style->decode : NULL, style->interpolate) : NULL;
    UIImage *result = output ? [UIImage imageWithCGImage:output scale:image.scale orientation:UIImageOrientationUp] : nil;
    if (output) CGImageRelease(output);
    if (provider) CGDataProviderRelease(provider);
    if (!result) return reference ?: strikeImage(image, selector, settings, strength, size, type, pool);
    if (!style->verified) {
        style->verified = YES;
        if (icon) report([NSString stringWithFormat:@"SpringBoard pid=%d hakios_icon_shadow %zux%zu matched=%zu\n",
                getpid(), w, h, w * h]);
        else [[NSString stringWithFormat:@"SpringBoard hakios_legibility %zux%zu opacity=%u matched=%zu\n",
                w, h, opacity, w * h] writeToFile:@"/private/var/idroid/legibility.log" atomically:YES
                encoding:NSUTF8StringEncoding error:nil];
    }
    [shadows setObject:result forKey:key cost:w * h + CGImageGetBytesPerRow(mask) * h];
    return result;
}

static BOOL update(id view, SEL selector)
{
    Class previous = drawingLabel;
    drawingLabel = NSThread.isMainThread ? object_getClass(view) : Nil;
    BOOL changed = updateShadow(view, selector);
    drawingLabel = previous;
    return changed;
}

__attribute__((constructor)) static void install(void)
{
    if (strcmp(getprogname(), "SpringBoard")) return;
    unlink("/private/var/idroid/legibility.log");
    unlink("/private/var/idroid/calendar.log");
    unlink("/private/var/idroid/fitness.log");
    unlink("/private/var/idroid/stopwatch.log");
    unlink("/private/var/idroid/pages.log");
    unlink("/private/var/idroid/streets.log");
    unlink("/private/var/idroid/SpringBoard-forecast.log");
    unlink("/private/var/idroid/Weather-forecast.log");
    iconLabel = objc_getClass("SBIconLegibilityLabelView");
    Method change = class_getInstanceMethod(objc_getClass("SBUILegibilityView"), sel_registerName("_updateShadow"));
    Method strike = class_getInstanceMethod(objc_getClass("UIImage"),
        sel_registerName("sbui_strikeImageForLegibilitySettings:strength:size:type:pool:"));
    if (!iconLabel || !change || !strike) return;
    strikeImage = (void *)method_setImplementation(strike, (IMP)render);
    updateShadow = (void *)method_setImplementation(change, (IMP)update);
    report(@"waiting for icon shadow\n");
}
