#import <UIKit/UIKit.h>
#include <sys/sysctl.h>
#include "hakios.apkgpu.h"

@interface PSViewController : UIViewController
@end

@interface APNetworksController : PSViewController <UITableViewDataSource, UITableViewDelegate>
@end

@implementation APNetworksController {
    UITableView *_table;
    NSTimer *_timer;
    uint32_t _state;
    BOOL _chinese;
}

- (NSString *)english:(NSString *)english chinese:(NSString *)chinese
{
    return _chinese ? chinese : english;
}

- (void)viewDidLoad
{
    [super viewDidLoad];
    _chinese = [NSLocale.preferredLanguages.firstObject hasPrefix:@"zh"];
    self.title = @"Wi-Fi";
    _table = [[UITableView alloc] initWithFrame:self.view.bounds style:UITableViewStyleGrouped];
    _table.autoresizingMask = UIViewAutoresizingFlexibleWidth | UIViewAutoresizingFlexibleHeight;
    _table.dataSource = self;
    _table.delegate = self;
    [self.view addSubview:_table];
}

- (void)refresh
{
    uint32_t state = 0;
    size_t size = sizeof(state);
    if (sysctlbyname("kern.hakios_android_wifi", &state, &size, NULL, 0) ||
        size != sizeof(state) || (state & HAKIOS_APK_WIFI_TAG_MASK) != HAKIOS_APK_WIFI_TAG) state = 0;
    if (_state != state) {
        _state = state;
        [_table reloadData];
    }
}

- (void)viewWillAppear:(BOOL)animated
{
    [super viewWillAppear:animated];
    [self refresh];
    [_timer invalidate];
    __weak APNetworksController *weakSelf = self;
    _timer = [NSTimer scheduledTimerWithTimeInterval:1 repeats:YES block:^(NSTimer *timer) {
        [weakSelf refresh];
    }];
    _timer.tolerance = 0.2;
}

- (void)viewDidDisappear:(BOOL)animated
{
    [_timer invalidate];
    _timer = nil;
    [super viewDidDisappear:animated];
}

- (void)dealloc
{
    [_timer invalidate];
}

- (NSInteger)tableView:(UITableView *)table numberOfRowsInSection:(NSInteger)section
{
    return 3;
}

- (UITableViewCell *)tableView:(UITableView *)table cellForRowAtIndexPath:(NSIndexPath *)indexPath
{
    UITableViewCell *cell = [[UITableViewCell alloc] initWithStyle:UITableViewCellStyleValue1 reuseIdentifier:nil];
    NSString *unknown = [self english:@"Unknown" chinese:@"未知"];
    if (indexPath.row == 0) {
        NSArray *labels = _chinese ? @[@"正在关闭", @"已关闭", @"正在打开", @"已打开"] :
            @[@"Turning off", @"Off", @"Turning on", @"On"];
        unsigned power = _state & 15;
        cell.textLabel.text = @"Android Wi-Fi";
        cell.detailTextLabel.text = _state && power < labels.count ? labels[power] : unknown;
    } else if (indexPath.row == 1) {
        NSArray *labels = _chinese ? @[unknown, @"无", @"Wi-Fi", @"蜂窝网络", @"以太网", @"VPN", @"其他"] :
            @[unknown, @"None", @"Wi-Fi", @"Cellular", @"Ethernet", @"VPN", @"Other"];
        unsigned route = (_state >> 4) & 15;
        cell.textLabel.text = [self english:@"Default network" chinese:@"默认网络"];
        cell.detailTextLabel.text = route < labels.count ? labels[route] : unknown;
    } else {
        cell.textLabel.text = [self english:@"Manage Wi-Fi on Android" chinese:@"在 Android 中管理 Wi-Fi"];
        cell.textLabel.textColor = _state ? self.view.tintColor : UIColor.secondaryLabelColor;
        cell.accessibilityTraits |= _state ? UIAccessibilityTraitButton : UIAccessibilityTraitNotEnabled;
    }
    cell.selectionStyle = indexPath.row == 2 && _state ? UITableViewCellSelectionStyleDefault : UITableViewCellSelectionStyleNone;
    return cell;
}

- (NSString *)tableView:(UITableView *)table titleForFooterInSection:(NSInteger)section
{
    return _state ? [self english:@"Android manages wireless networks for this device." chinese:@"此设备的无线网络由 Android 管理。"] :
        [self english:@"Android network status is unavailable." chinese:@"暂时无法读取 Android 网络状态。"];
}

- (void)tableView:(UITableView *)table didSelectRowAtIndexPath:(NSIndexPath *)indexPath
{
    [table deselectRowAtIndexPath:indexPath animated:YES];
    if (indexPath.row != 2 || !_state) return;
    uint32_t action = HAKIOS_APK_WIFI_MANAGE;
    if (sysctlbyname("kern.hakios_android_wifi", NULL, NULL, &action, sizeof(action))) [self refresh];
}
@end
