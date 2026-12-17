#import "UIKitScroll.h"
#import <QuartzCore/QuartzCore.h>
#include "ScrollMotion.h"

static ScrollRange scrollRange(UIScrollView *view, BOOL vertical)
{
    UIEdgeInsets inset = view.adjustedContentInset;
    double length = vertical ? view.bounds.size.height : view.bounds.size.width;
    double content = vertical ? view.contentSize.height : view.contentSize.width;
    double lower = vertical ? -inset.top : -inset.left;
    double upper = MAX(lower, content - length + (vertical ? inset.bottom : inset.right));
    BOOL always = vertical ? (view.alwaysBounceVertical || view.refreshControl != nil) : view.alwaysBounceHorizontal;
    return (ScrollRange){lower, upper, length, view.bounces && (upper > lower || always)};
}

static UIScrollView *scrollTarget(UIWindow *window, CGPoint start, CGPoint point)
{
    BOOL vertical = fabs(point.y - start.y) >= fabs(point.x - start.x);
    for (UIView *hit = [window hitTest:start withEvent:nil]; hit; hit = hit.superview) {
        if (![hit isKindOfClass:UIScrollView.class]) continue;
        UIScrollView *view = (UIScrollView *)hit;
        if (!view.scrollEnabled) continue;
        ScrollRange range = scrollRange(view, vertical);
        if (range.maximum > range.minimum || range.elastic) return view;
    }
    return nil;
}

static CGFloat scrollDestination(ScrollRange range, ScrollAxis axis, CGFloat initial, BOOL paging, double decay)
{
    double destination = axis.position + axis.velocity / decay;
    if (paging && range.extent > 0) {
        double first = round((initial - range.minimum) / range.extent);
        double page = round((axis.position - range.minimum) / range.extent);
        if (fabs(axis.velocity) >= 300 && page == first) page += copysign(1, axis.velocity);
        destination = range.minimum + page * range.extent;
    }
    return scrollLimit(range, destination);
}

@implementation HakiOSScroll {
    __weak UIScrollView *_target;
    unsigned _identifier;
    CGPoint _initialOffset;
    ScrollAxis _x, _y;
    CFTimeInterval _last;
    BOOL _running, _snap;
    BOOL _lockX, _lockY;
    CGPoint _releaseOffset, _destination;
    CFTimeInterval _started;
}

- (BOOL)stop
{
    UIScrollView *view = _target;
    BOOL interrupted = _running;
    if (view && view.window) {
        CGPoint position = view.contentOffset;
        CGPoint clamped = CGPointMake(scrollLimit(scrollRange(view, NO), position.x),
                                      scrollLimit(scrollRange(view, YES), position.y));
        if (!CGPointEqualToPoint(position, clamped)) [view setContentOffset:clamped animated:NO];
    }
    id<UIScrollViewDelegate> delegate = view.delegate;
    if (_running && [delegate respondsToSelector:@selector(scrollViewDidEndDecelerating:)])
        [delegate scrollViewDidEndDecelerating:view];
    else if (!_running && _identifier && [delegate respondsToSelector:@selector(scrollViewDidEndDragging:willDecelerate:)])
        [delegate scrollViewDidEndDragging:view willDecelerate:NO];
    _running = NO;
    _snap = NO;
    _target = nil;
    _identifier = 0;
    return interrupted;
}

- (void)drag:(unsigned)identifier in:(UIWindow *)window from:(CGPoint)start to:(CGPoint)point
{
    if (_identifier != identifier) {
        [self stop];
        _identifier = identifier;
        UIScrollView *target = scrollTarget(window, start, point);
        _target = target;
        _initialOffset = target.contentOffset;
        _lockX = target.directionalLockEnabled && fabs(point.y - start.y) > fabs(point.x - start.x);
        _lockY = target.directionalLockEnabled && !_lockX;
        if ([target.delegate respondsToSelector:@selector(scrollViewWillBeginDragging:)])
            [target.delegate scrollViewWillBeginDragging:target];
    }
    UIScrollView *view = _target;
    if (!view.scrollEnabled || view.window != window) return;
    CGPoint before = [view convertPoint:start fromView:window];
    CGPoint after = [view convertPoint:point fromView:window];
    CGPoint position = CGPointMake(scrollDrag(scrollRange(view, NO), _initialOffset.x + before.x - after.x),
                                   scrollDrag(scrollRange(view, YES), _initialOffset.y + before.y - after.y));
    if (_lockX) position.x = _initialOffset.x;
    if (_lockY) position.y = _initialOffset.y;
    [view setContentOffset:position animated:NO];
}

- (void)releaseWithVelocity:(CGPoint)velocity
{
    UIScrollView *view = _target;
    if (!view.scrollEnabled || !view.window) return;
    CGPoint origin = [view convertPoint:CGPointZero fromView:view.window];
    CGPoint end = [view convertPoint:velocity fromView:view.window];
    ScrollRange horizontal = scrollRange(view, NO), vertical = scrollRange(view, YES);
    _x = scrollRelease(horizontal, view.contentOffset.x, _lockX ? 0 : origin.x - end.x);
    _y = scrollRelease(vertical, view.contentOffset.y, _lockY ? 0 : origin.y - end.y);
    _identifier = 0;
    id<UIScrollViewDelegate> delegate = view.delegate;
    double decay = scrollDecay(view.decelerationRate);
    CGPoint projected = CGPointMake(scrollDestination(horizontal, _x, _initialOffset.x, view.pagingEnabled, decay),
                                    scrollDestination(vertical, _y, _initialOffset.y, view.pagingEnabled, decay));
    CGPoint target = projected;
    if ([delegate respondsToSelector:@selector(scrollViewWillEndDragging:withVelocity:targetContentOffset:)]) {
        CGPoint speed = CGPointMake(_x.velocity / 1000, _y.velocity / 1000);
        [delegate scrollViewWillEndDragging:view withVelocity:speed targetContentOffset:&target];
    }
    if (!isfinite(target.x) || !isfinite(target.y)) target = projected;
    _snap = view.pagingEnabled || !CGPointEqualToPoint(projected, target);
    _destination = CGPointMake(scrollLimit(horizontal, target.x), scrollLimit(vertical, target.y));
    _releaseOffset = view.contentOffset;
    _started = _last = CACurrentMediaTime();
    _running = _snap ? !CGPointEqualToPoint(_destination, _releaseOffset) :
        (_x.velocity != 0 || _y.velocity != 0 || _x.position != scrollLimit(horizontal, _x.position) ||
         _y.position != scrollLimit(vertical, _y.position));
    if ([delegate respondsToSelector:@selector(scrollViewDidEndDragging:willDecelerate:)])
        [delegate scrollViewDidEndDragging:view willDecelerate:_running];
    if (_running && [delegate respondsToSelector:@selector(scrollViewWillBeginDecelerating:)])
        [delegate scrollViewWillBeginDecelerating:view];
    UIRefreshControl *refresh = view.refreshControl;
    if (refresh.enabled && !refresh.refreshing &&
        vertical.minimum - _releaseOffset.y >= MAX(52, refresh.bounds.size.height)) {
        [refresh beginRefreshing];
        [refresh sendActionsForControlEvents:UIControlEventValueChanged];
    }
    if (!_running) _target = nil;
}

- (void)advance
{
    if (!_running) return;
    UIScrollView *view = _target;
    if (!view.scrollEnabled || !view.window) {
        [self stop];
        return;
    }
    CFTimeInterval now = CACurrentMediaTime();
    double seconds = MAX(0, now - _last);
    _last = now;
    if (_snap) {
        double t = MIN(1, MAX(0, (now - _started) / 0.28));
        double eased = 1 - pow(1 - t, 3);
        CGPoint end = CGPointMake(scrollLimit(scrollRange(view, NO), _destination.x),
                                  scrollLimit(scrollRange(view, YES), _destination.y));
        CGPoint point = CGPointMake(_releaseOffset.x + (end.x - _releaseOffset.x) * eased,
                                    _releaseOffset.y + (end.y - _releaseOffset.y) * eased);
        [view setContentOffset:point animated:NO];
        _running = t < 1;
    } else {
        double decay = scrollDecay(view.decelerationRate);
        BOOL horizontal = scrollAdvance(&_x, scrollRange(view, NO), seconds, decay);
        BOOL vertical = scrollAdvance(&_y, scrollRange(view, YES), seconds, decay);
        [view setContentOffset:CGPointMake(_x.position, _y.position) animated:NO];
        _running = horizontal || vertical;
    }
    if (!_running) {
        _target = nil;
        if ([view.delegate respondsToSelector:@selector(scrollViewDidEndDecelerating:)])
            [view.delegate scrollViewDidEndDecelerating:view];
    }
}
@end

@implementation HakiOSZoom {
    __weak UIScrollView *_target;
    __weak UIView *_content;
    unsigned _identifier;
    CGFloat _scale;
    CGPoint _anchor;
}

- (void)finish
{
    UIScrollView *view = _target;
    UIView *content = _content;
    _target = nil;
    _content = nil;
    _identifier = 0;
    if (view && [view.delegate respondsToSelector:@selector(scrollViewDidEndZooming:withView:atScale:)])
        [view.delegate scrollViewDidEndZooming:view withView:content atScale:view.zoomScale];
}

- (void)zoom:(unsigned)identifier in:(UIWindow *)window from:(CGPoint)start to:(CGPoint)point scale:(CGFloat)ratio
{
    if (identifier != _identifier) {
        [self finish];
        _identifier = identifier;
        for (UIView *hit = [window hitTest:start withEvent:nil]; hit; hit = hit.superview) {
            if (![hit isKindOfClass:UIScrollView.class]) continue;
            UIScrollView *candidate = (UIScrollView *)hit;
            if (!candidate.scrollEnabled || candidate.minimumZoomScale >= candidate.maximumZoomScale ||
                !candidate.pinchGestureRecognizer.enabled) continue;
            id<UIScrollViewDelegate> delegate = candidate.delegate;
            if (![delegate respondsToSelector:@selector(viewForZoomingInScrollView:)]) continue;
            UIView *content = [delegate viewForZoomingInScrollView:candidate];
            if (!content || content == candidate || ![content isDescendantOfView:candidate]) continue;
            _target = candidate;
            _content = content;
            _scale = candidate.zoomScale;
            _anchor = [content convertPoint:start fromView:window];
            if ([delegate respondsToSelector:@selector(scrollViewWillBeginZooming:withView:)])
                [delegate scrollViewWillBeginZooming:candidate withView:content];
            break;
        }
    }
    UIScrollView *view = _target;
    UIView *content = _content;
    if (!view.scrollEnabled || view.window != window || ![content isDescendantOfView:view]) return;
    CGFloat scale = MIN(view.maximumZoomScale, MAX(view.minimumZoomScale, _scale * ratio));
    if (scale != view.zoomScale) [view setZoomScale:scale animated:NO];
    [view layoutIfNeeded];
    CGPoint actual = [view convertPoint:_anchor fromView:content];
    CGPoint desired = [view convertPoint:point fromView:window];
    CGPoint offset = view.contentOffset;
    offset.x = scrollLimit(scrollRange(view, NO), offset.x + actual.x - desired.x);
    offset.y = scrollLimit(scrollRange(view, YES), offset.y + actual.y - desired.y);
    [view setContentOffset:offset animated:NO];
}
@end
