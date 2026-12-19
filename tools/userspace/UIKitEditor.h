#import <UIKit/UIKit.h>

enum { HakiOSEditCapacity = 3072 };

@interface HakiOSEditor : NSObject
+ (instancetype)sharedEditor;
- (void)resign;
- (BOOL)focus:(UIView *)field;
@property(nonatomic, readonly) NSRange selection;
- (void)placeCaret:(CGPoint)point inWindow:(UIWindow *)window;
- (BOOL)handle:(const char *)line;
- (uint32_t)publish:(uint8_t *)bytes length:(uint32_t *)length;
@end
