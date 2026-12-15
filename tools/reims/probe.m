#import <Foundation/Foundation.h>
#import <IOKit/IOKitLib.h>
#import <Metal/Metal.h>
#import <objc/runtime.h>
#include <stdio.h>
#include "RgfxUserClientABI.hpp"

@interface NSObject (ReimsDevice)
- (instancetype)initWithAcceleratorPort:(mach_port_t)port;
@end

int main(void)
{
    setvbuf(stdout, NULL, _IONBF, 0);
    @autoreleasepool {
        printf("reims: begin\n");
        NSBundle *bundle = [NSBundle bundleWithPath:@"/redwood/lib/reims-graphics.bundle"];
        NSError *error = nil;
        if (![bundle loadAndReturnError:&error]) {
            printf("reims: load failed %s\n", error.description.UTF8String ?: "missing bundle");
            return 1;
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
        io_service_t service = IOServiceGetMatchingService(MACH_PORT_NULL, IOServiceMatching("IOAcceleratorES"));
        if (!service) {
            printf("reims: no IOAcceleratorES\n");
            return 3;
        }
        CFTypeRef plugin = IORegistryEntryCreateCFProperty(service, CFSTR("MetalPluginName"), NULL, 0);
        io_connect_t client = MACH_PORT_NULL;
        kern_return_t result = IOServiceOpen(service, mach_task_self(), 1, &client);
        printf("reims: plugin=%s IOGPU=0x%08x\n", plugin ? "present" : "absent", result);
        if (result == KERN_SUCCESS) IOServiceClose(client);
        CFTypeRef control = IORegistryEntryCreateCFProperty(service, CFSTR("HakiOSReimsControl"), NULL, 0);
        if (control) {
            CFRelease(control);
            printf("reims: opening device\n");
            id<MTLDevice> metal = [[driver alloc] initWithAcceleratorPort:service];
            printf("reims: device=%s name=%s\n", metal ? object_getClassName(metal) : "nil",
                   metal.name.UTF8String ?: "nil");
            if (!metal || result != KERN_SUCCESS) return 4;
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
            texture = nil;
        } else {
            result = IOServiceOpen(service, mach_task_self(), kRgfxAccelUserClientType, &client);
            printf("reims: RGFX=0x%08x\n", result);
            if (result == KERN_SUCCESS) {
                uint64_t features[3] = {0};
                uint32_t count = 3;
                result = IOConnectCallScalarMethod(client, kRgfxAccelMethodFeatures, NULL, 0, features, &count);
                printf("reims: features=0x%08x words=%u map=%llu expected=%u\n",
                       result, count, features[2], kRgfxSelectorMap);
                IOServiceClose(client);
            }
        }
        if (plugin) CFRelease(plugin);
        IOObjectRelease(service);
        id<MTLDevice> device = MTLCreateSystemDefaultDevice();
        printf("reims: default=%s\n", device ? object_getClassName(device) : "nil");
        printf("reims: probe finished\n");
    }
    return 0;
}
