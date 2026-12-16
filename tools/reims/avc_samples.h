#pragma once
#import <CoreMedia/CoreMedia.h>
#import "avc_guest.h"

@protocol HKAVCSampleDecoding <NSObject>
+ (instancetype)decoderWithFormatDescription:(CMVideoFormatDescriptionRef)format;
- (enum HkAvcStatus)enqueueSampleBuffer:(CMSampleBufferRef)sample;
- (enum HkAvcStatus)receiveSampleBuffer:(CMSampleBufferRef *)output;
- (enum HkAvcStatus)enqueueSampleBuffer:(CMSampleBufferRef)sample identifier:(int64_t *)identifier;
- (enum HkAvcStatus)receiveSampleBuffer:(CMSampleBufferRef *)output identifier:(int64_t *)identifier;
- (enum HkAvcStatus)drain;
- (void)close;
@end
