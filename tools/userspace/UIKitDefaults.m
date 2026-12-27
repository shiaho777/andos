#import <Foundation/Foundation.h>
#import <objc/runtime.h>

static NSMutableSet<NSString *> *names;
static NSURL *storage;
static NSDictionary *saved;

BOOL AndOSSavePreferences(void)
{
    if (!names) return NO;
    NSUserDefaults *defaults = NSUserDefaults.standardUserDefaults;
    @synchronized (names) {
        NSMutableDictionary *domains = [NSMutableDictionary dictionary];
        for (NSString *name in names) {
            NSDictionary *values = [defaults persistentDomainForName:name];
            if (values.count) domains[name] = values;
        }
        if ([saved isEqualToDictionary:domains]) return YES;
        NSData *data = [NSPropertyListSerialization dataWithPropertyList:domains
            format:NSPropertyListBinaryFormat_v1_0 options:0 error:nil];
        if (![data writeToURL:storage options:NSDataWritingAtomic error:nil]) return NO;
        saved = [domains copy];
        return YES;
    }
}

static void trackDomain(NSString *name)
{
    if (!name.length || [name isEqualToString:NSGlobalDomain] || [name isEqualToString:NSRegistrationDomain]) return;
    @synchronized (names) {
        [names addObject:[name copy]];
    }
}

@implementation NSUserDefaults (AndOSPersistence)
- (instancetype)initAndOSWithSuiteName:(NSString *)name
{
    self = [self initAndOSWithSuiteName:name];
    if (self) trackDomain(name);
    return self;
}

- (void)andosSetPersistentDomain:(NSDictionary *)domain forName:(NSString *)name
{
    trackDomain(name);
    [self andosSetPersistentDomain:domain forName:name];
}

- (BOOL)andosSynchronize
{
    return AndOSSavePreferences();
}
@end

static void exchange(SEL first, SEL second)
{
    Class cls = NSUserDefaults.class;
    method_exchangeImplementations(class_getInstanceMethod(cls, first), class_getInstanceMethod(cls, second));
}

static void installPreferences(void)
{
    NSString *bundle = NSBundle.mainBundle.bundleIdentifier;
    if (!bundle.length) return;
    NSURL *home = [NSURL fileURLWithPath:NSHomeDirectory() isDirectory:YES];
    NSURL *folder = [home URLByAppendingPathComponent:@"Library/Preferences" isDirectory:YES];
    storage = [folder URLByAppendingPathComponent:[bundle stringByAppendingString:@".andos.plist"]];
    NSDictionary *domains = @{};
    if ([NSFileManager.defaultManager fileExistsAtPath:storage.path]) {
        domains = [NSDictionary dictionaryWithContentsOfURL:storage error:nil];
        if (!domains) return;
        for (NSString *name in domains) {
            if (![name isKindOfClass:NSString.class] || !name.length ||
                ![domains[name] isKindOfClass:NSDictionary.class]) return;
        }
    }
    NSUserDefaults *defaults = NSUserDefaults.standardUserDefaults;
    for (NSString *name in domains) [defaults setPersistentDomain:domains[name] forName:name];
    saved = domains;
    names = [NSMutableSet setWithArray:domains.allKeys];
    trackDomain(bundle);
    exchange(@selector(initWithSuiteName:), @selector(initAndOSWithSuiteName:));
    exchange(@selector(setPersistentDomain:forName:), @selector(andosSetPersistentDomain:forName:));
    exchange(@selector(synchronize), @selector(andosSynchronize));
    [NSNotificationCenter.defaultCenter addObserverForName:NSUserDefaultsDidChangeNotification
        object:nil queue:nil usingBlock:^(__unused NSNotification *note) {
            AndOSSavePreferences();
        }];
}

__attribute__((constructor))
static void initializeDefaults(void)
{
    @autoreleasepool {
        installPreferences();
    }
}
