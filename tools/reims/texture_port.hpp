#pragma once
#import <xpc/xpc.h>
#include <mach/mach.h>

extern "C" void xpc_dictionary_set_mach_send(xpc_object_t, const char *, mach_port_t);
extern "C" mach_port_t xpc_dictionary_copy_mach_send(xpc_object_t, const char *);

@interface HKTexturePort : NSObject
@property (readonly) mach_port_t right;
- (instancetype)initTakingRight:(mach_port_t)right;
@end

@implementation HKTexturePort
- (instancetype)initTakingRight:(mach_port_t)right
{
    self = [super init];
    if (!MACH_PORT_VALID(right)) return nil;
    if (self) _right = right;
    else mach_port_deallocate(mach_task_self(), right);
    return self;
}

- (void)dealloc
{
    if (MACH_PORT_VALID(_right)) mach_port_deallocate(mach_task_self(), _right);
}
@end

@interface HKSharedTextureHandle : MTLSharedTextureHandle
@property (readonly) HKTexturePort *token;
- (instancetype)initWithToken:(HKTexturePort *)token device:(id<MTLDevice>)device label:(NSString *)label;
@end

@implementation HKSharedTextureHandle {
    id<MTLDevice> _owner;
    NSString *_textureLabel;
}

- (instancetype)initWithToken:(HKTexturePort *)token device:(id<MTLDevice>)device label:(NSString *)label
{
    if (!token || !device) return nil;
    self = [super init];
    if (self) {
        _token = token;
        _owner = device;
        _textureLabel = [label copy];
    }
    return self;
}

- (id<MTLDevice>)device { return _owner; }
- (NSString *)label { return _textureLabel; }
+ (BOOL)supportsSecureCoding { return YES; }

- (instancetype)initWithMachPort:(mach_port_t)port
{
    if (!MACH_PORT_VALID(port) || mach_port_mod_refs(mach_task_self(), port, MACH_PORT_RIGHT_SEND, 1)) return nil;
    HKTexturePort *token = [[HKTexturePort alloc] initTakingRight:port];
    return [self initWithToken:token device:MTLCreateSystemDefaultDevice() label:nil];
}

- (mach_port_t)createMachPort
{
    mach_port_t port = _token.right;
    if (mach_port_mod_refs(mach_task_self(), port, MACH_PORT_RIGHT_SEND, 1)) return MACH_PORT_NULL;
    return port;
}

- (void)encodeWithCoder:(NSCoder *)coder
{
    if (![coder isKindOfClass:NSXPCCoder.class]) {
        [coder failWithError:[NSError errorWithDomain:NSCocoaErrorDomain code:NSCoderInvalidValueError userInfo:nil]];
        return;
    }
    xpc_object_t message = xpc_dictionary_create(nullptr, nullptr, 0);
    xpc_dictionary_set_mach_send(message, "texture", _token.right);
    xpc_dictionary_set_uint64(message, "device", _owner.registryID);
    [(NSXPCCoder *)coder encodeXPCObject:message forKey:@"resource"];
    [coder encodeObject:_textureLabel forKey:@"label"];
}

- (instancetype)initWithCoder:(NSCoder *)coder
{
    if (![coder isKindOfClass:NSXPCCoder.class]) return nil;
    xpc_object_t message = [(NSXPCCoder *)coder decodeXPCObjectOfType:XPC_TYPE_DICTIONARY forKey:@"resource"];
    id<MTLDevice> device = MTLCreateSystemDefaultDevice();
    if (!message || !device || xpc_dictionary_get_uint64(message, "device") != device.registryID) return nil;
    HKTexturePort *token = [[HKTexturePort alloc] initTakingRight:xpc_dictionary_copy_mach_send(message, "texture")];
    return [self initWithToken:token device:device label:[coder decodeObjectOfClass:NSString.class forKey:@"label"]];
}
@end
