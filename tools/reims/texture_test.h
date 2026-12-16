@protocol TextureReceiver
- (void)receiveTexture:(MTLSharedTextureHandle *)handle reply:(void (^)(BOOL))reply;
@end

@interface TextureService : NSObject <NSXPCListenerDelegate, TextureReceiver>
@property (atomic, strong) MTLSharedTextureHandle *received;
@end

@implementation TextureService
- (BOOL)listener:(NSXPCListener *)listener shouldAcceptNewConnection:(NSXPCConnection *)connection
{
    connection.exportedInterface = [NSXPCInterface interfaceWithProtocol:@protocol(TextureReceiver)];
    connection.exportedObject = self;
    [connection resume];
    return YES;
}

- (void)receiveTexture:(MTLSharedTextureHandle *)handle reply:(void (^)(BOOL))reply
{
    self.received = handle;
    reply(handle != nil);
}
@end

static MTLSharedTextureHandle *transferTexture(MTLSharedTextureHandle *handle)
{
    TextureService *service = [TextureService new];
    NSXPCListener *listener = [NSXPCListener anonymousListener];
    listener.delegate = service;
    [listener resume];
    NSXPCConnection *connection = [[NSXPCConnection alloc] initWithListenerEndpoint:listener.endpoint];
    connection.remoteObjectInterface = [NSXPCInterface interfaceWithProtocol:@protocol(TextureReceiver)];
    [connection resume];
    dispatch_semaphore_t ready = dispatch_semaphore_create(0);
    id<TextureReceiver> receiver = [connection remoteObjectProxyWithErrorHandler:^(NSError *error) {
        printf("reims: texture transfer failed %s\n", error.description.UTF8String);
        dispatch_semaphore_signal(ready);
    }];
    __block BOOL delivered = NO;
    [receiver receiveTexture:handle reply:^(BOOL success) {
        delivered = success;
        dispatch_semaphore_signal(ready);
    }];
    long timedOut = dispatch_semaphore_wait(ready, dispatch_time(DISPATCH_TIME_NOW, 10 * NSEC_PER_SEC));
    [connection invalidate];
    [listener invalidate];
    MTLSharedTextureHandle *received = service.received;
    if (timedOut || !delivered || received == handle || received.device != handle.device ||
        ![received.label isEqual:handle.label]) return nil;
    return received;
}
