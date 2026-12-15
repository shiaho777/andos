#import <Foundation/Foundation.h>
#import <Metal/Metal.h>
#include <stdio.h>
#include <string.h>

static BOOL finish(id<MTLCommandBuffer> command)
{
    [command commit];
    [command waitUntilCompleted];
    if (command.status == MTLCommandBufferStatusCompleted) return YES;
    NSLog(@"%@", command.error);
    return NO;
}

#include "xr_mip_test.h"
#include "xr_write_test.h"
#include "xr_transfer_test.h"

int main(int argc, const char **argv)
{
    @autoreleasepool {
        BOOL full = argc == 3 && strcmp(argv[2], "--full-551") == 0;
        if (argc != 2 && !full) {
            fprintf(stderr, "Usage: %s tools/reims [--full-551]\n", argv[0]);
            return 2;
        }
        id<MTLDevice> device = MTLCreateSystemDefaultDevice();
        id<MTLCommandQueue> queue = [device newCommandQueue];
        if (!queue) return 1;
        NSLog(@"%@", device.name);
        NSString *directory = [NSString stringWithUTF8String:argv[1]];
        NSMutableString *source = [NSMutableString string];
        NSError *error = nil;
        for (NSString *name in @[@"check.metal", @"xr_fetch.metal", @"xr_write.metal"]) {
            NSString *path = [directory stringByAppendingPathComponent:name];
            NSString *text = [NSString stringWithContentsOfFile:path encoding:NSUTF8StringEncoding error:&error];
            if (!text) {
                NSLog(@"%@", error);
                return 1;
            }
            [source appendFormat:@"%@\n", text];
        }
        id<MTLLibrary> lib = [device newLibraryWithSource:source options:nil error:&error];
        if (!lib) {
            NSLog(@"%@", error);
            return 1;
        }
        BOOL ok = checkXRMips(queue, lib, lib, 551, 1);
        if (full) ok &= checkXRMips(queue, lib, lib, 551, 7);
        ok &= checkXRMips(queue, lib, lib, 553, 7);
        ok &= checkXRMips(queue, lib, lib, 555, 7);
        for (unsigned code = 551; code <= 555; code += 2) ok &= checkXRWrites(queue, lib, lib, code);
        for (unsigned code = 553; code <= 555; code += 2) ok &= checkXRTransfers(queue, lib, code);
        return ok ? 0 : 1;
    }
}
