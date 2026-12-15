#import <Foundation/Foundation.h>

int showAtlas(NSDictionary *report, NSUInteger count);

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

int main(void)
{
    @autoreleasepool {
        NSBundle *app = NSBundle.mainBundle;
        NSArray *arguments = NSProcessInfo.processInfo.arguments;
        if (arguments.count != 2 || ![app.bundleIdentifier isEqualToString:@"org.hakios.atlas"]) return 1;
        NSURL *url = [app URLForResource:@"route" withExtension:@"json"];
        if (!url) return 2;
        NSData *data = [NSData dataWithContentsOfURL:url];
        if (!data) return 3;
        NSArray *stops = [NSJSONSerialization JSONObjectWithData:data options:0 error:NULL];
        if (![stops isKindOfClass:NSArray.class] || !stops.count) return 4;
        puts("NSBundle + JSON OK");
        Class routeClass = NSClassFromString(@"AtlasRoute");
        if (!routeClass || ![routeClass instancesRespondToSelector:@selector(reportForStops:request:)]) return 5;
        NSOperationQueue *queue = [NSOperationQueue new];
        __block NSDictionary *report;
        [queue addOperationWithBlock:^{
            @autoreleasepool {
                AtlasRoute *route = [routeClass new];
                report = [route reportForStops:stops request:arguments[1]];
            }
        }];
        [queue waitUntilAllOperationsAreFinished];
        if (!report) return 6;
        puts("Objective-C + NSOperationQueue OK");
        NSURL *directory = [NSURL fileURLWithPath:@"/private/var/tmp/Atlas" isDirectory:YES];
        NSFileManager *manager = NSFileManager.defaultManager;
        if (![manager createDirectoryAtURL:directory withIntermediateDirectories:YES attributes:nil error:NULL]) return 7;
        NSURL *file = [directory URLByAppendingPathComponent:@"report.json"];
        NSData *json = [NSJSONSerialization dataWithJSONObject:report options:0 error:NULL];
        if (![json writeToURL:file options:NSDataWritingAtomic error:NULL]) return 8;
        if (![[NSData dataWithContentsOfURL:file] isEqualToData:json]) return 9;
        printf("Foundation report OK %s\n", [report[@"request"] UTF8String]);
        return showAtlas(report, stops.count);
    }
}
