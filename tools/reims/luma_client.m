#import "luma_xpc.h"

static BOOL waitForReply(dispatch_semaphore_t semaphore)
{
    return dispatch_semaphore_wait(semaphore, dispatch_time(DISPATCH_TIME_NOW, 8 * NSEC_PER_SEC)) == 0;
}

BOOL copyLumaFrame(id<MTLDevice> device, uint32_t scene, id<MTLCommandBuffer> buffer, id<MTLTexture> target)
{
    dispatch_semaphore_t ready = dispatch_semaphore_create(0);
    dispatch_semaphore_t ended = dispatch_semaphore_create(0);
    NSXPCConnection *connection = [(id<LumaMachService>)[NSXPCConnection alloc]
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
    BOOL ok = waitForReply(ready) && texture.width == target.width && texture.height == target.height &&
        texture.storageMode == MTLStorageModePrivate && texture.pixelFormat == target.pixelFormat &&
        event && event.signaledValue == 0;
    if (ok) {
        dispatch_semaphore_t signaled = dispatch_semaphore_create(0);
        MTLSharedEventListener *listener = [MTLSharedEventListener new];
        [event notifyListener:listener atValue:1 block:^(id<MTLSharedEvent> source, uint64_t value) {
            if (value == 1) dispatch_semaphore_signal(signaled);
        }];
        [renderer render:scene];
        ok = waitForReply(ended) && waitForReply(signaled) && event.signaledValue == 1;
    }
    [connection invalidate];
    if (!ok) return NO;
    [buffer encodeWaitForEvent:event value:1];
    id<MTLBuffer> star = [device newBufferWithLength:256 * 24 options:MTLResourceStorageModeShared];
    if (!star.contents) return NO;
    uint32_t *pixels = star.contents;
    for (int i = 0; i < 64 * 24; ++i) pixels[i] = 0xffffefaf;
    id<MTLBlitCommandEncoder> blit = [buffer blitCommandEncoder];
    if (!blit) return NO;
    for (int i = 0; i < 2; ++i) {
        [blit copyFromBuffer:star sourceOffset:0 sourceBytesPerRow:256 sourceBytesPerImage:256 * 24
                  sourceSize:MTLSizeMake(i ? 8 : 24, i ? 24 : 8, 1) toTexture:texture
            destinationSlice:0 destinationLevel:0 destinationOrigin:MTLOriginMake(i ? 52 : 44, i ? 58 : 66, 0)];
    }
    MTLOrigin zero = MTLOriginMake(0, 0, 0);
    [blit copyFromTexture:texture sourceSlice:0 sourceLevel:0 sourceOrigin:zero
               sourceSize:MTLSizeMake(texture.width, texture.height, 1)
                toTexture:target destinationSlice:0 destinationLevel:0 destinationOrigin:zero];
    [blit endEncoding];
    return YES;
}
