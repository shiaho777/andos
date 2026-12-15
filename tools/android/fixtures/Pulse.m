#import <UIKit/UIKit.h>

static UIColor *ink(unsigned rgb) {
    return [UIColor colorWithRed:(rgb >> 16) / 255.0 green:((rgb >> 8) & 255) / 255.0 blue:(rgb & 255) / 255.0 alpha:1];
}

@interface Pulse : UIResponder <UIApplicationDelegate>
@property(nonatomic, strong) UIWindow *window;
@property(nonatomic, strong) UILabel *clock;
@property(nonatomic, strong) UIView *progress;
@property(nonatomic, strong) NSTimer *timer;
@property(nonatomic) NSTimeInterval start;
@property(nonatomic) NSTimeInterval elapsed;
@end

@implementation Pulse
- (UILabel *)label:(NSString *)title y:(CGFloat)y size:(CGFloat)size color:(unsigned)color {
    UILabel *view = [[UILabel alloc] initWithFrame:CGRectMake(0, y, self.window.bounds.size.width, size * 1.5)];
    view.text = title;
    view.textColor = ink(color);
    view.font = [UIFont systemFontOfSize:size weight:UIFontWeightSemibold];
    view.textAlignment = NSTextAlignmentCenter;
    [self.window.rootViewController.view addSubview:view];
    return view;
}

- (void)tick:(NSTimer *)timer {
    if (timer) self.elapsed = NSProcessInfo.processInfo.systemUptime - self.start;
    NSInteger ticks = self.elapsed * 100;
    self.clock.text = [NSString stringWithFormat:@"%02ld:%02ld.%02ld",
                       (long)(ticks / 6000), (long)(ticks / 100 % 60), (long)(ticks % 100)];
    self.progress.frame = CGRectMake(0, 0, self.progress.superview.bounds.size.width * (ticks % 1000) / 1000, 6);
}

- (void)toggle:(UIButton *)button {
    if (self.timer) {
        [self tick:self.timer];
        [self.timer invalidate];
        self.timer = nil;
    } else {
        self.start = NSProcessInfo.processInfo.systemUptime - self.elapsed;
        self.timer = [NSTimer scheduledTimerWithTimeInterval:0.05 target:self selector:@selector(tick:)
                                                   userInfo:nil repeats:YES];
    }
    [button setTitle:self.timer ? @"暂停" : @"继续" forState:UIControlStateNormal];
    button.backgroundColor = ink(self.timer ? 0x86f5cb : 0xffbd86);
}

- (void)reset {
    self.elapsed = 0;
    self.start = NSProcessInfo.processInfo.systemUptime;
    [self tick:nil];
}

- (UIButton *)button:(NSString *)title x:(CGFloat)x action:(SEL)action color:(unsigned)color {
    UIButton *button = [UIButton buttonWithType:UIButtonTypeCustom];
    button.frame = CGRectMake(x, 392, self.window.bounds.size.width / 2 - 32, 68);
    button.backgroundColor = ink(0x263e4a);
    button.layer.cornerRadius = 18;
    button.titleLabel.font = [UIFont boldSystemFontOfSize:19];
    [button setTitle:title forState:UIControlStateNormal];
    [button setTitleColor:ink(color) forState:UIControlStateNormal];
    [button addTarget:self action:action forControlEvents:UIControlEventTouchUpInside];
    [self.window.rootViewController.view addSubview:button];
    return button;
}

- (BOOL)application:(UIApplication *)app didFinishLaunchingWithOptions:(NSDictionary *)options {
    self.window = [[UIWindow alloc] initWithFrame:UIScreen.mainScreen.bounds];
    self.window.rootViewController = [UIViewController new];
    self.window.rootViewController.view.backgroundColor = ink(0x10232f);
    CGFloat width = self.window.bounds.size.width;
    [self label:@"P U L S E" y:52 size:17 color:0x86f5cb];
    [self label:@"秒表" y:149 size:20 color:0xbdcfda];
    self.clock = [self label:@"" y:195 size:64 color:0xffffff];
    self.clock.font = [UIFont monospacedDigitSystemFontOfSize:64 weight:UIFontWeightMedium];
    self.clock.adjustsFontSizeToFitWidth = YES;
    UIView *track = [[UIView alloc] initWithFrame:CGRectMake(24, 305, width - 48, 6)];
    track.backgroundColor = ink(0x263e4a);
    [self.window.rootViewController.view addSubview:track];
    self.progress = [UIView new];
    self.progress.backgroundColor = ink(0x86f5cb);
    [track addSubview:self.progress];
    [self button:@"归零" x:24 action:@selector(reset) color:0xffffff];
    [self reset];
    [self toggle:[self button:@"" x:width / 2 + 8 action:@selector(toggle:) color:0x10232f]];
    [self.window makeKeyAndVisible];
    return YES;
}

- (void)applicationWillTerminate:(UIApplication *)application {
    [self.timer invalidate];
}
@end

int main(int argc, char **argv) {
    @autoreleasepool {
        return UIApplicationMain(argc, argv, nil, NSStringFromClass(Pulse.class));
    }
}
