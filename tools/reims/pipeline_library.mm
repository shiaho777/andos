#import "RgfxMetalDevice.h"
#import "RgfxMetalError.h"
#import <CommonCrypto/CommonDigest.h>
#include <vector>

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
    if (![attrs.fileType isEqualToString:NSFileTypeRegular] || attrs.fileSize > 4 * 1024 * 1024) {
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

namespace {
using Bytes = const uint8_t *;
enum Section : uint32_t { Libraries = 0, FunctionNames = 1, RenderNames = 3, Functions = 5, Renders = 7 };

uint32_t word(Bytes p)
{
    uint32_t value;
    memcpy(&value, p, sizeof(value));
    return value;
}

Bytes item(Bytes table, uint32_t index)
{
    return table + word(table + 4 * (index + 1));
}

NSString *textAt(Bytes bytes)
{
    return [NSString stringWithUTF8String:(const char *)bytes];
}

NSDictionary<NSString *, NSNumber *> *indices(Bytes table)
{
    NSMutableDictionary *result = [NSMutableDictionary dictionary];
    for (uint32_t i = 0; i < word(table); ++i) {
        Bytes entry = item(table, i);
        result[textAt(item(entry, 1))] = @(word(item(entry, 0)));
    }
    return result;
}

MTLFunctionConstantValues *vertexConstants(Bytes table)
{
    MTLFunctionConstantValues *values = [MTLFunctionConstantValues new];
    for (uint32_t i = 0; i < word(table); ++i) {
        Bytes entry = item(table, i);
        bool indexed = entry[1] == 0;
        uint32_t index = indexed ? word(entry + 3) : 0;
        Bytes type = entry + (indexed ? 7 : 1);
        uint32_t value = word(type + 8);
        [values setConstantValue:&value type:MTLDataTypeInt atIndex:index];
    }
    return values;
}
}

@interface HKPipelineFunctions : NSObject
@property(nonatomic, strong) id<MTLLibrary> library;
@property(nonatomic, copy) NSDictionary<NSString *, NSNumber *> *indices;
@property(nonatomic, strong) NSCache<NSString *, id<MTLFunction>> *cache;
@property(nonatomic, strong) NSData *descriptors;
@property(nonatomic, strong) NSData *archive;
- (BOOL)indexFunctions;
- (id<MTLFunction>)function:(Bytes)reference allowSpecialization:(BOOL)allowed error:(NSError **)error;
@end

@implementation HKPipelineFunctions {
    std::vector<uint32_t> _offsets;
}

- (BOOL)indexFunctions
{
    Bytes table = item((Bytes)_descriptors.bytes, Functions);
    if (!word(table)) return !_archive;
    if (!_archive) return NO;
    Bytes base = (Bytes)_archive.bytes;
    uint32_t offset = word(base + 32);
    for (uint32_t i = 0; i < word(table); ++i) {
        Bytes spec = item(table, i);
        NSString *entry = textAt(item(spec + word(spec + 3), 0));
        if ([entry isEqualToString:@"uber_vertex"]) {
            _offsets.push_back(0);
            continue;
        }
        if (offset + 24 > _archive.length || memcmp(base + offset, "MTLB", 4)) return NO;
        uint32_t length = word(base + offset + 16);
        if (length < 24 || length > _archive.length - offset) return NO;
        _offsets.push_back(offset);
        offset += length;
    }
    return offset == _archive.length;
}

- (id<MTLFunction>)function:(Bytes)reference allowSpecialization:(BOOL)allowed error:(NSError **)error
{
    NSString *name = textAt(item(reference, 0));
    id<MTLFunction> function = [_cache objectForKey:name];
    if (function) return function;
    if (word(item(reference, 1)) == 1) {
        function = [_library newFunctionWithName:name];
    } else {
        NSNumber *index = _indices[name];
        if (!index) return nil;
        Bytes spec = item(item((Bytes)_descriptors.bytes, Functions), index.unsignedIntValue);
        Bytes base = spec + word(spec + 3);
        NSString *entry = textAt(item(base, 0));
        uint32_t offset = _offsets[index.unsignedIntValue];
        if (offset) {
            Bytes bytes = (Bytes)_archive.bytes + offset;
            dispatch_data_t data = dispatch_data_create(bytes, word(bytes + 16), nil, DISPATCH_DATA_DESTRUCTOR_DEFAULT);
            id<MTLLibrary> specialized = [_library.device newLibraryWithData:data error:error];
            function = [specialized newFunctionWithName:entry];
        } else if (allowed) {
            function = [_library newFunctionWithName:entry
                                     constantValues:vertexConstants(spec + word(spec + 9)) error:error];
        } else if (error) {
            *error = pipelineError(@"Metal function specialization disabled");
        }
    }
    if (function) [_cache setObject:function forKey:name];
    return function;
}
@end

@interface HKPipelineContext : NSObject
@property(nonatomic, strong) HKPipelineFunctions *functions;
@property(nonatomic) Bytes record;
@property(nonatomic) BOOL allowSpecialization;
@property(nonatomic, strong) NSError *error;
@end

@implementation HKPipelineContext
- (id<MTLFunction>)functionWithFunctionRef:(uint32_t)offset
{
    NSError *error = nil;
    id<MTLFunction> function = [_functions function:_record + offset allowSpecialization:_allowSpecialization error:&error];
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
    NSString *_framework;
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
    _data = archiveFile([path stringByAppendingPathComponent:@"pipelines.desc"], error);
    if (!_data) return nil;
    bool rings = matches(_data, 1704, @"8881a99ae48f0a54dfd697f7076f39da2595007b8104053750709529ebc364e5");
    NSData *archive = nil;
    if (!rings) {
        archive = archiveFile([path stringByAppendingPathComponent:@"functions"], error);
        if (!archive) return nil;
    }
    bool quartz = matches(_data, 1593060, @"a6a43ffb97c3461389c71437d5dd16e42fa2ac3f3ed826340c3802407bda27bb") &&
                  matches(archive, 3584636, @"1cb383a63bce78f486ceb41c4b91d93c58e570a27efd0a14863caa5e69fcbe91");
    bool renderBox = matches(_data, 5348, @"5de1f34e0ab919b376c1d82e9fb67b3f72d7d0b2a9ee548b067705356a918dd0") &&
                     matches(archive, 158384, @"6d84b728fbe095778b66e4f46ee77c3c0943dc54fcd1142e32521d7b98d3438f");
    if (!quartz && !renderBox && !rings) {
        if (error) *error = pipelineError(@"Unknown Metal pipeline archive");
        return nil;
    }
    Bytes root = (Bytes)_data.bytes;
    _framework = quartz ? @"QuartzCore" : renderBox ? @"RenderBox" : @"ActivityRingsUI";
    NSString *filename = textAt(item(item(item(root, Libraries), 0), 0));
    NSString *shader = [path.stringByDeletingLastPathComponent stringByAppendingPathComponent:filename];
    _device = device;
    _functions = [HKPipelineFunctions new];
    _functions.library = [device newLibraryWithURL:[NSURL fileURLWithPath:shader] error:error];
    if (!_functions.library) return nil;
    _functions.indices = indices(item(root, FunctionNames));
    _functions.descriptors = _data;
    _functions.archive = archive;
    if (![_functions indexFunctions]) {
        if (error) *error = pipelineError(@"Invalid embedded Metal library");
        return nil;
    }
    _functions.cache = [NSCache new];
    _functions.cache.countLimit = 128;
    _renders = indices(item(root, RenderNames));
    _pipelineNames = [_renders keysSortedByValueUsingSelector:@selector(compare:)];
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
    Bytes root = (Bytes)_data.bytes;
    Bytes table = item(root, Renders);
    uint32_t i = index.unsignedIntValue;
    Bytes start = item(table, i);
    Bytes end = i + 1 < word(table) ? item(table, i + 1) : item(root, Renders + 1);
    HKPipelineContext *context = [HKPipelineContext new];
    context.functions = _functions;
    context.allowSpecialization = !self.disableRunTimeCompilation;
    context.record = start;
    dispatch_data_t record = dispatch_data_create(start, end - start, nil, DISPATCH_DATA_DESTRUCTOR_DEFAULT);
    MTLRenderPipelineDescriptor *descriptor = [(id<HKPipelineDecoder>)_device
        newRenderPipelineDescriptorWithSerializedData:record deserializationContext:context];
    if (context.error || !descriptor.vertexFunction || !descriptor.fragmentFunction) {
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
    if (generic) {
        MTLPixelFormat format = descriptor.colorAttachments[0].pixelFormat;
        BOOL needsFiveInputs = format == (MTLPixelFormat)550 &&
                               descriptor.colorAttachments[1].pixelFormat == format &&
                               descriptor.colorAttachments[2].pixelFormat != MTLPixelFormatInvalid;
        if (format == MTLPixelFormatBGRA8Unorm || format == (MTLPixelFormat)551 ||
            format == MTLPixelFormatBGRA10_XR_sRGB || needsFiveInputs) {
            if (error) *error = pipelineError(@"This framebuffer format requires a specialized pipeline");
            return nil;
        }
    }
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

- (id)newComputePipelineDescriptorWithName:(NSString *)name error:(NSError **)error
{
    if (error) *error = pipelineError(@"No compute pipelines in this library");
    return nil;
}

- (id)newComputePipelineStateWithName:(NSString *)name options:(MTLPipelineOption)options
                           reflection:(id *)reflection error:(NSError **)error
{
    if (reflection) *reflection = nil;
    return [self newComputePipelineDescriptorWithName:name error:error];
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
