#import <UIKit/UIKit.h>

static UIColor *ink(unsigned rgb) {
    return [UIColor colorWithRed:(rgb >> 16) / 255.0 green:((rgb >> 8) & 255) / 255.0 blue:(rgb & 255) / 255.0 alpha:1];
}

@interface Postcard : UIResponder <UIApplicationDelegate, UITextFieldDelegate>
@property(nonatomic, strong) UIWindow *window;
@property(nonatomic, strong) UITextField *place;
@property(nonatomic, strong) UITextField *note;
@property(nonatomic, strong) UILabel *preview;
@property(nonatomic, strong) UILabel *status;
@end

@implementation Postcard
- (UILabel *)label:(NSString *)text box:(CGRect)box size:(CGFloat)size color:(unsigned)color {
    UILabel *label = [[UILabel alloc] initWithFrame:box];
    label.font = [UIFont systemFontOfSize:size weight:UIFontWeightSemibold];
    label.text = text;
    label.textColor = ink(color);
    [self.window.rootViewController.view addSubview:label];
    return label;
}

- (UITextField *)field:(NSString *)title y:(CGFloat)y {
    CGFloat width = self.window.bounds.size.width - 44;
    [self label:title box:CGRectMake(24, y - 31, width, 24) size:14 color:0x52645e];
    UITextField *field = [[UITextField alloc] initWithFrame:CGRectMake(22, y, width, 56)];
    field.textColor = ink(0x193b39);
    field.backgroundColor = ink(0xffffff);
    field.font = [UIFont systemFontOfSize:20];
    field.leftView = [[UIView alloc] initWithFrame:CGRectMake(0, 0, 14, 1)];
    field.leftViewMode = UITextFieldViewModeAlways;
    field.layer.cornerRadius = 12;
    field.returnKeyType = UIReturnKeyDone;
    field.delegate = self;
    [field addTarget:self action:@selector(update) forControlEvents:UIControlEventEditingChanged];
    [self.window.rootViewController.view addSubview:field];
    return field;
}

- (void)update {
    self.preview.text = [NSString stringWithFormat:@"%@  /  %@", self.place.text, self.note.text];
}

- (BOOL)textField:(UITextField *)field shouldChangeCharactersInRange:(NSRange)range replacementString:(NSString *)value {
    NSString *candidate = [field.text stringByReplacingCharactersInRange:range withString:value];
    return candidate.length <= 24 && ![candidate containsString:@"#"];
}

- (void)textFieldDidBeginEditing:(UITextField *)field {
    field.backgroundColor = ink(0xd0eee0);
    self.status.text = @"正在编辑";
    self.status.backgroundColor = ink(0xf3a967);
}

- (void)textFieldDidEndEditing:(UITextField *)field {
    field.backgroundColor = ink(0xffffff);
    self.status.text = @"草稿";
    self.status.backgroundColor = ink(0xe4e7df);
}

- (BOOL)textFieldShouldReturn:(UITextField *)field {
    return field.text.length > 0;
}

- (NSURL *)fileURL {
    NSURL *documents = [NSFileManager.defaultManager URLsForDirectory:NSDocumentDirectory inDomains:NSUserDomainMask].firstObject;
    return [documents URLByAppendingPathComponent:@"Postcard.json"];
}

- (void)showSaved:(BOOL)saved error:(NSString *)error {
    self.status.text = saved ? @"已保存" : error;
    self.status.backgroundColor = ink(saved ? 0x87d5b1 : 0xff9986);
}

- (void)restore {
    NSURL *file = self.fileURL;
    if (!file || ![NSFileManager.defaultManager fileExistsAtPath:file.path]) return;
    NSData *data = [NSData dataWithContentsOfURL:file];
    id card = data ? [NSJSONSerialization JSONObjectWithData:data options:0 error:nil] : nil;
    BOOL valid = [card isKindOfClass:NSDictionary.class] && [card[@"place"] isKindOfClass:NSString.class]
        && [card[@"note"] isKindOfClass:NSString.class];
    if (valid) {
        self.place.text = card[@"place"];
        self.note.text = card[@"note"];
    }
    [self showSaved:valid error:@"读取失败"];
}

- (void)finish {
    NSURL *file = self.fileURL;
    NSDictionary *card = @{@"place": self.place.text ?: @"", @"note": self.note.text ?: @""};
    NSData *data = [NSJSONSerialization dataWithJSONObject:card options:0 error:nil];
    BOOL saved = file && [data writeToURL:file options:NSDataWritingAtomic error:nil];
    [self showSaved:saved error:@"保存失败"];
}

- (BOOL)application:(UIApplication *)app didFinishLaunchingWithOptions:(NSDictionary *)options {
    self.window = [[UIWindow alloc] initWithFrame:UIScreen.mainScreen.bounds];
    self.window.rootViewController = [UIViewController new];
    self.window.rootViewController.view.backgroundColor = ink(0xf6f3ea);
    CGFloat width = self.window.bounds.size.width;
    [self label:@"P O S T C A R D" box:CGRectMake(24, 30, 240, 24) size:13 color:0x267969];
    [self label:@"旅行明信片" box:CGRectMake(22, 60, width - 44, 43) size:30 color:0x193b39];
    self.place = [self field:@"旅行地点" y:163];
    self.place.text = @"杭州";
    self.note = [self field:@"一句话" y:275];
    self.status = [self label:@"草稿" box:CGRectMake(width - 108, 34, 86, 32) size:14 color:0x193b39];
    self.status.textAlignment = NSTextAlignmentCenter;
    self.status.backgroundColor = ink(0xe4e7df);
    self.status.layer.cornerRadius = 16;
    self.status.clipsToBounds = YES;
    [self label:@"预览" box:CGRectMake(24, 354, 120, 24) size:14 color:0x52645e];
    self.preview = [self label:@"" box:CGRectMake(24, 382, width - 48, 60) size:19 color:0x193b39];
    self.preview.numberOfLines = 2;
    [self restore];
    [self update];
    UIButton *button = [UIButton buttonWithType:UIButtonTypeCustom];
    button.backgroundColor = ink(0x156454);
    button.frame = CGRectMake(22, 470, width - 44, 62);
    button.layer.cornerRadius = 16;
    [button setTitle:@"保存明信片" forState:UIControlStateNormal];
    [button addTarget:self action:@selector(finish) forControlEvents:UIControlEventTouchUpInside];
    [self.window.rootViewController.view addSubview:button];
    [self.window makeKeyAndVisible];
    return YES;
}
@end

int main(int argc, char **argv) {
    @autoreleasepool {
        return UIApplicationMain(argc, argv, nil, NSStringFromClass(Postcard.class));
    }
}
