#import <Foundation/Foundation.h>
#import <IOKit/IOKitLib.h>
#import <Metal/Metal.h>
#import <IOSurface/IOSurfaceRef.h>
#import <objc/runtime.h>
#include <mach/mach.h>
#include <stdio.h>
#include <spawn.h>
#include <sys/sysctl.h>
#include <sys/wait.h>
#include <time.h>
#include <unistd.h>
#include "RgfxUserClientABI.hpp"
#include "texture_test.h"
#include "../../xnu/files/bsd/sys/hakios.panel.h"

static BOOL finish(id<MTLCommandBuffer> command)
{
    [command commit];
    [command waitUntilCompleted];
    if (command.status == MTLCommandBufferStatusCompleted) return YES;
    printf("reims: command status=%lu error=%s\n", (unsigned long)command.status,
           command.error.description.UTF8String ?: "unknown");
    return NO;
}

#ifdef HK_TEST_PIPELINES
#include "rgb444_test.h"
#endif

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

@interface MTLSharedEventHandle (ReimsPort)
- (mach_port_t)eventPort;
@end

@protocol ReimsEventDevice <MTLDevice>
- (id<MTLSharedEvent>)newSharedEventWithMachPort:(mach_port_t)port;
@end

struct EventMessage {
    mach_msg_header_t header;
    mach_msg_body_t body;
    mach_msg_port_descriptor_t port;
};

static mach_port_t inheritedPort(unsigned index)
{
    mach_port_array_t ports = NULL;
    mach_msg_type_number_t count = 0;
    if (mach_ports_lookup(mach_task_self(), &ports, &count) != KERN_SUCCESS || !count) return MACH_PORT_NULL;
    mach_port_t port = index < count ? ports[index] : MACH_PORT_NULL;
    for (unsigned i = 0; i < count; i++)
        if (i != index && MACH_PORT_VALID(ports[i])) mach_port_deallocate(mach_task_self(), ports[i]);
    vm_deallocate(mach_task_self(), (vm_address_t)ports, count * sizeof(*ports));
    return port;
}

@interface MTLSharedTextureHandle (ReimsPort)
- (mach_port_t)createMachPort;
- (instancetype)initWithMachPort:(mach_port_t)port;
@end

static id<MTLTexture> openTexture(id<MTLDevice> device, mach_port_t port)
{
    Class type = NSClassFromString(@"HKSharedTextureHandle");
    MTLSharedTextureHandle *handle = [[type alloc] initWithMachPort:port];
    return handle ? [device newSharedTextureWithHandle:handle] : nil;
}

static BOOL sendPort(mach_port_t port)
{
    struct EventMessage message = {0};
    message.header.msgh_bits = MACH_MSGH_BITS(MACH_MSG_TYPE_COPY_SEND, 0) | MACH_MSGH_BITS_COMPLEX;
    message.header.msgh_size = sizeof(message);
    message.header.msgh_remote_port = inheritedPort(0);
    message.body.msgh_descriptor_count = 1;
    message.port.name = port;
    message.port.disposition = MACH_MSG_TYPE_COPY_SEND;
    message.port.type = MACH_MSG_PORT_DESCRIPTOR;
    BOOL sent = mach_msg(&message.header, MACH_SEND_MSG | MACH_SEND_TIMEOUT, sizeof(message), 0,
                    MACH_PORT_NULL, 2000, MACH_PORT_NULL) == KERN_SUCCESS;
    mach_port_deallocate(mach_task_self(), message.header.msgh_remote_port);
    return sent;
}

enum Frame { Initial, FirstDraw, SecondDraw, Patched };

static BOOL checkFrame(const uint32_t *pixels, size_t stride, enum Frame frame)
{
    for (unsigned y = 0; y < 16; ++y) {
        for (unsigned x = 0; x < stride; ++x) {
            uint32_t expected = 0xababababu;
            if (x < 64) {
                if (frame == Patched && x >= 14 && x < 22 && y >= 7 && y < 10) expected = 0xff0000ffu;
                else if (frame == Patched && x >= 5 && x < 18 && y >= 3 && y < 10) expected = 0x68686868u;
                else if (frame == Patched && x >= 57 && y >= 14) expected = 0x68686868u;
                else if (frame == Initial || frame == Patched) expected = 0xff123400u + 64 * y + x;
                else expected = ((x < 32) == (frame == FirstDraw)) ? 0xff0000ffu : 0xff00ff00u;
            }
            if (pixels[stride * y + x] != expected) {
                printf("reims: IOSurface frame %u at %u,%u expected %08x got %08x\n",
                       frame, x, y, expected, pixels[stride * y + x]);
                return NO;
            }
        }
    }
    return YES;
}

static BOOL surfaceFrame(IOSurfaceRef surface, enum Frame frame, BOOL initialize)
{
    IOSurfaceLockOptions options = initialize ? 0 : kIOSurfaceLockReadOnly;
    if (IOSurfaceLock(surface, options, NULL)) return NO;
    size_t stride = IOSurfaceGetBytesPerRow(surface) / sizeof(uint32_t);
    uint32_t *pixels = IOSurfaceGetBaseAddress(surface);
    BOOL valid = pixels && stride == 80 && IOSurfaceGetAllocSize(surface) >= 16 * 320;
    if (valid && initialize) {
        memset(pixels, 0xab, 16 * 320);
        for (unsigned i = 0; i < 1024; ++i) pixels[i / 64 * stride + i % 64] = 0xff123400u + i;
    }
    valid = valid && checkFrame(pixels, stride, frame);
    return !IOSurfaceUnlock(surface, options, NULL) && valid;
}

static BOOL runWriter(char *mode, mach_port_t event, IOSurfaceRef surface, enum Frame frame, mach_port_t texture)
{
    task_t task = mach_task_self();
    mach_port_t ports[] = {event, IOSurfaceCreateMachPort(surface), texture};
    if (!MACH_PORT_VALID(ports[1])) return NO;
    BOOL registered = !mach_ports_register(task, ports, texture ? 3 : 2);
    mach_port_deallocate(task, ports[1]);
    if (!registered) return NO;
    uint32_t seed = IOSurfaceGetSeed(surface);
    BOOL success = runChild(mode);
    if (mach_ports_register(task, NULL, 0) || !success || !surfaceFrame(surface, frame, NO)) return NO;
    if (seed == IOSurfaceGetSeed(surface)) {
        printf("reims: IOSurface frame %u left the seed unchanged\n", frame);
        return NO;
    }
    printf("reims: IOSurface CPU frame %u and padding verified\n", frame);
    return YES;
}

static mach_port_t receivePort(mach_port_t inbox)
{
    struct {
        struct EventMessage message;
        mach_msg_trailer_t trailer;
    } received = {0};
    if (mach_msg(&received.message.header, MACH_RCV_MSG | MACH_RCV_TIMEOUT, 0, sizeof(received),
                 inbox, 2000, MACH_PORT_NULL) || received.message.body.msgh_descriptor_count != 1 ||
        received.message.port.type != MACH_MSG_PORT_DESCRIPTOR ||
        received.message.port.disposition != MACH_MSG_TYPE_PORT_SEND) return MACH_PORT_NULL;
    return received.message.port.name;
}

static id<MTLSharedEvent> receiveEvent(id<ReimsEventDevice> metal, IOSurfaceRef surface,
                                       id<MTLTexture> *shared)
{
    mach_port_t inbox = MACH_PORT_NULL;
    task_t task = mach_task_self();
    if (mach_port_allocate(task, MACH_PORT_RIGHT_RECEIVE, &inbox) ||
        mach_port_insert_right(task, inbox, inbox, MACH_MSG_TYPE_MAKE_SEND) ||
        !runWriter("abrupt", inbox, surface, FirstDraw, MACH_PORT_NULL)) return nil;
    mach_port_t port = receivePort(inbox);
    mach_port_t texture = receivePort(inbox);
    if (!MACH_PORT_VALID(port) || !MACH_PORT_VALID(texture) || openTexture(metal, port)) return nil;
    *shared = openTexture(metal, texture);
    if (!*shared) return nil;
    printf("reims: private texture opened after exporter exit and event port rejected\n");
    id<MTLSharedEvent> event = [metal newSharedEventWithMachPort:port];
    if (!event || event.signaledValue != 7) return nil;
    printf("reims: event survived exporter exit at 7\n");
    static char key;
    dispatch_queue_t queue = dispatch_queue_create("org.hakios.reims.listener", DISPATCH_QUEUE_SERIAL);
    dispatch_queue_set_specific(queue, &key, &key, NULL);
    MTLSharedEventListener *automatic = [MTLSharedEventListener new];
    MTLSharedEventListener *listener = [[MTLSharedEventListener alloc] initWithDispatchQueue:queue];
    if (!automatic.dispatchQueue || listener.dispatchQueue != queue) return nil;
    dispatch_semaphore_t notified = dispatch_semaphore_create(0);
    [event notifyListener:listener atValue:19 block:^(id<MTLSharedEvent> source, uint64_t value) {
        if (value == 19 && source.signaledValue == 19 && dispatch_get_specific(&key) == &key)
            dispatch_semaphore_signal(notified);
    }];
    if ([(id<ReimsEventDevice>)metal newSharedEventWithMachPort:texture]) return nil;
    if (!runWriter("normal", port, surface, SecondDraw, texture)) return nil;
    mach_port_deallocate(task, texture);
    mach_port_deallocate(task, port);
    mach_port_deallocate(task, inbox);
    mach_port_mod_refs(task, inbox, MACH_PORT_RIGHT_RECEIVE, -1);
    if (dispatch_semaphore_wait(notified, dispatch_time(DISPATCH_TIME_NOW, 5 * NSEC_PER_SEC)) ||
        event.signaledValue != 19) {
        printf("reims: event notification timeout at %llu\n", event.signaledValue);
        return nil;
    }
    printf("reims: cross-process GPU event notification at 19 verified\n");
    return event;
}

static void readFrame(id<MTLBlitCommandEncoder> blit, id<MTLTexture> image, id<MTLBuffer> output)
{
    [blit copyFromTexture:image sourceSlice:0 sourceLevel:0 sourceOrigin:MTLOriginMake(0, 0, 0)
               sourceSize:MTLSizeMake(64, 16, 1) toBuffer:output destinationOffset:0
   destinationBytesPerRow:256 destinationBytesPerImage:4096];
}

#ifdef HK_TEST_PIPELINES
#include "pipeline_test.h"
#include "xr_fetch_test.h"
#endif

static IOSurfaceRef createSurface(uint32_t format) CF_RETURNS_RETAINED
{
    return IOSurfaceCreate((__bridge CFDictionaryRef)@{
        (__bridge NSString *)kIOSurfaceWidth: @64, (__bridge NSString *)kIOSurfaceHeight: @16,
        (__bridge NSString *)kIOSurfaceBytesPerElement: @4, (__bridge NSString *)kIOSurfaceBytesPerRow: @320,
        (__bridge NSString *)kIOSurfacePixelFormat: @(format)
    });
}

static IOSurfaceRef inheritedSurface(unsigned index) CF_RETURNS_RETAINED
{
    mach_port_t port = inheritedPort(index);
    if (!MACH_PORT_VALID(port)) return NULL;
    IOSurfaceRef surface = IOSurfaceLookupFromMachPort(port);
    mach_port_deallocate(mach_task_self(), port);
    return surface;
}

#include "video_planes_test.h"
#include "video_color_test.h"
#include "avc_test.h"
static BOOL playSample(IOSurfaceRef image, IOSurfaceRef overlay, unsigned frame);
#include "avc_samples_test.h"
#include "avc_vt_test.h"

static BOOL presentLayers(IOSurfaceRef base, IOSurfaceRef overlay, VideoFrames *video);

static BOOL checkQueueWait(id<MTLCommandQueue> consumer, id<MTLTexture> source, const char *arguments)
{
    id<MTLDevice> device = consumer.device;
    id<MTLCommandQueue> producer = [device newCommandQueue];
    id<MTLSharedEvent> gate = [device newSharedEvent];
    id<MTLBuffer> input = [device newBufferWithLength:4096 options:MTLResourceStorageModeShared];
    id<MTLBuffer> output = [device newBufferWithLength:4096 options:MTLResourceStorageModeShared];
    if (!producer || !gate || gate.signaledValue || !input.contents || !output.contents) return NO;
    memset(input.contents, 0x37, 4096);
    memset(output.contents, 0x92, 4096);
    IOSurfaceRef surface = createSurface('RGBA');
    if (!surface) return NO;
    MTLTextureDescriptor *desc = [MTLTextureDescriptor texture2DDescriptorWithPixelFormat:source.pixelFormat
                                                                                 width:64 height:16 mipmapped:NO];
    desc.storageMode = MTLStorageModeShared;
    id<MTLTexture> target = [device newTextureWithDescriptor:desc iosurface:surface plane:0];
    CFRelease(surface);
    if (!target || target.iosurface != surface || IOSurfaceGetAllocSize(surface) < 16 * 320 ||
        !IOSurfaceGetBaseAddress(surface) || IOSurfaceLock(surface, 0, NULL)) return NO;
    memset(IOSurfaceGetBaseAddress(surface), 0x68, 16 * 320);
    if (IOSurfaceUnlock(surface, 0, NULL)) return NO;
    id<MTLCommandBuffer> read = [consumer commandBuffer];
    [read encodeWaitForEvent:gate value:31];
    VideoFrames frames = {};
    if (!encodeVideoFrames(read, &frames)) return NO;
    id<MTLBlitCommandEncoder> blit = [read blitCommandEncoder];
    [blit copyFromBuffer:input sourceOffset:0 toBuffer:output destinationOffset:0 size:4096];
    [blit copyFromBuffer:input sourceOffset:0 sourceBytesPerRow:256 sourceBytesPerImage:4096
              sourceSize:MTLSizeMake(13, 7, 1) toTexture:target destinationSlice:0 destinationLevel:0
       destinationOrigin:MTLOriginMake(5, 3, 0)];
    [blit copyFromBuffer:input sourceOffset:0 sourceBytesPerRow:256 sourceBytesPerImage:4096
              sourceSize:MTLSizeMake(7, 2, 1) toTexture:target destinationSlice:0 destinationLevel:0
       destinationOrigin:MTLOriginMake(57, 14, 0) options:MTLBlitOptionNone];
    [blit copyFromTexture:source sourceSlice:0 sourceLevel:0 sourceOrigin:MTLOriginMake(0, 0, 0)
               sourceSize:MTLSizeMake(8, 3, 1) toTexture:target destinationSlice:0 destinationLevel:0
        destinationOrigin:MTLOriginMake(14, 7, 0)];
    [blit endEncoding];
    id<MTLCommandBuffer> tail = [consumer commandBuffer];
    blit = [tail blitCommandEncoder];
    [blit fillBuffer:output range:NSMakeRange(1024, 2048) value:0xb4];
    [blit endEncoding];
    id<MTLCommandBuffer> write = [producer commandBuffer];
    blit = [write blitCommandEncoder];
    [blit fillBuffer:input range:NSMakeRange(0, 4096) value:0x68];
    [blit endEncoding];
    [write encodeSignalEvent:gate value:31];
    [read commit];
    [tail commit];
    BOOL prolonged = strstr(arguments, "hk_queue_test=1") != NULL;
    if (prolonged) {
        printf("reims: extended event wait started\n");
        uint64_t start = clock_gettime_nsec_np(CLOCK_MONOTONIC);
        for (;;) {
            if (gate.signaledValue || read.status < MTLCommandBufferStatusCommitted ||
                read.status >= MTLCommandBufferStatusCompleted || tail.status < MTLCommandBufferStatusCommitted ||
                tail.status >= MTLCommandBufferStatusCompleted) return NO;
            const uint8_t *pending = output.contents;
            for (unsigned i = 0; i < 4096; i++) if (pending[i] != 0x92) return NO;
            if (clock_gettime_nsec_np(CLOCK_MONOTONIC) - start >= 135000000000ull) break;
            usleep(500000);
        }
        printf("reims: extended event wait preserved 4096 bytes\n");
    } else {
        usleep(150000);
    }
    if (read.status >= MTLCommandBufferStatusCompleted || tail.status >= MTLCommandBufferStatusCompleted ||
        gate.signaledValue) return NO;
    printf("reims: two commands waiting before cross-queue signal\n");
    if (!runWriter("patch", MACH_PORT_NULL, surface, Initial, MACH_PORT_NULL)) return NO;
    if (!updateVideoFrames(&frames, 0) || !updateVideoFrames(&frames, 2) || !finish(write)) return NO;
    [tail waitUntilCompleted];
    if (read.status != MTLCommandBufferStatusCompleted || tail.status != MTLCommandBufferStatusCompleted ||
        gate.signaledValue != 31) return NO;
    const uint8_t *bytes = output.contents;
    for (unsigned i = 0; i < 4096; ++i) {
        if (bytes[i] != (i >= 1024 && i < 3072 ? 0xb4 : 0x68)) {
            printf("reims: cross-queue mismatch at %u got %02x\n", i, bytes[i]);
            return NO;
        }
    }
    printf("reims: cross-queue wait at 31 and ordered blits verified across 4096 bytes\n");
    if (!surfaceFrame(surface, Patched, NO)) return NO;
    uint32_t pixels[1024] = {0};
    [target getBytes:pixels bytesPerRow:256 fromRegion:MTLRegionMake2D(0, 0, 64, 16) mipmapLevel:0];
    if (!checkFrame(pixels, 64, Patched)) return NO;
    printf("reims: IOSurface partial blits, peer pixels and padding verified\n");
    if (strstr(arguments, "hk_video_panel=1") && !presentLayers(NULL, NULL, &frames)) return NO;
    return checkVideoFrames(consumer, &frames);
}

static BOOL checkOverlayLock(id<MTLCommandBuffer> command, IOSurfaceRef surface)
{
    uint32_t before = IOSurfaceGetSeed(surface), locked = 0, after = 0;
    [command commit];
    if (IOSurfaceLock(surface, kIOSurfaceLockReadOnly, &locked)) return NO;
    const uint32_t *pixels = IOSurfaceGetBaseAddress(surface);
    BOOL valid = pixels && IOSurfaceGetBytesPerRow(surface) == 320 && locked != before;
    for (unsigned y = 0; valid && y < 16; y++) {
        for (unsigned x = 0; x < 64; x++) {
            uint32_t expected = y / 4 == 1 ? 0 : y / 4 == 2 ? 0x80000080u :
                                x < 32 ? 0xffff0000u : 0xff00ff00u;
            if (pixels[y * 80 + x] != expected) valid = NO;
        }
    }
    if (IOSurfaceUnlock(surface, kIOSurfaceLockReadOnly, &after)) return NO;
    [command waitUntilCompleted];
    if (!valid || after != locked || command.status != MTLCommandBufferStatusCompleted) {
        printf("reims: overlay lock failed seeds %u %u %u status=%lu\n",
               before, locked, after, (unsigned long)command.status);
        return NO;
    }
    printf("reims: IOSurface CPU lock verified 1024 BGRA pixels before completion wait\n");
    return YES;
}

static io_connect_t openPanel(int32_t *width, int32_t *height)
{
    io_service_t service = IOServiceGetMatchingService(MACH_PORT_NULL, IOServiceMatching("IOMobileFramebuffer"));
    if (!service) return MACH_PORT_NULL;
    io_connect_t fb = MACH_PORT_NULL;
    kern_return_t result = IOServiceOpen(service, mach_task_self(), 0, &fb);
    IOObjectRelease(service);
    if (result) return MACH_PORT_NULL;
    uint64_t size[2] = {};
    uint32_t count = 2;
    result = IOConnectCallScalarMethod(fb, kFBMethodGetDisplaySize, NULL, 0, size, &count);
    if (result || count != 2 || size[0] < 4 || size[1] < 4 || size[0] > 4096 || size[1] > 4096) {
        IOServiceClose(fb);
        return MACH_PORT_NULL;
    }
    *width = (int32_t)size[0];
    *height = (int32_t)size[1];
    return fb;
}

static BOOL submitPanel(io_connect_t fb, struct HkPanelSwap *swap)
{
    uint64_t ticket = 0;
    uint32_t count = 1;
    kern_return_t result = IOConnectCallScalarMethod(fb, kFBMethodSwapBegin, NULL, 0, &ticket, &count);
    if (result || count != 1 || !ticket || ticket > UINT32_MAX) return NO;
    swap->id = (uint32_t)ticket;
    result = IOConnectCallStructMethod(fb, kFBMethodSwapEnd, swap, sizeof(*swap), NULL, NULL);
    if (!result) result = IOConnectCallScalarMethod(fb, kFBMethodSwapWait, &ticket, 1, NULL, NULL);
    return result == KERN_SUCCESS;
}

static BOOL playSample(IOSurfaceRef image, IOSurfaceRef overlay, unsigned frame)
{
    int32_t w, h;
    io_connect_t fb = openPanel(&w, &h);
    if (!fb) return NO;
    struct HkPanelSwap swap = {};
    swap.surface[0] = IOSurfaceGetID(image);
    swap.enabled[0] = 1;
    swap.source[0] = (struct HkPanelRect){0, 0, AvcWidth, AvcHeight};
    swap.destination[0] = (struct HkPanelRect){0, 0, w, h};
    swap.set = 1;
    BOOL ok = YES;
    for (unsigned step = 0; step < 2; ++step) {
        if (step) {
            swap = (struct HkPanelSwap){};
            if (frame == 2) swap.cleared = 2;
        }
        if ((step && frame == 1) || (!step && frame == 4)) {
            swap.surface[1] = IOSurfaceGetID(overlay);
            swap.enabled[1] = 1;
            swap.source[1] = (struct HkPanelRect){0, 0, 64, 16};
            swap.destination[1] = (struct HkPanelRect){0, step ? h - h / 4 : 0, w, h / 4};
            swap.set |= 2;
        }
        if (!swap.set && !swap.cleared) break;
        ok = submitPanel(fb, &swap);
        if (!ok) break;
        printf("reims: playback frame=%u swap=%u set=%u cleared=%u\n", frame, swap.id, swap.set, swap.cleared);
        usleep(500000);
    }
    IOServiceClose(fb);
    return ok;
}

#include "dual_playback.h"

static BOOL presentLayers(IOSurfaceRef base, IOSurfaceRef overlay, VideoFrames *video)
{
    int32_t w, h;
    io_connect_t fb = openPanel(&w, &h);
    if (!fb) return NO;
    BOOL ok = YES;
    struct HkPanelSwap swap = {};
    swap.source[0] = swap.source[1] = (struct HkPanelRect){0, 0, 64, 16};
    swap.destination[0] = (struct HkPanelRect){0, 0, w, h};
    swap.destination[1] = (struct HkPanelRect){w / 4, h / 4, w - 2 * (w / 4), h - 2 * (h / 4)};
    if (video) {
        CFStringRef matrices[] = {NULL, CFSTR("ITU_R_709_2"), CFSTR("ITU_R_2020"), CFSTR("ITU_R_601_4")};
        for (unsigned i = 0; i < 4; ++i) {
            IOSurfaceRef surface = video->planes[i][0].iosurface;
            if (matrices[i]) IOSurfaceSetValue(surface, CFSTR("IOSurfaceYCbCrMatrix"), matrices[i]);
            swap.surface[i] = IOSurfaceGetID(surface);
            swap.enabled[i] = 1;
            int x = (i & 1) ? w / 2 : 0, y = (i & 2) ? h / 2 : 0;
            swap.destination[i] = (struct HkPanelRect){x, y, x ? w - x : w / 2, y ? h - y : h / 2};
            swap.source[i] = (i & 1) ? (struct HkPanelRect){1, 1, 52, 16} : (struct HkPanelRect){0, 0, 54, 18};
        }
        swap.set = 15;
    }
    for (unsigned i = 0; i < (video ? 1u : 2u); ++i) {
        if (!video) {
            swap.surface[0] = 0;
            swap.enabled[0] = 0;
            swap.surface[i] = IOSurfaceGetID(i ? overlay : base);
            swap.enabled[i] = 1;
            swap.set = 1u << i;
        }
        ok = submitPanel(fb, &swap);
        if (!ok) break;
        if (video) printf("reims: video swap %u layers=4 display=%dx%d completed\n", swap.id, w, h);
        else printf("reims: panel swap %u layers=%u display=%dx%d completed\n", swap.id, i + 1, w, h);
    }
    IOServiceClose(fb);
    return ok;
}

static void drawFrame(id<MTLCommandBuffer> command, id<MTLTexture> texture,
                      id<MTLRenderPipelineState> render, id<MTLBuffer> vertices)
{
    MTLRenderPassDescriptor *pass = [MTLRenderPassDescriptor renderPassDescriptor];
    pass.colorAttachments[0].texture = texture;
    pass.colorAttachments[0].loadAction = MTLLoadActionClear;
    pass.colorAttachments[0].storeAction = MTLStoreActionStore;
    id<MTLRenderCommandEncoder> draw = [command renderCommandEncoderWithDescriptor:pass];
    [draw setRenderPipelineState:render];
    if (vertices) [draw setVertexBuffer:vertices offset:0 atIndex:0];
    [draw drawPrimitives:MTLPrimitiveTypeTriangle vertexStart:0 vertexCount:3];
    [draw endEncoding];
}

static BOOL checkQueue(id<MTLDevice> metal, id<MTLTexture> texture, const char *mode)
{
    IOSurfaceRef surface;
    if (mode) {
        surface = inheritedSurface(1);
    } else {
        surface = createSurface('RGBA');
    }
    if (!surface) return NO;
    MTLTextureDescriptor *desc = [MTLTextureDescriptor texture2DDescriptorWithPixelFormat:texture.pixelFormat
                                                                                 width:64 height:16 mipmapped:NO];
    desc.storageMode = MTLStorageModeShared;
    desc.usage = MTLTextureUsageShaderRead | MTLTextureUsageRenderTarget;
    id<MTLTexture> image = [metal newTextureWithDescriptor:desc iosurface:surface plane:0];
    CFRelease(surface);
    if (!image || image.iosurface != surface || image.iosurfacePlane != 0) return NO;
    if (!mode && !surfaceFrame(surface, Initial, YES)) return NO;
    id<MTLBuffer> output = [metal newBufferWithLength:4096 options:MTLResourceStorageModeShared];
    if (!output.contents) return NO;
    BOOL exporting = mode && !strcmp(mode, "abrupt");
    enum Frame input = mode && !exporting ? FirstDraw : Initial;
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
    readFrame(blit, image, output);
    [blit endEncoding];
    if (!finish(command) || !checkFrame(output.contents, 64, input)) return NO;
    printf("reims: IOSurface GPU frame %u verified\n", input);
    for (unsigned i = 0; i < 4096; i++)
        if (values[i] != (i < 1024 ? 0xa7a7a7a7u : 0x5a5a5a5au)) return NO;
    printf("reims: blit verified\n");
    id<MTLSharedEvent> event;
    id<MTLTexture> shared = nil;
    if (!mode) {
        event = receiveEvent((id<ReimsEventDevice>)metal, surface, &shared);
        if (!event) return NO;
        for (unsigned i = 0; i < 4096; i++)
            if (values[i] != (i < 1024 ? 0xa7a7a7a7u : 0x5a5a5a5au)) return NO;
        printf("reims: parent buffer preserved\n");
    } else if (exporting) {
        event = [metal newSharedEvent];
        if (!event || event.signaledValue != 0) return NO;
        MTLSharedEventHandle *handle = [event newSharedEventHandle];
        if (!handle || ![metal newSharedEventWithHandle:handle] || !sendPort(handle.eventPort)) return NO;
        MTLTextureDescriptor *privateDesc = [desc copy];
        if ([metal newSharedTextureWithDescriptor:privateDesc] || texture.shareable ||
            [texture newSharedTextureHandle]) return NO;
        privateDesc.storageMode = MTLStorageModePrivate;
        shared = [metal newSharedTextureWithDescriptor:privateDesc];
        shared.label = @"HakiOS";
        MTLSharedTextureHandle *first = [shared newSharedTextureHandle];
        shared.label = @"Reims";
        MTLSharedTextureHandle *second = [shared newSharedTextureHandle];
        if (!first || second == first || first.device != metal || ![first.label isEqual:@"HakiOS"] ||
            ![second.label isEqual:@"Reims"]) return NO;
        first = transferTexture(first);
        if (!first) return NO;
        mach_port_t token = [first createMachPort];
        if (!MACH_PORT_VALID(token) || !sendPort(token)) return NO;
        mach_port_deallocate(mach_task_self(), token);
        printf("reims: private texture label snapshots and NSXPC handle verified\n");
        printf("reims: event port sent\n");
    } else {
        mach_port_t port = inheritedPort(0);
        event = [(id<ReimsEventDevice>)metal newSharedEventWithMachPort:port];
        mach_port_deallocate(mach_task_self(), port);
        if (!event || event.signaledValue != 7) return NO;
        mach_port_t token = inheritedPort(2);
        shared = openTexture(metal, token);
        mach_port_deallocate(mach_task_self(), token);
        printf("reims: peer imported event at 7\n");
    }
    if (!shared.shareable || shared.device != metal || shared.iosurface ||
        shared.storageMode != MTLStorageModePrivate || shared.width != 64 || shared.height != 16 ||
        shared.usage != desc.usage || shared.pixelFormat != MTLPixelFormatRGBA8Unorm) return NO;
    id<MTLBuffer> privatePixels = [metal newBufferWithLength:4096 options:MTLResourceStorageModeShared];
    if (!privatePixels.contents) return NO;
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
    if (!exporting) [command encodeWaitForEvent:event value:mode ? 7 : 19];
    id<MTLComputeCommandEncoder> compute = [command computeCommandEncoder];
    [compute setComputePipelineState:kernel];
    [compute setBuffer:buffer offset:0 atIndex:0];
    [compute dispatchThreadgroups:MTLSizeMake(32, 1, 1) threadsPerThreadgroup:MTLSizeMake(32, 1, 1)];
    [compute endEncoding];
    if (mode) [command encodeSignalEvent:event value:exporting ? 7 : 19];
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
#ifdef HK_TEST_DRAW_ERROR
    if (!mode) {
        desc.pixelFormat = MTLPixelFormatBGRA8Unorm;
        id<MTLTexture> mismatch = [metal newTextureWithDescriptor:desc];
        for (unsigned batch = 0; batch < 2; batch++) {
            id<MTLCommandBuffer> rejected = [queue commandBuffer];
            if (!mismatch || !rejected) return NO;
            drawFrame(rejected, mismatch, render, batch ? buffer : nil);
            __block unsigned callbacks = 0;
            __block NSError *failure = nil;
            [rejected addCompletedHandler:^(id<MTLCommandBuffer> done) {
                callbacks++;
                if (done.status == MTLCommandBufferStatusError) failure = done.error;
            }];
            [rejected commit];
            [rejected waitUntilCompleted];
            if (callbacks != 1 || rejected.status != MTLCommandBufferStatusError ||
                ![failure.domain isEqualToString:MTLCommandBufferErrorDomain] ||
                failure.code != MTLCommandBufferErrorInternal || ![failure isEqual:rejected.error]) {
                printf("reims: refused draw callbacks=%u status=%lu error=%s\n", callbacks,
                       (unsigned long)rejected.status, rejected.error.description.UTF8String ?: "none");
                return NO;
            }
            printf("reims: refused %s draw reported MTLCommandBufferErrorInternal once\n",
                   batch ? "batched" : "direct");
        }
    }
#endif
    command = [queue commandBuffer];
    drawFrame(command, texture, render, nil);
    if (exporting) drawFrame(command, shared, render, nil);
    __attribute__((objc_precise_lifetime)) id<MTLTexture> overlay = nil;
    if (!mode) {
        IOSurfaceRef layer = createSurface('BGRA');
        if (!layer) return NO;
        desc.pixelFormat = MTLPixelFormatBGRA8Unorm;
        overlay = [metal newTextureWithDescriptor:desc iosurface:layer plane:0];
        CFRelease(layer);
        if (!overlay || overlay.iosurface != layer || IOSurfaceGetID(layer) == IOSurfaceGetID(surface)) return NO;
        pipeline.colorAttachments[0].pixelFormat = overlay.pixelFormat;
        pipeline.fragmentFunction = [library newFunctionWithName:@"hakios_overlay"];
        id<MTLRenderPipelineState> bgra = [metal newRenderPipelineStateWithDescriptor:pipeline error:&error];
        if (!bgra) return NO;
        drawFrame(command, overlay, bgra, nil);
    }
    blit = [command blitCommandEncoder];
    [blit copyFromTexture:texture sourceSlice:0 sourceLevel:0 sourceOrigin:MTLOriginMake(0, 0, 0)
               sourceSize:MTLSizeMake(64, 16, 1) toBuffer:buffer destinationOffset:4096
   destinationBytesPerRow:256 destinationBytesPerImage:4096];
    readFrame(blit, shared, privatePixels);
    if (mode && !exporting) {
        for (unsigned x = 0; x < 64; x += 32)
            [blit copyFromTexture:texture sourceSlice:0 sourceLevel:0 sourceOrigin:MTLOriginMake(x, 0, 0)
                       sourceSize:MTLSizeMake(32, 16, 1) toTexture:shared destinationSlice:0 destinationLevel:0
                destinationOrigin:MTLOriginMake(32 - x, 0, 0)];
    }
    if (mode) {
        for (unsigned x = 0; x < 64; x += 32)
            [blit copyFromTexture:texture sourceSlice:0 sourceLevel:0 sourceOrigin:MTLOriginMake(x, 0, 0)
                       sourceSize:MTLSizeMake(32, 16, 1) toTexture:image destinationSlice:0 destinationLevel:0
                destinationOrigin:MTLOriginMake(exporting ? x : 32 - x, 0, 0)];
    } else {
        readFrame(blit, image, output);
    }
    [blit endEncoding];
    if (mode) {
        if (!finish(command)) return NO;
    } else {
        if (!checkOverlayLock(command, overlay.iosurface)) return NO;
        if (!checkFrame(output.contents, 64, SecondDraw)) return NO;
        printf("reims: IOSurface GPU frame 2 verified\n");
        if (!presentLayers(image.iosurface, overlay.iosurface, NULL)) return NO;
    }
    if (!checkFrame(privatePixels.contents, 64, mode ? FirstDraw : SecondDraw)) return NO;
    printf("reims: private texture %s verified 1024 pixels\n", exporting ? "render" : mode ? "peer read" : "peer update");
    for (unsigned i = 1024; i < 4096; i++) {
        uint32_t expected = i >= 2048 ? 0x5a5a5a5au : (i % 64 < 32 ? 0xff0000ffu : 0xff00ff00u);
        if (values[i] != expected) {
            printf("reims: render word %u expected %08x got %08x\n", i, expected, values[i]);
            return NO;
        }
    }
    printf("reims: 1024 pixels and 2048 guard words verified\n");
#ifdef HK_TEST_PIPELINES
    if (!mode && (!checkRGB444(queue, library) || !checkXRFetch(queue, library) ||
                  !checkVectorKit(queue, output))) return NO;
#endif
    if (!mode) {
        char arguments[1024] = {};
        size_t length = sizeof(arguments) - 1;
        if (sysctlbyname("kern.bootargs", arguments, &length, NULL, 0)) arguments[0] = 0;
        if (!checkQueueWait(queue, texture, arguments)) return NO;
        NSURL *videoURL = [NSURL fileURLWithPath:@"/redwood/lib/video.metallib"];
        id<MTLLibrary> video = [metal newLibraryWithURL:videoURL error:&error];
        if (!video) {
            printf("reims: video library failed %s\n", error.description.UTF8String ?: "unknown");
            return NO;
        }
        IOSurfaceRef layer = strstr(arguments, "hk_video_play=1") ? overlay.iosurface : NULL;
        if (!checkVideoColor(queue, video) || !checkAvc(queue, video) ||
            !checkAvcSamples(queue, video, layer) || !checkAvcVT(queue, video)) return NO;
        if (strstr(arguments, "hk_video_dual=1") && !checkDualPlayback(queue, video)) return NO;
    }
    if (exporting) {
        id<MTLCommandBuffer> blocked = [queue commandBuffer];
        [blocked encodeWaitForEvent:event value:19];
        blit = [blocked blitCommandEncoder];
        [blit fillBuffer:buffer range:NSMakeRange(0, 4096) value:0x45];
        [blit endEncoding];
        [blocked commit];
        usleep(100000);
        if (blocked.status < MTLCommandBufferStatusCommitted ||
            blocked.status >= MTLCommandBufferStatusCompleted || event.signaledValue != 7) return NO;
        printf("reims: exporter exiting while waiting for 19 at 7\n");
        _exit(0);
    }
    return YES;
}

int main(int argc, char **argv)
{
    setvbuf(stdout, NULL, _IONBF, 0);
    @autoreleasepool {
        if (argc == 2 && !strcmp(argv[1], "video")) return writeVideoFrames(0) ? 0 : 10;
        if (argc == 2 && !strcmp(argv[1], "video-full")) return writeVideoFrames(2) ? 0 : 10;
        if (argc == 2 && !strcmp(argv[1], "patch")) {
            IOSurfaceRef surface = inheritedSurface(1);
            if (!surface) return 9;
            BOOL ok = surfaceFrame(surface, Initial, YES);
            CFRelease(surface);
            return ok ? 0 : 9;
        }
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
                ![metal supportsFamily:MTLGPUFamilyApple3] || [metal supportsFamily:MTLGPUFamilyApple4] ||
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
#ifdef HK_TEST_PIPELINES
            if (argc == 1 && !checkPipelineLibraries(metal)) return 9;
#endif
        }
        IOObjectRelease(service);
        if (argc == 1) printf("reims: probe finished\n");
    }
    return 0;
}
