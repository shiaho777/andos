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

- (void)render:(uint32_t)scene
{
    if (!_texture || scene > 2) _exit(3);
    NSURL *url = [NSURL fileURLWithPath:@"/redwood/bin/luma.metallib"];
    id<MTLLibrary> library = [_device newLibraryWithURL:url error:NULL];
    id<MTLRenderPipelineState> pipeline = lumaPipeline(library, _texture.pixelFormat);
    if (!pipeline) _exit(4);
    id<MTLCommandQueue> queue = [_device newCommandQueue];
    id<MTLCommandBuffer> buffer = [queue commandBuffer];
    if (!drawLuma(buffer, pipeline, _texture, scene)) _exit(5);
    [buffer encodeSignalEvent:_event value:1];
    [buffer commit];
    [buffer waitUntilCompleted];
    if (buffer.status != MTLCommandBufferStatusCompleted || _event.signaledValue != 1) _exit(6);
    fprintf(stderr, "reims: renderer completed pid=%d scene=%u signal=1\n", getpid(), scene);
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
