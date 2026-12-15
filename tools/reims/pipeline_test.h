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
