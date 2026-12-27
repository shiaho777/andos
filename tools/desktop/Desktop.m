#import <Foundation/Foundation.h>
#import <objc/message.h>
#import <objc/runtime.h>
#include <malloc/malloc.h>
#include <dlfcn.h>
#include <notify.h>
#include <sys/mman.h>
#include <sys/sysctl.h>
#include <unistd.h>

void configureWeather(void);
extern const void *_dyld_get_shared_cache_range(size_t *length);

static void (*setReason)(id, SEL, NSUInteger);
static BOOL (*usesDefaultProvider)(id, SEL);

static BOOL notificationProvider(id source, SEL command)
{
    if (usesDefaultProvider(source, command)) return YES;
    SEL identifier = sel_registerName("bundleIdentifier");
    if (![source respondsToSelector:identifier]) return NO;
    NSString *bundle = ((id (*)(id, SEL))objc_msgSend)(source, identifier);
    return [bundle isEqualToString:@"com.apple.mobilecal"];
}

static void configureCalendar(void)
{
    if (!access("/System/Library/UserNotifications", F_OK)) return;
    Class source = objc_getClass("UNSNotificationSourceDescription");
    Method method = class_getInstanceMethod(source, sel_registerName("useDefaultDataProvider"));
    if (method && method_getNumberOfArguments(method) == 2 && method_getTypeEncoding(method)[0] == 'B')
        usesDefaultProvider = (BOOL (*)(id, SEL))method_setImplementation(method, (IMP)notificationProvider);
}

static void trimStartupCaches(void *context)
{
    malloc_zone_pressure_relief(NULL, 0);
    size_t length = 0;
    const void *cache = _dyld_get_shared_cache_range(&length);
    if (cache && length) madvise((void *)cache, length, MADV_DONTNEED);
}

static void scheduleStartupTrim(void)
{
    int token;
    notify_register_dispatch("com.apple.springboard.finishedstartup", &token,
        dispatch_get_main_queue(), ^(int notification) {
            notify_cancel(notification);
            CFRunLoopObserverRef idle = CFRunLoopObserverCreateWithHandler(NULL, kCFRunLoopBeforeWaiting,
                false, 0, ^(CFRunLoopObserverRef observer, CFRunLoopActivity activity) {
                    dispatch_async_f(dispatch_get_global_queue(QOS_CLASS_UTILITY, 0), NULL, trimStartupCaches);
                });
            if (!idle) return;
            CFRunLoopAddObserver(CFRunLoopGetMain(), idle, kCFRunLoopCommonModes);
            CFRelease(idle);
        });
}

static void skipUnavailableFeature(id object, SEL command)
{
}

static BOOL dictationUnavailable(id object, SEL command)
{
    return NO;
}

static void skipAction(const char *name, const char *action)
{
    Method method = class_getInstanceMethod(objc_getClass(name), sel_registerName(action));
    if (method && method_getNumberOfArguments(method) == 2 && method_getTypeEncoding(method)[0] == 'v')
        method_setImplementation(method, (IMP)skipUnavailableFeature);
}

static void configureDictation(void)
{
    if (!access("/usr/libexec/assistantd", F_OK) ||
        !access("/System/Library/PrivateFrameworks/AssistantServices.framework/assistantd", F_OK)) return;
    Class connection = objc_getClass("UIDictationConnection");
    Method available = class_getInstanceMethod(connection, sel_registerName("isDictationAvailable"));
    skipAction("UIDictationConnection", "beginAvailabilityMonitoring");
    skipAction("UIDictationController", "postUIKeyboardDictationAvailabilityDidChangeNotification");
    if (available && method_getNumberOfArguments(available) == 2 && method_getTypeEncoding(available)[0] == 'B')
        method_setImplementation(available, (IMP)dictationUnavailable);
}

static void skipTelephonyRestart(id object, SEL command)
{
    static dispatch_once_t once;
    dispatch_once(&once, ^{
        fprintf(stderr, "HakiOS SpringBoard skipped telephony restart without CommCenter\n");
    });
}

static void configureTelephony(void)
{
    const char *absent = getenv("HAKIOS_NO_COMMCENTER");
    if (!absent || strcmp(absent, "1")) return;
    Class manager = objc_getClass("SBTelephonyManager");
    SEL restart = sel_registerName("_handleTelephonyDaemonRestart");
    Method method = class_getInstanceMethod(manager, restart);
    Method connection = class_getInstanceMethod(manager, sel_registerName("_serverConnection"));
    char type[64] = {};
    if (!connection || method_getNumberOfArguments(connection) != 2) return;
    method_getReturnType(connection, type, sizeof(type));
    if (!method || method_getNumberOfArguments(method) != 2 || method_getTypeEncoding(method)[0] != 'v' ||
        strcmp(type, "^{__CTServerConnection=}")) return;
    class_replaceMethod(manager, restart, (IMP)skipTelephonyRestart, method_getTypeEncoding(method));
}

static NSInteger snapshotFormat(id controller, SEL command, id snapshot)
{
    SEL opaque = sel_registerName("isImageOpaque");
    return [snapshot respondsToSelector:opaque] && ((BOOL (*)(id, SEL))objc_msgSend)(snapshot, opaque) ? 3 : 0;
}

static void configureSession(id controller, SEL command, NSUInteger reason)
{
    NSDictionary *profile = [NSDictionary dictionaryWithContentsOfFile:
        @"/private/var/mobile/Library/Preferences/com.apple.purplebuddy.plist"];
    BOOL configured = [profile[@"ForceNoBuddy"] boolValue] && [profile[@"SetupDone"] boolValue];
    setReason(controller, command, configured ? 0 : reason);
}

__attribute__((constructor)) static void startDesktop(void)
{
    char version[256] = {};
    size_t size = sizeof(version);
    if (sysctlbyname("kern.version", version, &size, NULL, 0) != 0 ||
        !strstr(version, "HakiOS xnu-8796.121.2/RELEASE_ARM64_T8015") ||
        access("/.hakios16", R_OK) != 0) return;
    @autoreleasepool {
        if (![[NSString stringWithContentsOfFile:@"/.hakios16" encoding:NSUTF8StringEncoding error:nil]
              isEqualToString:@"20F66\n"]) return;
        configureDictation();
        configureWeather();
        if (getenv("HAKIOS_INTERACTIVE_METAL")) {
            if (!strcmp(getprogname(), "MobileCal") || !strcmp(getprogname(), "Fitness") ||
                !strcmp(getprogname(), "MobileTimer"))
                dlopen("/usr/libexec/hakios-shadow.dylib", RTLD_NOW | RTLD_LOCAL);
            if (!strcmp(getprogname(), "Maps") && !access("/private/var/idroid/streets.mbtiles", F_OK) &&
                !dlopen("/usr/libexec/hakios-tiles.dylib", RTLD_NOW | RTLD_LOCAL)) {
                const char *error = dlerror();
                [[NSString stringWithFormat:@"Maps tile adapter unavailable %s\n", error ?: ""]
                    writeToFile:@"/private/var/idroid/streets.log" atomically:YES encoding:NSUTF8StringEncoding error:nil];
            }
        }
        if (strcmp(getprogname(), "SpringBoard")) return;
        scheduleStartupTrim();
        configureCalendar();
        configureTelephony();
        NSUserDefaults *keyboard = [[NSUserDefaults alloc] initWithSuiteName:@"com.apple.keyboard.preferences"];
        if (![keyboard boolForKey:@"DidShowContinuousPathIntroduction"])
            [keyboard setBool:YES forKey:@"DidShowContinuousPathIntroduction"];
        skipAction("SBAppSwitcherPageView", "_createOrDestroyWallpaperOverlayView");
        Method format = class_getClassMethod(objc_getClass("XBApplicationSnapshotManifestImpl"),
                                             sel_registerName("_outputFormatForSnapshot:"));
        char type[8] = {};
        if (format && method_getNumberOfArguments(format) == 3) {
            method_getReturnType(format, type, sizeof(type));
            if (!strcmp(type, @encode(NSInteger)) || !strcmp(type, @encode(NSUInteger)))
                method_setImplementation(format, (IMP)snapshotFormat);
        }
        Method method = class_getInstanceMethod(objc_getClass("SBSetupManager"),
                                                sel_registerName("_setSetupRequiredReason:"));
        if (!method || method_getNumberOfArguments(method) != 3) return;
        method_getArgumentType(method, 2, type, sizeof(type));
        if (strcmp(type, @encode(NSUInteger)) != 0) return;
        setReason = (void (*)(id, SEL, NSUInteger))method_setImplementation(method, (IMP)configureSession);
    }
}
