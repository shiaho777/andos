#import <AVFoundation/AVFoundation.h>
#import <UIKit/UIKit.h>
#include <notify.h>

static UIColor *ink(unsigned rgb)
{
    return [UIColor colorWithRed:(rgb >> 16) / 255.0 green:((rgb >> 8) & 255) / 255.0 blue:(rgb & 255) / 255.0 alpha:1];
}

@interface PrismController : UIViewController
@end

@implementation PrismController {
    AVPlayer *_player;
    AVPlayerLayer *_video;
    UILabel *_clock, *_counter;
    UIButton *_toggle;
    UISlider *_position;
    id _observer;
    BOOL _scrubbing, _resume, _autoplay, _ended;
}

- (UIStatusBarStyle)preferredStatusBarStyle
{
    return UIStatusBarStyleLightContent;
}

- (UILabel *)label:(NSString *)text frame:(CGRect)frame size:(CGFloat)size weight:(UIFontWeight)weight color:(unsigned)color
{
    UILabel *label = [[UILabel alloc] initWithFrame:frame];
    label.font = [UIFont systemFontOfSize:size weight:weight];
    label.textColor = ink(color);
    label.text = text;
    [self.view addSubview:label];
    return label;
}

- (UIButton *)button:(NSString *)symbol x:(CGFloat)x y:(CGFloat)y action:(SEL)action
{
    UIButton *button = [UIButton buttonWithType:UIButtonTypeSystem];
    button.frame = CGRectMake(x - 34, y - 34, 68, 68);
    button.tintColor = UIColor.whiteColor;
    [button setPreferredSymbolConfiguration:[UIImageSymbolConfiguration configurationWithPointSize:23
                                                         weight:UIImageSymbolWeightSemibold] forImageInState:UIControlStateNormal];
    [button setImage:[UIImage systemImageNamed:symbol] forState:UIControlStateNormal];
    [button addTarget:self action:action forControlEvents:UIControlEventTouchUpInside];
    [self.view addSubview:button];
    return button;
}

- (void)viewDidLoad
{
    [super viewDidLoad];
    self.view.backgroundColor = ink(0x10111a);
    CGFloat width = self.view.bounds.size.width, mid = width / 2;
    CGFloat top = round(self.view.bounds.size.height / 2) - 154;
    CGFloat w = MIN(330, width - 32), h = w * 6 / 11, left = mid - w / 2;
    CGFloat controls = top + h;
    const unsigned colors[] = {0x9577ff, 0x64ddff, 0xbafa79};
    for (int i = 0; i < 3; ++i) {
        UIView *bar = [[UIView alloc] initWithFrame:CGRectMake(left + 3 + 8 * i, top - 172 - 3 * i, 6, 15 + 3 * i)];
        bar.backgroundColor = ink(colors[i]);
        bar.layer.cornerRadius = 3;
        bar.transform = CGAffineTransformMakeRotation(0.32);
        [self.view addSubview:bar];
    }
    [self label:@"Prism" frame:CGRectMake(left + 35, top - 182, 140, 32)
          size:21 weight:UIFontWeightBold color:0xffffff];
    UILabel *matrix = [self label:@"BT.709" frame:CGRectMake(width - left - 70, top - 179, 70, 26)
                            size:12 weight:UIFontWeightSemibold color:0xbafa79];
    matrix.backgroundColor = ink(0x233229);
    matrix.textAlignment = NSTextAlignmentCenter;
    matrix.layer.cornerRadius = 13;
    matrix.clipsToBounds = YES;
    [self label:@"Color study" frame:CGRectMake(left, top - 98, w, 46)
          size:35 weight:UIFontWeightBold color:0xffffff];
    [self label:@"H.264   /   176 × 96   /   2 fps" frame:CGRectMake(left, top - 48, w, 24)
          size:15 weight:UIFontWeightMedium color:0xa4a9bd];

    _player = [AVPlayer playerWithURL:[NSBundle.mainBundle URLForResource:@"clip" withExtension:@"mp4"]];
    _player.muted = YES;
    _video = [AVPlayerLayer playerLayerWithPlayer:_player];
    _video.frame = CGRectMake(left, top, w, h);
    _video.cornerRadius = 16;
    _video.masksToBounds = YES;
    _video.backgroundColor = UIColor.blackColor.CGColor;
    [self.view.layer addSublayer:_video];
    _position = [[UISlider alloc] initWithFrame:CGRectMake(left, controls + 22, w, 44)];
    _position.maximumValue = 3;
    _position.tintColor = ink(0xbafa79);
    _position.maximumTrackTintColor = ink(0x383b50);
    _position.thumbTintColor = _position.tintColor;
    [_position addTarget:self action:@selector(scrubStart) forControlEvents:UIControlEventTouchDown];
    [_position addTarget:self action:@selector(scrub) forControlEvents:UIControlEventValueChanged];
    [_position addTarget:self action:@selector(scrubEnd) forControlEvents:UIControlEventTouchUpInside |
                                            UIControlEventTouchUpOutside | UIControlEventTouchCancel];
    [self.view addSubview:_position];
    _clock = [self label:@"0:00" frame:CGRectMake(left, controls + 64, 78, 22)
                   size:14 weight:UIFontWeightMedium color:0xc4cad9];
    _clock.font = [UIFont monospacedDigitSystemFontOfSize:14 weight:UIFontWeightMedium];
    UILabel *duration = [self label:@"0:03" frame:CGRectMake(width - left - 78, controls + 64, 78, 22)
                              size:14 weight:UIFontWeightMedium color:0xc4cad9];
    duration.textAlignment = NSTextAlignmentRight;
    duration.font = _clock.font;
    _counter = [self label:@"FRAME  01 / 06" frame:CGRectMake(left, controls + 64, w, 22)
                     size:12 weight:UIFontWeightSemibold color:0x999fb5];
    _counter.font = [UIFont monospacedSystemFontOfSize:12 weight:UIFontWeightMedium];
    _counter.textAlignment = NSTextAlignmentCenter;
    CGFloat y = MIN(controls + 166, self.view.bounds.size.height - 68);
    [self button:@"backward.end.fill" x:mid - 98 y:y action:@selector(previous)].accessibilityLabel = @"Previous frame";
    [self button:@"forward.end.fill" x:mid + 98 y:y action:@selector(next)].accessibilityLabel = @"Next frame";
    _toggle = [self button:@"play.fill" x:mid y:y action:@selector(toggle)];
    _toggle.layer.cornerRadius = 34;
    _toggle.backgroundColor = ink(0xbafa79);
    _toggle.tintColor = self.view.backgroundColor;
    __weak PrismController *weak = self;
    _observer = [_player addPeriodicTimeObserverForInterval:CMTimeMake(1, 20) queue:dispatch_get_main_queue()
        usingBlock:^(CMTime time) { [weak update]; }];
    [NSNotificationCenter.defaultCenter addObserver:self selector:@selector(finished:)
        name:AVPlayerItemDidPlayToEndTimeNotification object:_player.currentItem];
    [self update];
}

- (void)dealloc
{
    if (_observer) [_player removeTimeObserver:_observer];
    [NSNotificationCenter.defaultCenter removeObserver:self];
}

- (void)viewDidAppear:(BOOL)animated
{
    [super viewDidAppear:animated];
    _autoplay = YES;
    dispatch_after(dispatch_time(DISPATCH_TIME_NOW, 650 * NSEC_PER_MSEC), dispatch_get_main_queue(), ^{
        if (self->_autoplay && !self->_scrubbing) [self toggle];
    });
}

- (void)update
{
    double t = CMTimeGetSeconds(_player.currentTime);
    if (!isfinite(t)) t = 0;
    if (!_scrubbing) _position.value = t;
    _clock.text = [NSString stringWithFormat:@"0:%02d", (int)_position.value];
    _counter.text = [NSString stringWithFormat:@"FRAME  %02d / 06", MIN(6, 1 + (int)(_position.value * 2))];
    BOOL playing = _player.rate > 0;
    NSString *symbol = _ended ? @"arrow.counterclockwise" : playing ? @"pause.fill" : @"play.fill";
    _toggle.accessibilityLabel = _ended ? @"Replay" : playing ? @"Pause" : @"Play";
    [_toggle setImage:[UIImage systemImageNamed:symbol] forState:UIControlStateNormal];
}

- (void)finished:(NSNotification *)note
{
    _ended = YES;
    [self update];
    if (_video.readyForDisplay && UIApplication.sharedApplication.applicationState == UIApplicationStateActive)
        notify_post("org.hakios.prism.ended");
}

- (void)seek:(double)t
{
    _autoplay = NO;
    _ended = NO;
    [_player seekToTime:CMTimeMakeWithSeconds(MAX(0, MIN(2.999, t)), 30000)
        toleranceBefore:kCMTimeZero toleranceAfter:kCMTimeZero];
}

- (void)previous
{
    [_player pause];
    [self seek:(MIN(5, floor(_position.value * 2)) - 1) / 2];
}

- (void)next
{
    [_player pause];
    [self seek:MIN(5, floor(_position.value * 2) + 1) / 2];
}

- (void)toggle
{
    _autoplay = NO;
    if (_ended) [self seek:0];
    if (_player.rate > 0) [_player pause];
    else [_player play];
    [self update];
}

- (void)scrubStart
{
    _autoplay = NO;
    _scrubbing = YES;
    _resume = _player.rate > 0;
    [_player pause];
}

- (void)scrub
{
    [self seek:_position.value];
    [self update];
}

- (void)scrubEnd
{
    _scrubbing = NO;
    if (_resume) [_player play];
}
@end

@interface PrismDelegate : UIResponder <UIApplicationDelegate>
@property(nonatomic, strong) UIWindow *window;
@end

@implementation PrismDelegate
- (BOOL)application:(UIApplication *)application didFinishLaunchingWithOptions:(NSDictionary *)options
{
    self.window = [[UIWindow alloc] initWithFrame:UIScreen.mainScreen.bounds];
    self.window.rootViewController = [PrismController new];
    [self.window makeKeyAndVisible];
    return YES;
}
@end

int main(int argc, char **argv)
{
    @autoreleasepool {
        return UIApplicationMain(argc, argv, nil, NSStringFromClass(PrismDelegate.class));
    }
}
