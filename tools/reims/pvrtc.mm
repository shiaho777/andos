#import "pvrtc.h"
#include "hk_pvrtc_data.h"
#import <dispatch/dispatch.h>

@implementation HKPVKernels
@end

static HKPVKernels *hkPVLoad(id<MTLDevice> device) {
    static NSMapTable<id<MTLDevice>, HKPVKernels *> *cache;
    static dispatch_once_t once;
    dispatch_once(&once, ^{
        cache = [NSMapTable weakToWeakObjectsMapTable];
    });
    @synchronized (cache) {
        HKPVKernels *pipelines = [cache objectForKey:device];
        if (pipelines) return pipelines;
        dispatch_data_t data = dispatch_data_create(hkPVBytes, sizeof(hkPVBytes),
            dispatch_get_global_queue(QOS_CLASS_DEFAULT, 0), ^{});
        NSError *error = nil;
        id<MTLLibrary> library = [device newLibraryWithData:data error:&error];
        id<MTLFunction> decode = [library newFunctionWithName:@"hkPVDecode"];
        id<MTLFunction> layout = [library newFunctionWithName:@"hkPVLayout"];
        if (!decode || !layout) {
            NSLog(@"HakiOS PVRTC library unavailable %@", error);
            return nil;
        }
        pipelines = [HKPVKernels new];
        pipelines.decode = [device newComputePipelineStateWithFunction:decode error:&error];
        if (pipelines.decode)
            pipelines.layout = [device newComputePipelineStateWithFunction:layout error:&error];
        if (!pipelines.decode || !pipelines.layout) {
            NSLog(@"HakiOS PVRTC pipeline unavailable %@", error);
            return nil;
        }
        [cache setObject:pipelines forKey:device];
        return pipelines;
    }
}

@implementation HKPVTexture

- (HKPVGrid)gridForLevel:(NSUInteger)level slice:(NSUInteger)slice {
    HKPVGrid grid = {};
    grid.span = (_format & 2) ? 4 : 8;
    grid.alpha = (_format & 4) != 0;
    grid.base = uint32_t((_base + slice * _sliceBytes) / 8);
    for (NSUInteger i = 0; i <= level; i++) {
        grid.width = std::max(1u, uint32_t(_width >> i));
        grid.height = std::max(1u, uint32_t(_height >> i));
        grid.columns = std::max(2u, grid.width / grid.span);
        grid.rows = std::max(2u, grid.height / 4);
        if (i < level) grid.base += grid.columns * grid.rows;
    }
    return grid;
}

- (HKPVTexture *)view:(MTLPixelFormat)format level:(NSUInteger)level slice:(NSUInteger)slice {
    HKPVGrid grid = [self gridForLevel:level slice:slice];
    HKPVTexture *view = [HKPVTexture new];
    view.kernels = _kernels;
    view.raw = _raw;
    view.format = format;
    view.width = grid.width;
    view.height = grid.height;
    view.base = NSUInteger(grid.base) * 8;
    view.sliceBytes = _sliceBytes;
    return view;
}
@end

RgfxTexture *hkPVNewTexture(id<MTLDevice> device, MTLTextureDescriptor *desc,
                            id<MTLHeap> heap, NSUInteger offset) {
    const NSUInteger w = desc.width, h = desc.height;
    const MTLTextureType type = desc.textureType;
    const bool cube = type == MTLTextureTypeCube || type == MTLTextureTypeCubeArray;
    if (!cube && type != MTLTextureType2D && type != MTLTextureType2DArray) return nil;
    if (!w || !h || w > 16384 || h > 16384 || (w & (w - 1)) || (h & (h - 1)) ||
        (cube && w != h) || desc.depth != 1 || desc.sampleCount != 1 ||
        !desc.arrayLength || desc.arrayLength > 2048 || !desc.mipmapLevelCount ||
        desc.mipmapLevelCount > 15 || !(std::max(w, h) >> (desc.mipmapLevelCount - 1)) ||
        (desc.usage & (MTLTextureUsageShaderWrite | MTLTextureUsageRenderTarget)) ||
        (desc.storageMode != MTLStorageModeShared && desc.storageMode != MTLStorageModePrivate))
        return nil;
    if ((type == MTLTextureTypeCube || type == MTLTextureType2D) && desc.arrayLength != 1) return nil;
    HKPVTexture *state = [HKPVTexture new];
    state.width = w;
    state.height = h;
    state.format = desc.pixelFormat;
    HKPVGrid last = [state gridForLevel:desc.mipmapLevelCount - 1 slice:0];
    state.sliceBytes = NSUInteger(last.base) * 8 + last.bytes();
    NSUInteger length = state.sliceBytes * desc.arrayLength * (cube ? 6 : 1);
    if (length > device.maxBufferLength || length > UINT32_MAX) return nil;
    state.kernels = hkPVLoad(device);
    if (!state.kernels) return nil;
    state.raw = [device newBufferWithLength:length options:MTLResourceStorageModePrivate];
    if (!state.raw) return nil;
    MTLTextureDescriptor *physical = hkPVDescriptor(desc);
    RgfxTexture *texture;
    if (!heap) texture = (RgfxTexture *)[device newTextureWithDescriptor:physical];
    else if (offset == NSNotFound) texture = (RgfxTexture *)[heap newTextureWithDescriptor:physical];
    else texture = (RgfxTexture *)[heap newTextureWithDescriptor:physical offset:offset];
    texture.hkPV = state;
    return texture;
}
