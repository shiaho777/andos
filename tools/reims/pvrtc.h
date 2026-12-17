#pragma once
#import <Metal/Metal.h>
#import "RgfxTexture.h"
#include <algorithm>

struct HKPVGrid {
    uint32_t width, height, columns, rows;
    uint32_t span, alpha, base, stride;
    uint32_t linearBase, reverse, firstRow;

    NSUInteger bytes() const { return NSUInteger(columns) * rows * 8; }
    bool matches(MTLRegion region) const {
        return !region.origin.x && !region.origin.y && !region.origin.z &&
               region.size.width == width && region.size.height == height && region.size.depth == 1;
    }
};

static inline bool hkPVFormat(MTLPixelFormat format) {
    return format >= MTLPixelFormatPVRTC_RGB_2BPP && format <= MTLPixelFormatPVRTC_RGBA_4BPP_sRGB;
}

static inline MTLPixelFormat hkPVBacking(MTLPixelFormat format) {
    return (format & 1) ? MTLPixelFormatRGBA8Unorm_sRGB : MTLPixelFormatRGBA8Unorm;
}

@interface HKPVKernels : NSObject
@property(nonatomic, strong) id<MTLComputePipelineState> layout;
@property(nonatomic, strong) id<MTLComputePipelineState> decode;
@end

@interface HKPVTexture : NSObject
@property(nonatomic, strong) HKPVKernels *kernels;
@property(nonatomic, strong) id<MTLBuffer> raw;
@property(nonatomic) MTLPixelFormat format;
@property(nonatomic) NSUInteger width;
@property(nonatomic) NSUInteger height;
@property(nonatomic) NSUInteger base;
@property(nonatomic) NSUInteger sliceBytes;
- (HKPVGrid)gridForLevel:(NSUInteger)level slice:(NSUInteger)slice;
- (HKPVTexture *)view:(MTLPixelFormat)format level:(NSUInteger)level slice:(NSUInteger)slice;
@end

static inline HKPVTexture *hkPVOf(id<MTLTexture> texture) {
    return [texture isKindOfClass:[RgfxTexture class]] ? ((RgfxTexture *)texture).hkPV : nil;
}

static inline NSUInteger hkPVSlices(id<MTLTexture> texture) {
    MTLTextureType type = texture.textureType;
    return texture.arrayLength * ((type == MTLTextureTypeCube || type == MTLTextureTypeCubeArray) ? 6 : 1);
}

static inline MTLTextureDescriptor *hkPVDescriptor(MTLTextureDescriptor *desc) {
    MTLTextureDescriptor *physical = [desc copy];
    physical.pixelFormat = hkPVBacking(desc.pixelFormat);
    return physical;
}

RgfxTexture *hkPVNewTexture(id<MTLDevice> device, MTLTextureDescriptor *desc,
                            id<MTLHeap> heap = nil, NSUInteger offset = NSNotFound) NS_RETURNS_RETAINED;
