#import <Foundation/Foundation.h>

int checkDefaults(NSString *request)
{
    NSArray<NSString *> *parts = [request componentsSeparatedByString:@":"];
    if (parts.count != 2 || !parts.lastObject.length) return 41;
    NSString *step = parts.firstObject;
    NSString *token = parts.lastObject;
    NSString *domain = NSBundle.mainBundle.bundleIdentifier;
    NSString *suite = @"org.hakios.atlas.routes";
    NSUserDefaults *app = NSUserDefaults.standardUserDefaults;
    NSUserDefaults *routes = [[NSUserDefaults alloc] initWithSuiteName:suite];
    NSDictionary *route = @{@"stops": @[@"江湾", @"竹林"], @"meters": @4150,
                            @"request": [token dataUsingEncoding:NSUTF8StringEncoding]};
    if ([step isEqualToString:@"defaults-write"]) {
        [app registerDefaults:@{@"atlasDefault": @12}];
        if ([app integerForKey:@"atlasDefault"] != 12 || [app objectForKey:@"atlasRequest"]) return 42;
        [app setObject:token forKey:@"atlasRequest"];
        [app setBool:YES forKey:@"atlasEnabled"];
        [app setInteger:3 forKey:@"atlasCount"];
        [routes setObject:route forKey:@"atlasRequest"];
    } else if ([step isEqualToString:@"defaults-read"]) {
        if (![[app stringForKey:@"atlasRequest"] isEqual:token] || ![app boolForKey:@"atlasEnabled"] ||
            [app integerForKey:@"atlasCount"] != 3 || [app objectForKey:@"atlasDefault"] ||
            ![[routes dictionaryForKey:@"atlasRequest"] isEqual:route]) return 43;
        [app registerDefaults:@{@"atlasCount": @8}];
        [app removeObjectForKey:@"atlasCount"];
        if ([app integerForKey:@"atlasCount"] != 8) return 44;
        [app removePersistentDomainForName:suite];
        [app setPersistentDomain:@{@"atlasReplaced": token} forName:domain];
        if (![app synchronize]) return 45;
    } else if ([step isEqualToString:@"defaults-reset"]) {
        if (![[app stringForKey:@"atlasReplaced"] isEqual:token] || [app objectForKey:@"atlasRequest"] ||
            [app objectForKey:@"atlasCount"] || [routes objectForKey:@"atlasRequest"]) return 46;
        [app removePersistentDomainForName:domain];
    } else return 47;
    printf("NSUserDefaults OK %s\n", request.UTF8String);
    return 0;
}
