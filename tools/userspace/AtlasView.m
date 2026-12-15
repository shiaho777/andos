#import <UIKit/UIKit.h>
#import <QuartzCore/QuartzCore.h>

static UIColor *color(unsigned rgb)
{
    return [UIColor colorWithRed:(rgb >> 16) / 255.0 green:((rgb >> 8) & 255) / 255.0
                            blue:(rgb & 255) / 255.0 alpha:1];
}

static UILabel *label(UIView *parent, NSString *text, CGRect frame, CGFloat size, unsigned ink)
{
    UILabel *view = [[UILabel alloc] initWithFrame:frame];
    view.contentScaleFactor = 2;
    view.font = [UIFont systemFontOfSize:size weight:UIFontWeightSemibold];
    view.textColor = color(ink);
    view.text = text;
    [parent addSubview:view];
    return view;
}

static void ridge(CGContextRef c, unsigned ink, const CGPoint *points, size_t count)
{
    CGContextSetFillColorWithColor(c, color(ink).CGColor);
    CGContextBeginPath(c);
    CGContextAddLines(c, points, count);
    CGContextAddLineToPoint(c, 336, 248);
    CGContextAddLineToPoint(c, 0, 248);
    CGContextFillPath(c);
}

static void pine(CGContextRef c, CGFloat x, CGFloat y, CGFloat height)
{
    CGContextSetFillColorWithColor(c, color(0x103446).CGColor);
    CGContextFillRect(c, CGRectMake(x - 0.75, y - height, 1.5, height + 1));
    for (int i = 0; i < 3; i++) {
        CGFloat radius = height * (0.12 + 0.035 * i);
        CGFloat top = y - height * (1 - 0.22 * i);
        CGPoint tree[] = {{x, top}, {x - radius, top + height * 0.45}, {x + radius, top + height * 0.45}};
        CGContextAddLines(c, tree, 3);
        CGContextFillPath(c);
    }
}

static UIImage *landscape(void)
{
    UIGraphicsBeginImageContextWithOptions(CGSizeMake(336, 248), YES, 2);
    CGContextRef c = UIGraphicsGetCurrentContext();
    NSArray *sky = @[(id)color(0x112337).CGColor, (id)color(0x296377).CGColor, (id)color(0xffbd86).CGColor];
    CGFloat stops[] = {0, 0.42, 0.86};
    CGGradientRef gradient = CGGradientCreateWithColors(NULL, (__bridge CFArrayRef)sky, stops);
    CGContextDrawLinearGradient(c, gradient, CGPointZero, CGPointMake(0, 230), kCGGradientDrawsAfterEndLocation);
    CGGradientRelease(gradient);
    CGContextSetFillColorWithColor(c, color(0xffdb9c).CGColor);
    CGContextFillEllipseInRect(c, CGRectMake(199, 100, 46, 46));
    CGPoint far[] = {{0,133},{48,105},{75,126},{89,120},{137,154},{192,125},{214,138},{241,121},{302,157},{336,144}};
    CGPoint mid[] = {{0,122},{22,143},{40,140},{79,167},{114,156},{149,176},{191,150},{205,155},{278,96},{319,132},{336,123}};
    CGPoint near[] = {{0,155},{73,183},{102,173},{126,189},{172,166},{215,180},{267,145},{293,140},{336,163}};
    CGPoint front[] = {{0,180},{55,193},{85,209},{163,185},{221,199},{272,175},{336,151}};
    ridge(c, 0x669698, far, sizeof far / sizeof *far);
    ridge(c, 0x386e7e, mid, sizeof mid / sizeof *mid);
    ridge(c, 0x1c5062, near, sizeof near / sizeof *near);
    ridge(c, 0x103446, front, sizeof front / sizeof *front);
    pine(c, 12, 184, 26);
    pine(c, 22, 186, 16);
    pine(c, 31, 188, 22);
    pine(c, 300, 165, 17);
    pine(c, 311, 162, 24);
    pine(c, 324, 157, 34);
    CGPoint points[] = {{39,213},{158,178},{278,115}};
    CGContextSetLineWidth(c, 2.5);
    CGContextSetLineCap(c, kCGLineCapRound);
    CGContextSetStrokeColorWithColor(c, color(0x86f5cb).CGColor);
    CGContextMoveToPoint(c, 39, 213);
    CGContextAddCurveToPoint(c, 75, 184, 126, 228, 158, 178);
    CGContextAddCurveToPoint(c, 183, 139, 232, 188, 278, 115);
    CGContextStrokePath(c);
    for (int i = 0; i < 3; i++) {
        CGPoint p = points[i];
        CGContextSetFillColorWithColor(c, UIColor.whiteColor.CGColor);
        CGContextFillEllipseInRect(c, CGRectMake(p.x - 6, p.y - 6, 12, 12));
        CGContextSetFillColorWithColor(c, color(0x128070).CGColor);
        CGContextFillEllipseInRect(c, CGRectMake(p.x - 3, p.y - 3, 6, 6));
    }
    UIImage *image = UIGraphicsGetImageFromCurrentImageContext();
    UIGraphicsEndImageContext();
    return image;
}

static UIView *card(NSDictionary *report, NSUInteger count)
{
    UIView *view = [[UIView alloc] initWithFrame:CGRectMake(0, 0, 336, 392)];
    view.backgroundColor = color(0x102335);
    UIImageView *map = [[UIImageView alloc] initWithImage:landscape()];
    [view addSubview:map];
    label(view, @"A T L A S", CGRectMake(22, 17, 100, 22), 13, 0x8fedce);
    UILabel *status = label(view, @"待出发", CGRectMake(227, 17, 87, 22), 13, 0xf2fafc);
    status.textAlignment = NSTextAlignmentRight;
    label(view, report[@"route"], CGRectMake(21, 43, 296, 38), 23, 0xffffff);
    label(view, @"路线全长", CGRectMake(23, 256, 112, 22), 12, 0xacc4d7);
    label(view, @"途经站点", CGRectMake(189, 256, 112, 22), 12, 0xacc4d7);
    NSString *distance = [NSString stringWithFormat:@"%.2f 公里", [report[@"meters"] doubleValue] / 1000];
    NSString *stops = [NSString stringWithFormat:@"%lu 站", (unsigned long)count];
    label(view, distance, CGRectMake(22, 278, 161, 29), 21, 0xffffff);
    label(view, stops, CGRectMake(188, 278, 126, 29), 21, 0xffffff);
    UIButton *button = [UIButton buttonWithType:UIButtonTypeCustom];
    button.frame = CGRectMake(20, 322, 296, 50);
    button.titleLabel.contentScaleFactor = 2;
    button.titleLabel.font = [UIFont boldSystemFontOfSize:17];
    button.layer.cornerRadius = 16;
    button.backgroundColor = color(0x86f5cb);
    [button setTitle:@"开始徒步" forState:UIControlStateNormal];
    [button setTitle:@"结束徒步" forState:UIControlStateSelected];
    [button setTitleColor:color(0x0d2b38) forState:UIControlStateNormal];
    [button addAction:[UIAction actionWithHandler:^(UIAction *action) {
        UIButton *sender = (UIButton *)action.sender;
        sender.selected = !sender.selected;
        sender.backgroundColor = color(sender.selected ? 0xffbd86 : 0x86f5cb);
        status.text = sender.selected ? @"徒步中" : @"待出发";
    }] forControlEvents:UIControlEventTouchUpInside];
    [view addSubview:button];
    return view;
}

int showAtlas(NSDictionary *report, NSUInteger count)
{
    UIView *view = card(report, count);
    for (unsigned frame = 0; ; frame++) {
        @autoreleasepool {
            [view layoutIfNeeded];
            UIGraphicsBeginImageContextWithOptions(view.bounds.size, YES, 2);
            [view.layer renderInContext:UIGraphicsGetCurrentContext()];
            UIImage *image = UIGraphicsGetImageFromCurrentImageContext();
            UIGraphicsEndImageContext();
            NSData *data = UIImagePNGRepresentation(image);
            NSString *path = [NSString stringWithFormat:@"/private/var/tmp/Atlas/frame-%u.png", frame];
            if (![data writeToFile:path atomically:YES]) return 10;
            printf("UIKit frame %u OK\n", frame);
            fflush(stdout);
        }
        int x, y;
        if (scanf("%d %d", &x, &y) != 2) return feof(stdin) ? 0 : 11;
        if (x < 0 || x >= 672 || y < 0 || y >= 784) return 12;
        CGPoint point = CGPointMake(x * 0.5, y * 0.5);
        UIView *hit = [view hitTest:point withEvent:nil];
        if ([hit isKindOfClass:UIControl.class])
            [(UIControl *)hit sendActionsForControlEvents:UIControlEventTouchUpInside];
    }
}
