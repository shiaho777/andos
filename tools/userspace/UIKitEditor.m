#import "UIKitEditor.h"
#import <objc/runtime.h>

static BOOL validText(NSString *value, BOOL multiline)
{
    for (NSUInteger i = 0; i < value.length; i++) {
        unichar c = [value characterAtIndex:i];
        if (c == 0 || c == '\r' || (!multiline && c == '\n')) return NO;
    }
    return YES;
}

static BOOL multiline(UIView *field)
{
    return [field isKindOfClass:UITextView.class];
}

static NSString *valueOf(UIView *field)
{
    return (multiline(field) ? ((UITextView *)field).text : ((UITextField *)field).text) ?: @"";
}

static BOOL editable(UIView<UITextInputTraits> *field)
{
    if (!field || !field.window) return NO;
    if (multiline(field)) {
        if (!((UITextView *)field).editable) return NO;
    } else if (![field isKindOfClass:UITextField.class] || !((UITextField *)field).enabled) {
        return NO;
    }
    if (field.secureTextEntry) return NO;
    for (UIView *view = field; view; view = view.superview) {
        if (view.hidden || view.alpha <= 0.01 || !view.userInteractionEnabled) return NO;
    }
    NSString *type = field.textContentType;
    if ([type isEqualToString:UITextContentTypePassword] || [type isEqualToString:UITextContentTypeNewPassword] ||
        [type isEqualToString:UITextContentTypeOneTimeCode]) return NO;
    NSString *value = valueOf(field);
    return [value lengthOfBytesUsingEncoding:NSUTF8StringEncoding] <= HakiOSEditCapacity && validText(value, multiline(field));
}

@interface HakiOSEditor ()
@property(nonatomic, readonly) UIView *current;
- (BOOL)endInView:(UIView *)view force:(BOOL)force;
@end

@implementation UIView (HakiOSEditing)
- (BOOL)hakiosEndEditing:(BOOL)force
{
    HakiOSEditor *editor = HakiOSEditor.sharedEditor;
    if ([editor.current isDescendantOfView:self]) return [editor endInView:self force:force];
    return [self hakiosEndEditing:force];
}
@end

static BOOL responder(UIView *view, SEL command)
{
    HakiOSEditor *editor = HakiOSEditor.sharedEditor;
    if (command == @selector(isFirstResponder)) return editor.current == view;
    if (command == @selector(resignFirstResponder)) return editor.current != view || [editor focus:nil];
    if (!editable((UIView<UITextInputTraits> *)view)) return NO;
    return [editor focus:view] && editor.current == view;
}

@implementation HakiOSEditor {
    __weak UIView<UITextInputTraits> *_field;
    uint32_t _publishedLength;
    uint32_t _session;
    BOOL _changing;
}

+ (instancetype)sharedEditor
{
    static HakiOSEditor *editor;
    static dispatch_once_t once;
    dispatch_once(&once, ^{
        editor = [HakiOSEditor new];
        SEL commands[] = {@selector(becomeFirstResponder), @selector(resignFirstResponder), @selector(isFirstResponder)};
        for (Class type in @[UITextField.class, UITextView.class]) {
            for (NSUInteger i = 0; i < sizeof(commands) / sizeof(SEL); i++) {
                SEL command = commands[i];
                Method method = class_getInstanceMethod(type, command);
                class_replaceMethod(type, command, (IMP)responder, method_getTypeEncoding(method));
            }
        }
        method_exchangeImplementations(class_getInstanceMethod(UIView.class, @selector(endEditing:)),
                                       class_getInstanceMethod(UIView.class, @selector(hakiosEndEditing:)));
    });
    return editor;
}

- (UIView *)current { return _field; }

- (BOOL)finish:(BOOL)submit force:(BOOL)force
{
    if (!_field) return YES;
    if (multiline(_field)) {
        UITextView *view = (UITextView *)_field;
        id<UITextViewDelegate> delegate = view.delegate;
        if (!force && [delegate respondsToSelector:@selector(textViewShouldEndEditing:)] &&
            ![delegate textViewShouldEndEditing:view]) return NO;
        _field = nil;
        if ([delegate respondsToSelector:@selector(textViewDidEndEditing:)])
            [delegate textViewDidEndEditing:view];
        [NSNotificationCenter.defaultCenter postNotificationName:UITextViewTextDidEndEditingNotification object:view];
        return YES;
    }
    UITextField *field = (UITextField *)_field;
    id<UITextFieldDelegate> delegate = field.delegate;
    if (!force && [delegate respondsToSelector:@selector(textFieldShouldEndEditing:)] &&
        ![delegate textFieldShouldEndEditing:field]) return NO;
    _field = nil;
    if (submit) [field sendActionsForControlEvents:UIControlEventEditingDidEndOnExit];
    [field sendActionsForControlEvents:UIControlEventEditingDidEnd];
    if ([delegate respondsToSelector:@selector(textFieldDidEndEditing:reason:)])
        [delegate textFieldDidEndEditing:field reason:UITextFieldDidEndEditingReasonCommitted];
    else if ([delegate respondsToSelector:@selector(textFieldDidEndEditing:)])
        [delegate textFieldDidEndEditing:field];
    [NSNotificationCenter.defaultCenter postNotificationName:UITextFieldTextDidEndEditingNotification object:field];
    return YES;
}

- (BOOL)begin:(UIView *)target
{
    if (!target) return YES;
    if (!editable((UIView<UITextInputTraits> *)target)) return NO;
    if (multiline(target)) {
        UITextView *view = (UITextView *)target;
        id<UITextViewDelegate> delegate = view.delegate;
        if ([delegate respondsToSelector:@selector(textViewShouldBeginEditing:)] &&
            ![delegate textViewShouldBeginEditing:view]) return NO;
        _session = _session == INT32_MAX ? 1 : _session + 1;
        _field = view;
        if ([delegate respondsToSelector:@selector(textViewDidBeginEditing:)])
            [delegate textViewDidBeginEditing:view];
        [NSNotificationCenter.defaultCenter postNotificationName:UITextViewTextDidBeginEditingNotification object:view];
        return YES;
    }
    UITextField *field = (UITextField *)target;
    id<UITextFieldDelegate> delegate = field.delegate;
    if ([delegate respondsToSelector:@selector(textFieldShouldBeginEditing:)] &&
        ![delegate textFieldShouldBeginEditing:field]) return NO;
    _session = _session == INT32_MAX ? 1 : _session + 1;
    _field = field;
    if ([delegate respondsToSelector:@selector(textFieldDidBeginEditing:)])
        [delegate textFieldDidBeginEditing:field];
    [field sendActionsForControlEvents:UIControlEventEditingDidBegin];
    [NSNotificationCenter.defaultCenter postNotificationName:UITextFieldTextDidBeginEditingNotification object:field];
    return YES;
}

- (BOOL)changeTo:(UIView *)target submit:(BOOL)submit force:(BOOL)force
{
    if (_field == target) return YES;
    if (_changing) return NO;
    _changing = YES;
    BOOL changed = [self finish:submit force:force] && [self begin:target];
    _changing = NO;
    return changed;
}

- (void)resign
{
    [self changeTo:nil submit:NO force:YES];
}

- (BOOL)focus:(UIView *)target
{
    return [self changeTo:target submit:NO force:NO];
}

- (BOOL)endInView:(UIView *)view force:(BOOL)force
{
    if (![_field isDescendantOfView:view]) return YES;
    return [self changeTo:nil submit:NO force:force];
}

- (void)submit
{
    UIView *current = _field;
    if (!current) return;
    uint32_t session = _session;
    if (!multiline(current)) {
        UITextField *field = (UITextField *)current;
        if ([field.delegate respondsToSelector:@selector(textFieldShouldReturn:)] &&
            ![field.delegate textFieldShouldReturn:field]) return;
    }
    if (current == _field && session == _session) [self changeTo:nil submit:YES force:NO];
}

- (void)replace:(NSString *)text
{
    NSString *old = valueOf(_field);
    if ([old isEqualToString:text]) return;
    NSUInteger prefix = [old commonPrefixWithString:text options:NSLiteralSearch].length;
    NSUInteger suffix = 0;
    while (prefix + suffix < MIN(old.length, text.length) &&
           [old characterAtIndex:old.length - 1 - suffix] == [text characterAtIndex:text.length - 1 - suffix]) {
        suffix++;
    }
    if (prefix && CFStringIsSurrogateHighCharacter([old characterAtIndex:prefix - 1])) prefix--;
    if (suffix && CFStringIsSurrogateLowCharacter([old characterAtIndex:old.length - suffix])) suffix--;
    NSRange range = NSMakeRange(prefix, old.length - prefix - suffix);
    NSString *replacement = [text substringWithRange:NSMakeRange(prefix, text.length - prefix - suffix)];
    if (multiline(_field)) {
        UITextView *view = (UITextView *)_field;
        id<UITextViewDelegate> delegate = view.delegate;
        if ([delegate respondsToSelector:@selector(textView:shouldChangeTextInRange:replacementText:)] &&
            ![delegate textView:view shouldChangeTextInRange:range replacementText:replacement]) return;
        if (!editable(view) || _field != view || ![valueOf(view) isEqual:old]) return;
        [view.textStorage replaceCharactersInRange:range withString:replacement];
        view.selectedRange = NSMakeRange(prefix + replacement.length, 0);
        [view scrollRangeToVisible:view.selectedRange];
        if ([delegate respondsToSelector:@selector(textViewDidChange:)]) [delegate textViewDidChange:view];
        [NSNotificationCenter.defaultCenter postNotificationName:UITextViewTextDidChangeNotification object:view];
        return;
    }
    UITextField *field = (UITextField *)_field;
    id<UITextFieldDelegate> delegate = field.delegate;
    if ([delegate respondsToSelector:@selector(textField:shouldChangeCharactersInRange:replacementString:)] &&
        ![delegate textField:field shouldChangeCharactersInRange:range replacementString:replacement]) return;
    if (!editable(field) || _field != field || ![valueOf(field) isEqual:old]) return;
    field.text = text;
    [field sendActionsForControlEvents:UIControlEventEditingChanged];
    [NSNotificationCenter.defaultCenter postNotificationName:UITextFieldTextDidChangeNotification object:field];
}

static BOOL boundary(NSString *value, NSUInteger position)
{
    return position == value.length || (position < value.length &&
        !CFStringIsSurrogateLowCharacter([value characterAtIndex:position]));
}

- (NSRange)selection
{
    UIView<UITextInput> *field = (UIView<UITextInput> *)_field;
    if (!field) return NSMakeRange(0, 0);
    NSString *value = valueOf(field);
    UITextRange *range = field.selectedTextRange;
    if (range) {
        NSInteger start = [field offsetFromPosition:field.beginningOfDocument toPosition:range.start];
        NSInteger end = [field offsetFromPosition:field.beginningOfDocument toPosition:range.end];
        if (start >= 0 && start <= end && boundary(value, start) && boundary(value, end))
            return NSMakeRange(start, end - start);
    }
    return NSMakeRange(value.length, 0);
}

- (void)selectFrom:(NSUInteger)start to:(NSUInteger)end
{
    UIView<UITextInput> *field = (UIView<UITextInput> *)_field;
    if (!field || NSEqualRanges(self.selection, NSMakeRange(start, end - start))) return;
    UITextPosition *first = [field positionFromPosition:field.beginningOfDocument offset:start];
    UITextPosition *last = [field positionFromPosition:field.beginningOfDocument offset:end];
    if (!first || !last) return;
    field.selectedTextRange = [field textRangeFromPosition:first toPosition:last];
    if (multiline(field)) [(UITextView *)field scrollRangeToVisible:NSMakeRange(start, end - start)];
}

- (void)placeCaret:(CGPoint)point inWindow:(UIWindow *)window
{
    UIView<UITextInput> *field = (UIView<UITextInput> *)_field;
    if (field.window != window || !editable(_field)) return;
    CGPoint local = [field convertPoint:point fromView:window];
    UITextPosition *position = [field closestPositionToPoint:local];
    if (!position) return;
    NSInteger index = [field offsetFromPosition:field.beginningOfDocument toPosition:position];
    if (index >= 0 && boundary(valueOf(field), index)) [self selectFrom:index to:index];
}

- (BOOL)handle:(const char *)line
{
    unsigned session;
    int offset = 0;
    char extra;
    if (sscanf(line, "done %u %c", &session, &extra) == 1) {
        if (session == _session && editable(_field)) [self submit];
        return YES;
    }
    unsigned start = 0, end = 0;
    BOOL selection = sscanf(line, "input %u %u %u%n", &session, &start, &end, &offset) == 3;
    if (!selection && sscanf(line, "edit %u%n", &session, &offset) != 1) return NO;
    if (offset <= 0 || line[offset] != ' ') return NO;
    if (session != _session || !editable(_field)) return YES;
    const char *value = line + offset + 1;
    size_t size = strcspn(value, "\n");
    if (size > 4096 || value[size] != '\n') return NO;
    NSData *encoded = [NSData dataWithBytes:value length:size];
    NSData *data = size ? [[NSData alloc] initWithBase64EncodedData:encoded options:0] : [NSData data];
    if (!data || data.length > HakiOSEditCapacity) return NO;
    NSString *text = [[NSString alloc] initWithData:data encoding:NSUTF8StringEncoding];
    if (!text || !validText(text, multiline(_field))) return NO;
    if (selection && (start > end || !boundary(text, start) || !boundary(text, end))) return NO;
    [self replace:text];
    if (selection && session == _session && editable(_field) && [valueOf(_field) isEqual:text])
        [self selectFrom:start to:end];
    return YES;
}

- (uint32_t)publish:(uint8_t *)bytes length:(uint32_t *)length
{
    UIView<UITextInputTraits> *field = _field;
    NSData *data = editable(field) ? [valueOf(field) dataUsingEncoding:NSUTF8StringEncoding] : nil;
    if (data.length > HakiOSEditCapacity) data = nil;
    if (data.length) memcpy(bytes, data.bytes, data.length);
    if (_publishedLength > data.length) memset(bytes + data.length, 0, _publishedLength - data.length);
    _publishedLength = (uint32_t)data.length;
    if (!data) {
        _field = nil;
        *length = 0;
        return 0;
    }
    uint32_t keyboard = (uint32_t)field.keyboardType;
    uint32_t action = (uint32_t)field.returnKeyType;
    *length = _publishedLength | (multiline(field) ? 1u << 16 : 0) |
              (keyboard <= 15 ? keyboard << 17 : 0) | (action <= 15 ? action << 21 : 0);
    return _session;
}
@end
