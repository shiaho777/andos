#import <Foundation/Foundation.h>
#import <Metal/Metal.h>
#import "luma_frames.h"

#define LUMA_SERVICE @"com.hakios.luma-renderer"

@protocol LumaRenderer
- (void)prepare:(void (^)(MTLSharedTextureHandle *, MTLSharedEventHandle *))reply;
- (void)render:(uint32_t)scene frames:(uint32_t)frames;
@end

@protocol LumaMachService
- (NSXPCListener *)initWithMachServiceName:(NSString *)name;
- (NSXPCConnection *)initWithMachServiceName:(NSString *)name options:(NSXPCConnectionOptions)options;
@end

@interface LumaStream : NSObject
- (instancetype)initWithScene:(uint32_t)scene frames:(uint32_t)frames;
- (BOOL)encodeFrame:(uint32_t)frame buffer:(id<MTLCommandBuffer>)buffer target:(id<MTLTexture>)target;
@end
