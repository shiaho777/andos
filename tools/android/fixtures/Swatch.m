#import <UIKit/UIKit.h>

static const unsigned palette[] = {
    0xe45f45, 0xffac55, 0xeccc54, 0xa1c379, 0x379880, 0x228295,
    0x3e76c5, 0x6861bc, 0x9d72bd, 0xca5786, 0x895a46, 0x34455a
};

static UIColor *ink(unsigned rgb) {
    return [UIColor colorWithRed:(rgb >> 16) / 255.0 green:((rgb >> 8) & 255) / 255.0 blue:(rgb & 255) / 255.0 alpha:1];
}

@interface Swatch : UIResponder <UIApplicationDelegate>
@property(nonatomic, strong) UIWindow *window;
@property(nonatomic, strong) UILabel *selection;
@property(nonatomic, strong) UIView *sample;
@end

@implementation Swatch
- (UILabel *)label:(NSString *)text in:(UIView *)parent frame:(CGRect)frame size:(CGFloat)size color:(unsigned)color {
    UILabel *label = [[UILabel alloc] initWithFrame:frame];
    label.text = text;
    label.font = [UIFont systemFontOfSize:size weight:UIFontWeightSemibold];
    label.textColor = ink(color);
    [parent addSubview:label];
    return label;
}

- (void)displayColor:(NSInteger)index {
    unsigned color = palette[index];
    self.sample.backgroundColor = ink(color);
    self.selection.text = [NSString stringWithFormat:@"#%06X", color];
}

- (void)selectColor:(UIButton *)sender {
    [self displayColor:sender.tag];
    [NSUserDefaults.standardUserDefaults setInteger:sender.tag forKey:@"SelectedColor"];
}

- (UIButton *)button:(NSInteger)index in:(UIView *)parent frame:(CGRect)frame color:(unsigned)color {
    UIButton *button = [UIButton buttonWithType:UIButtonTypeCustom];
    button.tag = index;
    button.frame = frame;
    button.layer.cornerRadius = 14;
    button.backgroundColor = ink(color);
    [button addTarget:self action:@selector(selectColor:) forControlEvents:UIControlEventTouchUpInside];
    [parent addSubview:button];
    return button;
}

- (UIScrollView *)scroll:(UIView *)parent frame:(CGRect)frame size:(CGSize)size {
    UIScrollView *view = [[UIScrollView alloc] initWithFrame:frame];
    view.contentInsetAdjustmentBehavior = UIScrollViewContentInsetAdjustmentNever;
    view.contentSize = size;
    view.showsVerticalScrollIndicator = NO;
    view.showsHorizontalScrollIndicator = NO;
    [parent addSubview:view];
    return view;
}

- (BOOL)application:(UIApplication *)app didFinishLaunchingWithOptions:(NSDictionary *)options {
    self.window = [[UIWindow alloc] initWithFrame:UIScreen.mainScreen.bounds];
    self.window.rootViewController = [UIViewController new];
    UIView *root = self.window.rootViewController.view;
    root.backgroundColor = ink(0xf5f4f0);
    CGFloat width = self.window.bounds.size.width;
    NSArray *names = @[@"朱砂", @"杏橙", @"秋葵", @"芽绿", @"松石", @"湖蓝",
                       @"晴空", @"蓝楹", @"紫藤", @"蔷薇", @"栗棕", @"青黛"];
    [self label:@"S W A T C H" in:root frame:CGRectMake(20, 18, 140, 20) size:12 color:0x716e67];
    [self label:@"色彩手册" in:root frame:CGRectMake(20, 40, 180, 38) size:27 color:0x222c36];
    self.selection = [self label:@"点按选色" in:root frame:CGRectMake(width - 154, 42, 92, 32) size:15 color:0x455460];
    self.selection.textAlignment = NSTextAlignmentRight;
    self.sample = [[UIView alloc] initWithFrame:CGRectMake(width - 52, 42, 32, 32)];
    self.sample.layer.cornerRadius = 16;
    self.sample.backgroundColor = ink(0xe1dfd9);
    [root addSubview:self.sample];
    NSUserDefaults *defaults = NSUserDefaults.standardUserDefaults;
    [defaults registerDefaults:@{@"SelectedColor": @(-1)}];
    NSInteger selected = [defaults integerForKey:@"SelectedColor"];
    if (selected >= 0 && (NSUInteger)selected < names.count) [self displayColor:selected];
    UIScrollView *list = [self scroll:root frame:CGRectMake(0, 94, width, self.window.bounds.size.height - 94)
                                size:CGSizeMake(width, 136 + names.count * 76)];
    list.contentInset = UIEdgeInsetsMake(0, 0, 12, 0);
    UIScrollView *strip = [self scroll:list frame:CGRectMake(0, 0, width, 90)
                                 size:CGSizeMake(32 + names.count * 84, 90)];
    [self label:@"全部色卡    /    12" in:list frame:CGRectMake(20, 98, 200, 26) size:14 color:0x716e67];
    for (NSUInteger i = 0; i < names.count; i++) {
        [self button:i in:strip frame:CGRectMake(20 + i * 84, 0, 76, 90) color:palette[i]];
        UIButton *row = [self button:i in:list frame:CGRectMake(16, 136 + i * 76, width - 32, 66) color:0xffffff];
        UIView *chip = [[UIView alloc] initWithFrame:CGRectMake(12, 10, 46, 46)];
        chip.backgroundColor = ink(palette[i]);
        chip.layer.cornerRadius = 10;
        chip.userInteractionEnabled = NO;
        [row addSubview:chip];
        [self label:names[i] in:row frame:CGRectMake(76, 13, 90, 40) size:18 color:0x222c36];
        NSString *value = [NSString stringWithFormat:@"#%06X", palette[i]];
        [self label:value in:row frame:CGRectMake(width - 151, 13, 100, 40) size:15 color:0x716e67].textAlignment = NSTextAlignmentRight;
    }
    [self.window makeKeyAndVisible];
    return YES;
}
@end

int main(int argc, char **argv) {
    @autoreleasepool {
        return UIApplicationMain(argc, argv, nil, NSStringFromClass(Swatch.class));
    }
}
