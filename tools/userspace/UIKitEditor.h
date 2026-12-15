#import <UIKit/UIKit.h>

enum { HakiOSEditCapacity = 3072 };

@interface HakiOSEditor : NSObject
- (BOOL)focus:(UITextField *)field;
- (BOOL)handle:(const char *)line;
- (uint32_t)publish:(uint8_t *)bytes length:(uint32_t *)length;
@end
