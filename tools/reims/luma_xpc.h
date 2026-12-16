#import <Foundation/Foundation.h>
#import <Metal/Metal.h>

#define LUMA_SERVICE @"com.hakios.luma-renderer"

@protocol LumaRenderer
- (void)prepare:(void (^)(MTLSharedTextureHandle *, MTLSharedEventHandle *))reply;
- (void)render:(uint32_t)scene;
@end

@protocol LumaMachService
- (NSXPCListener *)initWithMachServiceName:(NSString *)name;
- (NSXPCConnection *)initWithMachServiceName:(NSString *)name options:(NSXPCConnectionOptions)options;
@end

BOOL copyLumaFrame(id<MTLDevice> device, uint32_t scene, id<MTLCommandBuffer> buffer, id<MTLTexture> target);
