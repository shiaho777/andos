#include <dlfcn.h>
#import <UIKit/UIKit.h>
#import <objc/runtime.h>
#import <sys/stat.h>
#import <unistd.h>

static NSString *const snapshotPath = @"/private/var/idroid/weather/weather.json";
static NSString *const cityPath = @"/private/var/idroid/weather/city";

static NSArray<NSString *> *condition(NSInteger code, BOOL day)
{
    if (code == 0) return day ? @[@"Clear", @"sun.max.fill"] : @[@"Clear", @"moon.stars.fill"];
    if (code == 1 || code == 2)
        return day ? @[@"Partly Cloudy", @"cloud.sun.fill"] : @[@"Partly Cloudy", @"cloud.moon.fill"];
    if (code == 3) return @[@"Cloudy", @"cloud.fill"];
    if (code == 45 || code == 48) return @[@"Fog", @"cloud.fog.fill"];
    if (code >= 51 && code <= 57) return @[@"Drizzle", @"cloud.drizzle.fill"];
    if (code >= 61 && code <= 67) return @[@"Rain", @"cloud.rain.fill"];
    if ((code >= 71 && code <= 77) || code == 85 || code == 86) return @[@"Snow", @"cloud.snow.fill"];
    if (code >= 80 && code <= 82) return @[@"Showers", @"cloud.heavyrain.fill"];
    if (code >= 95) return @[@"Thunderstorms", @"cloud.bolt.rain.fill"];
    return @[@"", @"thermometer.medium"];
}

static NSString *degrees(NSNumber *value)
{
    return [NSString stringWithFormat:@"%@°", value];
}

static BOOL currentForecast(NSDictionary *data)
{
    NSTimeInterval age = NSDate.date.timeIntervalSince1970 - [data[@"time"] doubleValue];
    return age >= -900 && age < 21600;
}

static BOOL validForecast(NSDictionary *data)
{
    if (![data isKindOfClass:NSDictionary.class]) return NO;
    BOOL apple = [data[@"source"] isEqual:@"WeatherKit"];
    if (apple) {
        for (NSString *key in @[@"symbol", @"condition", @"legal"])
            if (![data[key] isKindOfClass:NSString.class]) return NO;
    } else if (![data[@"code"] isKindOfClass:NSNumber.class]) return NO;
    for (NSString *key in @[@"day", @"temperature", @"time", @"offset"])
        if (![data[key] isKindOfClass:NSNumber.class]) return NO;
    if (!currentForecast(data) || fabs([data[@"offset"] doubleValue]) > 50400) return NO;
    NSArray *days = data[@"days"];
    if (![days isKindOfClass:NSArray.class] || days.count != 7) return NO;
    for (NSDictionary *row in days) {
        if (![row isKindOfClass:NSDictionary.class]) return NO;
        if (apple ? ![row[@"symbol"] isKindOfClass:NSString.class] : ![row[@"code"] isKindOfClass:NSNumber.class]) return NO;
        for (NSString *key in @[@"time", @"low", @"high"])
            if (![row[key] isKindOfClass:NSNumber.class]) return NO;
    }
    return YES;
}

static void (*drawForecast)(CGSize, CGFloat, UIColor *, UIColor *, CGFloat, CGFloat, BOOL (^)(id));

@interface HKForecastView : UIView
@property(nonatomic) BOOL detailed;
@property(nonatomic, weak) UIViewController *presenter;
@property(nonatomic) NSDictionary *snapshot;
@property(nonatomic) NSTimer *timer;
@property(nonatomic) ino_t revision;
@property(nonatomic) struct timespec modified;
@property(nonatomic) CGSize renderedSize;
@property(nonatomic) UIView *backdrop;
@property(nonatomic) NSArray *appearance;
@end

@implementation HKForecastView

+ (Class)layerClass
{
    return CAGradientLayer.class;
}

- (void)dealloc
{
    [_timer invalidate];
}

- (void)didMoveToWindow
{
    [super didMoveToWindow];
    [self.timer invalidate];
    self.timer = nil;
    if (!self.window) return;
    [self setNeedsLayout];
    [self refresh];
    __weak HKForecastView *weakView = self;
    self.timer = [NSTimer scheduledTimerWithTimeInterval:5 repeats:YES block:^(NSTimer *timer) {
        [weakView refresh];
    }];
    self.timer.tolerance = 1;
}

- (void)refresh
{
    struct stat status;
    if (stat(snapshotPath.fileSystemRepresentation, &status) || status.st_size > 16384) {
        if (!self.snapshot) return;
        self.snapshot = nil;
        self.revision = 0;
        self.renderedSize = CGSizeZero;
        [self setNeedsLayout];
        return;
    }
    if (self.revision == status.st_ino && self.modified.tv_sec == status.st_mtimespec.tv_sec &&
        self.modified.tv_nsec == status.st_mtimespec.tv_nsec && self.snapshot) {
        if (!self.snapshot[@"forecast"] || currentForecast(self.snapshot[@"forecast"])) return;
    }
    NSData *bytes = [NSData dataWithContentsOfFile:snapshotPath];
    id obj = bytes ? [NSJSONSerialization JSONObjectWithData:bytes options:0 error:nil] : nil;
    if (![obj isKindOfClass:NSDictionary.class] || ![obj[@"city"] isKindOfClass:NSString.class] ||
        ![obj[@"cities"] isKindOfClass:NSArray.class] || ![obj[@"state"] isKindOfClass:NSString.class]) obj = nil;
    NSMutableDictionary *snapshot = [obj mutableCopy];
    if (!validForecast(snapshot[@"forecast"])) [snapshot removeObjectForKey:@"forecast"];
    self.snapshot = snapshot;
    self.revision = status.st_ino;
    self.modified = status.st_mtimespec;
    self.renderedSize = CGSizeZero;
    [self setNeedsLayout];
}

- (void)openWeather
{
    [UIApplication.sharedApplication openURL:[NSURL URLWithString:@"weather://"] options:@{} completionHandler:nil];
}

- (void)closeForecast
{
    [self.presenter dismissViewControllerAnimated:YES completion:nil];
}

- (void)showAttribution
{
    NSURL *url = [NSURL URLWithString:self.snapshot[@"forecast"][@"legal"]];
    if ([url.scheme isEqualToString:@"https"] && [url.host hasSuffix:@".apple.com"])
        [UIApplication.sharedApplication openURL:url options:@{} completionHandler:nil];
}

- (void)chooseCity
{
    UIViewController *controller = self.presenter;
    if (!controller || controller.presentedViewController) return;
    NSString *message = @"While HakiOS is open, Android can share location with iOS. Current Location sends rounded coordinates to WeatherKit and, if unavailable, Open-Meteo.";
    UIAlertController *menu = [UIAlertController alertControllerWithTitle:@"Weather location" message:message
                                                          preferredStyle:UIAlertControllerStyleActionSheet];
    for (NSString *name in self.snapshot[@"cities"]) {
        if (![name isKindOfClass:NSString.class] || name.length > 40) continue;
        [menu addAction:[UIAlertAction actionWithTitle:name style:UIAlertActionStyleDefault handler:^(UIAlertAction *action) {
            [name writeToFile:cityPath atomically:YES encoding:NSUTF8StringEncoding error:nil];
        }]];
    }
    [menu addAction:[UIAlertAction actionWithTitle:@"Cancel" style:UIAlertActionStyleCancel handler:nil]];
    menu.popoverPresentationController.sourceView = self;
    menu.popoverPresentationController.sourceRect = CGRectMake(CGRectGetMidX(self.bounds), 90, 1, 1);
    [controller presentViewController:menu animated:YES completion:nil];
}

- (void)label:(NSString *)text frame:(CGRect)frame size:(CGFloat)size weight:(CGFloat)weight alpha:(CGFloat)alpha
{
    UILabel *label = [[UILabel alloc] initWithFrame:frame];
    label.font = [UIFont systemFontOfSize:size weight:weight];
    label.textColor = [UIColor.whiteColor colorWithAlphaComponent:alpha];
    label.textAlignment = self.detailed ? NSTextAlignmentCenter : NSTextAlignmentLeft;
    label.adjustsFontSizeToFitWidth = YES;
    label.minimumScaleFactor = 0.64;
    label.text = text;
    [self addSubview:label];
}

- (void)symbol:(NSString *)name frame:(CGRect)frame
{
    UIImageView *icon = [[UIImageView alloc] initWithFrame:frame];
    UIImageSymbolConfiguration *style = [UIImageSymbolConfiguration configurationPreferringMulticolor];
    icon.image = [UIImage systemImageNamed:name withConfiguration:style];
    icon.tintColor = UIColor.whiteColor;
    icon.contentMode = UIViewContentModeScaleAspectFit;
    [self addSubview:icon];
}

- (void)button:(NSString *)title action:(SEL)action frame:(CGRect)frame
{
    UIButton *button = [UIButton buttonWithType:UIButtonTypeSystem];
    button.frame = frame;
    button.tintColor = UIColor.whiteColor;
    if (action == @selector(chooseCity)) {
        button.titleLabel.font = [UIFont systemFontOfSize:26 weight:UIFontWeightMedium];
        button.semanticContentAttribute = UISemanticContentAttributeForceRightToLeft;
        [button setTitle:[title stringByAppendingString:@"  "] forState:UIControlStateNormal];
        [button setImage:[UIImage systemImageNamed:@"chevron.down.circle.fill"] forState:UIControlStateNormal];
    } else {
        button.accessibilityLabel = title;
        [button setImage:[UIImage systemImageNamed:@"xmark"] forState:UIControlStateNormal];
    }
    [button addTarget:self action:action forControlEvents:UIControlEventTouchUpInside];
    [self addSubview:button];
}

- (UIView *)backgroundFrom:(UIColor *)top to:(UIColor *)bottom panelY:(CGFloat)y step:(CGFloat)step
{
    CAGradientLayer *gradient = (CAGradientLayer *)self.layer;
    CGFloat scale = self.window.screen.scale ?: self.contentScaleFactor;
    NSArray *appearance = @[top, bottom, [NSValue valueWithCGSize:self.bounds.size], @(scale), @(y), @(step)];
    if (self.backdrop && [self.appearance isEqual:appearance]) {
        [self insertSubview:self.backdrop atIndex:0];
        return self.backdrop;
    }
    gradient.colors = @[(id)top.CGColor, (id)bottom.CGColor];
    UIView *background = [[UIView alloc] initWithFrame:self.bounds];
    background.userInteractionEnabled = NO;
    self.backdrop = background;
    self.appearance = appearance;
    [self insertSubview:background atIndex:0];
    if (drawForecast && self.window) {
        __weak HKForecastView *weakView = self;
        __weak UIView *weakBackground = background;
        drawForecast(self.bounds.size, scale, top, bottom, y, step, ^BOOL(id contents) {
            HKForecastView *view = weakView;
            UIView *current = weakBackground;
            if (!current || current != view.backdrop || current.superview != view) return NO;
            [CATransaction begin];
            [CATransaction setDisableActions:YES];
            current.layer.contentsScale = scale;
            current.layer.contents = contents;
            for (UIView *part in current.subviews) [part removeFromSuperview];
            ((CAGradientLayer *)view.layer).colors = nil;
            [CATransaction commit];
            return YES;
        });
    }
    return background;
}

- (void)layoutSubviews
{
    [super layoutSubviews];
    if (drawForecast && !self.window) return;
    if (self.subviews.count && CGSizeEqualToSize(self.renderedSize, self.bounds.size)) return;
    self.renderedSize = self.bounds.size;
    for (UIView *view in self.subviews) [view removeFromSuperview];
    NSDictionary *data = self.snapshot[@"forecast"];
    NSString *city = self.snapshot[@"city"] ?: @"Weather";
    BOOL automatic = [city isEqualToString:@"Current Location"];
    NSString *nearby = self.snapshot[@"nearby"];
    if (!automatic || ![nearby isKindOfClass:NSString.class] || !nearby.length) nearby = nil;
    BOOL apple = [data[@"source"] isEqual:@"WeatherKit"];
    BOOL night = data && ![data[@"day"] boolValue];
    BOOL offline = [self.snapshot[@"state"] isEqual:@"offline"];
    NSString *status = offline ? @"Offline · Retrying…" : @"No weather data";
    NSString *state = self.snapshot[@"state"] ?: @"";
    NSDictionary *messages = @{@"loading": @"Updating…", @"permission": @"Allow location in Android settings",
                               @"disabled": @"Turn on Android location", @"locating": @"Finding your location…"};
    status = messages[state] ?: status;
    NSArray *sky = apple ? @[data[@"condition"], data[@"symbol"]] : condition([data[@"code"] integerValue], !night);
    NSArray *days = data[@"days"];
    NSDictionary *today = days.firstObject;
    NSString *range = [NSString stringWithFormat:@"H:%@  L:%@", degrees(today[@"high"]), degrees(today[@"low"])];
    UIColor *top = night ? [UIColor colorWithRed:0.06 green:0.11 blue:0.28 alpha:1]
                         : [UIColor colorWithRed:0.06 green:0.37 blue:0.71 alpha:1];
    UIColor *bottom = night ? [UIColor colorWithRed:0.26 green:0.34 blue:0.55 alpha:1]
                            : [UIColor colorWithRed:0.28 green:0.65 blue:0.88 alpha:1];
    CGFloat w = self.bounds.size.width, h = self.bounds.size.height;
    CGFloat panelY = MAX(48, self.safeAreaInsets.top) + 234;
    CGFloat step = self.detailed && data ? MIN(52, (h - panelY - 143) / 7) : 0;
    UIView *background = [self backgroundFrom:top to:bottom panelY:step > 0 ? panelY : 0 step:step];
    BOOL fallback = !background.layer.contents && !background.subviews.count;
    if (!self.detailed) {
        CGFloat left = 14, width = w - left * 2;
        CGFloat inset = automatic ? 18 : 0;
        if (automatic) [self symbol:@"location.fill" frame:CGRectMake(left, 15, 13, 13)];
        [self label:automatic ? (nearby ?: @"My Location") : city frame:CGRectMake(left + inset, 11, width - inset, 21)
               size:16 weight:UIFontWeightSemibold alpha:1];
        if (data) {
            [self label:degrees(data[@"temperature"]) frame:CGRectMake(left - 1, 29, width, 50)
                   size:42 weight:UIFontWeightLight alpha:1];
            [self symbol:sky[1] frame:CGRectMake(left, h - 76, 25, 20)];
            [self label:sky[0] frame:CGRectMake(left, h - 56, width, 16) size:13 weight:UIFontWeightSemibold alpha:1];
            [self label:range frame:CGRectMake(left, h - 40, width, 16) size:13 weight:UIFontWeightMedium alpha:1];
        } else {
            [self label:status frame:CGRectMake(left, h / 2 - 10, width, 21) size:14 weight:UIFontWeightMedium alpha:1];
        }
        NSString *credit = apple ? @" Weather" : @"Open-Meteo";
        if (!data) credit = @"";
        if (offline && data) credit = [credit stringByAppendingString:@" · Offline"];
        [self label:credit frame:CGRectMake(left, h - 22, width, 13)
               size:10 weight:UIFontWeightMedium alpha:0.85];
        return;
    }
    CGFloat y = MAX(48, self.safeAreaInsets.top) + 12;
    [self button:nearby ?: city action:@selector(chooseCity) frame:CGRectMake(46, y, w - 92, 46)];
    [self button:@"Show system weather" action:@selector(closeForecast) frame:CGRectMake(w - 49, y, 44, 44)];
    y += 48;
    if (data) {
        [self label:degrees(data[@"temperature"]) frame:CGRectMake(0, y, w, 96) size:88 weight:UIFontWeightThin alpha:1];
        [self label:sky[0] frame:CGRectMake(0, y + 98, w, 26) size:20 weight:UIFontWeightMedium alpha:1];
        [self label:range frame:CGRectMake(0, y + 124, w, 24) size:18 weight:UIFontWeightMedium alpha:1];
        y += 174;
        if (fallback) {
            UIView *panel = [[UIView alloc] initWithFrame:CGRectMake(18, y, w - 36, step * 7 + 45)];
            panel.backgroundColor = [UIColor colorWithWhite:0.1 alpha:0.17];
            panel.layer.cornerRadius = 18;
            [background addSubview:panel];
        }
        NSDateFormatter *dates = [NSDateFormatter new];
        dates.timeZone = [NSTimeZone timeZoneForSecondsFromGMT:[data[@"offset"] integerValue]];
        dates.dateFormat = @"EEE";
        [self label:@"7-DAY FORECAST" frame:CGRectMake(34, y + 9, 116, 21) size:12 weight:UIFontWeightSemibold alpha:0.8];
        [self label:@"°C" frame:CGRectMake(w - 63, y + 9, 34, 21) size:13 weight:UIFontWeightSemibold alpha:0.85];
        y += 36;
        for (NSDictionary *row in days) {
            NSDate *date = [NSDate dateWithTimeIntervalSince1970:[row[@"time"] doubleValue]];
            NSString *weekday = row == today ? @"Today" : [dates stringFromDate:date];
            if (fallback) {
                UIView *line = [[UIView alloc] initWithFrame:CGRectMake(34, y, w - 68, 0.5)];
                line.backgroundColor = [UIColor colorWithWhite:1 alpha:0.22];
                [background addSubview:line];
            }
            [self label:weekday frame:CGRectMake(29, y, 65, step) size:17 weight:UIFontWeightMedium alpha:1];
            [self symbol:apple ? row[@"symbol"] : condition([row[@"code"] integerValue], YES)[1]
                   frame:CGRectMake(w * 0.32, y + step / 2 - 11, 28, 22)];
            [self label:degrees(row[@"low"]) frame:CGRectMake(w - 165, y, 48, step) size:17 weight:UIFontWeightMedium alpha:0.75];
            [self label:degrees(row[@"high"]) frame:CGRectMake(w - 89, y, 48, step) size:17 weight:UIFontWeightMedium alpha:1];
            y += step;
        }
        dates.dateFormat = @"MMM d, HH:mm";
        NSString *time = [dates stringFromDate:[NSDate dateWithTimeIntervalSince1970:[data[@"time"] doubleValue]]];
        status = [NSString stringWithFormat:@"%@ · %@ local time", offline ? @"Offline" : @"Forecast", time];
        y += 27;
    } else {
        y = h * 0.47;
    }
    [self label:status frame:CGRectMake(0, y, w, 23) size:14 weight:UIFontWeightRegular alpha:0.95];
    if (apple) {
        UIButton *button = [UIButton buttonWithType:UIButtonTypeSystem];
        button.frame = CGRectMake(0, y + 15, w, 40);
        [button setTitle:@" Weather  ·  Other data sources ↗" forState:UIControlStateNormal];
        button.tintColor = UIColor.whiteColor;
        [button addTarget:self action:@selector(showAttribution) forControlEvents:UIControlEventTouchUpInside];
        [self addSubview:button];
    } else {
        NSString *credit = data ? @"Weather data by Open-Meteo · open-meteo.com" : @"Tap the location above to choose a city";
        if (automatic && data) credit = @"Current Location · Open-Meteo";
        [self label:credit frame:CGRectMake(0, y + 25, w, 20) size:12 weight:UIFontWeightMedium alpha:0.85];
    }
}

@end

@protocol HKWidget <NSObject>
- (NSString *)extensionBundleIdentifier;
- (id<HKWidget>)activeWidget;
@end

static void (*layoutStack)(UIViewController *, SEL);
static void (*activateWidget)(UIViewController *, SEL, id);

static void updateStack(UIViewController<HKWidget> *controller)
{
    UIView *view = controller.viewIfLoaded;
    if (!view) return;
    id<HKWidget> widget = [controller activeWidget];
    HKForecastView *card = objc_getAssociatedObject(controller, &layoutStack);
    if (![widget respondsToSelector:@selector(extensionBundleIdentifier)] ||
        ![[widget extensionBundleIdentifier] isEqualToString:@"com.apple.weather.widget"] ||
        fabs(view.bounds.size.width - view.bounds.size.height) > 1 || view.bounds.size.height < 145) {
        [card removeFromSuperview];
        objc_setAssociatedObject(controller, &layoutStack, nil, OBJC_ASSOCIATION_RETAIN_NONATOMIC);
        return;
    }
    if (card && card.superview == view) return;
    card = [[HKForecastView alloc] initWithFrame:view.bounds];
    [card addGestureRecognizer:[[UITapGestureRecognizer alloc] initWithTarget:card action:@selector(openWeather)]];
    card.layer.cornerRadius = 23;
    card.layer.cornerCurve = kCACornerCurveContinuous;
    card.clipsToBounds = YES;
    card.autoresizingMask = UIViewAutoresizingFlexibleWidth | UIViewAutoresizingFlexibleHeight;
    [view addSubview:card];
    objc_setAssociatedObject(controller, &layoutStack, card, OBJC_ASSOCIATION_RETAIN_NONATOMIC);
}

static void layoutWidget(UIViewController<HKWidget> *controller, SEL command)
{
    layoutStack(controller, command);
    updateStack(controller);
}

static void showWidget(UIViewController<HKWidget> *controller, SEL command, id widget)
{
    activateWidget(controller, command, widget);
    updateStack(controller);
}

void configureWeather(void)
{
    if ((!strcmp(getprogname(), "SpringBoard") && getenv("HAKIOS_SB_METAL")) ||
        (!strcmp(getprogname(), "Weather") && getenv("HAKIOS_WEATHER_METAL"))) {
        void *library = dlopen("/usr/libexec/hakios-shadow.dylib", RTLD_LOCAL | RTLD_NOW);
        if (library) drawForecast = dlsym(library, "drawForecast");
    }
    if (!access("/usr/libexec/locationd", F_OK) && access("/usr/libexec/hakios-weather", F_OK)) return;
    if (!strcmp(getprogname(), "Weather")) {
        [NSNotificationCenter.defaultCenter addObserverForName:UIApplicationDidBecomeActiveNotification
            object:nil queue:NSOperationQueue.mainQueue usingBlock:^(NSNotification *notification) {
                for (UIScene *scene in UIApplication.sharedApplication.connectedScenes) {
                    if (![scene isKindOfClass:UIWindowScene.class]) continue;
                    UIWindow *window = ((UIWindowScene *)scene).keyWindow;
                    UIViewController *parent = window.rootViewController;
                    if (!parent.viewIfLoaded.window || parent.presentedViewController) continue;
                    UIViewController *detail = [UIViewController new];
                    detail.modalPresentationStyle = UIModalPresentationFullScreen;
                    detail.overrideUserInterfaceStyle = UIUserInterfaceStyleDark;
                    HKForecastView *view = [[HKForecastView alloc] initWithFrame:window.bounds];
                    view.detailed = YES;
                    view.presenter = detail;
                    detail.view = view;
                    [parent presentViewController:detail animated:NO completion:nil];
                    return;
                }
            }];
        return;
    }
    if (strcmp(getprogname(), "SpringBoard")) return;
    Class stack = objc_getClass("SBHWidgetStackViewController");
    Method layout = class_getInstanceMethod(stack, @selector(viewWillLayoutSubviews));
    Method active = class_getInstanceMethod(stack, sel_registerName("setActiveWidget:"));
    if (!layout || !active || !class_getInstanceMethod(stack, @selector(activeWidget)) ||
        layout == class_getInstanceMethod(class_getSuperclass(stack), @selector(viewWillLayoutSubviews)) ||
        method_getNumberOfArguments(active) != 3 || method_getTypeEncoding(active)[0] != 'v') return;
    layoutStack = (void (*)(UIViewController *, SEL))method_setImplementation(layout, (IMP)layoutWidget);
    activateWidget = (void (*)(UIViewController *, SEL, id))method_setImplementation(active, (IMP)showWidget);
}
