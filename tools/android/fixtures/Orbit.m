#import <UIKit/UIKit.h>

@interface Demo : UIResponder <UIApplicationDelegate>
@property(nonatomic,strong) UIWindow *window;
@end

@implementation Demo
- (void)toggle:(UIButton *)button {
#ifdef HK_ORBIT_DOCUMENT
    NSURL *folder = [NSFileManager.defaultManager URLsForDirectory:NSDocumentDirectory inDomains:NSUserDomainMask].firstObject;
    NSURL *note = [folder URLByAppendingPathComponent:@"Orbit.txt"];
    if (![@"Orbit 2.0\n" writeToURL:note atomically:YES encoding:NSUTF8StringEncoding error:nil]) return;
#endif
    button.selected = !button.selected;
    self.window.rootViewController.view.backgroundColor = button.selected
        ? [UIColor colorWithRed:0.02 green:0.46 blue:0.42 alpha:1] : UIColor.systemIndigoColor;
}

- (BOOL)application:(UIApplication *)application didFinishLaunchingWithOptions:(NSDictionary *)options {
    self.window = [[UIWindow alloc] initWithFrame:UIScreen.mainScreen.bounds];
    UIViewController *controller = [UIViewController new];
    controller.view.backgroundColor = UIColor.systemIndigoColor;
    UILabel *title = [[UILabel alloc] initWithFrame:CGRectMake(0, CGRectGetMidY(controller.view.bounds) - 62,
                                                             CGRectGetWidth(controller.view.bounds), 44)];
    title.autoresizingMask = UIViewAutoresizingFlexibleWidth | UIViewAutoresizingFlexibleTopMargin | UIViewAutoresizingFlexibleBottomMargin;
    title.textAlignment = NSTextAlignmentCenter;
    title.textColor = UIColor.whiteColor;
    title.text = @"HakiOS · Orbit";
    title.font = [UIFont boldSystemFontOfSize:30];
    [controller.view addSubview:title];
    UIButton *button = [UIButton buttonWithType:UIButtonTypeCustom];
    button.frame = CGRectMake(CGRectGetMidX(controller.view.bounds) - 100, CGRectGetMidY(controller.view.bounds) + 10, 200, 52);
    button.autoresizingMask = UIViewAutoresizingFlexibleLeftMargin | UIViewAutoresizingFlexibleRightMargin |
                              UIViewAutoresizingFlexibleTopMargin | UIViewAutoresizingFlexibleBottomMargin;
    button.backgroundColor = UIColor.whiteColor;
    button.layer.cornerRadius = 26;
    button.titleLabel.font = [UIFont boldSystemFontOfSize:18];
    [button setTitleColor:UIColor.blackColor forState:UIControlStateNormal];
    [button setTitle:@"Tap to launch" forState:UIControlStateNormal];
    [button setTitle:@"In orbit" forState:UIControlStateSelected];
    [button addTarget:self action:@selector(toggle:) forControlEvents:UIControlEventTouchUpInside];
    [controller.view addSubview:button];
    self.window.rootViewController = controller;
    [self.window makeKeyAndVisible];
    return YES;
}
@end

int main(int argc, char *argv[]) {
    @autoreleasepool {
        return UIApplicationMain(argc, argv, nil, NSStringFromClass(Demo.class));
    }
}
