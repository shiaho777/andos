#import <IOKit/IOKitLib.h>
#import <Foundation/Foundation.h>
#import <IOSurface/IOSurfaceRef.h>
#include <mach/mach.h>
#include <poll.h>
#include <spawn.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/wait.h>
#include <time.h>
#include <unistd.h>
#include "RgfxUserClientABI.hpp"
#include "../../xnu/files/bsd/sys/hakios.reims.h"

static BOOL note(io_connect_t client, uint64_t offset, IOSurfaceRef surface, uint64_t queue, uint64_t seq)
{
    uint64_t args[] = {queue, seq, 1, offset, IOSurfaceGetID(surface)};
    return !IOConnectCallStructMethod(client, kRgfxAccelMethodSurfaceWrites, args, sizeof(args), NULL, NULL);
}

static BOOL retire(io_connect_t client, uint64_t queue, uint64_t seq)
{
    uint64_t args[] = {queue, seq};
    return !IOConnectCallScalarMethod(client, kRgfxAccelMethodSurfaceRetire, args, 2, NULL, NULL);
}

static BOOL busy(IOSurfaceRef surface)
{
    uint32_t seed = IOSurfaceGetSeed(surface);
    return IOSurfaceLock(surface, kIOSurfaceLockAvoidSync, NULL) == kIOReturnCannotLock &&
        IOSurfaceLock(surface, kIOSurfaceLockReadOnly | kIOSurfaceLockAvoidSync, NULL) == kIOReturnCannotLock &&
        IOSurfaceGetSeed(surface) == seed;
}

static BOOL readSurface(int fd)
{
    mach_port_array_t ports = NULL;
    mach_msg_type_number_t count = 0;
    if (mach_ports_lookup(mach_task_self(), &ports, &count) || !count) return NO;
    IOSurfaceRef surface = IOSurfaceLookupFromMachPort(ports[0]);
    for (unsigned i = 0; i < count; i++)
        if (MACH_PORT_VALID(ports[i])) mach_port_deallocate(mach_task_self(), ports[i]);
    vm_deallocate(mach_task_self(), (vm_address_t)ports, count * sizeof(*ports));
    if (!surface || !busy(surface)) return NO;
    uint32_t seed = IOSurfaceGetSeed(surface), start = 0, end = 0;
    if (write(fd, "R", 1) != 1 || IOSurfaceLock(surface, kIOSurfaceLockReadOnly, &start)) return NO;
    const uint32_t *pixels = IOSurfaceGetBaseAddress(surface);
    BOOL valid = start == seed && pixels && IOSurfaceGetBytesPerRow(surface) == 256 &&
                 IOSurfaceGetAllocSize(surface) >= 4096;
    for (unsigned i = 0; valid && i < 1024; i++) valid = pixels[i] == 0xff004000u + i;
    if (IOSurfaceUnlock(surface, kIOSurfaceLockReadOnly, &end) || !valid || start != end) return NO;
    CFRelease(surface);
    return YES;
}

static BOOL checkLocks(char *path, io_connect_t client, uint64_t offset)
{
    IOSurfaceRef surface = IOSurfaceCreate((__bridge CFDictionaryRef)@{
        (__bridge NSString *)kIOSurfaceWidth: @64, (__bridge NSString *)kIOSurfaceHeight: @16,
        (__bridge NSString *)kIOSurfaceBytesPerElement: @4, (__bridge NSString *)kIOSurfaceBytesPerRow: @256,
        (__bridge NSString *)kIOSurfacePixelFormat: @((uint32_t)'BGRA')
    });
    if (!surface) return NO;
    uint32_t initial = IOSurfaceGetSeed(surface);
    if (!note(client, offset, surface, 11, 1) || !note(client, offset, surface, 11, 2) ||
        !note(client, offset, surface, 12, 1) || IOSurfaceGetSeed(surface) != initial + 6 || !busy(surface))
        return NO;
    int pipefd[2];
    mach_port_t port = IOSurfaceCreateMachPort(surface);
    if (!MACH_PORT_VALID(port) || mach_ports_register(mach_task_self(), &port, 1) || pipe(pipefd)) return NO;
    char fd[16];
    snprintf(fd, sizeof(fd), "%d", pipefd[1]);
    char *args[] = {path, "read", fd, NULL}, *env[] = {NULL};
    pid_t child;
    if (posix_spawn(&child, path, NULL, NULL, args, env)) return NO;
    close(pipefd[1]);
    if (mach_ports_register(mach_task_self(), NULL, 0)) return NO;
    mach_port_deallocate(mach_task_self(), port);
    struct pollfd reader = {pipefd[0], POLLIN, 0};
    char token;
    if (poll(&reader, 1, 5000) != 1 || read(pipefd[0], &token, 1) != 1 || token != 'R') return NO;
    if (!retire(client, 11, 1) || !retire(client, 12, 1) || !busy(surface) || poll(&reader, 1, 150) != 0)
        return NO;
    uint32_t *pixels = IOSurfaceGetBaseAddress(surface);
    if (!pixels || IOSurfaceGetAllocSize(surface) < 4096) return NO;
    for (unsigned i = 0; i < 1024; i++) pixels[i] = 0xff004000u + i;
    int status;
    if (!retire(client, 11, 2) || waitpid(child, &status, 0) != child ||
        !WIFEXITED(status) || WEXITSTATUS(status)) return NO;
    close(pipefd[0]);
    printf("reims: surface lock waited for both queues and peer read 1024 pixels\n");
    if (!note(client, offset, surface, 13, 1) || !busy(surface)) return NO;
#ifdef HK_TEST_PIPELINES
    uint32_t pending = IOSurfaceGetSeed(surface);
    uint64_t began = clock_gettime_nsec_np(CLOCK_MONOTONIC_RAW);
    if (IOSurfaceLock(surface, 0, NULL) != kIOReturnTimeout ||
        clock_gettime_nsec_np(CLOCK_MONOTONIC_RAW) - began < 9900000000ull ||
        IOSurfaceGetSeed(surface) != pending || !busy(surface)) return NO;
    printf("reims: surface lock timed out without changing the seed\n");
#endif
    if (IOServiceClose(client)) return NO;
    uint32_t seed = IOSurfaceGetSeed(surface), locked = 0, unlocked = 0;
    if (IOSurfaceLock(surface, kIOSurfaceLockAvoidSync, &locked) || locked != seed + 1 ||
        IOSurfaceUnlock(surface, kIOSurfaceLockAvoidSync, &unlocked) || unlocked != seed + 2) return NO;
    CFRelease(surface);
    printf("reims: surface lock released on disconnect and write seeds verified\n");
    return YES;
}

static uint8_t *allocatePage(io_connect_t client, unsigned depth, uint64_t *grant)
{
    uint64_t context[6] = {0}, allocation[] = {HK_REIMS_PAGE, HK_REIMS_PAGE}, offset;
    uint32_t count = 6;
    if (IOConnectCallScalarMethod(client, kRgfxAccelMethodOpenContext, NULL, 0, context, &count) ||
        count != 6 || !context[3] || context[4] < HK_REIMS_PAGE) return NULL;
    if (!depth) {
        uint64_t inputs[] = {context[0], context[1] + 1, context[1] + 2, client};
        uint64_t outputs[2] = {0};
        count = 2;
        if (IOConnectCallScalarMethod(client, kReimsEventImport, inputs, 4, outputs, &count) !=
            kIOReturnBadArgument) return NULL;
        inputs[0]++;
        count = 2;
        if (IOConnectCallScalarMethod(client, kReimsEventExport, inputs, 3, outputs, &count) !=
            kIOReturnBadArgument) return NULL;
        printf("reims: invalid event requests rejected\n");
        count = 2;
        if (IOConnectCallScalarMethod(client, kReimsTextureExport, inputs, 2, outputs, &count) !=
            kIOReturnBadArgument) return NULL;
        inputs[0] = context[0];
        uint8_t desc[HK_REIMS_TEXTURE_DESC_BYTES];
        for (unsigned i = 0; i < 3; ++i) {
            count = 1;
            size_t size = sizeof(desc) - (i == 0);
            if (i == 2) inputs[3] = 0;
            if (IOConnectCallMethod(client, kReimsTextureImport, inputs, 4, NULL, 0, outputs, &count,
                                    desc, &size) != kIOReturnBadArgument) return NULL;
        }
        printf("reims: invalid texture requests rejected\n");
    }
    count = 1;
    if (IOConnectCallScalarMethod(client, kRgfxAccelMethodAlloc, allocation, 2, &offset, &count) ||
        count != 1 || offset > context[4] - HK_REIMS_PAGE) return NULL;
    if (!depth) {
        uint64_t writes[][5] = {{1, 1, 0, offset, 1}, {1, 1, 2, offset, 1},
                                {1, 1, 1, UINT64_MAX, 1}, {1, 1, 1, offset, 0}};
        for (unsigned i = 0; i < sizeof(writes) / sizeof(writes[0]); i++)
            if (IOConnectCallStructMethod(client, kRgfxAccelMethodSurfaceWrites, writes[i], sizeof(writes[i]),
                                          NULL, NULL) != kIOReturnBadArgument) return NULL;
        uint64_t retire[][2] = {{0, 1}, {1, 0}};
        for (unsigned i = 0; i < 2; i++)
            if (IOConnectCallScalarMethod(client, kRgfxAccelMethodSurfaceRetire, retire[i], 2,
                                          NULL, NULL) != kIOReturnBadArgument) return NULL;
        printf("reims: invalid surface write requests rejected\n");
    }
    uint8_t *page = (uint8_t *)(context[3] + offset);
    if (grant) *grant = offset;
    for (unsigned i = 0; i < HK_REIMS_PAGE; i++) if (page[i]) return NULL;
    memset(page, depth + 1, HK_REIMS_PAGE);
    return page;
}

static BOOL hasListener(mach_port_t port, BOOL expected)
{
    mach_port_status_t status = {0};
    mach_msg_type_number_t size = MACH_PORT_RECEIVE_STATUS_COUNT;
    return !mach_port_get_attributes(mach_task_self(), port, MACH_PORT_RECEIVE_STATUS,
                                     (mach_port_info_t)&status, &size) && !!status.mps_srights == expected;
}

static BOOL checkListeners(void)
{
    io_service_t root = IOServiceGetMatchingService(MACH_PORT_NULL, IOServiceMatching("IOCoreSurfaceRoot"));
    io_connect_t a, b;
    task_t task = mach_task_self();
    mach_port_t port;
    if (!root || IOServiceOpen(root, task, 0, &a) || IOServiceOpen(root, task, 0, &b) ||
        mach_port_allocate(task, MACH_PORT_RIGHT_RECEIVE, &port)) return NO;
    IOObjectRelease(root);
    uint64_t ref[] = {0, 1, 0x100000001};
    uint64_t key = ref[2];
    if (!hasListener(port, NO) ||
        IOConnectCallScalarMethod(a, 40, NULL, 0, NULL, NULL) != kIOReturnBadArgument ||
        IOConnectCallAsyncScalarMethod(a, 40, port, ref, 2, NULL, 0, NULL, NULL) != kIOReturnBadArgument ||
        !hasListener(port, NO) ||
        IOConnectCallAsyncScalarMethod(a, 40, port, ref, 3, NULL, 0, NULL, NULL) ||
        IOConnectCallAsyncScalarMethod(a, 40, port, ref, 3, NULL, 0, NULL, NULL) != kIOReturnExclusiveAccess ||
        IOConnectCallScalarMethod(b, 41, &key, 1, NULL, NULL) != kIOReturnNotFound ||
        !hasListener(port, YES) || IOConnectCallScalarMethod(a, 41, &key, 1, NULL, NULL) ||
        IOConnectCallScalarMethod(a, 41, &key, 1, NULL, NULL) != kIOReturnNotFound ||
        !hasListener(port, NO) ||
        IOConnectCallAsyncScalarMethod(a, 40, port, ref, 3, NULL, 0, NULL, NULL) ||
        IOConnectCallAsyncScalarMethod(b, 40, port, ref, 3, NULL, 0, NULL, NULL) ||
        IOServiceClose(a) || !hasListener(port, YES) || IOServiceClose(b) || !hasListener(port, NO) ||
        mach_port_mod_refs(task, port, MACH_PORT_RIGHT_RECEIVE, -1)) return NO;
    printf("reims: listener registration, isolation and port release verified\n");
    return YES;
}

int main(int argc, char **argv)
{
    setvbuf(stdout, NULL, _IONBF, 0);
    if (argc == 3 && !strcmp(argv[1], "read")) return readSurface(atoi(argv[2])) ? 0 : 7;
    if (argc == 1 && !checkListeners()) return 9;
    unsigned depth = argc == 1 ? 0 : (unsigned)atoi(argv[1]);
    io_service_t service = IOServiceGetMatchingService(MACH_PORT_NULL, IOServiceMatching("IOAcceleratorES"));
    io_connect_t client = MACH_PORT_NULL;
    kern_return_t result = IOServiceOpen(service, mach_task_self(), kRgfxAccelUserClientType, &client);
    if (depth == HK_REIMS_SESSIONS) {
        if (result != kIOReturnNoResources) return 1;
        printf("reims: session limit %u verified\n", depth);
        return 0;
    }
    if (result != KERN_SUCCESS || depth > HK_REIMS_SESSIONS) return 2;
    uint8_t *page = allocatePage(client, depth, NULL);
    if (!page) return 3;
    char next[16];
    snprintf(next, sizeof(next), "%u", depth + 1);
    char *args[] = {argv[0], next, NULL}, *env[] = {NULL};
    pid_t child;
    int status = 0;
    if (posix_spawn(&child, argv[0], NULL, NULL, args, env) ||
        waitpid(child, &status, 0) != child || !WIFEXITED(status) || WEXITSTATUS(status)) {
        printf("reims: session test child failed depth=%u status=%d\n", depth, status);
        return 4;
    }
    for (unsigned i = 0; i < HK_REIMS_PAGE; i++) if (page[i] != depth + 1) return 5;
    uint64_t grant;
    if (IOServiceClose(client) ||
        IOServiceOpen(service, mach_task_self(), kRgfxAccelUserClientType, &client) ||
        !allocatePage(client, depth, &grant)) return 6;
    if (depth) {
        if (IOServiceClose(client)) return 6;
    } else if (!checkLocks(argv[0], client, grant)) {
        printf("reims: surface lock check failed\n");
        return 8;
    }
    IOObjectRelease(service);
    if (!depth) printf("reims: session reopen and zero fill verified\n");
    return 0;
}
