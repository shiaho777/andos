#import "avc_samples.h"
#include <map>
#include "hevc.hpp"

static const uint8_t startCode[] = {0, 0, 0, 1};

static bool appendNAL(NSMutableData *unit, const uint8_t *bytes, size_t size)
{
    if (!size || size > HK_AVC_MAX_UNIT - sizeof(startCode) ||
        unit.length > HK_AVC_MAX_UNIT - sizeof(startCode) - size || (bytes[0] & 0x80)) return false;
    [unit appendBytes:startCode length:sizeof(startCode)];
    [unit appendBytes:bytes length:size];
    return true;
}

static NSData *parameterSets(CMVideoFormatDescriptionRef format, int *prefix, bool hevc)
{
    if (hevc) {
        auto atoms = CMFormatDescriptionGetExtension(format, kCMFormatDescriptionExtension_SampleDescriptionExtensionAtoms);
        if (!atoms || CFGetTypeID(atoms) != CFDictionaryGetTypeID()) return nil;
        auto data = (CFDataRef)CFDictionaryGetValue((CFDictionaryRef)atoms, CFSTR("hvcC"));
        if (!data || CFGetTypeID(data) != CFDataGetTypeID() ||
            !hevcMain420(CFDataGetBytePtr(data), CFDataGetLength(data))) return nil;
    }
    auto getSet = hevc ? CMVideoFormatDescriptionGetHEVCParameterSetAtIndex :
                         CMVideoFormatDescriptionGetH264ParameterSetAtIndex;
    size_t count = 0;
    if (getSet(format, 0, nullptr, nullptr, &count, prefix) ||
        (*prefix != 1 && *prefix != 2 && *prefix != 4) || count < 2 || count > 32 + 256) return nil;
    NSMutableData *sets = [NSMutableData data];
    bool vps = !hevc, sps = false, pps = false;
    for (size_t index = 0; index < count; ++index) {
        const uint8_t *bytes;
        size_t size;
        if (getSet(format, index, &bytes, &size, nullptr, nullptr) ||
            !appendNAL(sets, bytes, size)) return nil;
        if (hevc) {
            switch (hevcType(bytes, size)) {
                case 32: vps = true; break;
                case 33: sps = true; break;
                case 34: pps = true; break;
                case 39: case 40: break;
                default: return nil;
            }
            continue;
        }
        switch (bytes[0] & 31) {
            case 7: sps = true; break;
            case 8: pps = true; break;
            default: return nil;
        }
    }
    return vps && sps && pps ? sets : nil;
}

static NSData *accessUnit(CMSampleBufferRef sample, size_t prefix, NSData *sets, bool first, bool hevc)
{
    CMBlockBufferRef block = CMSampleBufferGetDataBuffer(sample);
    size_t length = CMSampleBufferGetSampleSize(sample, 0);
    if (!block || !length || length > HK_AVC_MAX_UNIT || CMBlockBufferGetDataLength(block) != length) return nil;
    NSMutableData *input = [NSMutableData dataWithLength:length];
    if (CMBlockBufferCopyDataBytes(block, 0, length, input.mutableBytes)) return nil;
    const auto *bytes = (const uint8_t *)input.bytes;
    NSMutableData *unit = [NSMutableData data];
    size_t insert = 0;
    unsigned slice = 0;
    HevcPicture picture;
    for (size_t pos = 0; pos < length;) {
        if (length - pos < prefix) return nil;
        uint32_t size = 0;
        for (size_t i = 0; i < prefix; ++i) size = (size << 8) | bytes[pos++];
        if (!size || size > length - pos || !appendNAL(unit, bytes + pos, size)) return nil;
        unsigned type = bytes[pos] & 31;
        if (hevc) {
            int nal = hevcType(bytes + pos, size);
            if (!picture.accept(nal, pos == prefix)) return nil;
            if (nal == 35) insert = unit.length;
        } else if (type == 1 || type == 5) {
            if (slice && type != slice) return nil;
            slice = type;
        } else if (type == 9 && pos == prefix) {
            insert = unit.length;
        } else if (type != 6 && type != 12) return nil;
        pos += size;
    }
    if (hevc ? picture.slice < 0 : !slice) return nil;
    bool key = hevc ? picture.randomAccess() : slice == 5;
    if (first && !key) return nil;
    if (key) {
        if (sets.length > HK_AVC_MAX_UNIT - unit.length) return nil;
        [unit replaceBytesInRange:NSMakeRange(insert, 0) withBytes:sets.bytes length:sets.length];
    }
    return unit;
}

@interface HKAVCSampleDecoder : NSObject <HKAVCSampleDecoding> {
    CMVideoFormatDescriptionRef _format;
    CVPixelBufferPoolRef _pool;
    id<HKAVCDecoding> _codec;
    NSData *_sets;
    int _prefix;
    int64_t _next;
    std::map<int64_t, CMSampleTimingInfo> _timings;
    CMSampleBufferRef _pending;
    NSData *_unit;
    CMSampleTimingInfo _timing;
    bool _draining, _hevc;
}
@end

@implementation HKAVCSampleDecoder
+ (instancetype)decoderWithFormatDescription:(CMVideoFormatDescriptionRef)format
{
    if (!format || CMFormatDescriptionGetMediaType(format) != kCMMediaType_Video ||
        CMFormatDescriptionGetExtension(format, kCMFormatDescriptionExtension_FullRangeVideo) == kCFBooleanTrue) return nil;
    bool hevc = CMFormatDescriptionGetMediaSubType(format) == kCMVideoCodecType_HEVC;
    if (!hevc && CMFormatDescriptionGetMediaSubType(format) != kCMVideoCodecType_H264) return nil;
    auto size = CMVideoFormatDescriptionGetDimensions(format);
    if (!hkAvcDimensions(size.width, size.height)) return nil;
    HKAVCSampleDecoder *decoder = [self new];
    decoder->_hevc = hevc;
    decoder->_sets = parameterSets(format, &decoder->_prefix, hevc);
    if (!decoder->_sets) return nil;
    NSDictionary *attrs = @{
        (__bridge NSString *)kCVPixelBufferWidthKey: @(size.width),
        (__bridge NSString *)kCVPixelBufferHeightKey: @(size.height),
        (__bridge NSString *)kCVPixelBufferPixelFormatTypeKey: @(kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange),
        (__bridge NSString *)kCVPixelBufferIOSurfacePropertiesKey: @{},
        (__bridge NSString *)kCVPixelBufferMetalCompatibilityKey: @YES
    };
    if (CVPixelBufferPoolCreate(nullptr, nullptr, (__bridge CFDictionaryRef)attrs, &decoder->_pool)) return nil;
    Class<HKAVCDecoding> type = NSClassFromString(@"HKAVCDecoder");
    decoder->_codec = [type decoderWithWidth:size.width height:size.height hevc:hevc];
    if (!decoder->_codec) return nil;
    decoder->_format = (CMVideoFormatDescriptionRef)CFRetain(format);
    decoder->_next = 1;
    return decoder;
}

- (void)close
{
    [_codec close];
    _codec = nil;
    _timings.clear();
    _unit = nil;
    if (_pending) CFRelease(_pending);
    if (_pool) CFRelease(_pool);
    if (_format) CFRelease(_format);
    _pending = nullptr;
    _pool = nullptr;
    _format = nullptr;
}

- (void)dealloc
{
    [self close];
}

- (HkAvcStatus)enqueueSampleBuffer:(CMSampleBufferRef)sample
{
    return [self enqueueSampleBuffer:sample identifier:nullptr];
}

- (HkAvcStatus)enqueueSampleBuffer:(CMSampleBufferRef)sample identifier:(int64_t *)identifier
{
    if (!_codec) return HkAvcFailed;
    if (_draining || !sample || (_pending && _pending != sample)) return HkAvcInvalid;
    if (_next == INT64_MAX) return HkAvcFailed;
    if (_timings.size() >= 64) return HkAvcAgain;
    if (!_pending) {
        if (!CMSampleBufferIsValid(sample) || !CMSampleBufferDataIsReady(sample) ||
            CMSampleBufferGetNumSamples(sample) != 1 || !CMSampleBufferGetFormatDescription(sample) ||
            !CMFormatDescriptionEqual(_format, CMSampleBufferGetFormatDescription(sample)) ||
            CMSampleBufferGetSampleTimingInfo(sample, 0, &_timing) ||
            !CMTIME_IS_NUMERIC(_timing.presentationTimeStamp)) return HkAvcInvalid;
        _timing.decodeTimeStamp = kCMTimeInvalid;
        _unit = accessUnit(sample, _prefix, _sets, _next == 1, _hevc);
        if (!_unit) return HkAvcInvalid;
        _pending = (CMSampleBufferRef)CFRetain(sample);
    }
    auto status = [_codec enqueueAnnexB:_unit presentationTimeUs:_next];
    if (status == HkAvcOK) {
        if (identifier) *identifier = _next;
        _timings.emplace(_next, _timing);
        ++_next;
    }
    if (status != HkAvcAgain) {
        CFRelease(_pending);
        _pending = nullptr;
        _unit = nil;
    }
    return status;
}

- (HkAvcStatus)drain
{
    if (!_codec) return HkAvcFailed;
    if (_draining || _pending) return HkAvcInvalid;
    auto status = [_codec drain];
    if (status == HkAvcOK) _draining = true;
    return status;
}

- (HkAvcStatus)copyFrame:(CVPixelBufferRef)image output:(CMSampleBufferRef *)output identifier:(int64_t *)identifier
{
    IOSurfaceRef surface = CVPixelBufferGetIOSurface(image);
    if (!surface) return HkAvcFailed;
    int64_t tag;
    auto status = [_codec receiveInto:surface presentationTimeUs:&tag];
    if (status == HkAvcEnd && !_timings.empty()) return HkAvcFailed;
    if (status != HkAvcOK) return status;
    auto entry = _timings.find(tag);
    if (entry == _timings.end()) return HkAvcFailed;
    const CFStringRef keys[][2] = {
        {kCMFormatDescriptionExtension_YCbCrMatrix, kCVImageBufferYCbCrMatrixKey},
        {kCMFormatDescriptionExtension_ColorPrimaries, kCVImageBufferColorPrimariesKey},
        {kCMFormatDescriptionExtension_TransferFunction, kCVImageBufferTransferFunctionKey}
    };
    for (const auto &pair : keys) {
        CFTypeRef value = CMFormatDescriptionGetExtension(_format, pair[0]);
        if (!value) continue;
        CVBufferSetAttachment(image, pair[1], value, kCVAttachmentMode_ShouldPropagate);
        if (pair[1] == kCVImageBufferYCbCrMatrixKey)
            IOSurfaceSetValue(surface, CFSTR("IOSurfaceYCbCrMatrix"), value);
    }
    CMVideoFormatDescriptionRef format;
    if (CMVideoFormatDescriptionCreateForImageBuffer(nullptr, image, &format)) return HkAvcFailed;
    OSStatus result = CMSampleBufferCreateReadyWithImageBuffer(nullptr, image, format, &entry->second, output);
    CFRelease(format);
    if (!result && identifier) *identifier = tag;
    _timings.erase(entry);
    return result ? HkAvcFailed : HkAvcOK;
}

- (HkAvcStatus)receiveSampleBuffer:(CMSampleBufferRef *)output
{
    return [self receiveSampleBuffer:output identifier:nullptr];
}

- (HkAvcStatus)receiveSampleBuffer:(CMSampleBufferRef *)output identifier:(int64_t *)identifier
{
    if (!output) return HkAvcInvalid;
    *output = nullptr;
    if (!_codec) return HkAvcFailed;
    NSDictionary *options = @{(__bridge NSString *)kCVPixelBufferPoolAllocationThresholdKey: @8};
    CVPixelBufferRef image;
    CVReturn result = CVPixelBufferPoolCreatePixelBufferWithAuxAttributes(nullptr, _pool,
        (__bridge CFDictionaryRef)options, &image);
    if (result == kCVReturnWouldExceedAllocationThreshold) return HkAvcAgain;
    if (result) return HkAvcFailed;
    auto status = [self copyFrame:image output:output identifier:identifier];
    CFRelease(image);
    if (status == HkAvcFailed) [self close];
    return status;
}
@end
