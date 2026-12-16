#pragma once
#import <Foundation/Foundation.h>
#import <CoreMedia/CoreMedia.h>
#include "avc_clip.h"

static CMVideoFormatDescriptionRef avcFormat(unsigned *slice)
{
    AvcUnit unit;
    unsigned length = avcMakeUnit(&unit, 0);
    const uint8_t *sets[2] = {unit.data + 4};
    size_t sizes[2];
    unsigned count = 0;
    for (unsigned i = 4; i + 4 < length; ++i) {
        if (memcmp(unit.data + i, "\0\0\0\1", 4)) continue;
        sizes[count] = unit.data + i - sets[count];
        if (++count == 2) {
            *slice = i + 4;
            break;
        }
        sets[count] = unit.data + i + 4;
    }
    CMVideoFormatDescriptionRef base, format = NULL;
    if (count != 2 || CMVideoFormatDescriptionCreateFromH264ParameterSets(NULL, count, sets, sizes, 2, &base))
        return NULL;
    NSMutableDictionary *attrs = [(__bridge NSDictionary *)CMFormatDescriptionGetExtensions(base) mutableCopy];
    attrs[(__bridge NSString *)kCMFormatDescriptionExtension_YCbCrMatrix] =
        (__bridge NSString *)kCVImageBufferYCbCrMatrix_ITU_R_709_2;
    CMVideoDimensions size = CMVideoFormatDescriptionGetDimensions(base);
    CFRelease(base);
    if (size.width != AvcWidth || size.height != AvcHeight ||
        CMVideoFormatDescriptionCreate(NULL, kCMVideoCodecType_H264, size.width, size.height,
                                       (__bridge CFDictionaryRef)attrs, &format)) return NULL;
    return format;
}

static CMSampleBufferRef avcTimedSample(CMVideoFormatDescriptionRef format, unsigned slice, unsigned frame,
                                        int delta, CMSampleTimingInfo timing)
{
    AvcUnit unit;
    unsigned offset = frame ? 4 : slice;
    unsigned bytes = avcMakeUnit(&unit, frame) - offset;
    unsigned size = bytes + delta;
    const uint8_t header[] = {0, 2, 9, 0xf0, size >> 8, size & 255};
    size_t length = bytes + sizeof(header);
    CMBlockBufferRef block;
    if (CMBlockBufferCreateEmpty(NULL, 2, 0, &block)) return NULL;
    CMSampleBufferRef sample = NULL;
    if (!CMBlockBufferAppendMemoryBlock(block, NULL, 5, kCFAllocatorDefault, NULL, 0, 5, kCMBlockBufferAssureMemoryNowFlag) &&
        !CMBlockBufferAppendMemoryBlock(block, NULL, length - 5, kCFAllocatorDefault, NULL, 0, length - 5,
                                        kCMBlockBufferAssureMemoryNowFlag) &&
        !CMBlockBufferReplaceDataBytes(header, block, 0, sizeof(header)) &&
        !CMBlockBufferReplaceDataBytes(unit.data + offset, block, sizeof(header), bytes) &&
        !CMBlockBufferIsRangeContiguous(block, 0, length))
        CMSampleBufferCreateReady(NULL, block, format, 1, 1, &timing, 1, &length, &sample);
    CFRelease(block);
    return sample;
}
