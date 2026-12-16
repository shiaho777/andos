#import "avc_samples.h"
#import "avc_vt.h"
#include <map>
#include <unistd.h>

struct BaseClass {
    uint64_t version, size;
    void *equal;
    OSStatus (*invalidate)(void *);
    void (*finalize)(void *);
    void *describe;
    OSStatus (*get)(void *, CFStringRef, CFAllocatorRef, CFTypeRef *);
    OSStatus (*set)(void *, CFStringRef, CFTypeRef);
    void *barrier, *protocols, *reserved;
};

struct DecoderClass {
    uint64_t version;
    OSStatus (*start)(void *, void *, CMVideoFormatDescriptionRef);
    OSStatus (*decode)(void *, void *, CMSampleBufferRef, VTDecodeFrameFlags, VTDecodeInfoFlags *);
    void *reserved[3];
    Boolean (*accept)(void *, CMVideoFormatDescriptionRef);
    OSStatus (*finish)(void *);
};

struct DecoderTable {
    void *reserved;
    const BaseClass *base;
    const DecoderClass *decoder;
};

extern "C" {
OSStatus CMDerivedObjectCreate(CFAllocatorRef, const DecoderTable *, const void *, void **);
void *CMBaseObjectGetDerivedStorage(void *);
const void *VTVideoDecoderGetClassID(void);
OSStatus VTRegisterVideoDecoderWithInfo(CMVideoCodecType, CFDictionaryRef,
                                       OSStatus (*)(CMVideoCodecType, CFAllocatorRef, void **));
OSStatus VTDecoderSessionSetPixelBufferAttributes(void *, CFDictionaryRef);
OSStatus VTDecoderSessionEmitDecodedFrame(void *, void *, OSStatus, VTDecodeInfoFlags, CVImageBufferRef);
extern const CFStringRef kVTVideoDecoderList_DecoderID;
extern const CFStringRef kVTVideoDecoderList_CodecName;
extern const CFStringRef kVTVideoDecoder_IsHardwareAccelerated;
extern const CFStringRef kVTVideoDecoderSpecification_DecoderID;
extern const CFStringRef kVTDecompressionSessionOption_AllowClientProcessDecode;
extern const CFStringRef kVTVideoDecoderInfo_RequiredSpecificationEntries;
extern const CFStringRef kVTVideoDecoderInfo_Rating;
OSStatus VTDecompressionSessionCreateWithOptions(CFAllocatorRef, CMVideoFormatDescriptionRef,
    CFDictionaryRef, CFDictionaryRef, const VTDecompressionOutputCallbackRecord *, CFDictionaryRef,
    VTDecompressionSessionRef *);
}

struct PendingFrame {
    void *reference;
    bool suppress;
};

@interface HKAVCVideoDecoder : NSObject <HKAVCVideoToolbox> {
@public
    void *_session;
    bool _failed;
    CMVideoFormatDescriptionRef _format;
    id<HKAVCSampleDecoding> _codec;
    std::map<int64_t, PendingFrame> _pending;
}
@end

static HKAVCVideoDecoder *state(void *object)
{
    return (__bridge HKAVCVideoDecoder *)*(CFTypeRef *)CMBaseObjectGetDerivedStorage(object);
}

static OSStatus invalidateDecoder(void *object)
{
    HKAVCVideoDecoder *decoder = state(object);
    if (!decoder) return noErr;
    @synchronized (decoder) {
        decoder->_session = nullptr;
        [decoder->_codec close];
        decoder->_codec = nil;
        decoder->_pending.clear();
    }
    return noErr;
}

static void finalizeDecoder(void *object)
{
    invalidateDecoder(object);
    auto slot = (CFTypeRef *)CMBaseObjectGetDerivedStorage(object);
    if (*slot) CFRelease(*slot);
    *slot = nullptr;
}

static id<HKAVCSampleDecoding> openCodec(CMVideoFormatDescriptionRef format)
{
    Class<HKAVCSampleDecoding> type = NSClassFromString(@"HKAVCSampleDecoder");
    return [type decoderWithFormatDescription:format];
}

static OSStatus startDecoder(void *object, void *session, CMVideoFormatDescriptionRef format)
{
    HKAVCVideoDecoder *decoder = [HKAVCVideoDecoder new];
    decoder->_codec = openCodec(format);
    if (strcmp(getprogname(), "mediaserverd") == 0)
        fprintf(stderr, "hakios: mediaserverd: %s pid=%d MediaCodec=%d\n",
                CMFormatDescriptionGetMediaSubType(format) == kCMVideoCodecType_HEVC ? "HEVC" : "AVC",
                getpid(), !!decoder->_codec);
    if (!decoder->_codec) return kVTVideoDecoderNotAvailableNowErr;
    auto size = CMVideoFormatDescriptionGetDimensions(format);
    NSDictionary *attrs = @{
        (__bridge NSString *)kCVPixelBufferWidthKey: @(size.width),
        (__bridge NSString *)kCVPixelBufferHeightKey: @(size.height),
        (__bridge NSString *)kCVPixelBufferPixelFormatTypeKey: @((uint32_t)'420v'),
        (__bridge NSString *)kCVPixelBufferIOSurfacePropertiesKey: @{}
    };
    OSStatus result = VTDecoderSessionSetPixelBufferAttributes(session, (__bridge CFDictionaryRef)attrs);
    if (result) return result;
    decoder->_session = session;
    decoder->_format = (CMVideoFormatDescriptionRef)CFRetain(format);
    *(CFTypeRef *)CMBaseObjectGetDerivedStorage(object) = CFBridgingRetain(decoder);
    return noErr;
}

static Boolean acceptFormat(void *object, CMVideoFormatDescriptionRef format)
{
    HKAVCVideoDecoder *decoder = state(object);
    return decoder && format && CMFormatDescriptionEqual(decoder->_format, format);
}

static HkAvcStatus receiveFrame(HKAVCVideoDecoder *decoder)
{
    CMSampleBufferRef sample;
    int64_t tag;
    auto status = [decoder->_codec receiveSampleBuffer:&sample identifier:&tag];
    if (status != HkAvcOK) return status;
    auto &pending = decoder->_pending;
    auto entry = pending.find(tag);
    if (entry == pending.end()) {
        CFRelease(sample);
        return HkAvcFailed;
    }
    auto frame = entry->second;
    pending.erase(entry);
    CVImageBufferRef image = frame.suppress ? nullptr : CMSampleBufferGetImageBuffer(sample);
    OSStatus result = VTDecoderSessionEmitDecodedFrame(decoder->_session, frame.reference, noErr,
                                                       frame.suppress ? kVTDecodeInfo_FrameDropped : 0, image);
    CFRelease(sample);
    return result || !decoder->_session ? HkAvcFailed : HkAvcOK;
}

static OSStatus failDecoder(HKAVCVideoDecoder *decoder, int64_t current = 0)
{
    decoder->_failed = true;
    decoder->_pending.erase(current);
    [decoder->_codec close];
    decoder->_codec = nil;
    while (!decoder->_pending.empty() && decoder->_session) {
        auto entry = decoder->_pending.begin();
        auto reference = entry->second.reference;
        decoder->_pending.erase(entry);
        VTDecoderSessionEmitDecodedFrame(decoder->_session, reference, kVTVideoDecoderMalfunctionErr,
                                         kVTDecodeInfo_FrameDropped, nullptr);
    }
    return kVTVideoDecoderMalfunctionErr;
}

static OSStatus decodeFrame(void *object, void *frame, CMSampleBufferRef sample,
                            VTDecodeFrameFlags flags, VTDecodeInfoFlags *info)
{
    HKAVCVideoDecoder *decoder = state(object);
    @synchronized (decoder) {
        if (!decoder || !decoder->_session || decoder->_failed) return kVTInvalidSessionErr;
        if (!decoder->_codec) decoder->_codec = openCodec(decoder->_format);
        if (!decoder->_codec) return kVTVideoDecoderNotAvailableNowErr;
        if (info) *info = 0;
        int64_t tag;
        for (int attempt = 0;; ++attempt) {
            auto status = [decoder->_codec enqueueSampleBuffer:sample identifier:&tag];
            if (status == HkAvcOK) break;
            if (status == HkAvcInvalid) return kVTVideoDecoderBadDataErr;
            if (status != HkAvcAgain || attempt >= 100) return failDecoder(decoder);
            auto received = receiveFrame(decoder);
            if (received != HkAvcOK && received != HkAvcAgain) return failDecoder(decoder);
        }
        auto &pending = decoder->_pending;
        pending.emplace(tag, PendingFrame{frame, (flags & kVTDecodeFrame_DoNotOutputFrame) != 0});
        for (int attempt = 0; pending.count(tag); ++attempt) {
            auto status = receiveFrame(decoder);
            if (status == HkAvcOK) continue;
            if (status != HkAvcAgain || attempt >= 100) return failDecoder(decoder, tag);
            if (flags & kVTDecodeFrame_EnableTemporalProcessing) {
                if (info) *info = kVTDecodeInfo_Asynchronous;
                break;
            }
        }
        return noErr;
    }
}

static OSStatus finishDecoder(void *object)
{
    HKAVCVideoDecoder *decoder = state(object);
    @synchronized (decoder) {
        if (!decoder || !decoder->_session || decoder->_failed) return kVTInvalidSessionErr;
        bool draining = false;
        for (int attempts = 0; draining || !decoder->_pending.empty();) {
            auto status = receiveFrame(decoder);
            if (status == HkAvcOK) {
                attempts = 0;
                continue;
            }
            if (status == HkAvcEnd && draining && decoder->_pending.empty()) {
                [decoder->_codec close];
                decoder->_codec = nil;
                return noErr;
            }
            if (status != HkAvcAgain || ++attempts >= 100) return failDecoder(decoder);
            if (!draining && attempts >= 20) {
                auto result = [decoder->_codec drain];
                if (result == HkAvcOK) draining = true;
                else if (result != HkAvcAgain) return failDecoder(decoder);
            }
        }
        return noErr;
    }
}

static OSStatus createDecoder(CMVideoCodecType codec, CFAllocatorRef allocator, void **out)
{
    if (!out || (codec != kCMVideoCodecType_H264 && codec != kCMVideoCodecType_HEVC)) return kVTParameterErr;
    static const BaseClass base = {1, sizeof(CFTypeRef), nullptr, invalidateDecoder, finalizeDecoder};
    static const DecoderClass decoder = {2, startDecoder, decodeFrame, {}, acceptFormat, finishDecoder};
    static const DecoderTable table = {nullptr, &base, &decoder};
    return CMDerivedObjectCreate(allocator, &table, VTVideoDecoderGetClassID(), out);
}

static NSString *decoderID(bool hevc)
{
    return hevc ? @"org.hakios.mediacodec.hvc1" : @"org.hakios.mediacodec.avc1";
}

static NSDictionary *decoderSpec(bool hevc)
{
    return @{(__bridge NSString *)kVTVideoDecoderSpecification_DecoderID: decoderID(hevc)};
}

static OSStatus registerDecoder(bool service, bool hevc)
{
    NSMutableDictionary *info = [@{
        @"CMClassImplementationID": hevc ? @"org.hakios.mediacodec.hevc" : @"org.hakios.mediacodec",
        (__bridge NSString *)kVTVideoDecoderList_DecoderID: decoderID(hevc),
        (__bridge NSString *)kVTVideoDecoderList_CodecName: hevc ? @"HakiOS HEVC MediaCodec" : @"HakiOS H.264 MediaCodec",
        (__bridge NSString *)kVTVideoDecoder_IsHardwareAccelerated: @NO
    } mutableCopy];
    if (service) info[(__bridge NSString *)kVTVideoDecoderInfo_Rating] = @100;
    else info[(__bridge NSString *)kVTVideoDecoderInfo_RequiredSpecificationEntries] = decoderSpec(hevc);
    return VTRegisterVideoDecoderWithInfo(hevc ? kCMVideoCodecType_HEVC : kCMVideoCodecType_H264,
                                          (__bridge CFDictionaryRef)info, createDecoder);
}

@implementation HKAVCVideoDecoder
- (void)dealloc
{
    [_codec close];
    if (_format) CFRelease(_format);
}

+ (OSStatus)registerServiceDecoder
{
    OSStatus avc = registerDecoder(true, false);
    OSStatus hevc = registerDecoder(true, true);
    fprintf(stderr, "hakios: mediaserverd: MediaCodec HEVC registration status=%d\n", (int)hevc);
    return avc;
}

+ (OSStatus)createSessionWithFormatDescription:(CMVideoFormatDescriptionRef)format
                                      callback:(const VTDecompressionOutputCallbackRecord *)callback
                                       session:(VTDecompressionSessionRef *)session
{
    if (!session) return kVTParameterErr;
    *session = nullptr;
    if (!format || (callback && !callback->decompressionOutputCallback)) return kVTParameterErr;
    bool hevc = CMFormatDescriptionGetMediaSubType(format) == kCMVideoCodecType_HEVC;
    if (CMFormatDescriptionGetMediaType(format) != kCMMediaType_Video ||
        (!hevc && CMFormatDescriptionGetMediaSubType(format) != kCMVideoCodecType_H264))
        return kVTVideoDecoderUnsupportedDataFormatErr;
    static dispatch_once_t once[2];
    static OSStatus status[2];
    unsigned index = hevc ? 1 : 0;
    dispatch_once(&once[index], ^{
        status[index] = registerDecoder(false, hevc);
    });
    if (status[index]) return status[index];
    NSDictionary *options = @{(__bridge NSString *)kVTDecompressionSessionOption_AllowClientProcessDecode: @YES};
    return VTDecompressionSessionCreateWithOptions(nullptr, format, (__bridge CFDictionaryRef)decoderSpec(hevc), nullptr, callback,
                                                   (__bridge CFDictionaryRef)options, session);
}
@end
