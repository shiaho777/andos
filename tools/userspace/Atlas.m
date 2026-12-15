#import <UIKit/UIKit.h>

UIView *atlasCard(NSDictionary *report, NSUInteger count);
int checkDefaults(NSString *request);

@interface AtlasRoute : NSObject
- (NSDictionary *)reportForStops:(NSArray *)stops request:(NSString *)request;
@end

@implementation AtlasRoute
- (NSDictionary *)reportForStops:(NSArray *)stops request:(NSString *)request
{
    NSMutableArray *names = [NSMutableArray array];
    NSInteger distance = 0;
    for (NSDictionary *stop in stops) {
        [names addObject:stop[@"name"]];
        distance += [stop[@"meters"] integerValue];
    }
    return @{@"request": request, @"route": [names componentsJoinedByString:@" → "],
             @"meters": @(distance), @"bundle": NSBundle.mainBundle.bundleIdentifier};
}
@end

@interface AtlasDelegate : UIResponder <UIApplicationDelegate>
@property(nonatomic, strong) UIWindow *window;
@end

@implementation AtlasDelegate
- (BOOL)application:(UIApplication *)application didFinishLaunchingWithOptions:(NSDictionary *)options
{
    NSBundle *app = NSBundle.mainBundle;
    NSArray *arguments = NSProcessInfo.processInfo.arguments;
    if (arguments.count != 2 || ![app.bundleIdentifier isEqualToString:@"org.hakios.atlas"]) return NO;
    NSURL *url = [app URLForResource:@"route" withExtension:@"json"];
    if (!url) return NO;
    NSData *data = [NSData dataWithContentsOfURL:url];
    if (!data) return NO;
    NSArray *stops = [NSJSONSerialization JSONObjectWithData:data options:0 error:NULL];
    if (![stops isKindOfClass:NSArray.class] || !stops.count) return NO;
    puts("NSBundle + JSON OK");
    Class routeClass = NSClassFromString(@"AtlasRoute");
    if (!routeClass || ![routeClass instancesRespondToSelector:@selector(reportForStops:request:)]) return NO;
    NSOperationQueue *queue = [NSOperationQueue new];
    __block NSDictionary *report;
    [queue addOperationWithBlock:^{
        @autoreleasepool {
            AtlasRoute *route = [routeClass new];
            report = [route reportForStops:stops request:arguments[1]];
        }
    }];
    [queue waitUntilAllOperationsAreFinished];
    if (!report) return NO;
    puts("Objective-C + NSOperationQueue OK");
    NSURL *directory = [NSURL fileURLWithPath:@"/private/var/tmp/Atlas" isDirectory:YES];
    NSFileManager *manager = NSFileManager.defaultManager;
    if (![manager createDirectoryAtURL:directory withIntermediateDirectories:YES attributes:nil error:NULL]) return NO;
    NSURL *file = [directory URLByAppendingPathComponent:@"report.json"];
    NSData *json = [NSJSONSerialization dataWithJSONObject:report options:0 error:NULL];
    if (![json writeToURL:file options:NSDataWritingAtomic error:NULL]) return NO;
    if (![[NSData dataWithContentsOfURL:file] isEqualToData:json]) return NO;
    printf("Foundation report OK %s\n", [report[@"request"] UTF8String]);
    UIViewController *controller = [UIViewController new];
    controller.view = atlasCard(report, stops.count);
    self.window = [[UIWindow alloc] initWithFrame:UIScreen.mainScreen.bounds];
    self.window.rootViewController = controller;
    [self.window makeKeyAndVisible];
    return YES;
}
@end

int main(int argc, char **argv)
{
    @autoreleasepool {
        if (argc == 2 && !strncmp(argv[1], "defaults-", 9))
            return checkDefaults([NSString stringWithUTF8String:argv[1]]);
        return UIApplicationMain(argc, argv, nil, NSStringFromClass(AtlasDelegate.class));
    }
}
