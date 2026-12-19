#import <UIKit/UIKit.h>

@interface HakiOSLifecycle : NSObject
@property(nonatomic, readonly) UIWindow *window;
@property(nonatomic, readonly) BOOL active;
- (int)launch:(UIApplication *)application delegate:(id<UIApplicationDelegate>)delegate;
- (BOOL)render:(CGContextRef)context;
- (UIWindow *)windowAt:(CGPoint)point;
- (CGPoint)convert:(CGPoint)point toWindow:(UIWindow *)window;
- (BOOL)navigateBack;
- (void)resume;
- (void)suspend;
- (void)terminate;
@end
