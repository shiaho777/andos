#pragma once
#import <Foundation/Foundation.h>
#import <VideoToolbox/VideoToolbox.h>

@protocol HKAVCVideoToolbox <NSObject>
+ (OSStatus)createSessionWithFormatDescription:(CMVideoFormatDescriptionRef)format
                                      callback:(const VTDecompressionOutputCallbackRecord *)callback
                                       session:(VTDecompressionSessionRef *)session;
@end
