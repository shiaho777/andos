#import <UIKit/UIKit.h>

@interface HakiOSPointer : NSObject
@property(nonatomic, readonly) UIWindow *window;
+ (void)install;
- (void)begin:(CGPoint)point inWindow:(UIWindow *)window;
- (BOOL)move:(CGPoint)point end:(BOOL)end tap:(BOOL)tap;
- (BOOL)pinch:(CGPoint)center inWindow:(UIWindow *)window scale:(CGFloat)scale end:(BOOL)end;
- (void)advance;
- (void)cancel;
@end
