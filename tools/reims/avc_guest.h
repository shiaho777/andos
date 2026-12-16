#pragma once
#import <Foundation/Foundation.h>
#import <IOSurface/IOSurfaceRef.h>
#include "avc_wire.h"

@protocol HKAVCDecoding <NSObject>
+ (instancetype)decoderWithWidth:(unsigned)width height:(unsigned)height;
+ (instancetype)decoderWithWidth:(unsigned)width height:(unsigned)height hevc:(BOOL)hevc;
- (enum HkAvcStatus)enqueueAnnexB:(NSData *)unit presentationTimeUs:(int64_t)time;
- (enum HkAvcStatus)receiveInto:(IOSurfaceRef)surface presentationTimeUs:(int64_t *)time;
- (enum HkAvcStatus)drain;
- (void)close;
@end
