#import <IOKit/IOKitLib.h>
#include <spawn.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/wait.h>
#include <unistd.h>
#include "RgfxUserClientABI.hpp"
#include "../../xnu/files/bsd/sys/hakios.reims.h"

static uint8_t *allocatePage(io_connect_t client, unsigned depth)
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
    for (unsigned i = 0; i < HK_REIMS_PAGE; i++) if (page[i]) return NULL;
    memset(page, depth + 1, HK_REIMS_PAGE);
    return page;
}

int main(int argc, char **argv)
{
    setvbuf(stdout, NULL, _IONBF, 0);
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
    uint8_t *page = allocatePage(client, depth);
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
    if (IOServiceClose(client) ||
        IOServiceOpen(service, mach_task_self(), kRgfxAccelUserClientType, &client) ||
        !allocatePage(client, depth) || IOServiceClose(client)) return 6;
    IOObjectRelease(service);
    if (!depth) printf("reims: session reopen and zero fill verified\n");
    return 0;
}
