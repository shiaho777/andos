#import <UIKit/UIKit.h>

@interface HakiOSScroll : NSObject
- (BOOL)stop;
- (void)drag:(unsigned)identifier in:(UIWindow *)window from:(CGPoint)start to:(CGPoint)point;
- (void)releaseWithVelocity:(CGPoint)velocity;
- (void)advance;
@end

@interface HakiOSZoom : NSObject
- (void)finish;
- (void)zoom:(unsigned)identifier in:(UIWindow *)window from:(CGPoint)start to:(CGPoint)point scale:(CGFloat)ratio;
@end
