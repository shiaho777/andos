#import <IOSurface/IOSurfaceRef.h>
#import <TargetConditionals.h>
#if !TARGET_OS_OSX
#import <UIKit/UIKit.h>
#endif
#import "DesktopMetal.h"

id<MTLRenderPipelineState> desktopPipeline(NSString *fragment, MTLPixelFormat format, NSError **error)
{
    static id<MTLLibrary> library;
    static id<MTLFunction> vertex;
    static NSError *failure;
    static dispatch_once_t once;
    dispatch_once(&once, ^{
        id<MTLDevice> device = MTLCreateSystemDefaultDevice();
#if TARGET_OS_OSX
        NSURL *url = [NSBundle.mainBundle URLForResource:@"hakios-shadow" withExtension:@"metallib"];
#else
        NSURL *url = [NSURL fileURLWithPath:@"/usr/libexec/hakios-shadow.metallib"];
#endif
        NSError *loadError = nil;
        library = [device newLibraryWithURL:url error:&loadError];
        failure = loadError;
        vertex = [library newFunctionWithName:@"hakios_vertex"];
    });
    if (!vertex) {
        if (error) *error = failure;
        return nil;
    }
    MTLRenderPipelineDescriptor *desc = [MTLRenderPipelineDescriptor new];
    desc.vertexFunction = vertex;
    desc.fragmentFunction = [library newFunctionWithName:fragment];
    desc.colorAttachments[0].pixelFormat = format;
    if (!desc.fragmentFunction) return nil;
    return [library.device newRenderPipelineStateWithDescriptor:desc error:error];
}

static id<MTLCommandBuffer> sampledDraw(id<MTLCommandQueue> queue, id<MTLRenderPipelineState> pipeline,
                                 id<MTLTexture> target, id<MTLTexture> source, const void *uniforms, NSUInteger length)
{
    MTLRenderPassDescriptor *pass = [MTLRenderPassDescriptor renderPassDescriptor];
    pass.colorAttachments[0].texture = target;
    pass.colorAttachments[0].loadAction = MTLLoadActionDontCare;
    pass.colorAttachments[0].storeAction = MTLStoreActionStore;
    id<MTLCommandBuffer> command = [queue commandBuffer];
    id<MTLRenderCommandEncoder> encoder = [command renderCommandEncoderWithDescriptor:pass];
    if (!encoder) return nil;
    [encoder setRenderPipelineState:pipeline];
    if (source) [encoder setFragmentTexture:source atIndex:0];
    [encoder setFragmentBytes:uniforms length:length atIndex:0];
    [encoder drawPrimitives:MTLPrimitiveTypeTriangle vertexStart:0 vertexCount:3];
    [encoder endEncoding];
    return command;
}

id<MTLCommandBuffer> desktopDraw(id<MTLCommandQueue> queue, id<MTLRenderPipelineState> pipeline,
                                 id<MTLTexture> target, const void *uniforms, NSUInteger length)
{
    return sampledDraw(queue, pipeline, target, nil, uniforms, length);
}

id<MTLTexture> desktopSnapshotTexture(id<MTLDevice> device, CGImageRef bitmap, id<MTLTexture> texture)
{
    if (!bitmap) return nil;
    size_t width = CGImageGetWidth(bitmap), height = CGImageGetHeight(bitmap);
    if (!device || !width || !height || width > 1536 || height > 3072) return nil;
    if (texture && (texture.device != device || texture.width != width || texture.height != height ||
        texture.pixelFormat != MTLPixelFormatBGRA8Unorm || texture.storageMode != MTLStorageModeShared)) return nil;
    size_t stride = (width * 4 + 255) & ~(size_t)255;
    CGColorSpaceRef color = CGColorSpaceCreateWithName(kCGColorSpaceSRGB);
    CGContextRef context = CGBitmapContextCreate(NULL, width, height, 8, stride, color,
        kCGBitmapByteOrder32Little | kCGImageAlphaPremultipliedFirst);
    CGColorSpaceRelease(color);
    if (!context) return nil;
    CGContextSetBlendMode(context, kCGBlendModeCopy);
    CGContextDrawImage(context, CGRectMake(0, 0, width, height), bitmap);
    if (!texture) {
        MTLTextureDescriptor *descriptor = [MTLTextureDescriptor texture2DDescriptorWithPixelFormat:MTLPixelFormatBGRA8Unorm
                                                                                              width:width height:height mipmapped:NO];
        descriptor.storageMode = MTLStorageModeShared;
        descriptor.usage = MTLTextureUsageShaderRead;
        texture = [device newTextureWithDescriptor:descriptor];
    }
    [texture replaceRegion:MTLRegionMake2D(0, 0, width, height) mipmapLevel:0
                 withBytes:CGBitmapContextGetData(context) bytesPerRow:stride];
    CGContextRelease(context);
    return texture;
}

#if !TARGET_OS_OSX
UIImage *desktopImage(id<MTLCommandQueue> queue, id<MTLRenderPipelineState> pipeline,
                      NSUInteger w, NSUInteger h, double scale, const void *bytes, NSUInteger length)
{
    if (!queue || !pipeline || !w || !h || w > 2048 || h > 2048 || scale <= 0) return nil;
    MTLTextureDescriptor *desc = [MTLTextureDescriptor texture2DDescriptorWithPixelFormat:MTLPixelFormatBGRA8Unorm
                                                                                  width:w height:h mipmapped:NO];
    desc.storageMode = MTLStorageModeShared;
    desc.usage = MTLTextureUsageRenderTarget;
    id<MTLTexture> texture = [queue.device newTextureWithDescriptor:desc];
    if (!texture) return nil;
    id<MTLCommandBuffer> command = desktopDraw(queue, pipeline, texture, bytes, length);
    [command commit];
    [command waitUntilCompleted];
    if (command.status != MTLCommandBufferStatusCompleted) return nil;
    NSMutableData *data = [NSMutableData dataWithLength:4 * w * h];
    [texture getBytes:data.mutableBytes bytesPerRow:4 * w fromRegion:MTLRegionMake2D(0, 0, w, h) mipmapLevel:0];
    const uint8_t *pixels = data.bytes;
    if (pixels[3] || pixels[4 * ((h / 2) * w + w / 2) + 3] != 255) return nil;
    CGColorSpaceRef space = CGColorSpaceCreateWithName(kCGColorSpaceSRGB);
    CGDataProviderRef provider = CGDataProviderCreateWithCFData((__bridge CFDataRef)data);
    CGImageRef output = CGImageCreate(w, h, 8, 32, 4 * w, space,
        kCGBitmapByteOrder32Little | kCGImageAlphaPremultipliedFirst, provider, NULL, false, kCGRenderingIntentDefault);
    CGDataProviderRelease(provider);
    CGColorSpaceRelease(space);
    if (!output) return nil;
    UIImage *image = [UIImage imageWithCGImage:output scale:scale orientation:UIImageOrientationUp];
    CGImageRelease(output);
    return image;
}
#endif

BOOL desktopSampleSurface(id<MTLCommandQueue> queue, id<MTLRenderPipelineState> pipeline,
                    id<MTLTexture> source, size_t w, size_t h, const void *bytes, NSUInteger length,
                    void (^finished)(id, uint32_t, NSError *))
{
    if (!queue || !pipeline || !w || !h || w > 4096 || h > 4096 || !finished) return NO;
    size_t stride = (w * 4 + 255) & ~(size_t)255;
    IOSurfaceRef surface = IOSurfaceCreate((__bridge CFDictionaryRef)@{
        (__bridge NSString *)kIOSurfaceWidth: @(w), (__bridge NSString *)kIOSurfaceHeight: @(h),
        (__bridge NSString *)kIOSurfaceBytesPerElement: @4, (__bridge NSString *)kIOSurfaceBytesPerRow: @(stride),
        (__bridge NSString *)kIOSurfacePixelFormat: @((uint32_t)'BGRA')
    });
    if (!surface) return NO;
    id contents = CFBridgingRelease(surface);
    MTLTextureDescriptor *desc = [MTLTextureDescriptor texture2DDescriptorWithPixelFormat:MTLPixelFormatBGRA8Unorm
                                                                                 width:w height:h mipmapped:NO];
    desc.storageMode = MTLStorageModeShared;
    desc.usage = MTLTextureUsageRenderTarget | MTLTextureUsageShaderRead;
    id<MTLTexture> target = [queue.device newTextureWithDescriptor:desc iosurface:surface plane:0];
    if (!target || target.iosurface != surface) return NO;
    id<MTLCommandBuffer> command = sampledDraw(queue, pipeline, target, source, bytes, length);
    if (!command) return NO;
    uint32_t identifier = IOSurfaceGetID(surface);
    [command addCompletedHandler:^(id<MTLCommandBuffer> completed) {
        BOOL ok = completed.status == MTLCommandBufferStatusCompleted;
        NSError *error = completed.error;
        dispatch_async(dispatch_get_main_queue(), ^{
            finished(ok ? contents : nil, identifier, error);
        });
    }];
    [command commit];
    return YES;
}

BOOL desktopSurface(id<MTLCommandQueue> queue, id<MTLRenderPipelineState> pipeline,
                    size_t w, size_t h, const void *bytes, NSUInteger length,
                    void (^finished)(id, uint32_t, NSError *))
{
    return desktopSampleSurface(queue, pipeline, nil, w, h, bytes, length, finished);
}
