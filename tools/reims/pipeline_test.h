@protocol HKTestPipelineLibrary <NSObject>
@property(nonatomic, readonly) id<MTLDevice> device;
@property(nonatomic, readonly) NSArray<NSString *> *pipelineNames;
@property(nonatomic) BOOL disableRunTimeCompilation;
- (MTLRenderPipelineDescriptor *)newRenderPipelineDescriptorWithName:(NSString *)name error:(NSError **)error;
- (id<MTLRenderPipelineState>)newRenderPipelineStateWithName:(NSString *)name options:(MTLPipelineOption)options
                                                 reflection:(MTLAutoreleasedRenderPipelineReflection *)reflection
                                                      error:(NSError **)error;
- (id)newComputePipelineDescriptorWithName:(NSString *)name error:(NSError **)error;
@end

@protocol HKTestPipelineDevice <MTLDevice>
- (id<HKTestPipelineLibrary>)newPipelineLibraryWithFilePath:(NSString *)path error:(NSError **)error;
@end

static BOOL checkLibrary(id<HKTestPipelineDevice> device, NSString *framework, NSString *archive, NSUInteger count,
                         NSString *pipeline, NSString *vertex, NSString *fragment)
{
    NSString *path = [NSString stringWithFormat:@"/System/Library/%@.framework/%@.pipelinelib", framework, archive];
    NSError *error = nil;
    id<HKTestPipelineLibrary> library = [device newPipelineLibraryWithFilePath:path error:&error];
    if (library.device != device || library.pipelineNames.count != count ||
        [NSSet setWithArray:library.pipelineNames].count != count) return NO;
    if ([library newRenderPipelineDescriptorWithName:@"missing" error:&error] || !error) return NO;
    error = nil;
    if ([library newComputePipelineDescriptorWithName:pipeline error:&error] || !error) return NO;
    library.disableRunTimeCompilation = YES;
    if ([framework.lastPathComponent isEqualToString:@"RenderBox"]) {
        error = nil;
        if ([library newRenderPipelineDescriptorWithName:pipeline error:&error] || !error) return NO;
        library.disableRunTimeCompilation = NO;
    }
    NSUInteger genericStates = 0;
    NSUInteger specializedFallbacks = 0;
    for (NSString *name in library.pipelineNames) @autoreleasepool {
        NSError *failure = nil;
        MTLRenderPipelineDescriptor *descriptor = [library newRenderPipelineDescriptorWithName:name error:&failure];
        if (descriptor.vertexFunction.functionType != MTLFunctionTypeVertex ||
            descriptor.fragmentFunction.functionType != MTLFunctionTypeFragment ||
            !descriptor.colorAttachments[0].pixelFormat || failure) {
            printf("reims: could not resolve %s %s\n", name.UTF8String, failure.description.UTF8String ?: "");
            return NO;
        }
        BOOL generic = [descriptor.vertexFunction.name isEqualToString:@"fixed_vert_lph_gen"];
        BOOL rings = [framework.lastPathComponent isEqualToString:@"ActivityRingsUI"];
        if (generic || (rings && ![name isEqualToString:pipeline])) {
            id<MTLRenderPipelineState> state = [library newRenderPipelineStateWithName:name options:0
                                                                          reflection:NULL error:&failure];
            if (generic && [name hasPrefix:@"PBGRA"] && !state && failure) {
                printf("reims: QuartzCore specialized fallback: %s\n", name.UTF8String);
                ++specializedFallbacks;
                continue;
            }
            if (state.device != device || failure) {
                printf("reims: could not create %s %s\n", name.UTF8String, failure.description.UTF8String ?: "");
                return NO;
            }
            if (generic) ++genericStates;
        }
    }
    if ([framework.lastPathComponent isEqualToString:@"QuartzCore"]) {
        if (genericStates + specializedFallbacks != 24 || specializedFallbacks > 2) return NO;
        printf("reims: verified %lu QuartzCore generic states and %lu specialized fallbacks\n",
               (unsigned long)genericStates, (unsigned long)specializedFallbacks);
    }
    MTLRenderPipelineDescriptor *a = [library newRenderPipelineDescriptorWithName:pipeline error:NULL];
    a.colorAttachments[0].pixelFormat = MTLPixelFormatInvalid;
    MTLRenderPipelineDescriptor *b = [library newRenderPipelineDescriptorWithName:pipeline error:NULL];
    if (b.colorAttachments[0].pixelFormat != MTLPixelFormatBGRA8Unorm ||
        ![b.vertexFunction.name isEqualToString:vertex] || ![b.fragmentFunction.name isEqualToString:fragment]) return NO;
    error = nil;
    id<MTLRenderPipelineState> state = [library newRenderPipelineStateWithName:pipeline options:0
                                                                  reflection:NULL error:&error];
    if (state.device != device || error) return NO;
    if ([framework.lastPathComponent isEqualToString:@"RenderBox"]) {
        NSString *name = @"34121e00000000:1";
        MTLRenderPipelineDescriptor *desc = [library newRenderPipelineDescriptorWithName:name error:&error];
        if (desc.colorAttachments[0].pixelFormat != (MTLPixelFormat)542 || error) return NO;
        state = [library newRenderPipelineStateWithName:name options:0 reflection:NULL error:&error];
        if (state.device != device || error) return NO;
        printf("reims: RenderBox RGB8_444_2P pipeline verified\n");
    }
    printf("reims: verified %lu %s descriptors\n", (unsigned long)count, framework.lastPathComponent.UTF8String);
    return YES;
}

static id<MTLLibrary> vectorKitLibrary(id<MTLDevice> device, NSString *file, NSUInteger vertices,
                                      NSUInteger fragments, NSUInteger kernels)
{
    NSString *path = [@"/System/Library/PrivateFrameworks/VectorKit.framework" stringByAppendingPathComponent:file];
    NSData *bytes = [NSData dataWithContentsOfFile:path];
    if (!bytes.length) return nil;
    dispatch_data_t data = dispatch_data_create(bytes.bytes, bytes.length, NULL, DISPATCH_DATA_DESTRUCTOR_DEFAULT);
    NSError *error = nil;
    id<MTLLibrary> library = [device newLibraryWithData:data error:&error];
    if (library.device != device || error) {
        printf("reims: could not load VectorKit %s %s\n", file.UTF8String, error.description.UTF8String ?: "");
        return nil;
    }
    NSArray<NSString *> *names = library.functionNames;
    if (names.count != vertices + fragments + kernels || [NSSet setWithArray:names].count != names.count) return nil;
    NSUInteger vertexCount = 0, fragmentCount = 0, kernelCount = 0;
    for (NSString *name in names) @autoreleasepool {
        id<MTLFunction> function = [library newFunctionWithName:name];
        if (function.device != device || ![function.name isEqualToString:name]) return nil;
        switch (function.functionType) {
            case MTLFunctionTypeVertex: ++vertexCount; break;
            case MTLFunctionTypeFragment: ++fragmentCount; break;
            case MTLFunctionTypeKernel: ++kernelCount; break;
            default: return nil;
        }
    }
    if (vertexCount != vertices || fragmentCount != fragments || kernelCount != kernels) return nil;
    printf("reims: verified %lu VectorKit functions in %s\n", (unsigned long)names.count, file.UTF8String);
    return library;
}

static BOOL checkVectorKit(id<MTLCommandQueue> queue, id<MTLBuffer> output)
{
    id<MTLDevice> device = queue.device;
    if (!vectorKitLibrary(device, @"default.metallib", 141, 166, 2)) return NO;
    id<MTLLibrary> alloy = vectorKitLibrary(device, @"metal_libraries/AlloyCommonLibrary.metallib", 5, 8, 0);
    if (!alloy) return NO;
    MTLRenderPipelineDescriptor *pipeline = [MTLRenderPipelineDescriptor new];
    pipeline.vertexFunction = [alloy newFunctionWithName:@"Clear::clear_vertex"];
    pipeline.fragmentFunction = [alloy newFunctionWithName:@"Clear::clear_fragment"];
    pipeline.vertexDescriptor = [MTLVertexDescriptor vertexDescriptor];
    pipeline.vertexDescriptor.attributes[0].format = MTLVertexFormatFloat2;
    pipeline.vertexDescriptor.layouts[0].stride = 2 * sizeof(float);
    pipeline.colorAttachments[0].pixelFormat = MTLPixelFormatRGBA8Unorm;
    NSError *error = nil;
    id<MTLRenderPipelineState> state = [device newRenderPipelineStateWithDescriptor:pipeline error:&error];
    if (!state || error) {
        printf("reims: VectorKit clear pipeline failed %s\n", error.description.UTF8String ?: "");
        return NO;
    }
    MTLTextureDescriptor *desc = [MTLTextureDescriptor texture2DDescriptorWithPixelFormat:MTLPixelFormatRGBA8Unorm
                                                                                   width:64 height:16 mipmapped:NO];
    desc.usage = MTLTextureUsageRenderTarget;
    desc.storageMode = MTLStorageModePrivate;
    id<MTLTexture> texture = [device newTextureWithDescriptor:desc];
    if (!texture || output.length < 4096 || !output.contents) return NO;
    memset(output.contents, 0xa5, 4096);
    MTLRenderPassDescriptor *pass = [MTLRenderPassDescriptor renderPassDescriptor];
    pass.colorAttachments[0].texture = texture;
    pass.colorAttachments[0].loadAction = MTLLoadActionClear;
    pass.colorAttachments[0].storeAction = MTLStoreActionStore;
    pass.colorAttachments[0].clearColor = MTLClearColorMake(0, 0, 0, 1);
    id<MTLCommandBuffer> command = [queue commandBuffer];
    id<MTLRenderCommandEncoder> draw = [command renderCommandEncoderWithDescriptor:pass];
    const float triangle[] = {-1, -1, 3, -1, -1, 3};
    const float constants[8] = {1, 0.25f, 0.75f, 1, 0.5f};
    [draw setRenderPipelineState:state];
    [draw setVertexBytes:triangle length:sizeof(triangle) atIndex:0];
    [draw setVertexBytes:constants length:sizeof(constants) atIndex:1];
    [draw setFragmentBytes:constants length:sizeof(constants) atIndex:0];
    [draw setScissorRect:(MTLScissorRect){8, 2, 48, 12}];
    [draw drawPrimitives:MTLPrimitiveTypeTriangle vertexStart:0 vertexCount:3];
    [draw endEncoding];
    id<MTLBlitCommandEncoder> blit = [command blitCommandEncoder];
    readFrame(blit, texture, output);
    [blit endEncoding];
    if (!finish(command)) return NO;
    const uint32_t *pixels = output.contents;
    for (unsigned y = 0; y < 16; ++y) for (unsigned x = 0; x < 64; ++x) {
        uint32_t expected = x >= 8 && x < 56 && y >= 2 && y < 14 ? 0xffbf40ffu : 0xff000000u;
        if (pixels[y * 64 + x] != expected) {
            printf("reims: VectorKit clear (%u,%u) expected %08x got %08x\n", x, y, expected, pixels[y * 64 + x]);
            return NO;
        }
    }
    printf("reims: VectorKit clear verified across 1024 pixels\n");
    return YES;
}

static BOOL checkPipelineLibraries(id<MTLDevice> metal)
{
    id<HKTestPipelineDevice> device = (id<HKTestPipelineDevice>)metal;
    for (NSString *path in @[@"/redwood/lib/missing.pipelinelib", @"/redwood/lib/invalid.pipelinelib"]) {
        NSError *error = nil;
        if ([device newPipelineLibraryWithFilePath:path error:&error] || !error) return NO;
    }
    if (!checkLibrary(device, @"Frameworks/QuartzCore", @"default", 1079, @"PBGRAXm_A2Xhf",
                      @"fixed_vert_lph_spc", @"fixed_frag_lph_cph")) return NO;
    if (!checkLibrary(device, @"PrivateFrameworks/RenderBox", @"default", 15, @"34105000000000:1",
                      @"uber_vertex", @"uber_fragment")) return NO;
    if (!checkLibrary(device, @"PrivateFrameworks/ActivityRingsUI", @"ARUIPrecompiledPipeline", 7,
                      @"ARUIRingsEmptyState", @"vertex_shader", @"fragment_emptycolor")) return NO;
    printf("reims: pipeline libraries verified\n");
    return YES;
}
