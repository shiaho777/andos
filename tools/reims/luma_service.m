#import "luma_xpc.h"
#import "../android/fixtures/LumaScene.h"
#include <unistd.h>

@interface Renderer : NSObject <NSXPCListenerDelegate, LumaRenderer>
@end

@implementation Renderer {
    id<MTLDevice> _device;
    id<MTLTexture> _texture;
    id<MTLSharedEvent> _event;
    NSXPCConnection *_client;
}

- (BOOL)listener:(NSXPCListener *)listener shouldAcceptNewConnection:(NSXPCConnection *)connection
{
    if (_client) return NO;
    _client = connection;
    connection.exportedInterface = [NSXPCInterface interfaceWithProtocol:@protocol(LumaRenderer)];
    connection.exportedObject = self;
    connection.invalidationHandler = ^{ _exit(1); };
    [connection resume];
    return YES;
}

- (void)prepare:(void (^)(MTLSharedTextureHandle *, MTLSharedEventHandle *))reply
{
    fprintf(stderr, "reims: renderer pid=%d client=%d\n", getpid(), NSXPCConnection.currentConnection.processIdentifier);
    if (_device) _exit(1);
    _device = MTLCreateSystemDefaultDevice();
    MTLTextureDescriptor *desc = [MTLTextureDescriptor texture2DDescriptorWithPixelFormat:MTLPixelFormatBGRA8Unorm
                                                                                 width:670 height:730 mipmapped:NO];
    desc.storageMode = MTLStorageModePrivate;
    desc.usage = MTLTextureUsageRenderTarget | MTLTextureUsageShaderRead;
    _texture = [_device newSharedTextureWithDescriptor:desc];
    _texture.label = @"Stillwater";
    _event = [_device newSharedEvent];
    MTLSharedTextureHandle *texture = [_texture newSharedTextureHandle];
    MTLSharedEventHandle *event = [_event newSharedEventHandle];
    if (!texture || !event || _event.signaledValue != 0) _exit(2);
    reply(texture, event);
}

- (void)render:(uint32_t)scene frames:(uint32_t)frames
{
    if (!_texture || scene > 2 || !frames || frames > LumaFrames) _exit(3);
    NSURL *url = [NSURL fileURLWithPath:@"/redwood/bin/luma.metallib"];
    id<MTLLibrary> library = [_device newLibraryWithURL:url error:NULL];
    id<MTLRenderPipelineState> pipeline = lumaPipeline(library, _texture.pixelFormat);
    if (!pipeline) _exit(4);
    id<MTLCommandQueue> queue = [_device newCommandQueue];
    id<MTLBuffer> previous = [_device newBufferWithLength:256 * 24 options:MTLResourceStorageModeShared];
    if (!previous.contents) _exit(5);
    for (uint32_t frame = 0; frame < frames; ++frame) {
        uint32_t remaining = frames - frame;
        uint32_t current = lumaScene(scene, remaining);
        uint32_t signal = 2 * frame + 1;
        id<MTLCommandBuffer> buffer = [queue commandBuffer];
        if (frame) {
            memset(previous.contents, 0, previous.length);
            [buffer encodeWaitForEvent:_event value:signal - 1];
            id<MTLBlitCommandEncoder> blit = [buffer blitCommandEncoder];
            if (!blit) _exit(6);
            [blit copyFromTexture:_texture sourceSlice:0 sourceLevel:0
                     sourceOrigin:MTLOriginMake(lumaStarX(remaining + 1) - 12, 58, 0)
                       sourceSize:MTLSizeMake(24, 24, 1) toBuffer:previous destinationOffset:0
           destinationBytesPerRow:256 destinationBytesPerImage:256 * 24];
            [blit endEncoding];
        }
        if (!drawLuma(buffer, pipeline, _texture, current)) _exit(7);
        [buffer encodeSignalEvent:_event value:signal];
        [buffer commit];
        [buffer waitUntilCompleted];
        if (buffer.status != MTLCommandBufferStatusCompleted || _event.signaledValue < signal) _exit(8);
        if (frame) {
            const uint32_t *pixels = previous.contents;
            for (int y = 0; y < 24; ++y) {
                for (int x = 0; x < 24; ++x) {
                    BOOL expected = (x >= 8 && x < 16) || (y >= 8 && y < 16);
                    if ((pixels[64 * y + x] == 0xffffefaf) != expected) _exit(9);
                }
            }
        }
        fprintf(stderr, "reims: renderer completed pid=%d scene=%u signal=%u readback=%u\n",
                getpid(), current, signal, frame ? 576 : 0);
    }
    _exit(0);
}
@end

int main(void)
{
    @autoreleasepool {
        __attribute__((objc_precise_lifetime)) Renderer *renderer = [Renderer new];
        NSXPCListener *listener = [(id<LumaMachService>)[NSXPCListener alloc] initWithMachServiceName:LUMA_SERVICE];
        listener.delegate = renderer;
        [listener resume];
        [[NSRunLoop currentRunLoop] run];
        [listener invalidate];
        return 0;
    }
}
