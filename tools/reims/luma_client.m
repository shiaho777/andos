#import "luma_xpc.h"
#include <notify.h>

static BOOL failFrame(uint64_t code)
{
    int token;
    if (notify_register_check("org.hakios.luma.ended", &token) == NOTIFY_STATUS_OK) {
        notify_set_state(token, code);
        notify_post("org.hakios.luma.ended");
        notify_cancel(token);
    }
    return NO;
}

static BOOL waitForReply(dispatch_semaphore_t semaphore)
{
    return dispatch_semaphore_wait(semaphore, dispatch_time(DISPATCH_TIME_NOW, 8 * NSEC_PER_SEC)) == 0;
}

static char queueKey;

@implementation LumaStream {
    NSXPCConnection *_connection;
    dispatch_semaphore_t _ended;
    MTLSharedEventListener *_listener;
    id<MTLTexture> _texture;
    id<MTLSharedEvent> _event;
    id<MTLBuffer> _star;
    uint32_t _scene;
    uint32_t _frames;
}

- (instancetype)initWithScene:(uint32_t)scene frames:(uint32_t)frames
{
    self = [super init];
    if (self) {
        _scene = scene;
        _frames = frames;
    }
    return self;
}

- (void)dealloc
{
    [_connection invalidate];
}

- (BOOL)prepare:(id<MTLTexture>)target
{
    id<MTLDevice> device = target.device;
    dispatch_semaphore_t ready = dispatch_semaphore_create(0);
    dispatch_semaphore_t ended = _ended = dispatch_semaphore_create(0);
    NSXPCConnection *connection = _connection = [(id<LumaMachService>)[NSXPCConnection alloc]
        initWithMachServiceName:LUMA_SERVICE options:0];
    connection.remoteObjectInterface = [NSXPCInterface interfaceWithProtocol:@protocol(LumaRenderer)];
    connection.interruptionHandler = ^{ dispatch_semaphore_signal(ended); };
    [connection resume];
    __block id<MTLTexture> texture;
    __block id<MTLSharedEvent> event;
    id<LumaRenderer> renderer = [connection remoteObjectProxyWithErrorHandler:^(NSError *error) {
        dispatch_semaphore_signal(ready);
    }];
    [renderer prepare:^(MTLSharedTextureHandle *handle, MTLSharedEventHandle *fence) {
        if (fence && [handle.label isEqualToString:@"Stillwater"] && handle.device.registryID == device.registryID) {
            texture = [device newSharedTextureWithHandle:handle];
            event = [device newSharedEventWithHandle:fence];
        }
        dispatch_semaphore_signal(ready);
    }];
    if (!waitForReply(ready)) return failFrame(1);
    if (texture.width != target.width || texture.height != target.height ||
        texture.storageMode != MTLStorageModePrivate || texture.pixelFormat != target.pixelFormat ||
        !event || event.signaledValue != 0) return failFrame(2);
    _texture = texture;
    _event = event;
    dispatch_queue_t queue = dispatch_queue_create("org.hakios.luma.listener", DISPATCH_QUEUE_SERIAL);
    dispatch_queue_set_specific(queue, &queueKey, &queueKey, NULL);
    _listener = [[MTLSharedEventListener alloc] initWithDispatchQueue:queue];
    _star = [device newBufferWithLength:256 * 24 options:MTLResourceStorageModeShared];
    if (!_star.contents) return failFrame(3);
    if (_listener.dispatchQueue != queue) return failFrame(4);
    uint32_t *pixels = _star.contents;
    for (int i = 0; i < 64 * 24; ++i) pixels[i] = 0xffffefaf;
    [renderer render:_scene frames:_frames];
    return YES;
}

- (BOOL)encodeFrame:(uint32_t)frame buffer:(id<MTLCommandBuffer>)buffer target:(id<MTLTexture>)target
{
    if (frame >= _frames || (frame == 0 && ![self prepare:target])) return NO;
    uint64_t value = 2 * frame + 1;
    uint32_t remaining = _frames - frame;
    dispatch_semaphore_t signaled = dispatch_semaphore_create(0);
    [_event notifyListener:_listener atValue:value block:^(id<MTLSharedEvent> source, uint64_t observed) {
        if (observed == value && dispatch_get_specific(&queueKey) == &queueKey)
            dispatch_semaphore_signal(signaled);
    }];
    if (!waitForReply(signaled) || _event.signaledValue != value) return failFrame(10 + frame);
    if (remaining == 1 && !waitForReply(_ended)) return failFrame(5);
    [buffer encodeWaitForEvent:_event value:value];
    NSUInteger x = lumaStarX(remaining);
    id<MTLBlitCommandEncoder> blit = [buffer blitCommandEncoder];
    if (!blit) return failFrame(6);
    for (int i = 0; i < 2; ++i) {
        [blit copyFromBuffer:_star sourceOffset:0 sourceBytesPerRow:256 sourceBytesPerImage:256 * 24
                  sourceSize:MTLSizeMake(i ? 8 : 24, i ? 24 : 8, 1) toTexture:_texture
            destinationSlice:0 destinationLevel:0 destinationOrigin:MTLOriginMake(x - (i ? 4 : 12), i ? 58 : 66, 0)];
    }
    MTLOrigin zero = MTLOriginMake(0, 0, 0);
    [blit copyFromTexture:_texture sourceSlice:0 sourceLevel:0 sourceOrigin:zero
               sourceSize:MTLSizeMake(_texture.width, _texture.height, 1)
                toTexture:target destinationSlice:0 destinationLevel:0 destinationOrigin:zero];
    [blit endEncoding];
    [buffer encodeSignalEvent:_event value:value + 1];
    return YES;
}
@end
