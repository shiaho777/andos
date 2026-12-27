#import <Metal/Metal.h>
#import <CoreGraphics/CoreGraphics.h>

id<MTLTexture> desktopSnapshotTexture(id<MTLDevice> device, CGImageRef bitmap, id<MTLTexture> texture);

id<MTLRenderPipelineState> desktopPipeline(NSString *fragment, MTLPixelFormat format, NSError **error);

id<MTLCommandBuffer> desktopDraw(id<MTLCommandQueue> queue, id<MTLRenderPipelineState> pipeline,
                                 id<MTLTexture> target, const void *uniforms, NSUInteger length);

@class UIImage;
UIImage *desktopImage(id<MTLCommandQueue> queue, id<MTLRenderPipelineState> pipeline,
                      NSUInteger w, NSUInteger h, double scale, const void *bytes, NSUInteger length);

BOOL desktopSurface(id<MTLCommandQueue> queue, id<MTLRenderPipelineState> pipeline,
                    size_t w, size_t h, const void *bytes, NSUInteger length,
                    void (^finished)(id, uint32_t, NSError *));

BOOL desktopSampleSurface(id<MTLCommandQueue> queue, id<MTLRenderPipelineState> pipeline,
                    id<MTLTexture> source, size_t w, size_t h, const void *bytes, NSUInteger length,
                    void (^finished)(id, uint32_t, NSError *));
