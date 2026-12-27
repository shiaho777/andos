#import <Foundation/Foundation.h>
#import <IOKit/IOKitLib.h>
#import <IOSurface/IOSurfaceRef.h>
#import <Metal/Metal.h>
#import "../reims/pipeline_check.h"
#import <objc/runtime.h>
#include <spawn.h>
#include <sys/wait.h>
#include <unistd.h>

static BOOL finish(id<MTLCommandBuffer> command)
{
    [command commit];
    [command waitUntilCompleted];
    if (command.status == MTLCommandBufferStatusCompleted) return YES;
    fprintf(stderr, "command status=%lu error=%s\n", (unsigned long)command.status,
            command.error.description.UTF8String ?: "unknown");
    return NO;
}

static BOOL compute(id<MTLDevice> device, id<MTLCommandQueue> queue, id<MTLLibrary> library)
{
    NSError *error = nil;
    id<MTLFunction> function = [library newFunctionWithName:@"hakios_check"];
    if (!function) return NO;
    id<MTLComputePipelineState> state = [device newComputePipelineStateWithFunction:function error:&error];
    if (!state) {
        fprintf(stderr, "compute pipeline %s\n", error.description.UTF8String);
        return NO;
    }
    id<MTLBuffer> buffer = [device newBufferWithLength:257 * 4 options:MTLResourceStorageModeShared];
    uint32_t *values = buffer.contents;
    if (!values) return NO;
    for (unsigned i = 0; i <= 256; ++i) values[i] = 11 * i + 7;
    id<MTLCommandBuffer> command = [queue commandBuffer];
    id<MTLComputeCommandEncoder> encoder = [command computeCommandEncoder];
    [encoder setComputePipelineState:state];
    [encoder setBuffer:buffer offset:0 atIndex:0];
    [encoder dispatchThreadgroups:MTLSizeMake(8, 1, 1) threadsPerThreadgroup:MTLSizeMake(32, 1, 1)];
    [encoder endEncoding];
    MTLTextureDescriptor *desc = [MTLTextureDescriptor texture2DDescriptorWithPixelFormat:MTLPixelFormatRGBA8Unorm
                                                                                  width:64 height:4 mipmapped:NO];
    desc.storageMode = MTLStorageModeShared;
    id<MTLTexture> image = [device newTextureWithDescriptor:desc];
    if (!image) return NO;
    id<MTLBlitCommandEncoder> blit = [command blitCommandEncoder];
    [blit copyFromBuffer:buffer sourceOffset:0 sourceBytesPerRow:256 sourceBytesPerImage:1024
              sourceSize:MTLSizeMake(64, 4, 1) toTexture:image destinationSlice:0 destinationLevel:0
       destinationOrigin:MTLOriginMake(0, 0, 0)];
    [blit endEncoding];
    if (!finish(command)) return NO;
    uint32_t pixels[256] = {};
    [image getBytes:pixels bytesPerRow:256 fromRegion:MTLRegionMake2D(0, 0, 64, 4) mipmapLevel:0];
    for (unsigned i = 0; i < 256; ++i) {
        uint32_t expected = ((11 * i + 7) ^ (i * 0x9e3779b9u)) + 0x484b4750u;
        if (values[i] != expected || pixels[i] != expected) {
            fprintf(stderr, "compute[%u] expected=%x buffer=%x pixel=%x\n", i, expected, values[i], pixels[i]);
            return NO;
        }
    }
    return values[256] == 11 * 256 + 7;
}

static id<MTLTexture> texture(id<MTLDevice> device, IOSurfaceRef surface)
{
    MTLTextureDescriptor *desc = [MTLTextureDescriptor texture2DDescriptorWithPixelFormat:MTLPixelFormatBGRA8Unorm
                                                                                  width:64 height:16 mipmapped:NO];
    desc.storageMode = MTLStorageModeShared;
    desc.usage = MTLTextureUsageRenderTarget | MTLTextureUsageShaderRead;
    return surface ? [device newTextureWithDescriptor:desc iosurface:surface plane:0] :
                     [device newTextureWithDescriptor:desc];
}

static BOOL verify(id<MTLTexture> target)
{
    uint32_t pixels[1024] = {};
    [target getBytes:pixels bytesPerRow:256 fromRegion:MTLRegionMake2D(0, 0, 64, 16) mipmapLevel:0];
    for (int i = 0; i < 1024; ++i) {
        uint32_t expected = i % 64 < 32 ? 0xffff0000 : 0xff00ff00;
        if (pixels[i] != expected) {
            fprintf(stderr, "pixel[%d] expected=%x got=%x\n", i, expected, pixels[i]);
            return NO;
        }
    }
    return YES;
}

static BOOL draw(id<MTLDevice> device, id<MTLCommandQueue> queue, id<MTLLibrary> library, id<MTLTexture> target)
{
    if (!target) return NO;
    MTLRenderPipelineDescriptor *desc = [MTLRenderPipelineDescriptor new];
    desc.vertexFunction = [library newFunctionWithName:@"hakios_vertex"];
    desc.fragmentFunction = [library newFunctionWithName:@"hakios_fragment"];
    desc.colorAttachments[0].pixelFormat = target.pixelFormat;
    NSError *error = nil;
    id<MTLRenderPipelineState> state = [device newRenderPipelineStateWithDescriptor:desc error:&error];
    if (!state) {
        fprintf(stderr, "render pipeline %s\n", error.description.UTF8String);
        return NO;
    }
    MTLRenderPassDescriptor *pass = [MTLRenderPassDescriptor renderPassDescriptor];
    pass.colorAttachments[0].texture = target;
    pass.colorAttachments[0].loadAction = MTLLoadActionClear;
    pass.colorAttachments[0].storeAction = MTLStoreActionStore;
    id<MTLCommandBuffer> command = [queue commandBuffer];
    id<MTLRenderCommandEncoder> encoder = [command renderCommandEncoderWithDescriptor:pass];
    [encoder setRenderPipelineState:state];
    [encoder drawPrimitives:MTLPrimitiveTypeTriangle vertexStart:0 vertexCount:3];
    [encoder endEncoding];
    return finish(command);
}

static BOOL share(id<MTLDevice> device, id<MTLCommandQueue> queue, id<MTLLibrary> library, char *path, char **env)
{
    IOSurfaceRef surface = IOSurfaceCreate((__bridge CFDictionaryRef)@{
        (__bridge NSString *)kIOSurfaceWidth: @64, (__bridge NSString *)kIOSurfaceHeight: @16,
        (__bridge NSString *)kIOSurfaceBytesPerElement: @4, (__bridge NSString *)kIOSurfaceBytesPerRow: @512,
        (__bridge NSString *)kIOSurfacePixelFormat: @((uint32_t)'BGRA')
    });
    if (!surface) return NO;
    id<MTLTexture> target = texture(device, surface);
    BOOL ok = target.iosurface == surface && draw(device, queue, library, target);
    if (ok) {
        char number[16];
        snprintf(number, sizeof(number), "%u", IOSurfaceGetID(surface));
        char *args[] = {path, "reader", number, NULL};
        pid_t child;
        int status = 0;
        int err = posix_spawn(&child, path, NULL, NULL, args, env);
        ok = !err && waitpid(child, &status, 0) == child && WIFEXITED(status) && !WEXITSTATUS(status);
        if (!ok) fprintf(stderr, "reader spawn=%d status=%x\n", err, status);
    }
    CFRelease(surface);
    return ok;
}

static BOOL compositor(id<MTLDevice> device)
{
    NSError *error = nil;
    NSURL *url = [NSURL fileURLWithPath:@"/System/Library/Frameworks/QuartzCore.framework/default.metallib"];
    id<MTLLibrary> quartz = [device newLibraryWithURL:url error:&error];
    MTLRenderPipelineDescriptor *desc = [MTLRenderPipelineDescriptor new];
    desc.vertexFunction = [quartz newFunctionWithName:@"std_vert1_lph"];
    MTLVertexDescriptor *layout = [MTLVertexDescriptor vertexDescriptor];
    layout.attributes[0].format = MTLVertexFormatFloat4;
    layout.attributes[1].format = MTLVertexFormatFloat2;
    layout.attributes[1].offset = 16;
    layout.attributes[3].format = MTLVertexFormatHalf4;
    layout.attributes[3].offset = 24;
    layout.layouts[0].stride = 32;
    desc.vertexDescriptor = layout;
    desc.fragmentFunction = [quartz newFunctionWithName:@"inplace_copy_lph"];
    desc.colorAttachments[0].pixelFormat = MTLPixelFormatBGRA8Unorm;
    if (!desc.vertexFunction || !desc.fragmentFunction || ![device newRenderPipelineStateWithDescriptor:desc error:&error]) {
        fprintf(stderr, "QuartzCore inplace_copy_lph failed %s\n", error.description.UTF8String ?: "unavailable");
        return NO;
    }
    puts("metal16 QuartzCore inplace_copy_lph ready");
    return YES;
}

int main(int argc, char **argv, char **env)
{
    @autoreleasepool {
        setbuf(stdout, NULL);
        id<MTLDevice> device = MTLCreateSystemDefaultDevice();
        io_service_t service = IOServiceGetMatchingService(MACH_PORT_NULL, IOServiceMatching("IOAcceleratorES"));
        uint64_t registry = 0;
        if (service) {
            IORegistryEntryGetRegistryEntryID(service, &registry);
            IOObjectRelease(service);
        }
        printf("metal16 pid=%d class=%s registry=%llx device=%llx name=%s\n", getpid(),
               object_getClassName(device), registry, device.registryID, device.name.UTF8String ?: "-");
        if (!device || !registry || device.registryID != registry ||
            object_getClass(device) != NSClassFromString(@"RgfxMetalDevice")) return 1;
        if (argc == 3 && !strcmp(argv[1], "reader")) {
            IOSurfaceRef surface = IOSurfaceLookup((IOSurfaceID)strtoul(argv[2], NULL, 10));
            if (!surface) return 4;
            id<MTLTexture> target = texture(device, surface);
            BOOL ok = target.iosurface == surface && verify(target);
            CFRelease(surface);
            return ok ? 0 : 4;
        }
        int level = argc >= 2 ? atoi(argv[1]) : 0;
        if (level < 1 || level > 4) return 64;
        puts("metal16 PASS 1 discovery");
        if (level == 1) return 0;
        NSError *error = nil;
        NSURL *url = [NSURL fileURLWithPath:@"/usr/libexec/hakios-check.metallib"];
        id<MTLLibrary> library = [device newLibraryWithURL:url error:&error];
        id<MTLCommandQueue> queue = [device newCommandQueue];
        if (!library || !queue) {
            fprintf(stderr, "library/queue %s\n", error.description.UTF8String ?: "unavailable");
            return 2;
        }
        if (!compute(device, queue, library)) return 2;
        puts("metal16 PASS 2 compute + RGBA 256");
        if (level == 2) return 0;
        if (argc == 3 && !strcmp(argv[2], "interactive")) {
            MTLRenderPipelineDescriptor *empty = [MTLRenderPipelineDescriptor new];
            NSError *invalid = nil;
            if ([device newRenderPipelineStateWithDescriptor:empty error:&invalid] ||
                ![invalid.domain isEqualToString:@"RgfxMetalErrorDomain"] || invalid.code != 3) {
                fprintf(stderr, "metal16 missing local descriptor validation, update the desktop APK\n");
                return 3;
            }
            puts("metal16 empty render descriptor rejected locally");
        }
        id<MTLTexture> target = texture(device, NULL);
        if (!draw(device, queue, library, target) || !verify(target)) return 3;
        puts("metal16 PASS 3 BGRA 1024");
        if (level == 3) return 0;
        if (!share(device, queue, library, argv[0], env)) return 4;
        puts("metal16 PASS 4 IOSurface 1024");
        if (argc == 3 && !compositor(device)) return 5;
        if (argc == 3 && !strcmp(argv[2], "interactive") &&
            !checkLibrary((id<HKTestPipelineDevice>)device, @"PrivateFrameworks/ActivityRingsUI",
                          @"ARUIPrecompiledPipeline", 7, @"ARUIRingsEmptyState",
                          @"vertex_shader", @"fragment_emptycolor")) return 7;
        return 0;
    }
}
