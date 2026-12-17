#import <UIKit/UIKit.h>

@interface HakiOSControls : NSObject
- (void)tap:(UIView *)hit at:(CGPoint)point;
- (BOOL)drag:(unsigned)identifier in:(UIWindow *)window from:(CGPoint)start to:(CGPoint)point end:(BOOL)end;
- (void)cancel;
@end
