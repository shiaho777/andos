#import "UIKitControls.h"

static BOOL containsRow(UITableView *table, NSIndexPath *path)
{
    return path && path.section < table.numberOfSections && path.row < [table numberOfRowsInSection:path.section];
}

static void selectRow(UITableView *table, NSIndexPath *path)
{
    if (!path || !(table.editing ? table.allowsSelectionDuringEditing : table.allowsSelection)) return;
    id<UITableViewDelegate> delegate = table.delegate;
    if ([delegate respondsToSelector:@selector(tableView:shouldHighlightRowAtIndexPath:)] &&
        ![delegate tableView:table shouldHighlightRowAtIndexPath:path]) return;
    BOOL multiple = table.editing ? table.allowsMultipleSelectionDuringEditing : table.allowsMultipleSelection;
    BOOL deselect = multiple && [table.indexPathsForSelectedRows containsObject:path];
    if (!deselect && [delegate respondsToSelector:@selector(tableView:willSelectRowAtIndexPath:)])
        path = [delegate tableView:table willSelectRowAtIndexPath:path];
    if (!containsRow(table, path)) return;
    NSIndexPath *previous = deselect ? path : (multiple ? nil : table.indexPathForSelectedRow);
    if (previous && (deselect || ![previous isEqual:path])) {
        if ([delegate respondsToSelector:@selector(tableView:willDeselectRowAtIndexPath:)])
            previous = [delegate tableView:table willDeselectRowAtIndexPath:previous];
        if (!containsRow(table, previous)) return;
        [table deselectRowAtIndexPath:previous animated:NO];
        if ([delegate respondsToSelector:@selector(tableView:didDeselectRowAtIndexPath:)])
            [delegate tableView:table didDeselectRowAtIndexPath:previous];
    }
    if (deselect || !containsRow(table, path)) return;
    [table selectRowAtIndexPath:path animated:NO scrollPosition:UITableViewScrollPositionNone];
    if ([delegate respondsToSelector:@selector(tableView:didSelectRowAtIndexPath:)])
        [delegate tableView:table didSelectRowAtIndexPath:path];
    if (!multiple && containsRow(table, path) &&
        [delegate respondsToSelector:@selector(tableView:performPrimaryActionForRowAtIndexPath:)] &&
        (![delegate respondsToSelector:@selector(tableView:canPerformPrimaryActionForRowAtIndexPath:)] ||
         [delegate tableView:table canPerformPrimaryActionForRowAtIndexPath:path]))
        [delegate tableView:table performPrimaryActionForRowAtIndexPath:path];
}

static BOOL containsItem(UICollectionView *list, NSIndexPath *path)
{
    return path && path.section < list.numberOfSections && path.item < [list numberOfItemsInSection:path.section];
}

static void selectItem(UICollectionView *list, NSIndexPath *path)
{
    if (!path || !(list.editing ? list.allowsSelectionDuringEditing : list.allowsSelection)) return;
    id<UICollectionViewDelegate> delegate = list.delegate;
    if ([delegate respondsToSelector:@selector(collectionView:shouldHighlightItemAtIndexPath:)] &&
        ![delegate collectionView:list shouldHighlightItemAtIndexPath:path]) return;
    BOOL multiple = list.editing ? list.allowsMultipleSelectionDuringEditing : list.allowsMultipleSelection;
    BOOL deselect = multiple && [list.indexPathsForSelectedItems containsObject:path];
    if (!deselect && [delegate respondsToSelector:@selector(collectionView:shouldSelectItemAtIndexPath:)] &&
        ![delegate collectionView:list shouldSelectItemAtIndexPath:path]) return;
    NSIndexPath *previous = deselect ? path : (multiple ? nil : list.indexPathsForSelectedItems.firstObject);
    if (previous && (deselect || ![previous isEqual:path])) {
        if ([delegate respondsToSelector:@selector(collectionView:shouldDeselectItemAtIndexPath:)] &&
            ![delegate collectionView:list shouldDeselectItemAtIndexPath:previous]) return;
        if (!containsItem(list, previous)) return;
        [list deselectItemAtIndexPath:previous animated:NO];
        if ([delegate respondsToSelector:@selector(collectionView:didDeselectItemAtIndexPath:)])
            [delegate collectionView:list didDeselectItemAtIndexPath:previous];
    }
    if (deselect || !containsItem(list, path)) return;
    [list selectItemAtIndexPath:path animated:NO scrollPosition:UICollectionViewScrollPositionNone];
    if ([delegate respondsToSelector:@selector(collectionView:didSelectItemAtIndexPath:)])
        [delegate collectionView:list didSelectItemAtIndexPath:path];
    if (!multiple && containsItem(list, path) &&
        [delegate respondsToSelector:@selector(collectionView:performPrimaryActionForItemAtIndexPath:)] &&
        (![delegate respondsToSelector:@selector(collectionView:canPerformPrimaryActionForItemAtIndexPath:)] ||
         [delegate collectionView:list canPerformPrimaryActionForItemAtIndexPath:path]))
        [delegate collectionView:list performPrimaryActionForItemAtIndexPath:path];
}

static CGFloat relativeX(UIControl *control, CGPoint point)
{
    CGFloat x = [control convertPoint:point fromView:control.window].x - CGRectGetMinX(control.bounds);
    CGFloat width = CGRectGetWidth(control.bounds);
    return control.effectiveUserInterfaceLayoutDirection == UIUserInterfaceLayoutDirectionRightToLeft ? width - x : x;
}

static void setSlider(UISlider *slider, CGPoint point)
{
    CGRect track = [slider trackRectForBounds:slider.bounds];
    CGFloat x = [slider convertPoint:point fromView:slider.window].x;
    CGFloat low = CGRectGetMidX([slider thumbRectForBounds:slider.bounds trackRect:track value:slider.minimumValue]);
    CGFloat high = CGRectGetMidX([slider thumbRectForBounds:slider.bounds trackRect:track value:slider.maximumValue]);
    if (low == high) return;
    CGFloat fraction = MIN(1, MAX(0, (x - low) / (high - low)));
    slider.value = slider.minimumValue + fraction * (slider.maximumValue - slider.minimumValue);
}

static void chooseSegment(UISegmentedControl *control, CGFloat x)
{
    CGFloat remaining = CGRectGetWidth(control.bounds);
    NSUInteger count = control.numberOfSegments;
    NSUInteger automatic = 0;
    for (NSUInteger i = 0; i < count; i++) {
        CGFloat width = [control widthForSegmentAtIndex:i];
        if (width > 0) remaining -= width;
        else automatic++;
    }
    for (NSUInteger i = 0; i < count; i++) {
        CGFloat width = [control widthForSegmentAtIndex:i];
        x -= width > 0 ? width : remaining / MAX(1u, automatic);
        if (x > 0 && i + 1 < count) continue;
        if (![control isEnabledForSegmentAtIndex:i] || control.selectedSegmentIndex == (NSInteger)i) return;
        control.selectedSegmentIndex = i;
        [control sendActionsForControlEvents:UIControlEventValueChanged];
        if (control.momentary) control.selectedSegmentIndex = UISegmentedControlNoSegment;
        return;
    }
}

static void activate(UIControl *control, CGPoint point)
{
    if (!control.enabled) return;
    [control sendActionsForControlEvents:UIControlEventTouchDown];
    if (!control.enabled || !control.window) return;
    CGFloat x = relativeX(control, point);
    CGFloat width = CGRectGetWidth(control.bounds);
    BOOL increase = x >= width / 2;
    BOOL changed = NO;
    if ([control isKindOfClass:UISwitch.class]) {
        UISwitch *toggle = (UISwitch *)control;
        [toggle setOn:!toggle.on animated:NO];
        changed = YES;
    } else if ([control isKindOfClass:UISlider.class]) {
        UISlider *slider = (UISlider *)control;
        float old = slider.value;
        setSlider(slider, point);
        changed = old != slider.value;
    } else if ([control isKindOfClass:UISegmentedControl.class]) {
        chooseSegment((UISegmentedControl *)control, x);
    } else if ([control isKindOfClass:UIStepper.class]) {
        UIStepper *stepper = (UIStepper *)control;
        double old = stepper.value;
        double value = old + (increase ? stepper.stepValue : -stepper.stepValue);
        if (stepper.wraps && value > stepper.maximumValue) value = stepper.minimumValue;
        else if (stepper.wraps && value < stepper.minimumValue) value = stepper.maximumValue;
        stepper.value = MIN(stepper.maximumValue, MAX(stepper.minimumValue, value));
        changed = old != stepper.value;
    } else if ([control isKindOfClass:UIPageControl.class]) {
        UIPageControl *pages = (UIPageControl *)control;
        NSInteger old = pages.currentPage;
        pages.currentPage = MAX(0, MIN(pages.numberOfPages - 1, old + (increase ? 1 : -1)));
        changed = old != pages.currentPage;
    }
    if (changed) [control sendActionsForControlEvents:UIControlEventValueChanged];
    UIControlEvents events = control.allControlEvents;
    if ((events & UIControlEventPrimaryActionTriggered) && !(events & UIControlEventTouchUpInside))
        [control sendActionsForControlEvents:UIControlEventPrimaryActionTriggered];
    else
        [control sendActionsForControlEvents:UIControlEventTouchUpInside];
}

@implementation HakiOSControls {
    __weak UISlider *_slider;
    unsigned _identifier;
    float _initial;
}

- (void)cancel
{
    UISlider *slider = _slider;
    _slider = nil;
    _identifier = 0;
    if (!slider) return;
    if (!slider.continuous) slider.value = _initial;
    slider.highlighted = NO;
    [slider sendActionsForControlEvents:UIControlEventTouchCancel];
}

- (BOOL)drag:(unsigned)identifier in:(UIWindow *)window from:(CGPoint)start to:(CGPoint)point end:(BOOL)end
{
    if (_identifier != identifier) {
        [self cancel];
        _identifier = identifier;
        for (UIView *view = [window hitTest:start withEvent:nil]; view; view = view.superview) {
            if (![view isKindOfClass:UISlider.class]) continue;
            UISlider *slider = (UISlider *)view;
            if (!slider.enabled) break;
            _slider = slider;
            _initial = slider.value;
            slider.highlighted = YES;
            [slider sendActionsForControlEvents:UIControlEventTouchDown];
            break;
        }
    }
    UISlider *slider = _slider;
    if (!slider) return NO;
    if (slider.window != window || !slider.enabled) {
        [self cancel];
        return YES;
    }
    float old = slider.value;
    setSlider(slider, point);
    if (slider.continuous ? old != slider.value : end && _initial != slider.value)
        [slider sendActionsForControlEvents:UIControlEventValueChanged];
    BOOL inside = [slider pointInside:[slider convertPoint:point fromView:window] withEvent:nil];
    if (end) {
        _identifier = 0;
        _slider = nil;
        slider.highlighted = NO;
        [slider sendActionsForControlEvents:inside ? UIControlEventTouchUpInside : UIControlEventTouchUpOutside];
    } else {
        [slider sendActionsForControlEvents:inside ? UIControlEventTouchDragInside : UIControlEventTouchDragOutside];
    }
    return YES;
}

- (void)tap:(UIView *)hit at:(CGPoint)point
{
    UIControl *control = nil;
    for (UIView *view = hit; view; view = view.superview) {
        if ([view isKindOfClass:UIStepper.class] || [view isKindOfClass:UISegmentedControl.class] ||
            [view isKindOfClass:UISwitch.class] || [view isKindOfClass:UISlider.class] ||
            [view isKindOfClass:UIPageControl.class]) {
            control = (UIControl *)view;
            break;
        }
        if (!control && [view isKindOfClass:UIControl.class]) control = (UIControl *)view;
        if ([view isKindOfClass:UITableView.class] || [view isKindOfClass:UICollectionView.class]) {
            if (control) break;
            CGPoint local = [view convertPoint:point fromView:view.window];
            if ([view isKindOfClass:UITableView.class]) {
                UITableView *table = (UITableView *)view;
                selectRow(table, [table indexPathForRowAtPoint:local]);
            } else {
                UICollectionView *list = (UICollectionView *)view;
                selectItem(list, [list indexPathForItemAtPoint:local]);
            }
            return;
        }
    }
    if (control) activate(control, point);
}
@end
