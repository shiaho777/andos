#import "UIKitPointer.h"
#import <QuartzCore/QuartzCore.h>
#import <objc/runtime.h>

@interface HakiOSTouch : UITouch
@property(nonatomic, weak) UIWindow *surface;
@property(nonatomic, weak) UIView *hit;
@property(nonatomic) CGPoint position;
@property(nonatomic) CGPoint previous;
@property(nonatomic) CGPoint panOrigin;
@property(nonatomic) CGPoint speed;
@property(nonatomic) CGFloat magnification;
@property(nonatomic) CGFloat scaleBase;
@property(nonatomic) CGFloat scaleSpeed;
@property(nonatomic) NSTimeInterval time;
@property(nonatomic) UITouchPhase stage;
@property(nonatomic) NSUInteger taps;
@property(nonatomic, copy) NSArray<UIGestureRecognizer *> *recognizers;
@end

@implementation HakiOSTouch
- (UIWindow *)window { return self.surface; }
- (UIView *)view { return self.hit; }
- (UITouchPhase)phase { return self.stage; }
- (UITouchType)type { return UITouchTypeDirect; }
- (NSTimeInterval)timestamp { return self.time; }
- (NSUInteger)tapCount { return self.taps; }
- (NSArray *)gestureRecognizers { return self.recognizers; }
- (CGPoint)locationInView:(UIView *)view
{
    return view ? [view convertPoint:self.position fromView:self.surface] : self.position;
}
- (CGPoint)previousLocationInView:(UIView *)view
{
    return view ? [view convertPoint:self.previous fromView:self.surface] : self.previous;
}
- (CGPoint)preciseLocationInView:(UIView *)view { return [self locationInView:view]; }
- (CGPoint)precisePreviousLocationInView:(UIView *)view { return [self previousLocationInView:view]; }
@end

@interface HakiOSEvent : UIEvent
@property(nonatomic, strong) HakiOSTouch *contact;
@end

@implementation HakiOSEvent
- (UIEventType)type { return UIEventTypeTouches; }
- (UIEventSubtype)subtype { return UIEventSubtypeNone; }
- (NSTimeInterval)timestamp { return self.contact.timestamp; }
- (NSSet *)allTouches { return [NSSet setWithObject:self.contact]; }
- (NSSet *)touchesForWindow:(UIWindow *)window { return self.contact.window == window ? self.allTouches : nil; }
- (NSSet *)touchesForView:(UIView *)view { return self.contact.view == view ? self.allTouches : nil; }
- (NSSet *)touchesForGestureRecognizer:(UIGestureRecognizer *)gesture
{
    return [self.contact.recognizers containsObject:gesture] ? self.allTouches : nil;
}
- (NSArray *)coalescedTouchesForTouch:(UITouch *)touch { return touch == self.contact ? @[touch] : nil; }
- (NSArray *)predictedTouchesForTouch:(UITouch *)touch { return nil; }
@end

@interface HakiOSAction : NSObject
@property(nonatomic, weak) id receiver;
@property(nonatomic) SEL selector;
@end

@implementation HakiOSAction
@end

static BOOL appClass(Class cls)
{
    NSString *path = [NSBundle bundleForClass:cls].bundlePath;
    NSString *root = NSBundle.mainBundle.bundlePath;
    return [path isEqualToString:root] || [path hasPrefix:[root stringByAppendingString:@"/"]];
}

static char registration;
static __weak UIGestureRecognizer *dispatching;
static HakiOSTouch *current;
static UIGestureRecognizerState currentState;

static NSMutableArray<HakiOSAction *> *handlers(UIGestureRecognizer *gesture)
{
    return objc_getAssociatedObject(gesture, &registration);
}

static void remember(UIGestureRecognizer *gesture, id target, SEL action)
{
    if (!gesture || !target || !action || !appClass([target class])) return;
    if (![gesture isKindOfClass:UITapGestureRecognizer.class] &&
        ![gesture isKindOfClass:UILongPressGestureRecognizer.class] &&
        ![gesture isKindOfClass:UISwipeGestureRecognizer.class] &&
        ![gesture isKindOfClass:UIPanGestureRecognizer.class] &&
        ![gesture isKindOfClass:UIPinchGestureRecognizer.class]) return;
    NSMutableArray *list = handlers(gesture);
    if (!list) {
        list = [NSMutableArray array];
        objc_setAssociatedObject(gesture, &registration, list, OBJC_ASSOCIATION_RETAIN_NONATOMIC);
    }
    for (HakiOSAction *item in list) if (item.receiver == target && item.selector == action) return;
    HakiOSAction *item = [HakiOSAction new];
    item.receiver = target;
    item.selector = action;
    [list addObject:item];
}

@implementation UIGestureRecognizer (HakiOSPointer)
- (instancetype)initHakiOSWithTarget:(id)target action:(SEL)action
{
    self = [self initHakiOSWithTarget:target action:action];
    remember(self, target, action);
    return self;
}
- (void)hakiosAddTarget:(id)target action:(SEL)action
{
    [self hakiosAddTarget:target action:action];
    remember(self, target, action);
}
- (void)hakiosRemoveTarget:(id)target action:(SEL)action
{
    [self hakiosRemoveTarget:target action:action];
    for (HakiOSAction *item in [handlers(self) copy]) {
        if ((!target || item.receiver == target) && (!action || item.selector == action))
            [handlers(self) removeObject:item];
    }
}
- (UIGestureRecognizerState)hakiosState
{
    return self == dispatching ? currentState : [self hakiosState];
}
- (CGPoint)hakiosLocationInView:(UIView *)view
{
    return self == dispatching ? [current locationInView:view] : [self hakiosLocationInView:view];
}
- (CGPoint)hakiosLocationOfTouch:(NSUInteger)index inView:(UIView *)view
{
    return self == dispatching ? [current locationInView:view] : [self hakiosLocationOfTouch:index inView:view];
}
- (NSUInteger)hakiosNumberOfTouches
{
    if (self != dispatching) return [self hakiosNumberOfTouches];
    return [self isKindOfClass:UIPinchGestureRecognizer.class] ? 2 : 1;
}
@end

static CGPoint convertedVector(CGPoint vector, UIView *from, UIView *to)
{
    if (!to || from == to) return vector;
    CGPoint zero = [to convertPoint:CGPointZero fromView:from];
    CGPoint end = [to convertPoint:vector fromView:from];
    return CGPointMake(end.x - zero.x, end.y - zero.y);
}

@implementation UIPanGestureRecognizer (HakiOSPan)
- (CGPoint)hakiosTranslationInView:(UIView *)view
{
    if (self != dispatching) return [self hakiosTranslationInView:view];
    CGPoint delta = CGPointMake(current.position.x - current.panOrigin.x, current.position.y - current.panOrigin.y);
    return convertedVector(delta, current.surface, view);
}
- (void)hakiosSetTranslation:(CGPoint)value inView:(UIView *)view
{
    if (self != dispatching) {
        [self hakiosSetTranslation:value inView:view];
        return;
    }
    CGPoint delta = convertedVector(value, view ?: current.surface, current.surface);
    current.panOrigin = CGPointMake(current.position.x - delta.x, current.position.y - delta.y);
}
- (CGPoint)hakiosVelocityInView:(UIView *)view
{
    return self == dispatching ? convertedVector(current.speed, current.surface, view) : [self hakiosVelocityInView:view];
}
@end

@implementation UIPinchGestureRecognizer (HakiOSPinch)
- (CGFloat)hakiosScale
{
    return self == dispatching ? current.magnification * current.scaleBase : [self hakiosScale];
}
- (void)hakiosSetScale:(CGFloat)scale
{
    if (self == dispatching) current.scaleBase = scale / current.magnification;
    else [self hakiosSetScale:scale];
}
- (CGFloat)hakiosVelocity
{
    return self == dispatching ? current.scaleSpeed * current.scaleBase : [self hakiosVelocity];
}
@end

static void exchange(Class cls, SEL first, SEL second)
{
    method_exchangeImplementations(class_getInstanceMethod(cls, first), class_getInstanceMethod(cls, second));
}

static BOOL recognize(UIGestureRecognizer *gesture, HakiOSTouch *touch, UIGestureRecognizerState state)
{
    if (!gesture.view || !gesture.enabled) return NO;
    dispatching = gesture;
    current = touch;
    currentState = state;
    BOOL sent = NO;
    id<UIGestureRecognizerDelegate> delegate = gesture.delegate;
    BOOL continuous = [gesture isKindOfClass:UILongPressGestureRecognizer.class] ||
        [gesture isKindOfClass:UIPanGestureRecognizer.class] || [gesture isKindOfClass:UIPinchGestureRecognizer.class];
    if ((state == UIGestureRecognizerStateEnded && continuous) ||
        (state != UIGestureRecognizerStateBegan && state != UIGestureRecognizerStateRecognized) ||
        ![delegate respondsToSelector:@selector(gestureRecognizerShouldBegin:)] ||
        [delegate gestureRecognizerShouldBegin:gesture]) {
        for (HakiOSAction *item in [handlers(gesture) copy]) {
            id target = item.receiver;
            if (target && [target respondsToSelector:item.selector])
                sent |= [UIApplication.sharedApplication sendAction:item.selector to:target from:gesture forEvent:nil];
        }
    }
    current = nil;
    dispatching = nil;
    return sent;
}

static BOOL implementsTouch(UIResponder *responder, SEL selector)
{
    Class cls = responder.class;
    IMP implementation = class_getMethodImplementation(cls, selector);
    while (cls && class_getSuperclass(cls) && class_getMethodImplementation(class_getSuperclass(cls), selector) == implementation)
        cls = class_getSuperclass(cls);
    return cls && appClass(cls);
}

@implementation HakiOSPointer {
    HakiOSEvent *_event;
    __weak UIResponder *_receiver;
    __weak UIView *_lastHit;
    __weak UILongPressGestureRecognizer *_hold;
    __weak UIPanGestureRecognizer *_pan;
    __weak UIPinchGestureRecognizer *_pinch;
    HakiOSTouch *_pair;
    CGPoint _origin, _lastPoint;
    NSTimeInterval _began, _lastTap;
    NSUInteger _count;
    BOOL _dragging, _consumed;
}

+ (void)install
{
    exchange(UIGestureRecognizer.class, @selector(initWithTarget:action:), @selector(initHakiOSWithTarget:action:));
    exchange(UIGestureRecognizer.class, @selector(addTarget:action:), @selector(hakiosAddTarget:action:));
    exchange(UIGestureRecognizer.class, @selector(removeTarget:action:), @selector(hakiosRemoveTarget:action:));
    exchange(UIGestureRecognizer.class, @selector(state), @selector(hakiosState));
    exchange(UIGestureRecognizer.class, @selector(locationInView:), @selector(hakiosLocationInView:));
    exchange(UIGestureRecognizer.class, @selector(locationOfTouch:inView:), @selector(hakiosLocationOfTouch:inView:));
    exchange(UIGestureRecognizer.class, @selector(numberOfTouches), @selector(hakiosNumberOfTouches));
    exchange(UIPanGestureRecognizer.class, @selector(translationInView:), @selector(hakiosTranslationInView:));
    exchange(UIPanGestureRecognizer.class, @selector(setTranslation:inView:), @selector(hakiosSetTranslation:inView:));
    exchange(UIPanGestureRecognizer.class, @selector(velocityInView:), @selector(hakiosVelocityInView:));
    exchange(UIPinchGestureRecognizer.class, @selector(scale), @selector(hakiosScale));
    exchange(UIPinchGestureRecognizer.class, @selector(setScale:), @selector(hakiosSetScale:));
    exchange(UIPinchGestureRecognizer.class, @selector(velocity), @selector(hakiosVelocity));
}

- (UIWindow *)window { return _event.contact.surface; }

- (void)deliver:(UITouchPhase)phase
{
    HakiOSTouch *touch = _event.contact;
    touch.stage = phase;
    touch.time = CACurrentMediaTime();
    UIResponder *receiver = _receiver;
    if (!receiver) return;
    NSSet *all = _event.allTouches;
    if (phase == UITouchPhaseBegan && implementsTouch(receiver, @selector(touchesBegan:withEvent:)))
        [receiver touchesBegan:all withEvent:_event];
    if (phase == UITouchPhaseMoved && implementsTouch(receiver, @selector(touchesMoved:withEvent:)))
        [receiver touchesMoved:all withEvent:_event];
    if (phase == UITouchPhaseEnded && implementsTouch(receiver, @selector(touchesEnded:withEvent:)))
        [receiver touchesEnded:all withEvent:_event];
    if (phase == UITouchPhaseCancelled && implementsTouch(receiver, @selector(touchesCancelled:withEvent:)))
        [receiver touchesCancelled:all withEvent:_event];
}

- (void)begin:(CGPoint)point inWindow:(UIWindow *)window
{
    [self cancel];
    UIView *hit = [window hitTest:point withEvent:nil];
    if (!hit) return;
    _origin = point;
    _began = CACurrentMediaTime();
    _count = hit == _lastHit && _began - _lastTap <= 0.32 &&
        hypot(point.x - _lastPoint.x, point.y - _lastPoint.y) < 22 ? _count + 1 : 1;
    _dragging = _consumed = NO;
    HakiOSTouch *touch = [HakiOSTouch new];
    touch.surface = window;
    touch.hit = hit;
    touch.time = _began;
    touch.taps = _count;
    touch.panOrigin = touch.position = touch.previous = point;
    _event = [HakiOSEvent new];
    _event.contact = touch;
    NSMutableArray *recognizers = [NSMutableArray array];
    for (UIView *view = hit; view; view = view.superview) {
        for (UIGestureRecognizer *gesture in view.gestureRecognizers) {
            if (!gesture.enabled || !handlers(gesture).count) continue;
            id<UIGestureRecognizerDelegate> delegate = gesture.delegate;
            if ([delegate respondsToSelector:@selector(gestureRecognizer:shouldReceiveTouch:)] &&
                ![delegate gestureRecognizer:gesture shouldReceiveTouch:touch]) continue;
            [recognizers addObject:gesture];
        }
    }
    touch.recognizers = recognizers;
    for (UIResponder *item = hit; item && item != window; item = item.nextResponder) {
        if (implementsTouch(item, @selector(touchesBegan:withEvent:)) ||
            implementsTouch(item, @selector(touchesEnded:withEvent:)) ||
            implementsTouch(item, @selector(touchesMoved:withEvent:))) {
            _receiver = item;
            break;
        }
        if ([item isKindOfClass:UIControl.class] || [item isKindOfClass:UIScrollView.class]) break;
    }
    [self deliver:UITouchPhaseBegan];
}

- (void)consume:(UIGestureRecognizer *)gesture
{
    if (!gesture.cancelsTouchesInView) return;
    _consumed = YES;
    [self deliver:UITouchPhaseCancelled];
    _receiver = nil;
}

- (void)advance
{
    if (!_event || _hold || _dragging) return;
    for (UIGestureRecognizer *gesture in _event.contact.recognizers) {
        if (![gesture isKindOfClass:UILongPressGestureRecognizer.class]) continue;
        UILongPressGestureRecognizer *hold = (UILongPressGestureRecognizer *)gesture;
        CGPoint location = _event.contact.position;
        if (hold.numberOfTouchesRequired != 1 || hold.numberOfTapsRequired + 1 != _count ||
            hypot(location.x - _origin.x, location.y - _origin.y) > hold.allowableMovement ||
            CACurrentMediaTime() - _began < hold.minimumPressDuration) continue;
        if (!recognize(hold, _event.contact, UIGestureRecognizerStateBegan)) continue;
        _hold = hold;
        [self consume:hold];
        break;
    }
}

- (BOOL)move:(CGPoint)point end:(BOOL)end tap:(BOOL)tap
{
    if (!_event) return NO;
    if (!_event.contact.hit || _event.contact.hit.window != self.window || self.window.hidden) {
        [self cancel];
        return YES;
    }
    [self advance];
    HakiOSTouch *touch = _event.contact;
    touch.previous = touch.position;
    touch.position = point;
    BOOL beganPan = NO;
    NSTimeInterval now = CACurrentMediaTime();
    NSTimeInterval delta = MAX(0.001, now - touch.time);
    touch.time = now;
    touch.speed = CGPointMake((point.x - touch.previous.x) / delta, (point.y - touch.previous.y) / delta);
    if (!tap && !_dragging && !_hold && !CGPointEqualToPoint(_origin, point)) {
        for (UIGestureRecognizer *gesture in touch.recognizers) {
            if (![gesture isKindOfClass:UIPanGestureRecognizer.class]) continue;
            UIPanGestureRecognizer *pan = (UIPanGestureRecognizer *)gesture;
            if (pan.minimumNumberOfTouches > 1 || pan.maximumNumberOfTouches < 1) continue;
            if (!recognize(pan, touch, UIGestureRecognizerStateBegan)) continue;
            _pan = pan;
            beganPan = YES;
            [self consume:pan];
            break;
        }
    }
    if (!tap) _dragging = YES;
    if (_pan) {
        if (end || !beganPan) recognize(_pan, touch, end ? UIGestureRecognizerStateEnded : UIGestureRecognizerStateChanged);
    } else if (_hold) {
        recognize(_hold, touch, end ? UIGestureRecognizerStateEnded : UIGestureRecognizerStateChanged);
    } else if (end) {
        CGFloat dx = point.x - _origin.x, dy = point.y - _origin.y;
        UISwipeGestureRecognizerDirection direction = fabs(dx) > fabs(dy) ?
            (dx < 0 ? UISwipeGestureRecognizerDirectionLeft : UISwipeGestureRecognizerDirectionRight) :
            (dy < 0 ? UISwipeGestureRecognizerDirectionUp : UISwipeGestureRecognizerDirectionDown);
        for (UIGestureRecognizer *gesture in touch.recognizers) {
            if (tap && [gesture isKindOfClass:UITapGestureRecognizer.class]) {
                UITapGestureRecognizer *click = (UITapGestureRecognizer *)gesture;
                if (click.numberOfTouchesRequired != 1 || !click.numberOfTapsRequired ||
                    _count % click.numberOfTapsRequired) continue;
            } else if (!tap && [gesture isKindOfClass:UISwipeGestureRecognizer.class]) {
                UISwipeGestureRecognizer *swipe = (UISwipeGestureRecognizer *)gesture;
                if (swipe.numberOfTouchesRequired != 1 || !(swipe.direction & direction) ||
                    hypot(dx, dy) < 35 || CACurrentMediaTime() - _began > 0.65) continue;
            } else continue;
            if (recognize(gesture, touch, UIGestureRecognizerStateRecognized)) [self consume:gesture];
        }
    }
    BOOL movedOff = end && tap && ![touch.hit pointInside:[touch locationInView:touch.hit] withEvent:nil];
    if (!_consumed) [self deliver:end ? UITouchPhaseEnded : UITouchPhaseMoved];
    BOOL consumed = _consumed || movedOff;
    if (end) {
        _lastHit = tap && !_hold ? touch.hit : nil;
        _lastTap = CACurrentMediaTime();
        _lastPoint = point;
        _receiver = nil;
        _hold = nil;
        _pan = nil;
        _event = nil;
    }
    return consumed;
}

- (BOOL)pinch:(CGPoint)center inWindow:(UIWindow *)window scale:(CGFloat)scale end:(BOOL)end
{
    if (!_pair) {
        [self cancel];
        _pair = [HakiOSTouch new];
        _pair.surface = window;
        _pair.position = _pair.previous = center;
        _pair.magnification = scale;
        _pair.scaleBase = 1;
        _pair.time = CACurrentMediaTime();
        _pair.hit = [window hitTest:center withEvent:nil];
        for (UIView *view = _pair.hit; view && !_pinch; view = view.superview) {
            for (UIGestureRecognizer *gesture in view.gestureRecognizers) {
                if (![gesture isKindOfClass:UIPinchGestureRecognizer.class] || !handlers(gesture).count) continue;
                if (!recognize(gesture, _pair, UIGestureRecognizerStateBegan)) continue;
                _pinch = (UIPinchGestureRecognizer *)gesture;
                break;
            }
        }
        if (!_pinch) _pair.hit = nil;
    } else {
        NSTimeInterval now = CACurrentMediaTime();
        _pair.previous = _pair.position;
        _pair.position = center;
        _pair.scaleSpeed = (scale - _pair.magnification) / MAX(0.001, now - _pair.time);
        _pair.magnification = scale;
        _pair.time = now;
        if (!end && _pinch) recognize(_pinch, _pair, UIGestureRecognizerStateChanged);
    }
    BOOL consumed = _pinch.cancelsTouchesInView;
    if (end) {
        if (_pinch) recognize(_pinch, _pair, UIGestureRecognizerStateEnded);
        _pinch = nil;
        _pair = nil;
    }
    return consumed;
}

- (void)cancel
{
    if (_pinch) recognize(_pinch, _pair, UIGestureRecognizerStateCancelled);
    _pinch = nil;
    _pair = nil;
    if (!_event) return;
    if (_pan) recognize(_pan, _event.contact, UIGestureRecognizerStateCancelled);
    _pan = nil;
    if (_hold) recognize(_hold, _event.contact, UIGestureRecognizerStateCancelled);
    if (!_consumed) [self deliver:UITouchPhaseCancelled];
    _event = nil;
    _receiver = nil;
    _hold = nil;
    _lastHit = nil;
}
@end
