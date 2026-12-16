#import <Metal/Metal.h>
#import <QuartzCore/CAMetalLayer.h>
#import <UIKit/UIKit.h>
#include <notify.h>
#ifdef HK_LUMA_XPC
#import "../../reims/luma_xpc.h"
#else
#import "LumaScene.h"
#endif

static UIColor *ink(unsigned rgb)
{
    return [UIColor colorWithRed:(rgb >> 16) / 255.0 green:((rgb >> 8) & 255) / 255.0 blue:(rgb & 255) / 255.0 alpha:1];
}

@interface LumaController : UIViewController
@end

@implementation LumaController {
    CAMetalLayer *_canvas;
    id<MTLCommandQueue> _queue;
#ifndef HK_LUMA_XPC
    id<MTLRenderPipelineState> _pipeline;
#endif
    NSArray<UIButton *> *_times;
    UILabel *_status;
}

- (UIStatusBarStyle)preferredStatusBarStyle
{
    return UIStatusBarStyleLightContent;
}

- (UILabel *)label:(NSString *)text frame:(CGRect)frame size:(CGFloat)size weight:(UIFontWeight)weight
{
    UILabel *label = [[UILabel alloc] initWithFrame:frame];
    label.text = text;
    label.font = [UIFont systemFontOfSize:size weight:weight];
    label.textColor = ink(0xfff9ee);
    [self.view addSubview:label];
    return label;
}

- (void)viewDidLoad
{
    [super viewDidLoad];
    self.view.backgroundColor = ink(0x141321);
    CGFloat width = self.view.bounds.size.width;
    CGFloat h = MIN(365, self.view.bounds.size.height - 286);
    CGFloat w = MIN(width - 40, h * 335 / 365);
    CGFloat left = (width - w) * 0.5;
    CGFloat top = round((self.view.bounds.size.height - h) * 0.5) - 8;
    UIView *sun = [[UIView alloc] initWithFrame:CGRectMake(left + 4, top - 131, 20, 20)];
    sun.backgroundColor = ink(0xffb691);
    sun.layer.cornerRadius = 10;
    [self.view addSubview:sun];
    UIView *horizon = [[UIView alloc] initWithFrame:CGRectMake(left, top - 113, 28, 3)];
    horizon.backgroundColor = ink(0xfff9ee);
    horizon.layer.cornerRadius = 1.5;
    [self.view addSubview:horizon];
    [self label:@"Luma" frame:CGRectMake(left + 37, top - 136, 120, 34) size:21 weight:UIFontWeightSemibold];
    UILabel *tag = [self label:@"METAL" frame:CGRectMake(left + w - 69, top - 132, 69, 26)
                           size:12 weight:UIFontWeightBold];
    tag.textAlignment = NSTextAlignmentCenter;
    tag.backgroundColor = ink(0x342838);
    tag.textColor = ink(0xffb691);
    tag.layer.cornerRadius = 13;
    tag.clipsToBounds = YES;
    [self label:@"Stillwater" frame:CGRectMake(left, top - 70, w, 53) size:38 weight:UIFontWeightBold];
    _canvas = [CAMetalLayer layer];
    _canvas.frame = CGRectMake(left, top, w, h);
    _canvas.drawableSize = CGSizeMake(670, 730);
    _canvas.pixelFormat = MTLPixelFormatBGRA8Unorm;
    _canvas.device = MTLCreateSystemDefaultDevice();
    [self.view.layer addSublayer:_canvas];
    _queue = [_canvas.device newCommandQueue];
#ifdef HK_LUMA_XPC
    tag.text = @"XPC";
    _canvas.framebufferOnly = NO;
#else
    _pipeline = lumaPipeline([_canvas.device newDefaultLibrary], _canvas.pixelFormat);
    if (!_pipeline) _queue = nil;
#endif

    NSMutableArray *buttons = [NSMutableArray array];
    CGFloat step = (w + 8) / 3;
    for (NSString *name in @[@"Dawn", @"Sunset", @"Night"]) {
        UIButton *button = [UIButton buttonWithType:UIButtonTypeSystem];
        button.tag = buttons.count;
        button.frame = CGRectMake(left + step * button.tag, top + h + 26, step - 8, 46);
        button.layer.cornerRadius = 23;
        [button setTitle:name forState:UIControlStateNormal];
        button.titleLabel.font = [UIFont systemFontOfSize:16 weight:UIFontWeightSemibold];
        [button addTarget:self action:@selector(render:) forControlEvents:UIControlEventTouchUpInside];
        [self.view addSubview:button];
        [buttons addObject:button];
    }
    _times = buttons;
    _status = [self label:@"" frame:CGRectMake(left, top + h + 86, w, 25) size:13 weight:UIFontWeightMedium];
    _status.textColor = ink(0xb6aecb);
    _status.textAlignment = NSTextAlignmentCenter;
}

- (void)viewDidAppear:(BOOL)animated
{
    [super viewDidAppear:animated];
    [self render:_times[1]];
}

- (void)render:(UIButton *)selected
{
    if (!_queue) {
        _status.text = @"Metal unavailable";
        return;
    }
    id<CAMetalDrawable> drawable = [_canvas nextDrawable];
    id<MTLCommandBuffer> buffer = [_queue commandBuffer];
    if (!drawable || !buffer) {
        _status.text = @"Could not acquire a drawable";
        return;
    }
    uint32_t scene = (uint32_t)selected.tag;
#ifdef HK_LUMA_XPC
    for (UIButton *button in _times) button.enabled = NO;
    _status.text = @"Waiting for renderer…";
    dispatch_async(dispatch_get_global_queue(QOS_CLASS_USER_INITIATED, 0), ^{
        BOOL ok = copyLumaFrame(drawable.texture.device, scene, buffer, drawable.texture);
        dispatch_async(dispatch_get_main_queue(), ^{
            for (UIButton *button in self->_times) button.enabled = YES;
            if (ok) [self present:drawable buffer:buffer selected:selected];
            else self->_status.text = @"Renderer unavailable";
        });
    });
#else
    if (!drawLuma(buffer, _pipeline, drawable.texture, scene)) {
        _status.text = @"Rendering failed";
        return;
    }
    [self present:drawable buffer:buffer selected:selected];
#endif
}

- (void)present:(id<CAMetalDrawable>)drawable buffer:(id<MTLCommandBuffer>)buffer selected:(UIButton *)selected
{
    uint32_t scene = (uint32_t)selected.tag;
    [buffer presentDrawable:drawable];
    [buffer addCompletedHandler:^(id<MTLCommandBuffer> command) {
        BOOL ok = command.status == MTLCommandBufferStatusCompleted;
        dispatch_async(dispatch_get_main_queue(), ^{
            self->_status.text = ok ? @"670 × 730   /   BGRA8" : @"Rendering failed";
            if (ok && scene == 1) notify_post("org.hakios.luma.ended");
        });
    }];
    [buffer commit];
    for (UIButton *button in _times) {
        button.backgroundColor = ink(button == selected ? 0xffb691 : 0x262437);
        [button setTitleColor:ink(button == selected ? 0x24172a : 0xede8f9) forState:UIControlStateNormal];
        button.accessibilityTraits = UIAccessibilityTraitButton | (button == selected ? UIAccessibilityTraitSelected : 0);
    }
}
@end

@interface LumaDelegate : UIResponder <UIApplicationDelegate>
@property(nonatomic, strong) UIWindow *window;
@end

@implementation LumaDelegate
- (BOOL)application:(UIApplication *)application didFinishLaunchingWithOptions:(NSDictionary *)options
{
    self.window = [[UIWindow alloc] initWithFrame:UIScreen.mainScreen.bounds];
    self.window.rootViewController = [LumaController new];
    [self.window makeKeyAndVisible];
    return YES;
}
@end

int main(int argc, char **argv)
{
    @autoreleasepool {
        return UIApplicationMain(argc, argv, nil, NSStringFromClass(LumaDelegate.class));
    }
}
