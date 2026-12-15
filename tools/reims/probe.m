#import <Foundation/Foundation.h>
#import <IOKit/IOKitLib.h>
#import <Metal/Metal.h>
#import <objc/runtime.h>
#include <stdio.h>
#include "RgfxUserClientABI.hpp"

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
        if (plugin) CFRelease(plugin);
        IOObjectRelease(service);
        id<MTLDevice> device = MTLCreateSystemDefaultDevice();
        printf("reims: default=%s\n", device ? object_getClassName(device) : "nil");
        printf("reims: probe finished\n");
    }
    return 0;
}
