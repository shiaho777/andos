#import "UIKitEditor.h"

static BOOL singleLine(NSString *value)
{
    for (NSUInteger i = 0; i < value.length; i++) {
        unichar c = [value characterAtIndex:i];
        if (c == 0 || c == '\r' || c == '\n') return NO;
    }
    return YES;
}

static BOOL editable(UITextField *field)
{
    if (!field.enabled || !field.window || field.hidden || field.secureTextEntry) return NO;
    NSString *type = field.textContentType;
    if ([type isEqualToString:UITextContentTypePassword] || [type isEqualToString:UITextContentTypeNewPassword] ||
        [type isEqualToString:UITextContentTypeOneTimeCode]) return NO;
    NSString *value = field.text;
    return [value lengthOfBytesUsingEncoding:NSUTF8StringEncoding] <= HakiOSEditCapacity && singleLine(value);
}

@implementation HakiOSEditor {
    __weak UITextField *_field;
    uint32_t _session;
}

- (BOOL)finish:(BOOL)submit
{
    UITextField *field = _field;
    if (!field) return YES;
    id<UITextFieldDelegate> delegate = field.delegate;
    if (submit && [delegate respondsToSelector:@selector(textFieldShouldReturn:)] &&
        ![delegate textFieldShouldReturn:field]) return NO;
    if ([delegate respondsToSelector:@selector(textFieldShouldEndEditing:)] &&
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

- (BOOL)focus:(UITextField *)field
{
    if (_field == field) return YES;
    if (![self finish:NO]) return NO;
    if (!field || !editable(field)) return YES;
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

- (void)replace:(NSString *)text
{
    UITextField *field = _field;
    NSString *old = field.text ?: @"";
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
    id<UITextFieldDelegate> delegate = field.delegate;
    if ([delegate respondsToSelector:@selector(textField:shouldChangeCharactersInRange:replacementString:)] &&
        ![delegate textField:field shouldChangeCharactersInRange:range replacementString:replacement]) return;
    field.text = text;
    [field sendActionsForControlEvents:UIControlEventEditingChanged];
    [NSNotificationCenter.defaultCenter postNotificationName:UITextFieldTextDidChangeNotification object:field];
}

- (BOOL)handle:(const char *)line
{
    unsigned session;
    int offset = 0;
    char extra;
    if (sscanf(line, "done %u %c", &session, &extra) == 1) {
        if (session == _session && editable(_field)) [self finish:YES];
        return YES;
    }
    if (sscanf(line, "edit %u%n", &session, &offset) != 1 || offset <= 0 || line[offset] != ' ') return NO;
    if (session != _session || !editable(_field)) return YES;
    const char *value = line + offset + 1;
    size_t size = strcspn(value, "\n");
    if (size > 4096 || value[size] != '\n') return NO;
    if (size == 0) {
        [self replace:@""];
        return YES;
    }
    NSData *encoded = [NSData dataWithBytes:value length:size];
    NSData *data = [[NSData alloc] initWithBase64EncodedData:encoded options:0];
    if (!data || data.length > HakiOSEditCapacity) return NO;
    NSString *text = [[NSString alloc] initWithData:data encoding:NSUTF8StringEncoding];
    if (!text || !singleLine(text)) return NO;
    [self replace:text];
    return YES;
}

- (uint32_t)publish:(uint8_t *)bytes length:(uint32_t *)length
{
    UITextField *field = _field;
    if (!editable(field)) {
        _field = nil;
        if (*length) memset(bytes, 0, *length);
        *length = 0;
        return 0;
    }
    NSData *data = [field.text dataUsingEncoding:NSUTF8StringEncoding];
    if (data.length) memcpy(bytes, data.bytes, data.length);
    if (*length > data.length) memset(bytes + data.length, 0, *length - data.length);
    *length = (uint32_t)data.length;
    return _session;
}
@end
