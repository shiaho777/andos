#import "avc_guest.h"
#import <IOKit/IOKitLib.h>
#import <Metal/Metal.h>

@protocol HKAVCDevice <MTLDevice>
- (kern_return_t)hkAvcCall:(const uint64_t *)args input:(const void *)input length:(size_t)length
                      reply:(uint64_t *)reply output:(void *)output size:(size_t *)size;
@end

@interface HKAVCDecoder : NSObject <HKAVCDecoding> {
    id<HKAVCDevice> _device;
    unsigned _width, _height;
    NSData *_pending;
    int64_t _time, _session;
    NSMutableData *_frame;
}
@end

@implementation HKAVCDecoder
- (void)close
{
    id<HKAVCDevice> device = _device;
    _device = nil;
    if (device && _session) {
        uint64_t args[] = {HK_AVC_MAGIC, HkAvcClose, 0, (uint64_t)_session}, reply[2] = {};
        size_t size = 0;
        [device hkAvcCall:args input:nullptr length:0 reply:reply output:nullptr size:&size];
    }
    _pending = nil;
    _frame = nil;
}

- (void)dealloc
{
    [self close];
}

- (HkAvcStatus)call:(HkAvcOperation)op first:(uint64_t)a second:(uint64_t)b
             input:(const void *)input length:(size_t)length output:(void *)output
          capacity:(size_t)capacity time:(int64_t *)time
{
    if (!_device) return HkAvcFailed;
    bool opening = op == HkAvcOpenSession || op == HkHevcOpenSession;
    uint64_t args[] = {HK_AVC_MAGIC, op, a, opening ? b : (uint64_t)_session}, reply[2] = {};
    size_t size = capacity;
    kern_return_t kr = [_device hkAvcCall:args input:input length:length reply:reply output:output size:&size];
    if (kr || reply[0] >= HkAvcFailed || size != (reply[0] == HkAvcOK ? capacity : 0)) {
        [self close];
        return HkAvcFailed;
    }
    if (time && reply[0] == HkAvcOK) *time = reply[1];
    return (HkAvcStatus)reply[0];
}

+ (instancetype)decoderWithWidth:(unsigned)width height:(unsigned)height
{
    return [self decoderWithWidth:width height:height hevc:NO];
}

+ (instancetype)decoderWithWidth:(unsigned)width height:(unsigned)height hevc:(BOOL)hevc
{
    if (!hkAvcDimensions(width, height)) return nil;
    id<HKAVCDevice> device = (id<HKAVCDevice>)MTLCreateSystemDefaultDevice();
    if (![device respondsToSelector:@selector(hkAvcCall:input:length:reply:output:size:)]) return nil;
    HKAVCDecoder *decoder = [self new];
    decoder->_device = device;
    if ([decoder call:(hevc ? HkHevcOpenSession : HkAvcOpenSession) first:width second:height input:nullptr length:0 output:nullptr
               capacity:0 time:&decoder->_session] != HkAvcOK || decoder->_session <= 0) {
        decoder->_device = nil;
        return nil;
    }
    decoder->_width = width;
    decoder->_height = height;
    decoder->_frame = [NSMutableData dataWithLength:width * height * 3 / 2];
    return decoder;
}

- (HkAvcStatus)enqueueAnnexB:(NSData *)unit presentationTimeUs:(int64_t)time
{
    if (!_device) return HkAvcFailed;
    if (!unit.length || unit.length > HK_AVC_MAX_UNIT || time < 0) return HkAvcInvalid;
    if (_pending) {
        if (_time != time || ![_pending isEqualToData:unit]) return HkAvcInvalid;
    } else {
        _pending = [unit copy];
        _time = time;
        for (size_t pos = 0; pos < _pending.length;) {
            size_t bytes = MIN(HK_AVC_CHUNK, _pending.length - pos);
            auto status = [self call:HkAvcAppend first:pos second:0 input:(const uint8_t *)_pending.bytes + pos
                             length:bytes output:nullptr capacity:0 time:nullptr];
            if (status != HkAvcOK) {
                _pending = nil;
                return status;
            }
            pos += bytes;
        }
    }
    auto status = [self call:HkAvcQueue first:time second:0 input:nullptr length:0 output:nullptr capacity:0 time:nullptr];
    if (status != HkAvcAgain) _pending = nil;
    return status;
}

- (HkAvcStatus)drain
{
    if (_pending) return HkAvcInvalid;
    return [self call:HkAvcDrain first:0 second:0 input:nullptr length:0 output:nullptr capacity:0 time:nullptr];
}

- (HkAvcStatus)receiveInto:(IOSurfaceRef)surface presentationTimeUs:(int64_t *)time
{
    if (!surface || !time || IOSurfaceGetPixelFormat(surface) != '420v' ||
        IOSurfaceGetPlaneCount(surface) != 2) return HkAvcInvalid;
    for (unsigned p = 0; p < 2; ++p) {
        if (IOSurfaceGetWidthOfPlane(surface, p) != (_width >> p) ||
            IOSurfaceGetHeightOfPlane(surface, p) != (_height >> p) ||
            IOSurfaceGetBytesPerElementOfPlane(surface, p) != 1u + p ||
            IOSurfaceGetBytesPerRowOfPlane(surface, p) < _width ||
            !IOSurfaceGetBaseAddressOfPlane(surface, p)) return HkAvcInvalid;
    }
    int64_t pts;
    auto status = [self call:HkAvcReceive first:0 second:0 input:nullptr length:0 output:nullptr capacity:0 time:&pts];
    if (status != HkAvcOK) return status;
    auto *data = (uint8_t *)_frame.mutableBytes;
    for (size_t pos = 0; pos < _frame.length;) {
        size_t bytes = MIN(HK_AVC_CHUNK, _frame.length - pos);
        status = [self call:HkAvcRead first:pos second:0 input:nullptr length:0 output:data + pos
                   capacity:bytes time:nullptr];
        if (status != HkAvcOK) {
            [self close];
            return HkAvcFailed;
        }
        pos += bytes;
    }
    if (IOSurfaceLock(surface, 0, nullptr)) return HkAvcFailed;
    for (unsigned p = 0; p < 2; ++p) {
        auto *out = (uint8_t *)IOSurfaceGetBaseAddressOfPlane(surface, p);
        size_t pitch = IOSurfaceGetBytesPerRowOfPlane(surface, p);
        for (unsigned y = 0; y < (_height >> p); ++y, data += _width)
            memcpy(out + pitch * y, data, _width);
    }
    if (IOSurfaceUnlock(surface, 0, nullptr)) return HkAvcFailed;
    *time = pts;
    return HkAvcOK;
}
@end
