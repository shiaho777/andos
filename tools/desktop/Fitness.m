#import <UIKit/UIKit.h>
#import <UserNotifications/UserNotifications.h>
#import <objc/runtime.h>
#include <unistd.h>

@protocol HKFitnessState <NSObject>
- (BOOL)stateKnown;
- (NSInteger)currentPhase;
@end

@protocol HKFitnessScene <NSObject>
@property(nonatomic) BOOL presentingOnboarding;
- (UIWindow *)window;
- (id<HKFitnessState>)onboardingCoordinator;
- (id<HKFitnessState>)seymourAvailabilityManager;
- (void)_presentWelcomeViewsSetupOnboarding:(BOOL)askNotifications;
- (void)_setupActivityAppAndLoadData;
- (UIViewController *)activityTileViewController;
- (UITabBarController *)tabBarController;
@end

static void report(NSString *status)
{
    [[NSString stringWithFormat:@"Fitness pid=%d %@\n", getpid(), status]
        writeToFile:@"/private/var/idroid/fitness.log" atomically:YES encoding:NSUTF8StringEncoding error:nil];
}

@protocol HKHistoryController <NSObject>
- (instancetype)initWithDateCache:(id)dates;
- (instancetype)initWithDataProvider:(id)provider activityDateCache:(id)dates
                 badgeImageFactory:(id)badges workoutFormattingManager:(id)formatting;
@end

static UIView *ringView(UIView *view)
{
    if ([view isKindOfClass:objc_getClass("ARUIRingsView")]) return view;
    for (UIView *child in view.subviews) {
        UIView *rings = ringView(child);
        if (rings) return rings;
    }
    return nil;
}

static void inspectSummary(id<HKFitnessScene> scene, NSInteger attempts)
{
    UIViewController *summary = scene.activityTileViewController;
    UITabBarController *tabs = scene.tabBarController;
    UITableView *table = [summary isKindOfClass:UITableViewController.class] ?
        ((UITableViewController *)summary).tableView : nil;
    UIView *rings = ringView(summary.viewIfLoaded);
    if (summary.viewIfLoaded.window && summary.view.window == scene.window &&
        tabs.selectedViewController == summary.navigationController && table.visibleCells.count &&
        rings.window && !rings.hidden && !CGRectIsEmpty(rings.bounds)) {
        report([NSString stringWithFormat:@"summary=%@ sections=%ld visible=%lu rings=%@",
            NSStringFromClass(summary.class), (long)table.numberOfSections, (unsigned long)table.visibleCells.count,
            rings.class]);
        return;
    }
    if (attempts > 0) {
        dispatch_after(dispatch_time(DISPATCH_TIME_NOW, 250 * NSEC_PER_MSEC), dispatch_get_main_queue(), ^{
            inspectSummary(scene, attempts - 1);
        });
    } else {
        report([NSString stringWithFormat:@"summary unavailable %@ tabs=%@ table=%@ visible=%lu rings=%@",
            summary.class, tabs.selectedViewController.class, table.class, (unsigned long)table.visibleCells.count, rings.class]);
    }
}

static void addOfflineViews(UIViewController *welcome, id<HKFitnessScene> scene)
{
    if (!welcome || !access("/System/Library/PrivateFrameworks/HealthDaemon.framework/healthd", F_OK) ||
        !access("/usr/libexec/healthd", F_OK)) return;
    Class cache = objc_getClass("_TtC10FitnessApp17ActivityDateCache");
    Class month = objc_getClass("MonthViewController");
    Class history = objc_getClass("CHActivityHistoryNavigationController");
    if (!cache || ![month isSubclassOfClass:UIViewController.class] ||
        ![history isSubclassOfClass:UINavigationController.class] ||
        ![month instancesRespondToSelector:@selector(initWithDataProvider:activityDateCache:badgeImageFactory:workoutFormattingManager:)] ||
        ![history instancesRespondToSelector:@selector(initWithDateCache:)]) return;
    __weak UIViewController *host = welcome;
    UIAction *open = [UIAction actionWithHandler:^(UIAction *action) {
        UIViewController *presenter = host;
        if (!presenter.view.window || presenter.presentedViewController) return;
        id dates = [cache new];
        if (!dates) return;
        UIViewController *calendar = [(UIViewController<HKHistoryController> *)[month alloc]
            initWithDataProvider:nil activityDateCache:dates badgeImageFactory:nil workoutFormattingManager:nil];
        UINavigationController *navigation = [(UINavigationController<HKHistoryController> *)[history alloc] initWithDateCache:dates];
        if (!calendar || !navigation) return;
        navigation.overrideUserInterfaceStyle = UIUserInterfaceStyleDark;
        navigation.viewControllers = @[calendar];
        [presenter presentViewController:navigation animated:YES completion:^{
            UIView *rings = ringView(calendar.view);
            if (rings.window && !rings.hidden && !CGRectIsEmpty(rings.bounds))
                report([NSString stringWithFormat:@"history=%@ rings=%@", calendar.class, rings.class]);
        }];
    }];
    UIButton *button = [UIButton buttonWithType:UIButtonTypeSystem primaryAction:open];
    BOOL chinese = [NSLocale.preferredLanguages.firstObject hasPrefix:@"zh"];
    [button setTitle:chinese ? @"离线活动月历" : @"Offline Calendar" forState:UIControlStateNormal];
    button.tintColor = UIColor.systemGreenColor;
    UIStackView *actions = [[UIStackView alloc] initWithArrangedSubviews:@[button]];
    actions.spacing = 20;
    if ([scene respondsToSelector:@selector(_setupActivityAppAndLoadData)] &&
        [scene respondsToSelector:@selector(activityTileViewController)] &&
        [scene respondsToSelector:@selector(tabBarController)] && !scene.activityTileViewController) {
        UIAction *show = [UIAction actionWithHandler:^(UIAction *action) {
            UIViewController *presenter = host;
            id<HKFitnessScene> current = (id)presenter.view.window.windowScene.delegate;
            if (!presenter.view.window || presenter.presentedViewController ||
                ![current isKindOfClass:objc_getClass("PhoneSceneDelegate")] || current.activityTileViewController) return;
            report(@"loading summary");
            current.presentingOnboarding = NO;
            [current _setupActivityAppAndLoadData];
            inspectSummary(current, 40);
        }];
        UIButton *summary = [UIButton buttonWithType:UIButtonTypeSystem primaryAction:show];
        [summary setTitle:chinese ? @"离线摘要" : @"Offline Summary" forState:UIControlStateNormal];
        summary.tintColor = button.tintColor;
        [actions insertArrangedSubview:summary atIndex:0];
    }
    actions.translatesAutoresizingMaskIntoConstraints = NO;
    [welcome.view addSubview:actions];
    UILayoutGuide *area = welcome.view.safeAreaLayoutGuide;
    [NSLayoutConstraint activateConstraints:@[
        [actions.centerXAnchor constraintEqualToAnchor:area.centerXAnchor],
        [actions.bottomAnchor constraintEqualToAnchor:area.bottomAnchor constant:-110],
        [actions.heightAnchor constraintGreaterThanOrEqualToConstant:44],
        [actions.widthAnchor constraintLessThanOrEqualToAnchor:area.widthAnchor constant:-24]
    ]];
}

static BOOL needsWelcome(id<HKFitnessScene> delegate)
{
    id<HKFitnessState> coordinator = delegate.onboardingCoordinator;
    id<HKFitnessState> availability = delegate.seymourAvailabilityManager;
    return delegate.window && !delegate.window.rootViewController && !delegate.presentingOnboarding &&
        [coordinator respondsToSelector:@selector(currentPhase)] && (NSUInteger)coordinator.currentPhase < 2 &&
        [availability respondsToSelector:@selector(stateKnown)] && !availability.stateKnown;
}

static void checkWindow(UIWindowScene *scene)
{
    id<HKFitnessScene> delegate = (id)scene.delegate;
    if (![delegate isKindOfClass:objc_getClass("PhoneSceneDelegate")] ||
        ![delegate respondsToSelector:@selector(window)] ||
        ![delegate respondsToSelector:@selector(onboardingCoordinator)] ||
        ![delegate respondsToSelector:@selector(seymourAvailabilityManager)] ||
        ![delegate respondsToSelector:@selector(presentingOnboarding)] ||
        ![delegate respondsToSelector:@selector(setPresentingOnboarding:)] ||
        ![delegate respondsToSelector:@selector(_presentWelcomeViewsSetupOnboarding:)]) return;
    if (!needsWelcome(delegate)) {
        report([NSString stringWithFormat:@"root=%@", delegate.window.rootViewController.class]);
        return;
    }
    report(@"waiting for notification settings");
    [UNUserNotificationCenter.currentNotificationCenter getNotificationSettingsWithCompletionHandler:^(UNNotificationSettings *settings) {
        dispatch_async(dispatch_get_main_queue(), ^{
            if (scene.delegate != (id)delegate || scene.activationState == UISceneActivationStateUnattached ||
                !needsWelcome(delegate)) return;
            delegate.presentingOnboarding = YES;
            [delegate _presentWelcomeViewsSetupOnboarding:settings.authorizationStatus == UNAuthorizationStatusNotDetermined];
            if (!delegate.window.rootViewController) delegate.presentingOnboarding = NO;
            UIViewController *root = delegate.window.rootViewController;
            report([NSString stringWithFormat:@"welcome root=%@", root.class]);
            dispatch_async(dispatch_get_main_queue(), ^{
                UIViewController *page = root.presentedViewController ?: root;
                if ([page isKindOfClass:UINavigationController.class])
                    page = ((UINavigationController *)page).topViewController;
                if ([page isKindOfClass:objc_getClass("CHWelcomeViewController")]) addOfflineViews(page, delegate);
                else report([NSString stringWithFormat:@"unexpected page %@ root=%@ presented=%@",
                    page.class, root.class, root.presentedViewController.class]);
            });
        });
    }];
}

__attribute__((constructor)) static void installFitness(void)
{
    if (strcmp(getprogname(), "Fitness") || !getenv("HAKIOS_INTERACTIVE_METAL")) return;
    report(@"waiting for scene");
    [NSNotificationCenter.defaultCenter addObserverForName:UISceneWillConnectNotification object:nil
        queue:NSOperationQueue.mainQueue usingBlock:^(NSNotification *note) {
            if (![note.object isKindOfClass:UIWindowScene.class]) return;
            dispatch_after(dispatch_time(DISPATCH_TIME_NOW, 1500 * NSEC_PER_MSEC), dispatch_get_main_queue(), ^{
                checkWindow(note.object);
            });
        }];
}
