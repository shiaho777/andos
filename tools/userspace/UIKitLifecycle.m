#import "UIKitLifecycle.h"
#import "UIKitDisplay.h"
#import <objc/runtime.h>
#import <QuartzCore/QuartzCore.h>

@interface HakiOSSession : UISceneSession
@property(nonatomic, strong) UISceneConfiguration *selected;
@property(nonatomic, weak) UIScene *attached;
@end

@implementation HakiOSSession
- (UISceneSessionRole)role { return UIWindowSceneSessionRoleApplication; }
- (NSString *)persistentIdentifier { return NSBundle.mainBundle.bundleIdentifier; }
- (UISceneConfiguration *)configuration { return self.selected; }
- (UIScene *)scene { return self.attached; }
@end

@interface HakiOSOptions : UISceneConnectionOptions
@end

@implementation HakiOSOptions
- (NSSet *)URLContexts { return [NSSet set]; }
- (NSSet *)userActivities { return [NSSet set]; }
@end

static __weak UIWindow *activeWindow;

@interface HakiOSScene : UIWindowScene
@property(nonatomic, strong) HakiOSSession *connection;
@property(nonatomic, strong) id<UIWindowSceneDelegate> handler;
@property(nonatomic, strong) NSPointerArray *members;
@property(nonatomic) UISceneActivationState state;
- (void)attach:(UIWindow *)window;
- (void)detach:(UIWindow *)window;
@end

@implementation HakiOSScene
- (UISceneSession *)session { return self.connection; }
- (id<UISceneDelegate>)delegate { return self.handler; }
- (void)setDelegate:(id<UISceneDelegate>)value { self.handler = (id<UIWindowSceneDelegate>)value; }
- (UISceneActivationState)activationState { return self.state; }
- (UIScreen *)screen { return UIScreen.mainScreen; }
- (UITraitCollection *)traitCollection { return self.screen.traitCollection; }
- (id<UICoordinateSpace>)coordinateSpace { return self.screen.coordinateSpace; }
- (UIInterfaceOrientation)interfaceOrientation
{
    CGSize size = self.screen.bounds.size;
    return size.width > size.height ? UIInterfaceOrientationLandscapeLeft : UIInterfaceOrientationPortrait;
}
- (UIResponder *)nextResponder { return UIApplication.sharedApplication; }
- (NSArray<UIWindow *> *)windows { return self.members.allObjects; }
- (UIWindow *)keyWindow
{
    UIWindow *visible = nil;
    for (UIWindow *window in self.windows) {
        if (window.hidden) continue;
        if (window == activeWindow) return window;
        visible = window;
    }
    return visible;
}
- (void)attach:(UIWindow *)window
{
    if (!window || [self.windows containsObject:window]) return;
    [self.members compact];
    [self.members addPointer:(__bridge void *)window];
}
- (void)detach:(UIWindow *)window
{
    for (NSUInteger i = 0; i < self.members.count; i++) {
        if ([self.members pointerAtIndex:i] == (__bridge void *)window) {
            [self.members removePointerAtIndex:i];
            break;
        }
    }
}
@end

static HakiOSScene *scene;
static UIApplicationState state = UIApplicationStateInactive;

@implementation UIApplication (HakiOSLifecycle)
- (UIApplicationState)hakiosApplicationState { return state; }
- (NSSet *)hakiosConnectedScenes { return scene ? [NSSet setWithObject:scene] : [self hakiosConnectedScenes]; }
- (NSSet *)hakiosOpenSessions { return scene ? [NSSet setWithObject:scene.session] : [self hakiosOpenSessions]; }
@end

@implementation UIWindow (HakiOSLifecycle)
- (instancetype)initHakiOSWithWindowScene:(UIWindowScene *)value
{
    if (!scene || value != scene) return [self initHakiOSWithWindowScene:value];
    self = [self initWithFrame:scene.screen.bounds];
    [scene attach:self];
    return self;
}
- (UIWindowScene *)hakiosWindowScene
{
    if (scene && [scene.windows containsObject:self]) return scene;
    return [self hakiosWindowScene];
}
- (void)hakiosSetWindowScene:(UIWindowScene *)value
{
    if (scene && value == scene) {
        [scene attach:self];
        return;
    }
    [scene detach:self];
    [self hakiosSetWindowScene:value];
}
@end

static void exchange(Class cls, SEL original, SEL replacement)
{
    method_exchangeImplementations(class_getInstanceMethod(cls, original), class_getInstanceMethod(cls, replacement));
}

static void sceneHooks(void)
{
    exchange(UIApplication.class, @selector(connectedScenes), @selector(hakiosConnectedScenes));
    exchange(UIApplication.class, @selector(openSessions), @selector(hakiosOpenSessions));
    exchange(UIWindow.class, @selector(initWithWindowScene:), @selector(initHakiOSWithWindowScene:));
    exchange(UIWindow.class, @selector(windowScene), @selector(hakiosWindowScene));
    exchange(UIWindow.class, @selector(setWindowScene:), @selector(hakiosSetWindowScene:));
}

static void notify(NSNotificationName name, id sender)
{
    [NSNotificationCenter.defaultCenter postNotificationName:name object:sender];
}

static UIStoryboard *storyboard(NSString *name)
{
    if (![name isKindOfClass:NSString.class] || !name.length || ![name.lastPathComponent isEqual:name]) return nil;
    if (![NSBundle.mainBundle URLForResource:name withExtension:@"storyboardc"]) return nil;
    return [UIStoryboard storyboardWithName:name bundle:NSBundle.mainBundle];
}

static UIWindow *initialWindow(UIStoryboard *board, id<UIWindowSceneDelegate> owner)
{
    if (!board) return nil;
    UIViewController *root = [board instantiateInitialViewController];
    if (!root) return nil;
    UIWindow *window = scene ? [[UIWindow alloc] initWithWindowScene:scene] :
                               [[UIWindow alloc] initWithFrame:UIScreen.mainScreen.bounds];
    window.rootViewController = root;
    if ([owner respondsToSelector:@selector(setWindow:)]) owner.window = window;
    return window;
}

@implementation HakiOSLifecycle {
    UIApplication *_app;
    id<UIApplicationDelegate> _delegate;
    UIWindow *_initial;
    NSPointerArray *_order;
}

- (void)windowChanged:(NSNotification *)note
{
    UIWindow *window = note.object;
    if (![window isKindOfClass:UIWindow.class]) return;
    BOOL hidden = [note.name isEqual:UIWindowDidBecomeHiddenNotification];
    if (hidden && window == activeWindow) activeWindow = nil;
    if ([note.name isEqual:UIWindowDidBecomeKeyNotification]) activeWindow = window;
    for (NSUInteger i = 0; i < _order.count; i++) {
        if ([_order pointerAtIndex:i] == (__bridge void *)window) {
            [_order removePointerAtIndex:i];
            break;
        }
    }
    [_order compact];
    if (!hidden) [_order addPointer:(__bridge void *)window];
}

- (NSArray<UIWindow *> *)visibleWindows
{
    NSMutableOrderedSet<UIWindow *> *windows = [NSMutableOrderedSet orderedSet];
    UIWindow *base = self.window;
    if (base) [windows addObject:base];
    for (UIWindow *window in scene.windows) {
        if (window != base && ![_order.allObjects containsObject:window]) [windows addObject:window];
    }
    for (UIWindow *window in _order.allObjects) {
        [windows removeObject:window];
        [windows addObject:window];
    }
    NSMutableArray<UIWindow *> *result = [NSMutableArray array];
    for (UIWindow *window in windows) {
        if (window.hidden || window.alpha <= 0.01 || CGRectIsEmpty(window.bounds)) continue;
        if (window != base && !window.rootViewController && ![scene.windows containsObject:window]) continue;
        NSUInteger index = result.count;
        while (index && result[index - 1].windowLevel > window.windowLevel) index--;
        [result insertObject:window atIndex:index];
    }
    return result;
}

static CGAffineTransform windowTransform(UIWindow *window)
{
    CALayer *layer = window.layer;
    CGPoint anchor = layer.anchorPoint;
    CGRect bounds = layer.bounds;
    CGAffineTransform matrix = CGAffineTransformMakeTranslation(layer.position.x, layer.position.y);
    matrix = CGAffineTransformConcat(layer.affineTransform, matrix);
    return CGAffineTransformTranslate(matrix, -bounds.origin.x - anchor.x * bounds.size.width,
                                      -bounds.origin.y - anchor.y * bounds.size.height);
}

- (CGPoint)convert:(CGPoint)point toWindow:(UIWindow *)window
{
    return CGPointApplyAffineTransform(point, CGAffineTransformInvert(windowTransform(window)));
}

- (UIWindow *)windowAt:(CGPoint)point
{
    for (UIWindow *window in self.visibleWindows.reverseObjectEnumerator) {
        CGPoint local = [self convert:point toWindow:window];
        if (window.userInteractionEnabled && [window hitTest:local withEvent:nil]) return window;
    }
    return nil;
}

- (BOOL)render:(CGContextRef)context
{
    NSArray<UIWindow *> *windows = self.visibleWindows;
    if (!windows.count) return NO;
    CGContextClearRect(context, UIScreen.mainScreen.bounds);
    UIGraphicsPushContext(context);
    for (UIWindow *window in windows) {
        [window layoutIfNeeded];
        CGContextSaveGState(context);
        CGContextConcatCTM(context, windowTransform(window));
        CGContextClipToRect(context, window.bounds);
        [window.layer renderInContext:context];
        CGContextRestoreGState(context);
    }
    UIGraphicsPopContext();
    return YES;
}

- (UIWindow *)window
{
    id<UIWindowSceneDelegate> owner = scene ? scene.handler : (id<UIWindowSceneDelegate>)_delegate;
    UIWindow *window = [owner respondsToSelector:@selector(window)] ? owner.window : nil;
    return window ?: scene.keyWindow ?: _initial;
}

- (BOOL)connect:(NSDictionary *)manifest
{
    HakiOSSession *session = class_createInstance(HakiOSSession.class, 0);
    HakiOSOptions *options = class_createInstance(HakiOSOptions.class, 0);
    NSDictionary *configurations = manifest[@"UISceneConfigurations"];
    if (configurations && ![configurations isKindOfClass:NSDictionary.class]) return NO;
    NSArray *entries = configurations[session.role] ?: @[];
    if (![entries isKindOfClass:NSArray.class]) return NO;
    NSDictionary *selected = entries.firstObject;
    if (selected && ![selected isKindOfClass:NSDictionary.class]) return NO;
    NSString *configurationName = selected[@"UISceneConfigurationName"];
    if (configurationName && ![configurationName isKindOfClass:NSString.class]) return NO;
    session.selected = [UISceneConfiguration configurationWithName:configurationName sessionRole:session.role];
    if ([_delegate respondsToSelector:@selector(application:configurationForConnectingSceneSession:options:)]) {
        UISceneConfiguration *config = [_delegate application:_app configurationForConnectingSceneSession:session
                                                      options:options];
        if (!config || ![config.role isEqual:session.role]) return NO;
        session.selected = config;
        if (config.name.length) {
            selected = nil;
            for (NSDictionary *entry in entries) {
                if ([entry isKindOfClass:NSDictionary.class] && [config.name isEqual:entry[@"UISceneConfigurationName"]]) {
                    selected = entry;
                    break;
                }
            }
        }
    }
    Class handler = session.selected.delegateClass;
    NSString *name = selected[@"UISceneDelegateClassName"];
    if (!handler && [name isKindOfClass:NSString.class]) {
        handler = NSClassFromString(name);
        if (!handler) return NO;
    }
    if (handler && ![handler conformsToProtocol:@protocol(UISceneDelegate)]) return NO;
    if (session.selected.sceneClass && session.selected.sceneClass != UIWindowScene.class) return NO;
    session.selected.delegateClass = handler;
    session.selected.sceneClass = UIWindowScene.class;
    scene = class_createInstance(HakiOSScene.class, 0);
    scene.connection = session;
    session.attached = scene;
    scene.members = NSPointerArray.weakObjectsPointerArray;
    scene.state = UISceneActivationStateUnattached;
    sceneHooks();
    scene.handler = [handler new];
    UIStoryboard *board = session.selected.storyboard ?: storyboard(selected[@"UISceneStoryboardFile"]);
    _initial = initialWindow(board, scene.handler);
    if ([scene.handler respondsToSelector:@selector(scene:willConnectToSession:options:)])
        [scene.handler scene:scene willConnectToSession:session options:options];
    notify(UISceneWillConnectNotification, scene);
    [scene attach:self.window];
    return YES;
}

- (int)launch:(UIApplication *)application delegate:(id<UIApplicationDelegate>)delegate
{
    _order = NSPointerArray.weakObjectsPointerArray;
    for (NSNotificationName name in @[UIWindowDidBecomeVisibleNotification, UIWindowDidBecomeHiddenNotification,
                                      UIWindowDidBecomeKeyNotification]) {
        [NSNotificationCenter.defaultCenter addObserver:self selector:@selector(windowChanged:) name:name object:nil];
    }
    _app = application;
    _delegate = delegate;
    _app.delegate = delegate;
    if (!_app || !delegate || _app.delegate != delegate) return 26;
    exchange(UIApplication.class, @selector(applicationState), @selector(hakiosApplicationState));
    NSDictionary *info = NSBundle.mainBundle.infoDictionary;
    NSDictionary *manifest = info[@"UIApplicationSceneManifest"];
    if (manifest && ![manifest isKindOfClass:NSDictionary.class]) return 35;
    if (!manifest[@"UISceneConfigurations"] &&
        ![delegate respondsToSelector:@selector(application:configurationForConnectingSceneSession:options:)])
        manifest = nil;
    if (!manifest) _initial = initialWindow(storyboard(info[@"UIMainStoryboardFile"]), (id<UIWindowSceneDelegate>)delegate);
    if ([delegate respondsToSelector:@selector(application:willFinishLaunchingWithOptions:)] &&
        ![delegate application:_app willFinishLaunchingWithOptions:nil]) return 27;
    if ([delegate respondsToSelector:@selector(application:didFinishLaunchingWithOptions:)] &&
        ![delegate application:_app didFinishLaunchingWithOptions:nil]) return 28;
    notify(UIApplicationDidFinishLaunchingNotification, _app);
    if (manifest && ![self connect:manifest]) return 35;
    UIWindow *window = self.window;
    if (!window.rootViewController) return 29;
    window.frame = UIScreen.mainScreen.bounds;
    if (window == _initial && window.hidden) [window makeKeyAndVisible];
    if (window.hidden) return 29;
    [self resume];
    return 0;
}

- (BOOL)navigateBack
{
    UIWindow *top = activeWindow;
    if (!top || top.hidden || !top.rootViewController) top = self.visibleWindows.lastObject;
    UIViewController *controller = top.rootViewController ?: self.window.rootViewController;
    UIViewController *modal = nil;
    UINavigationController *navigation = nil;
    while (controller) {
        if (controller.isBeingDismissed || controller.isBeingPresented || controller.transitionCoordinator) return YES;
        if (controller.presentedViewController) {
            controller = controller.presentedViewController;
            modal = controller;
            navigation = nil;
        } else if ([controller isKindOfClass:UINavigationController.class]) {
            UINavigationController *stack = (UINavigationController *)controller;
            if (stack.viewControllers.count > 1) navigation = stack;
            controller = stack.topViewController;
        } else if ([controller isKindOfClass:UITabBarController.class]) {
            controller = ((UITabBarController *)controller).selectedViewController;
        } else if ([controller isKindOfClass:UISplitViewController.class]) {
            controller = ((UISplitViewController *)controller).viewControllers.lastObject;
        } else {
            break;
        }
    }
    if (navigation) {
        [navigation popViewControllerAnimated:NO];
        return YES;
    }
    if (!modal) return NO;
    UIPresentationController *presentation = modal.presentationController;
    id<UIAdaptivePresentationControllerDelegate> delegate = presentation.delegate;
    if (modal.modalInPresentation ||
        ([delegate respondsToSelector:@selector(presentationControllerShouldDismiss:)] &&
         ![delegate presentationControllerShouldDismiss:presentation])) {
        if ([delegate respondsToSelector:@selector(presentationControllerDidAttemptToDismiss:)])
            [delegate presentationControllerDidAttemptToDismiss:presentation];
        return YES;
    }
    if ([delegate respondsToSelector:@selector(presentationControllerWillDismiss:)])
        [delegate presentationControllerWillDismiss:presentation];
    [modal dismissViewControllerAnimated:NO completion:^{
        if ([delegate respondsToSelector:@selector(presentationControllerDidDismiss:)])
            [delegate presentationControllerDidDismiss:presentation];
    }];
    return YES;
}

- (BOOL)active { return state == UIApplicationStateActive; }

- (void)resume
{
    if (self.active) return;
    if (state == UIApplicationStateBackground) {
        if (!scene && [_delegate respondsToSelector:@selector(applicationWillEnterForeground:)])
            [_delegate applicationWillEnterForeground:_app];
        notify(UIApplicationWillEnterForegroundNotification, _app);
    }
    state = UIApplicationStateInactive;
    if (scene) {
        scene.state = UISceneActivationStateForegroundInactive;
        if ([scene.handler respondsToSelector:@selector(sceneWillEnterForeground:)])
            [scene.handler sceneWillEnterForeground:scene];
        notify(UISceneWillEnterForegroundNotification, scene);
    }
    state = UIApplicationStateActive;
    HakiOSDisplayActive(YES);
    if (scene) {
        scene.state = UISceneActivationStateForegroundActive;
        if ([scene.handler respondsToSelector:@selector(sceneDidBecomeActive:)])
            [scene.handler sceneDidBecomeActive:scene];
        notify(UISceneDidActivateNotification, scene);
    } else if ([_delegate respondsToSelector:@selector(applicationDidBecomeActive:)]) {
        [_delegate applicationDidBecomeActive:_app];
    }
    notify(UIApplicationDidBecomeActiveNotification, _app);
}

- (void)suspend
{
    if (!self.active) return;
    HakiOSDisplayActive(NO);
    state = UIApplicationStateInactive;
    if (scene) {
        scene.state = UISceneActivationStateForegroundInactive;
        if ([scene.handler respondsToSelector:@selector(sceneWillResignActive:)])
            [scene.handler sceneWillResignActive:scene];
        notify(UISceneWillDeactivateNotification, scene);
    } else if ([_delegate respondsToSelector:@selector(applicationWillResignActive:)]) {
        [_delegate applicationWillResignActive:_app];
    }
    notify(UIApplicationWillResignActiveNotification, _app);
    state = UIApplicationStateBackground;
    if (scene) {
        scene.state = UISceneActivationStateBackground;
        if ([scene.handler respondsToSelector:@selector(sceneDidEnterBackground:)])
            [scene.handler sceneDidEnterBackground:scene];
        notify(UISceneDidEnterBackgroundNotification, scene);
    } else if ([_delegate respondsToSelector:@selector(applicationDidEnterBackground:)]) {
        [_delegate applicationDidEnterBackground:_app];
    }
    notify(UIApplicationDidEnterBackgroundNotification, _app);
}

- (void)terminate
{
    [self suspend];
    if (scene) {
        scene.state = UISceneActivationStateUnattached;
        if ([scene.handler respondsToSelector:@selector(sceneDidDisconnect:)])
            [scene.handler sceneDidDisconnect:scene];
        notify(UISceneDidDisconnectNotification, scene);
        scene.handler = nil;
        sceneHooks();
        scene = nil;
    }
    if ([_delegate respondsToSelector:@selector(applicationWillTerminate:)])
        [_delegate applicationWillTerminate:_app];
    notify(UIApplicationWillTerminateNotification, _app);
    [NSNotificationCenter.defaultCenter removeObserver:self];
    activeWindow = nil;
    _app.delegate = nil;
    exchange(UIApplication.class, @selector(applicationState), @selector(hakiosApplicationState));
}
@end
