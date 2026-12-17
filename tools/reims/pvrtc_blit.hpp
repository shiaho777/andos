#pragma once
#import "pvrtc.h"

struct HKPVBlit {
    std::shared_ptr<RgfxUploadArena> uploads;
    RgfxUploadCursor cursor = {};
    id<MTLBuffer> scratch = nil;

    bool dispatch(RgfxEncoder *enc, id<MTLComputePipelineState> pipeline,
                  id<MTLBuffer> src, id<MTLBuffer> dst, const HKPVGrid &grid,
                  uint32_t width, uint32_t height) {
        __unsafe_unretained id<MTLBuffer> buffer = nil;
        uint64_t offset = 0;
        if (!rgfxPutBytes(uploads.get(), cursor, &grid, sizeof(grid), &buffer, &offset)) return false;
        enc->endEncoder();
        enc->beginComputePass();
        enc->computeSetComputePipelineState(rgfxNamed(enc, pipeline));
        RgfxComputeBufferBinding bindings[3] = {};
        bindings[0].buffer_obj_id = rgfxReads(enc, src);
        bindings[1].buffer_obj_id = rgfxWrites(enc, dst);
        bindings[2].buffer_obj_id = rgfxReads(enc, buffer);
        bindings[2].offset = offset;
        enc->computeSetBuffers(0, bindings, 3);
        enc->computeDispatchThreadgroups((width + 7) / 8, (height + 3) / 4, 1, 8, 4, 1);
        enc->endEncoder();
        enc->beginBlitPass();
        return true;
    }

    bool transfer(RgfxEncoder *enc, id<MTLTexture> texture, NSUInteger level, NSUInteger slice,
                  MTLRegion region, id<MTLBuffer> buffer, NSUInteger offset, NSUInteger rowBytes,
                  MTLBlitOption options, bool readback) {
        HKPVTexture *state = hkPVOf(texture);
        if (!state) return false;
        if (level >= texture.mipmapLevelCount || slice >= hkPVSlices(texture) ||
            (options != MTLBlitOptionNone && options != MTLBlitOptionRowLinearPVRTC)) {
            NSLog(@"HakiOS PVRTC invalid subresource or transfer options");
            return true;
        }
        HKPVGrid grid = [state gridForLevel:level slice:slice];
        const bool linear = options == MTLBlitOptionRowLinearPVRTC;
        const NSUInteger packed = grid.columns * 8;
        const NSUInteger stride = linear && rowBytes ? rowBytes : packed;
        const NSUInteger length = buffer.length;
        if (!grid.matches(region) || offset > length || stride < packed || stride > UINT32_MAX ||
            (offset & 7) || (stride & 7) || offset > UINT32_MAX ||
            (grid.rows - 1) * stride + packed > length - offset) {
            NSLog(@"HakiOS PVRTC requires one complete mip level and a valid buffer range");
            return true;
        }
        const uint32_t row = grid.width * 4;
        const uint32_t rows = std::min(grid.height, (8u << 20) / row);
        if (!readback && scratch.length < row * rows) {
            scratch = [texture.device newBufferWithLength:row * rows options:MTLResourceStorageModePrivate];
            if (!scratch) {
                NSLog(@"HakiOS PVRTC staging allocation failed");
                return true;
            }
        }
        NSUInteger rawOffset = NSUInteger(grid.base) * 8;
        if (linear) {
            grid.stride = uint32_t(stride / 8);
            grid.linearBase = uint32_t(offset / 8);
            grid.reverse = readback;
            if (!dispatch(enc, state.kernels.layout, readback ? state.raw : buffer,
                          readback ? buffer : state.raw, grid, grid.columns, grid.rows)) return true;
        } else if (readback) {
            enc->blitCopyBufferToBuffer(rgfxReads(enc, state.raw), rgfxWrites(enc, buffer),
                                        rawOffset, offset, grid.bytes());
        } else {
            enc->blitCopyBufferToBuffer(rgfxReads(enc, buffer), rgfxWrites(enc, state.raw),
                                        offset, rawOffset, grid.bytes());
        }
        if (readback) return true;
        for (uint32_t y = 0; y < grid.height; y += rows) {
            uint32_t count = std::min(rows, grid.height - y);
            grid.firstRow = y;
            if (!dispatch(enc, state.kernels.decode, state.raw, scratch, grid, grid.width, count))
                return true;
            enc->blitCopyBufferToTexture(rgfxReads(enc, scratch), rgfxWrites(enc, texture),
                                         0, row, row * count, grid.width, count, 1,
                                         slice, level, 0, y, 0);
        }
        return true;
    }
};

static bool hkPVCopy(RgfxEncoder *enc, id<MTLTexture> source, NSUInteger srcLevel, NSUInteger srcSlice,
                     id<MTLTexture> destination, NSUInteger dstLevel, NSUInteger dstSlice,
                     NSUInteger levels, NSUInteger slices, const MTLRegion *region, MTLOrigin origin) {
    HKPVTexture *a = hkPVOf(source);
    HKPVTexture *b = hkPVOf(destination);
    if (!a && !b) return true;
    if (!a || !b || (a.format ^ b.format) > 1 || !levels || !slices ||
        origin.x || origin.y || origin.z ||
        srcLevel >= source.mipmapLevelCount || dstLevel >= destination.mipmapLevelCount ||
        levels > source.mipmapLevelCount - srcLevel || levels > destination.mipmapLevelCount - dstLevel ||
        srcSlice >= hkPVSlices(source) || dstSlice >= hkPVSlices(destination) ||
        slices > hkPVSlices(source) - srcSlice || slices > hkPVSlices(destination) - dstSlice) return false;
    HKPVGrid src = [a gridForLevel:srcLevel slice:srcSlice];
    HKPVGrid dst = [b gridForLevel:dstLevel slice:dstSlice];
    if (src.width != dst.width || src.height != dst.height || (region && !src.matches(*region))) return false;
    HKPVGrid last = [a gridForLevel:srcLevel + levels - 1 slice:srcSlice];
    NSUInteger bytes = NSUInteger(last.base - src.base) * 8 + last.bytes();
    for (NSUInteger i = 0; i < slices; i++) {
        enc->blitCopyBufferToBuffer(rgfxReads(enc, a.raw), rgfxWrites(enc, b.raw),
                                    NSUInteger(src.base) * 8 + i * a.sliceBytes,
                                    NSUInteger(dst.base) * 8 + i * b.sliceBytes, bytes);
    }
    return true;
}
