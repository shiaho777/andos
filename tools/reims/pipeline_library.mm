#import "RgfxMetalDevice.h"
#import "RgfxMetalError.h"
#import <CommonCrypto/CommonDigest.h>
#include <vector>
#include <algorithm>
#import "pipeline_archives.h"
#import "pipeline_record.h"

@protocol HKPipelineDecoder
- (MTLRenderPipelineDescriptor *)newRenderPipelineDescriptorWithSerializedData:(dispatch_data_t)data
                                                      deserializationContext:(id)context;
@end

static NSError *pipelineError(NSString *message)
{
    return RgfxMakeError(RgfxMetalErrorInvalidDescriptor, message);
}

static NSData *archiveFile(NSString *path, NSError **error)
{
    NSDictionary *attrs = [NSFileManager.defaultManager attributesOfItemAtPath:path error:error];
    if (!attrs) return nil;
    if (![attrs.fileType isEqualToString:NSFileTypeRegular] || attrs.fileSize > 32 * 1024 * 1024) {
        if (error) *error = pipelineError(@"Unexpected pipeline library file");
        return nil;
    }
    return [NSData dataWithContentsOfFile:path options:0 error:error];
}

static bool matches(NSData *data, NSUInteger size, NSString *digest)
{
    if (data.length != size) return false;
    unsigned char hash[CC_SHA256_DIGEST_LENGTH];
    CC_SHA256(data.bytes, (CC_LONG)data.length, hash);
    char hex[2 * sizeof(hash) + 1];
    for (size_t i = 0; i < sizeof(hash); ++i) snprintf(hex + 2 * i, 3, "%02x", hash[i]);
    return [digest isEqualToString:@(hex)];
}

static NSDictionary<NSString *, NSNumber *> *inferredNames(HKRecord table, bool compute)
{
    NSMutableDictionary *names = [NSMutableDictionary dictionary];
    NSMutableSet *duplicates = [NSMutableSet set];
    for (uint32_t i = 0; i < table.word(); ++i) {
        HKRecord record = table.item(i);
        HKRecord field = record.tail(record.property(0));
        NSString *name = compute ? (field.reference() ? field.field(0).text() : nil) : field.text();
        if (!name) continue;
        if (names[name]) [duplicates addObject:name];
        names[name] = @(i);
    }
    [names removeObjectsForKeys:duplicates.allObjects];
    return [names copy];
}

@interface HKPipelineFunctions : NSObject
@property(nonatomic, strong) id<MTLLibrary> library;
@property(nonatomic, copy) NSDictionary<NSString *, NSNumber *> *indices;
@property(nonatomic, strong) NSCache<NSString *, id<MTLFunction>> *cache;
@property(nonatomic, strong) NSData *descriptors;
@property(nonatomic, strong) NSData *archive;
@property(nonatomic) BOOL renderBox;
- (BOOL)indexFunctions;
- (id<MTLFunction>)function:(HKRecord)reference allowSpecialization:(BOOL)allowed error:(NSError **)error;
@end

@implementation HKPipelineFunctions {
    std::vector<uint32_t> _offsets;
}

- (BOOL)indexFunctions
{
    HKRecord table = HKRecord::from(_descriptors).item(Functions);
    if (!table.table()) return NO;
    HKRecord archive = HKRecord::from(_archive);
    uint32_t offset = 0;
    if (_archive) {
        if (archive.size < 40 || memcmp(archive.data, "LPPM", 4) ||
            archive.word(16) != archive.size || archive.word(20) || archive.word(36)) return NO;
        offset = archive.word(32);
        if (offset < 40 || offset > archive.size) return NO;
    }
    _offsets.reserve(table.word());
    for (uint32_t i = 0; i < table.word(); ++i) {
        HKRecord spec = table.item(i);
        HKRecord function = spec.tail(spec.property(0));
        if (!function.reference()) return NO;
        NSString *entry = function.field(0).text();
        if (!_archive || (_renderBox && [entry isEqualToString:@"uber_vertex"])) {
            if (!spec.tail(spec.property(1)).table()) return NO;
            _offsets.push_back(0);
            continue;
        }
        HKRecord code = archive.tail(offset);
        if (code.size < 24 || memcmp(code.data, "MTLB", 4) || code.word(20)) return NO;
        uint32_t length = code.word(16);
        if (length < 24 || length > code.size) return NO;
        _offsets.push_back(offset);
        offset += length;
    }
    return offset == archive.size;
}

- (id<MTLFunction>)function:(HKRecord)reference allowSpecialization:(BOOL)allowed error:(NSError **)error
{
    if (!reference.reference()) return nil;
    NSString *name = reference.field(0).text();
    bool direct = reference.field(1).word() == 1;
    NSString *key = [(direct ? @"d:" : @"s:") stringByAppendingString:name];
    id<MTLFunction> function = [_cache objectForKey:key];
    if (function) return function;
    if (direct) {
        function = [_library newFunctionWithName:name];
    } else {
        NSNumber *index = _indices[name];
        if (!index || index.unsignedIntValue >= _offsets.size()) return nil;
        HKRecord spec = HKRecord::from(_descriptors).item(Functions).item(index.unsignedIntValue);
        NSString *entry = spec.tail(spec.property(0)).field(0).text();
        uint32_t offset = _offsets[index.unsignedIntValue];
        if (offset) {
            HKRecord code = HKRecord::from(_archive).tail(offset);
            dispatch_data_t data = dispatch_data_create(code.data, code.word(16), nil, DISPATCH_DATA_DESTRUCTOR_DEFAULT);
            id<MTLLibrary> specialized = [_library.device newLibraryWithData:data error:error];
            function = [specialized newFunctionWithName:entry];
        } else if (allowed) {
            MTLFunctionConstantValues *values = functionConstants(spec.tail(spec.property(1)));
            if (!values) {
                if (error) *error = pipelineError(@"Unsupported function constants");
                return nil;
            }
            function = [_library newFunctionWithName:entry constantValues:values error:error];
        } else if (error) {
            *error = pipelineError(@"Metal function specialization disabled");
        }
    }
    if (function) [_cache setObject:function forKey:key];
    return function;
}
@end

@interface HKPipelineContext : NSObject
@property(nonatomic, strong) HKPipelineFunctions *functions;
@property(nonatomic) HKRecord record;
@property(nonatomic) BOOL allowSpecialization;
@property(nonatomic, strong) NSError *error;
@end

@implementation HKPipelineContext
- (id<MTLFunction>)functionWithFunctionRef:(uint32_t)offset
{
    NSError *error = nil;
    id<MTLFunction> function = [_functions function:_record.tail(offset) allowSpecialization:_allowSpecialization error:&error];
    if (!function && !_error) _error = error ?: pipelineError(@"Missing pipeline function");
    return function;
}
@end

@interface HKPipelineLibrary : NSObject
@property(nonatomic, readonly) id<MTLDevice> device;
@property(nonatomic, copy) NSString *label;
@property(atomic) BOOL disableRunTimeCompilation;
@property(nonatomic, readonly) NSArray<NSString *> *pipelineNames;
@end

@implementation HKPipelineLibrary {
    NSData *_data;
    HKPipelineFunctions *_functions;
    NSDictionary<NSString *, NSNumber *> *_renders;
    NSDictionary<NSString *, NSNumber *> *_computes;
    NSString *_framework;
    BOOL _bundled;
    BOOL _reported;
    BOOL _reportedRGB444;
}

- (instancetype)initWithDevice:(id<MTLDevice>)device path:(NSString *)path error:(NSError **)error
{
    if (!(self = [super init])) return nil;
    if (![path isKindOfClass:NSString.class] || !path.length ||
        ![device respondsToSelector:@selector(newRenderPipelineDescriptorWithSerializedData:deserializationContext:)]) {
        if (error) *error = pipelineError(@"Invalid pipeline library path or unavailable Metal decoder");
        return nil;
    }
    NSString *parent = path.stringByDeletingLastPathComponent;
    NSString *framework = parent.lastPathComponent.stringByDeletingPathExtension;
    const HKPipelineArchive *known = nullptr;
    for (const auto &entry : hkPipelineArchives) {
        if ([entry.framework isEqualToString:framework] && [entry.package isEqualToString:path.lastPathComponent]) {
            known = &entry;
            break;
        }
    }
    NSString *bundle = known ? nil : NSBundle.mainBundle.bundlePath.stringByResolvingSymlinksInPath;
    NSString *rootPath = [bundle stringByAppendingString:@"/"];
    BOOL bundled = [bundle.pathExtension isEqualToString:@"app"] &&
        [path.stringByResolvingSymlinksInPath hasPrefix:rootPath] &&
        [path.pathExtension isEqualToString:@"pipelinelib"];
    if (!known && !bundled) {
        if (error) *error = pipelineError(@"Unknown Metal pipeline archive");
        return nil;
    }
    _data = archiveFile([path stringByAppendingPathComponent:@"pipelines.desc"], error);
    if (!_data) return nil;
    if (known && !matches(_data, known->descriptorSize, known->descriptorHash)) {
        if (error) *error = pipelineError(@"Unknown Metal pipeline archive");
        return nil;
    }
    NSString *file = [path stringByAppendingPathComponent:@"functions"];
    NSData *archive = nil;
    if (known ? known->functionSize != 0 : [NSFileManager.defaultManager fileExistsAtPath:file]) {
        archive = archiveFile(file, error);
        if (!archive) return nil;
        if (known && !matches(archive, known->functionSize, known->functionHash)) {
            if (error) *error = pipelineError(@"Metal functions do not match the pipeline archive");
            return nil;
        }
    }
    HKRecord root = HKRecord::from(_data);
    HKRecord libraries = root.item(Libraries);
    HKRecord functions = root.item(Functions);
    HKRecord renders = root.item(Renders);
    HKRecord computes = root.item(Computes);
    if (root.word() != 11 || libraries.word() != 1 || !functions.table() ||
        !renders.table() || !computes.table() || (!renders.word() && !computes.word())) {
        if (error) *error = pipelineError(@"Unsupported pipeline archive layout");
        return nil;
    }
    NSString *filename = libraries.item(0).field(0).text();
    if (![filename.lastPathComponent isEqualToString:filename] || ![filename.pathExtension isEqualToString:@"metallib"]) {
        if (error) *error = pipelineError(@"Invalid Metal library filename");
        return nil;
    }
    NSString *shader = [parent stringByAppendingPathComponent:filename];
    if (!known && ![shader.stringByResolvingSymlinksInPath hasPrefix:rootPath]) {
        if (error) *error = pipelineError(@"Metal library outside application bundle");
        return nil;
    }
    _bundled = !known;
    _framework = framework;
    _renders = indices(root.item(RenderNames), renders.word());
    _computes = indices(root.item(ComputeNames), computes.word());
    NSDictionary *names = indices(root.item(FunctionNames), functions.word());
    if (!_renders || !_computes || !names) {
        if (error) *error = pipelineError(@"Invalid Metal pipeline name table");
        return nil;
    }
    _device = device;
    _functions = [HKPipelineFunctions new];
    _functions.library = [device newLibraryWithURL:[NSURL fileURLWithPath:shader] error:error];
    if (!_functions.library) return nil;
    _functions.indices = names;
    _functions.renderBox = known && [framework isEqualToString:@"RenderBox"];
    _functions.descriptors = _data;
    _functions.archive = archive;
    if (![_functions indexFunctions]) {
        if (error) *error = pipelineError(@"Invalid embedded Metal library");
        return nil;
    }
    _functions.cache = [NSCache new];
    _functions.cache.countLimit = 128;
    if (!_computes.count && computes.word()) _computes = inferredNames(computes, true);
    if (!_renders.count && renders.word()) _renders = inferredNames(renders, false);
    NSMutableOrderedSet *pipelineNames = [NSMutableOrderedSet orderedSetWithArray:
        [_renders keysSortedByValueUsingSelector:@selector(compare:)]];
    [pipelineNames addObjectsFromArray:[_computes keysSortedByValueUsingSelector:@selector(compare:)]];
    _pipelineNames = pipelineNames.array;
    fprintf(stderr, "reims: loaded %lu render pipelines from %s\n", (unsigned long)_renders.count, path.UTF8String);
    return self;
}

- (MTLRenderPipelineDescriptor *)newRenderPipelineDescriptorWithName:(NSString *)name error:(NSError **)error
{
    NSNumber *index = name ? _renders[name] : nil;
    if (!index) {
        if (error) *error = pipelineError(@"Unknown render pipeline name");
        return nil;
    }
    return [self newRenderPipelineDescriptorAtIndex:index.unsignedIntegerValue error:error];
}

- (MTLRenderPipelineDescriptor *)newRenderPipelineDescriptorAtIndex:(NSUInteger)index error:(NSError **)error
{
    HKRecord table = HKRecord::from(_data).item(Renders);
    HKRecord entry = index < table.word() ? table.item(uint32_t(index)) : HKRecord{};
    if (!entry.size || (_bundled && !entry.render()) || !entry.tail(entry.property(1)).reference() ||
        (entry.property(2) != UINT32_MAX && !entry.tail(entry.property(2)).reference())) {
        if (error) *error = pipelineError(@"Invalid Metal render pipeline record");
        return nil;
    }
    HKPipelineContext *context = [HKPipelineContext new];
    context.functions = _functions;
    context.allowSpecialization = !self.disableRunTimeCompilation;
    context.record = entry;
    dispatch_data_t record = dispatch_data_create(entry.data, entry.size, nil, DISPATCH_DATA_DESTRUCTOR_DEFAULT);
    MTLRenderPipelineDescriptor *descriptor = nil;
    @try {
        descriptor = [(id<HKPipelineDecoder>)_device
            newRenderPipelineDescriptorWithSerializedData:record deserializationContext:context];
    } @catch (NSException *exception) {
        context.error = pipelineError(exception.reason ?: @"Invalid render pipeline");
    }
    if (context.error || !descriptor.vertexFunction ||
        (entry.property(2) != UINT32_MAX && !descriptor.fragmentFunction)) {
        if (error) *error = context.error ?: pipelineError(@"Could not decode render pipeline");
        return nil;
    }
    return descriptor;
}

- (id<MTLRenderPipelineState>)newRenderPipelineStateWithName:(NSString *)name options:(MTLPipelineOption)options
                                                 reflection:(MTLAutoreleasedRenderPipelineReflection *)reflection
                                                      error:(NSError **)error
{
    if (reflection) *reflection = nil;
    MTLRenderPipelineDescriptor *descriptor = [self newRenderPipelineDescriptorWithName:name error:error];
    if (!descriptor) return nil;
    BOOL generic = [descriptor.vertexFunction.name isEqualToString:@"fixed_vert_lph_gen"] &&
                   [descriptor.fragmentFunction.name isEqualToString:@"fixed_frag_lph_cpf"];
    id<MTLRenderPipelineState> state = [_device newRenderPipelineStateWithDescriptor:descriptor
        options:options reflection:reflection error:error];
    if (state) {
        @synchronized (self) {
            if (!_reported)
                fprintf(stderr, "reims: %s named pipeline created: %s\n", _framework.UTF8String, name.UTF8String);
            _reported = YES;
            if (generic)
                fprintf(stderr, "reims: %s generic pipeline created: %s\n", _framework.UTF8String, name.UTF8String);
            if (!_reportedRGB444 && descriptor.colorAttachments[0].pixelFormat == (MTLPixelFormat)542) {
                fprintf(stderr, "reims: %s RGB8_444_2P pipeline created: %s\n", _framework.UTF8String, name.UTF8String);
                _reportedRGB444 = YES;
            }
        }
    }
    return state;
}

- (MTLComputePipelineDescriptor *)newComputePipelineDescriptorAtIndex:(NSUInteger)index error:(NSError **)error
{
    HKRecord table = HKRecord::from(_data).item(Computes);
    HKRecord entry = index < table.word() ? table.item(uint32_t(index)) : HKRecord{};
    HKRecord reference = entry.tail(entry.property(0));
    if (!reference.reference() || !entry.scalarFields(3) || entry.data[0] > 2 ||
        (entry.data[0] == 2 && !entry.tail(entry.property(2)).text())) {
        if (error) *error = pipelineError(@"Invalid or unsupported compute pipeline record");
        return nil;
    }
    NSError *failure = nil;
    id<MTLFunction> kernel = [_functions function:reference
        allowSpecialization:!self.disableRunTimeCompilation error:&failure];
    if (!kernel || kernel.functionType != MTLFunctionTypeKernel) {
        if (error) *error = failure ?: pipelineError(@"Missing Metal compute kernel");
        return nil;
    }
    MTLComputePipelineDescriptor *descriptor = [MTLComputePipelineDescriptor new];
    descriptor.computeFunction = kernel;
    descriptor.label = entry.tail(entry.property(2)).text() ?: kernel.name;
    return descriptor;
}

- (MTLComputePipelineDescriptor *)newComputePipelineDescriptorWithName:(NSString *)name error:(NSError **)error
{
    NSNumber *index = name ? _computes[name] : nil;
    if (!index) {
        if (error) *error = pipelineError(@"Unknown compute pipeline name");
        return nil;
    }
    return [self newComputePipelineDescriptorAtIndex:index.unsignedIntegerValue error:error];
}

- (id<MTLComputePipelineState>)newComputePipelineStateWithName:(NSString *)name options:(MTLPipelineOption)options
                          reflection:(MTLAutoreleasedComputePipelineReflection *)reflection error:(NSError **)error
{
    if (reflection) *reflection = nil;
    MTLComputePipelineDescriptor *descriptor = [self newComputePipelineDescriptorWithName:name error:error];
    if (!descriptor) return nil;
    return [_device newComputePipelineStateWithDescriptor:descriptor options:options reflection:reflection error:error];
}

- (id<MTLRenderPipelineState>)newRenderPipelineStateWithName:(NSString *)name error:(NSError **)error
{
    return [self newRenderPipelineStateWithName:name options:MTLPipelineOptionNone reflection:nullptr error:error];
}

- (id<MTLComputePipelineState>)newComputePipelineStateWithName:(NSString *)name error:(NSError **)error
{
    return [self newComputePipelineStateWithName:name options:MTLPipelineOptionNone reflection:nullptr error:error];
}

- (id<MTLRenderPipelineState>)newRenderPipelineStateAtIndex:(NSUInteger)index options:(MTLPipelineOption)options
                         reflection:(MTLAutoreleasedRenderPipelineReflection *)reflection error:(NSError **)error
{
    if (reflection) *reflection = nil;
    MTLRenderPipelineDescriptor *descriptor = [self newRenderPipelineDescriptorAtIndex:index error:error];
    if (!descriptor) return nil;
    return [_device newRenderPipelineStateWithDescriptor:descriptor options:options reflection:reflection error:error];
}

- (id<MTLComputePipelineState>)newComputePipelineStateAtIndex:(NSUInteger)index options:(MTLPipelineOption)options
                          reflection:(MTLAutoreleasedComputePipelineReflection *)reflection error:(NSError **)error
{
    if (reflection) *reflection = nil;
    MTLComputePipelineDescriptor *descriptor = [self newComputePipelineDescriptorAtIndex:index error:error];
    if (!descriptor) return nil;
    return [_device newComputePipelineStateWithDescriptor:descriptor options:options reflection:reflection error:error];
}

- (id)functionCache { return nil; }
- (id)pipelineCache { return nil; }
@end

@implementation RgfxMetalDevice (HKPipelineLoading)
- (id)newPipelineLibraryWithFilePath:(NSString *)path error:(NSError **)error
{
    return [[HKPipelineLibrary alloc] initWithDevice:self path:path error:error];
}
@end
