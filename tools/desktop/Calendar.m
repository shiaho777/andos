#import "Markers.h"
#import <objc/runtime.h>
#include <dlfcn.h>

@protocol HKCalendarDay
- (UIColor *)color;
- (BOOL)drawCircle;
- (BOOL)useTodayColors;
- (BOOL)usesRoundedRectInsteadOfCircle;
- (UIColor *)nonTodayCircleColor;
@end

static void (*drawNative)(UIView *, SEL, CGRect);
static void (*drawSelection)(UIView *, SEL, CGRect);
static CGFloat *cornerRadius;
static UIColor *(*todayTint)(void);

static void drawDay(UIView<HKCalendarDay> *view, SEL selector, CGRect rect)
{
    BOOL selection = [view isKindOfClass:objc_getClass("DayCircleView")];
    if (NSThread.isMainThread && (selection || view.drawCircle) &&
        (!view.usesRoundedRectInsteadOfCircle || (cornerRadius && *cornerRadius > 0))) {
        UIColor *tint = selection ? view.color :
            (view.useTodayColors ? (todayTint ? todayTint() : nil) : view.nonTodayCircleColor);
        CGFloat radius = view.usesRoundedRectInsteadOfCircle ? *cornerRadius : 0;
        UIImage *image = desktopMarker([tint resolvedColorWithTraitCollection:view.traitCollection],
                                view.bounds.size, view.contentScaleFactor, radius, (selection || radius) ? 0 : 1);
        if (image) {
            [image drawInRect:view.bounds];
            static dispatch_once_t logged;
            dispatch_once(&logged, ^{
                [[NSString stringWithFormat:@"MobileCal hakios_calendar %zux%zu\n",
                    CGImageGetWidth(image.CGImage), CGImageGetHeight(image.CGImage)]
                    writeToFile:@"/private/var/idroid/calendar.log" atomically:YES encoding:NSUTF8StringEncoding error:nil];
            });
            return;
        }
    }
    (selection ? drawSelection : drawNative)(view, selector, rect);
}

__attribute__((constructor)) static void installCalendar(void)
{
    if (strcmp(getprogname(), "MobileCal") || !getenv("HAKIOS_INTERACTIVE_METAL")) return;
    cornerRadius = dlsym(RTLD_DEFAULT, "EKUILargeTextRoundedRectCornerRadius");
    Class selection = objc_getClass("DayCircleView");
    Method method = class_getInstanceMethod(selection, @selector(drawRect:));
    if (method && method != class_getInstanceMethod(class_getSuperclass(selection), @selector(drawRect:)) &&
        [selection instancesRespondToSelector:@selector(color)] &&
        [selection instancesRespondToSelector:@selector(usesRoundedRectInsteadOfCircle)])
        drawSelection = (void *)method_setImplementation(method, (IMP)drawDay);
    Class day = objc_getClass("CompactMonthWeekTodayCircle");
    Method draw = class_getInstanceMethod(day, @selector(drawRect:));
    if (!draw || draw == class_getInstanceMethod(class_getSuperclass(day), @selector(drawRect:)) ||
        ![day instancesRespondToSelector:@selector(drawCircle)] ||
        ![day instancesRespondToSelector:@selector(usesRoundedRectInsteadOfCircle)] ||
        ![day instancesRespondToSelector:@selector(nonTodayCircleColor)] ||
        ![day instancesRespondToSelector:@selector(useTodayColors)]) return;
    todayTint = dlsym(RTLD_DEFAULT, "CalendarAppTintColor");
    drawNative = (void *)method_setImplementation(draw, (IMP)drawDay);
}
