#import <Foundation/Foundation.h>
#import <IOKit/IOKitLib.h>
#import <Metal/Metal.h>
#import <objc/runtime.h>
#include <stdio.h>
#include <spawn.h>
#include <sys/wait.h>
#include <unistd.h>
#include "RgfxUserClientABI.hpp"

static BOOL finish(id<MTLCommandBuffer> command)
{
    [command commit];
    [command waitUntilCompleted];
    if (command.status == MTLCommandBufferStatusCompleted) return YES;
    printf("reims: command status=%lu error=%s\n", (unsigned long)command.status,
           command.error.description.UTF8String ?: "unknown");
    return NO;
}

static BOOL runChild(char *mode)
{
    char *args[] = {"/redwood/bin/reims-probe", mode, NULL};
    char *env[] = {"HOME=/var/root", NULL};
    pid_t child;
    int status = 0;
    int error = posix_spawn(&child, args[0], NULL, NULL, args, env);
    if (error || waitpid(child, &status, 0) != child || !WIFEXITED(status) || WEXITSTATUS(status)) {
        printf("reims: child %s failed spawn=%d status=%d\n", mode, error, status);
        return NO;
    }
    printf("reims: child %s exited\n", mode);
    return YES;
}

static BOOL checkQueue(id<MTLDevice> metal, id<MTLTexture> texture, const char *mode)
{
    __attribute__((objc_precise_lifetime)) id<MTLCommandQueue> queue = [metal newCommandQueue];
    if (!queue) return NO;
    printf("reims: queue created\n");
    __attribute__((objc_precise_lifetime)) id<MTLBuffer> buffer = [metal newBufferWithLength:16384 options:MTLResourceStorageModeShared];
    if (!buffer || !buffer.contents) return NO;
    uint32_t *values = buffer.contents;
    for (unsigned i = 0; i < 4096; i++) values[i] = 0x5a5a5a5au;
    printf("reims: shared buffer written\n");
    id<MTLCommandBuffer> command = [queue commandBuffer];
    id<MTLBlitCommandEncoder> blit = [command blitCommandEncoder];
    [blit fillBuffer:buffer range:NSMakeRange(0, 4096) value:0xa7];
    [blit endEncoding];
    if (!finish(command)) return NO;
    for (unsigned i = 0; i < 4096; i++)
        if (values[i] != (i < 1024 ? 0xa7a7a7a7u : 0x5a5a5a5au)) return NO;
    printf("reims: blit verified\n");
    if (!mode) {
        if (!runChild("abrupt") || !runChild("normal")) return NO;
        for (unsigned i = 0; i < 4096; i++)
            if (values[i] != (i < 1024 ? 0xa7a7a7a7u : 0x5a5a5a5au)) return NO;
        printf("reims: parent buffer preserved\n");
    }
    NSError *error = nil;
    NSURL *url = [NSURL fileURLWithPath:@"/redwood/lib/check.metallib"];
    id<MTLLibrary> library = [metal newLibraryWithURL:url error:&error];
    if (!library) {
        printf("reims: library failed %s\n", error.description.UTF8String ?: "unknown");
        return NO;
    }
    id<MTLFunction> function = [library newFunctionWithName:@"hakios_check"];
    if (!function) return NO;
    id<MTLComputePipelineState> kernel = [metal newComputePipelineStateWithFunction:function error:&error];
    if (!kernel) {
        printf("reims: compute pipeline failed %s\n", error.description.UTF8String ?: "unknown");
        return NO;
    }
    for (unsigned i = 0; i < 1024; i += 3) values[i] = 17u * i;
    command = [queue commandBuffer];
    id<MTLComputeCommandEncoder> compute = [command computeCommandEncoder];
    [compute setComputePipelineState:kernel];
    [compute setBuffer:buffer offset:0 atIndex:0];
    [compute dispatchThreadgroups:MTLSizeMake(32, 1, 1) threadsPerThreadgroup:MTLSizeMake(32, 1, 1)];
    [compute endEncoding];
    if (!finish(command)) return NO;
    for (unsigned i = 0; i < 1024; i++) {
        uint32_t source = i % 3 ? 0xa7a7a7a7u : 17u * i;
        uint32_t expected = (source ^ (i * 0x9e3779b9u)) + 0x484b4750u;
        if (values[i] != expected) {
            printf("reims: compute word %u expected %08x got %08x\n", i, expected, values[i]);
            return NO;
        }
    }
    printf("reims: 1024 compute results verified\n");
    MTLRenderPipelineDescriptor *pipeline = [MTLRenderPipelineDescriptor new];
    pipeline.vertexFunction = [library newFunctionWithName:@"hakios_vertex"];
    pipeline.fragmentFunction = [library newFunctionWithName:@"hakios_fragment"];
    pipeline.colorAttachments[0].pixelFormat = texture.pixelFormat;
    id<MTLRenderPipelineState> render = [metal newRenderPipelineStateWithDescriptor:pipeline error:&error];
    if (!render) {
        printf("reims: render pipeline failed %s\n", error.description.UTF8String ?: "unknown");
        return NO;
    }
    MTLRenderPassDescriptor *pass = [MTLRenderPassDescriptor renderPassDescriptor];
    pass.colorAttachments[0].texture = texture;
    pass.colorAttachments[0].loadAction = MTLLoadActionClear;
    pass.colorAttachments[0].storeAction = MTLStoreActionStore;
    command = [queue commandBuffer];
    id<MTLRenderCommandEncoder> draw = [command renderCommandEncoderWithDescriptor:pass];
    [draw setRenderPipelineState:render];
    [draw drawPrimitives:MTLPrimitiveTypeTriangle vertexStart:0 vertexCount:3];
    [draw endEncoding];
    blit = [command blitCommandEncoder];
    [blit copyFromTexture:texture sourceSlice:0 sourceLevel:0 sourceOrigin:MTLOriginMake(0, 0, 0)
               sourceSize:MTLSizeMake(64, 16, 1) toBuffer:buffer destinationOffset:4096
   destinationBytesPerRow:256 destinationBytesPerImage:4096];
    [blit endEncoding];
    if (!finish(command)) return NO;
    for (unsigned i = 1024; i < 4096; i++) {
        uint32_t expected = i >= 2048 ? 0x5a5a5a5au : (i % 64 < 32 ? 0xff0000ffu : 0xff00ff00u);
        if (values[i] != expected) {
            printf("reims: render word %u expected %08x got %08x\n", i, expected, values[i]);
            return NO;
        }
    }
    printf("reims: 1024 pixels and 2048 guard words verified\n");
    if (mode && !strcmp(mode, "abrupt")) _exit(0);
    return YES;
}

int main(int argc, char **argv)
{
    setvbuf(stdout, NULL, _IONBF, 0);
    @autoreleasepool {
        printf("reims: begin\n");
        if (NSClassFromString(@"RgfxMetalDevice")) return 2;
        id<MTLDevice> metal = MTLCreateSystemDefaultDevice();
        io_service_t service = IOServiceGetMatchingService(MACH_PORT_NULL, IOServiceMatching("IOAcceleratorES"));
        if (!service) {
            printf("reims: no IOAcceleratorES\n");
            return 3;
        }
        id plugin = CFBridgingRelease(IORegistryEntryCreateCFProperty(service, CFSTR("MetalPluginName"), NULL, 0));
        id principal = CFBridgingRelease(IORegistryEntryCreateCFProperty(service, CFSTR("MetalPluginClassName"), NULL, 0));
        id control = CFBridgingRelease(IORegistryEntryCreateCFProperty(service, CFSTR("HakiOSReimsControl"), NULL, 0));
        io_connect_t client = MACH_PORT_NULL;
        kern_return_t result = IOServiceOpen(service, mach_task_self(), 1, &client);
        printf("reims: plugin=%s IOGPU=0x%08x\n", plugin ? "present" : "absent", result);
        if (result == KERN_SUCCESS) IOServiceClose(client);
        NSBundle *bundle = [NSBundle bundleWithPath:@"/System/Library/Extensions/reims-graphics.bundle"];
        if (control) {
            printf("reims: device=%s name=%s\n", metal ? object_getClassName(metal) : "nil",
                   metal.name.UTF8String ?: "nil");
            uint64_t registryID = 0;
            if (![plugin isEqual:@"reims-graphics"] || ![principal isEqual:@"RgfxMetalDevice"] ||
                !bundle.loaded || !metal.name.length || result != KERN_SUCCESS ||
                object_getClass(metal) != NSClassFromString(@"RgfxMetalDevice") ||
                IORegistryEntryGetRegistryEntryID(service, &registryID) != KERN_SUCCESS ||
                !registryID || metal.registryID != registryID || MTLCreateSystemDefaultDevice() != metal) return 4;
            printf("reims: default=RgfxMetalDevice registry verified\n");
        } else {
            printf("reims: default=%s\n", metal ? object_getClassName(metal) : "nil");
            if (metal || plugin || principal || result != kIOReturnUnsupported || bundle.loaded) return 4;
            result = IOServiceOpen(service, mach_task_self(), kRgfxAccelUserClientType, &client);
            printf("reims: RGFX=0x%08x\n", result);
            if (result == KERN_SUCCESS) IOServiceClose(client);
            if (result != kIOReturnUnsupported) return 7;
            NSError *error = nil;
            if (![bundle loadAndReturnError:&error]) {
                printf("reims: load failed %s\n", error.description.UTF8String ?: "missing bundle");
                return 1;
            }
        }
        Class driver = bundle.principalClass;
        Class base = NSClassFromString(@"_MTLDevice");
        Class iogpu = NSClassFromString(@"IOGPUMetalDevice");
        SEL entry = NSSelectorFromString(@"initWithAcceleratorPort:");
        printf("reims: class=%s parent=%s\n", class_getName(driver), class_getName(class_getSuperclass(driver)));
        if (!driver || !base || !iogpu || driver != NSClassFromString(@"RgfxMetalDevice") ||
            ![driver isSubclassOfClass:base] || class_getSuperclass(driver) != iogpu ||
            ![driver instancesRespondToSelector:entry] || ![iogpu instancesRespondToSelector:entry]) {
            printf("reims: invalid driver hierarchy or entry point\n");
            return 2;
        }
        if (metal) {
            io_connect_t duplicate = MACH_PORT_NULL;
            result = IOServiceOpen(service, mach_task_self(), kRgfxAccelUserClientType, &duplicate);
            if (result == KERN_SUCCESS) IOServiceClose(duplicate);
            if (result != kIOReturnExclusiveAccess) {
                printf("reims: unexpected second RGFX open 0x%08x\n", result);
                return 7;
            }
            MTLTextureDescriptor *desc = [MTLTextureDescriptor texture2DDescriptorWithPixelFormat:MTLPixelFormatRGBA8Unorm
                                                                                           width:64 height:16 mipmapped:NO];
            desc.storageMode = MTLStorageModePrivate;
            desc.usage = MTLTextureUsageRenderTarget;
            MTLSizeAndAlign layout = [metal heapTextureSizeAndAlignWithDescriptor:desc];
            printf("reims: texture size=%lu alignment=%lu\n", (unsigned long)layout.size, (unsigned long)layout.align);
            if (layout.size < 64 * 16 * 4 || !layout.align || (layout.align & (layout.align - 1))) return 6;
            id<MTLTexture> texture = [metal newTextureWithDescriptor:desc];
            if (texture.width != 64 || texture.height != 16 || texture.pixelFormat != desc.pixelFormat) return 5;
            printf("reims: private texture 64x16 RGBA8\n");
            if (!checkQueue(metal, texture, argc == 2 ? argv[1] : NULL)) return 8;
            texture = nil;
        }
        IOObjectRelease(service);
        if (argc == 1) printf("reims: probe finished\n");
    }
    return 0;
}
