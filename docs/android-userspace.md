# 在 Android 上运行 iOS 用户空间自检

这个实验在 ARM64 Android 上直接运行动态链接的 iOS 16.5 Mach-O 程序。它使用 HakiOS 的系统镜像和独立的 [iDroid ikernel](https://github.com/tiann/iDroid/tree/b0ccb2d2b7c7880657cec43f5c7a2874ae032ad5/kernel) 进程，不启动 QEMU、TCG、KVM 或 XNU。默认构建不含这个后端。

手动运行时可选择内置示例，也可从应用包列表运行匹配的示例包或[已登记的开发应用](#登记开发应用)。默认自动测试会依次启动以下两个示例。

| 应用 | 窗口尺寸 | 可验证的行为 |
|---|---|---|
| [Atlas](../tools/userspace/Atlas.m) | 336 × 392 点 | 读取中文路线，显示 4.15 公里，切换「开始徒步」和「结束徒步」 |
| [Orbit](../tools/android/fixtures/Orbit.m) | 375 × 812 点 | 点按「Tap to launch」，背景从靛蓝变成青绿，按钮变为「In orbit」。再次点按恢复 |

从应用包列表手动启动已登记的开发应用时，HakiOS 会[保留应用主目录](#管理无-kvm-应用数据)。内置示例和 Android 仪器测试使用临时目录。常规安装和 SpringBoard 仍走 XNU 虚拟机。

## 程序与窗口如何启动

1. Android 校验内置示例或已登记的开发应用。使用导入包时，选中和解压前分别核对文件摘要，只解压 `Payload` 下的应用目录。
2. [C 自检程序](../tools/userspace/probe.c)通过 dyld 加载共享缓存中的 libSystem，用 BSD 文件接口写入并读回随机字符串，再让 pthread 工作线程向主线程发送 Mach 消息。Android 核对退出码、阶段输出和随机值。
3. 每个应用由独立进程运行。应用的 `main` 仍调用 UIKit 的 `UIApplicationMain`。Android 校验独立的 [HakiOSWindow.dylib](../tools/userspace/UIKitMain.m)，将它放到临时 iOS 根目录，仅为所选应用进程加载。该库负责在缺少 backboardd 的环境中接管窗口启动。它在主屏幕尺寸为空时提供指定的逻辑尺寸和 2 倍缩放，调用 iOS 16.5 的私有接口 `UIApplicationInstantiateSingleton` 创建 UIApplication，并根据应用传入的类名构造委托。
4. 委托在 `application:didFinishLaunchingWithOptions:` 内创建 UIWindow，设置根控制器并显示窗口。兼容入口检查窗口和控制器，驱动主线程的 CFRunLoop，退出时调用委托已实现的失活、转入后台和终止回调。Android 核对窗口尺寸、包标识、请求随机值及进程的退出记录。

[Atlas 界面](../tools/userspace/AtlasView.m)由 Core Graphics、UILabel 和 UIButton 绘制。应用从 NSBundle 读取[路线数据](../tools/userspace/route.json)，在 NSOperationQueue 上合计距离，使用 Foundation 原子写入 JSON 报告并读回。Android 另行核对请求值、应用标识和「江湾 → 竹林 → 山顶 · 4150 米」。

Orbit 与虚拟机安装测试使用同一个[构建脚本](../tools/android/fixtures/build_orbit.py)。IPA 内不链接 HakiOS 窗口运行库。两个后端可以共享同一份包，虚拟机内仍由系统 UIKit 启动应用。

## 显示和输入

窗口运行库在主线程驱动 CFRunLoop，让 NSTimer 等事件在没有点按时也能更新界面。每次收到刷新请求，它用 CALayer 把窗口绘制到可复用的位图，比较像素，只在变化时更新共享文件 `window.rgba` 中的图像。该文件包含 32 字节的头部、一张 2 倍分辨率的预乘 RGBA 图像和 3,072 字节的编辑缓冲区。360 × 580 点的窗口共占 3,343,904 字节。

[Android 端](../apk/com.hakios.vm/app/src/main/java/com/hakios/vm/WindowStream.kt)每次只发送一个请求，核对帧序号、格式、宽高、行跨度、文件长度和画面版本。版本变化时才读取像素，在主线程更新同一张 Bitmap。默认刷新请求间隔为 33 毫秒，连续 6 次和 20 次没有变化后分别延长至 100 和 250 毫秒。收到点按、拖动、编辑输入或检测到画面变化后恢复原间隔。静止时仍有离屏绘制开销，实际帧率取决于应用和设备。

Android 把点按位置映射回图像像素，通过标准输入传给同一进程。UIKit 使用窗口的 `hitTest:withEvent:` 找到控件，触发 `UIControlEventTouchUpInside`，分别覆盖 Atlas 的 UIAction 和 Orbit 的 target-action 回调。普通刷新不会触发控件，也不会重置 120 秒的空闲计时。

[单指输入](../apk/com.hakios.vm/app/src/main/java/com/hakios/vm/WindowInput.kt)使用 Android 系统的触摸移动阈值。越过阈值就开始拖动，松手时即使回到起点也不会点按。未越过阈值的长按不触发点击。第二根手指加入或系统取消时，停止处理本次手势，不再启动惯性滑行。移动事件可以合并，同一次拖动始终携带相同的编号和起点。松手时，Android 的 `VelocityTracker` 估算手指速度，按窗口的显示比例换算为每秒移动的图像像素数。低于设备快速滑动阈值的分量按零处理。

iOS 窗口运行库从起点命中的视图向上查找，选取沿初始移动主方向有滚动空间、已启用的最近一层 UIScrollView。一次拖动始终作用于该视图。每次移动以手指起点和初始内容偏移为基准，按当前手指位置计算目标偏移。窗口运行库根据内容尺寸和 `adjustedContentInset` 限制边界，再调用 `setContentOffset:animated:` 更新画面。横向和纵向滚动都可用。

[滚动计算](../tools/userspace/ScrollMotion.h)使用视图的 `decelerationRate` 和实际刷新间隔，让松手后的速度按指数衰减。快速滑动后再次按下可停止滑行，这一次点按不会触发按钮。启用 `bounces` 时，越界拖动会遇到逐渐增大的阻力，松手或滑行到边界后通过临界阻尼弹簧回到边界。关闭回弹后，内容停在允许的范围内。内容不足一屏时，`alwaysBounceHorizontal` 和 `alwaysBounceVertical` 分别决定是否允许该方向的回弹。

这些运动由窗口运行库模拟。它直接更新内容偏移，尚未完整模拟 UIKit 手势识别、滚动委托的拖动和减速生命周期、分页吸附或多点触控。

两个示例各检查首帧、点按空白、点按按钮和再次点按这四个状态，最后额外请求一次无输入刷新，确认画面未变。手动入口随后显示该窗口。开发应用直接显示首帧，程序不会模拟点按。当前支持单窗口、点按、单指滚动和单行文本编辑，尚未实现系统窗口服务、场景管理、Core Animation 系统合成或完整的触摸事件分发。

### 单行文本编辑

点按普通的 `UITextField` 时，[iOS 窗口运行库](../tools/userspace/UIKitEditor.m)开启编辑会话，把该字段的初始值和会话编号送到 [Android 编辑栏](../apk/com.hakios.vm/app/src/main/java/com/hakios/vm/WindowEditor.kt)。Android 显示系统输入法并缩放窗口，编辑栏负责光标、选区和输入法候选。键盘打开时，点按另一个输入框可以切换。按 Android 返回键只收起键盘，点按输入框可以重新打开。点按空白处或按键盘完成键可结束编辑，应用委托可以拒绝结束。

编辑栏通过标准输入发送带会话编号的 UTF-8 文本，按 Base64 编码以保持每条命令占一行。仅合并同一会话相邻的文本更新。运行库忽略失效会话，按新旧文本的差异计算替换范围，调用 `UITextFieldDelegate` 的编辑校验，更新字段并触发相应的 UIControl 事件和通知。委托拒绝修改时，编辑栏恢复为应用接受的值。窗口图像没有变化时也会同步编辑状态。

当前每个字段最多 3,072 个 UTF-8 字节，不支持换行、NUL、`UITextView`、iOS 原生光标和完整的第一响应者机制。运行库排除启用了 `secureTextEntry` 的字段，以及声明为密码、新密码或一次性验证码的字段。普通字段文本在会话期间对 Android 进程、输入法和应用可见。请使用测试数据，避免输入个人信息或凭据。

## 本机构建

使用 macOS、Xcode、项目的 iPhoneOS 16.5 SDK、Android SDK 中的 NDK 28.2.13676358 和 CMake 3.22.1。APK 本身还需要项目 Gradle 配置中的 NDK。用自己有权使用的文件[生成系统镜像](android-install.md#准备文件)。在仓库根目录执行以下命令，输出目录应尚不存在。

```sh
python3 tools/userspace/build.py userland/system.apfs out/userspace/runtime
cd apk/com.hakios.vm
./gradlew -PhakiosUserspaceRuntime="$PWD/../../out/userspace/runtime" :app:assembleDebug :app:assembleDebugAndroidTest
```

[构建工具](../tools/userspace/build.py)会下载并校验固定版本源码。离线构建可在第一条命令中加入 `--archive /path/to/iDroid.tar.gz`，也可用 `--ndk`、`--cmake`、`--sdk` 指定工具目录。`assets/userspace/index.json` 应包含 `windowFormat` 为 `rgba-v2`、`windowInput` 为 `input-v3`、`windowDefaults` 为 `plist-v1` 的三项记录。若缺少任意一项或版本不符，请在新目录重新生成运行时，并相应调整 Gradle 参数。只传用户空间运行时参数时，APK 不含 QEMU。构建同时支持虚拟机和用户空间的 APK 时，在原来的 Gradle 命令中追加 `-PhakiosUserspaceRuntime="$PWD/../../out/userspace/runtime"`，保留 `hakiosQemuRuntime`、`hakiosQemuKernel` 和已有的 `hakiosMetalRuntime` 参数。

## 登记开发应用

**只登记你自己构建且信任的文件。** 用户空间进程和 HakiOS 共享 Android 权限，能访问 HakiOS 应用内数据。登记记录只能确认文件与构建者选中的版本一致，无法隔离应用。

在仓库根目录生成运行时后、构建 APK 前运行[登记工具](../tools/userspace/catalog.py)。以下命令使用单独构建的 IPA，应用代码无需链接 HakiOS。

```sh
python3 tools/userspace/catalog.py out/userspace/runtime /path/to/MyApp.ipa --viewport 390x844
cd apk/com.hakios.vm
./gradlew -PhakiosUserspaceRuntime="$PWD/../../out/userspace/runtime" :app:assembleDebug :app:assembleDebugAndroidTest
```

- 使用未加密、单一 ARM64 架构、部署目标不高于 iOS 16.5 的 iPhone 真机构建。应用应通过 `UIApplicationMain` 指定委托，在启动回调中创建并显示带根控制器的 UIWindow。依赖场景委托、系统服务或其他运行库的应用可能无法启动。
- 每次登记会重写 `assets/userspace/apps.json`，包含名称、包标识、窗口尺寸和整个 IPA 的 SHA-256。可以一次传入多个 IPA 路径，它们使用同一组尺寸。默认 375 × 812 点，每边上限 1024 点。仅传运行时目录可清空开发应用清单。
- APK 只携带登记信息，IPA 需另行导入。更新或重新压缩 IPA 后须重新登记并重建 APK。未登记的应用不会显示无 KVM 入口。系统应用标识和两个内置示例标识保留。
- `python3 -B tools/userspace/test_catalog.py` 可在仓库根目录检查登记工具。

## 在手机上验证

安装 `app/build/outputs/apk/debug/app-debug.apk`。从文件选择器导入**构建时使用的同一份** `system.apfs`，再点「无 KVM · 运行示例应用（实验）」并选择 Atlas 或 Orbit。手机需在已安装系统镜像之外留出约 2.7 GiB 临时空间。无需 root。在窗口内点按按钮切换状态，点「返回 HakiOS」查看自检结果。切到后台或连续 120 秒没有输入时，窗口也会关闭。

### 从 IPA 应用包列表启动

1. 将登记时使用的原始开发包、构建目录中的 `assets/userspace/Orbit.ipa` 或 `assets/userspace/Atlas.ipa` 复制到手机。也可使用之前用于虚拟机安装测试的同版本 Orbit。
2. 在首页点「管理 IPA 应用包」，选择文件并确认导入，再点「核对并运行 · 无 KVM（实验）」。此操作不会安排虚拟机安装或改动已有的安装计划。
3. 验证通过后运行导入的副本。退出后临时系统目录会被删除，应用包仍保留在列表中。

包含用户空间运行时的 APK 会在单个或批量导入预览中逐项显示[无 KVM 核对结果](../apk/com.hakios.vm/app/src/main/java/com/hakios/vm/WindowPreflight.kt)。打开应用包列表时会重新核对本地文件。只有从已安装系统的首页进入列表、且应用包匹配时，才显示运行按钮。

- 开发应用要求整个 IPA 的 SHA-256 与登记值完全一致。若提示版本不同，可用提示中的摘要前 12 位查找原始文件。即使只改了 ZIP 注释，也需要重新登记并构建 APK。运行前仍需确认共享权限提示。
- 内置示例会比较整个归档的条目数、每个条目的完整路径、大小和解压内容的 SHA-256。允许 ZIP 时间戳、排列顺序和压缩方式不同。若主程序、资源或签名有变化，请重新导入当前构建输出的示例。
- 未登记、内容不同或核对失败时，仍可保存本地副本。虚拟机安装遵循原有的平台和版本检查。未包含用户空间运行时的 APK 不显示这项检查。

这里仅核对应用包。启动时还会复核选中的文件、系统镜像、运行时和剩余空间。

### 管理无 KVM 应用数据

手动运行的开发应用可以通过 Foundation 的标准目录接口读写文件。HakiOS 为每个应用标识准备独立的 `/var/root`，包括 `Documents`、`Library/Application Support`、`Library/Preferences` 和 `Library/Caches`。Android 端文件位于 HakiOS 私有的 `no_backup/userspace-apps/<应用标识>/root/var/root`，不参与系统自动备份。

- 文件直接写入主目录。强制停止 HakiOS 后，已成功写入的文件仍可读取。未保存的编辑不会自动恢复。退出时会清除应用程序副本、系统库、窗口帧和临时目录。若进程中断，下次打开应用包列表或启动用户空间运行时会回收残留的临时文件。
- 删除导入的 IPA 会保留主目录。重新导入原包，或登记并验证同一标识的新版本后，可继续使用已有文件。更换应用来源前请先核实开发者，应用标识本身不能证明开发者身份。
- 在「管理 IPA 应用包」底部找到「无 KVM 应用数据」，选择对应应用并确认清除。此操作无法撤销，会保留 IPA、其他应用的文件和 XNU 虚拟机数据。清除 HakiOS 的 Android 应用存储或卸载 HakiOS 会同时移除所有主目录。

应用仍与 HakiOS 共享 Android 权限，独立目录无法提供安全隔离。请仅运行自己构建并信任的开发应用。

### 保存偏好设置

在已登记的开发应用中，使用 `NSUserDefaults.standardUserDefaults` 或 `initWithSuiteName:` 即可保存偏好。无需修改 IPA 来调用 HakiOS 接口。偏好设置和主目录一起保留或清除。

当前环境没有运行 `cfprefsd`。[窗口运行库](../tools/userspace/UIKitDefaults.m)在应用进入 `main` 前将已保存的偏好域交给 Foundation。Foundation 继续负责键值查找、默认值注册、类型转换和变更通知。运行库跟踪应用域和命名域，收到变更通知时，将有变化的持久域原子写入 `Library/Preferences/<应用标识>.hakios.plist`。显式调用 `synchronize` 或退出窗口时会再次检查。仅通过 `registerDefaults:` 提供的值不会写入文件。

偏好文件是本地二进制属性列表。无法读取或解析时，窗口启动会报错，原文件保留。该机制适用于单应用进程，不提供跨应用共享的 App Groups、iCloud 同步或钥匙串。即使两个应用使用相同的套件名称，其文件仍分开存放。

### 自动验证

在同一个 Android 项目目录执行以下命令。

```sh
adb install -r -t app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
adb shell am instrument -w -r -e userspace true com.hakios.vm.test/com.hakios.vm.LayerReplayTest
adb logcat -d -s HakiOSUserspace
```

导入 Orbit 后，可加上 `userspaceIpa` 参数，验证应用库中的文件在运行前后保持一致。测试仍会运行内置的 Atlas。若要验证导入的 Atlas，将应用标识改为 `org.hakios.atlas`。

```sh
adb shell am instrument -w -r -e userspace true -e userspaceIpa org.hakios.orbit com.hakios.vm.test/com.hakios.vm.LayerReplayTest
```

将 `userspaceIpa` 设为已登记且已导入的开发应用标识时，只运行该应用。自动测试校验包标识、窗口尺寸、首帧、退出记录及原始 IPA 摘要。应用内的具体交互需要另行验证。

默认自检还会在临时主目录中启动三个独立的 [Atlas 测试进程](../tools/userspace/AtlasDefaults.m)。第一步写入随机请求、数字、布尔值和包含中文与二进制数据的命名域。第二步检查读回结果、删除后的默认值、替换应用域和清除命名域。第三步确认上一步的变更在新进程中仍然生效。日志应有包含同一请求值的三条 `NSUserDefaults OK` 记录，依次为 `defaults-write`、`defaults-read`、`defaults-reset`。

示例测试要求两个应用各完成四个状态及一次静态刷新校验并退出。日志应包含两组 `UIKit window` 和 `UIKit shutdown` 记录，每组随机值一致。测试结果须为 `INSTRUMENTATION_CODE: -1` 且临时工作目录已删除。测试读取已安装的 APFS 文件，在应用私有临时目录创建独立根目录，全程不挂载或修改 XNU 虚拟机的数据盘。每帧最多等待 15 秒，关闭输入后最多等待 30 秒让进程退出，镜像校验和解压时间另计。如果系统在运行中强行结束应用，下次自检会先删除残留目录。

### 检查无触摸刷新

[Pulse 秒表](../tools/android/fixtures/Pulse.m)是独立的 UIKit 开发样例，使用 50 毫秒周期的 NSTimer 更新读数和进度条。要复测，在仓库根目录生成运行时后执行以下命令。登记会替换之前的开发应用清单。

```sh
python3 tools/android/fixtures/build_orbit.py --app Pulse out/userspace/Pulse.ipa
python3 tools/userspace/catalog.py out/userspace/runtime out/userspace/Pulse.ipa --viewport 360x580
cd apk/com.hakios.vm
./gradlew -PhakiosUserspaceRuntime="$PWD/../../out/userspace/runtime" :app:assembleDebug :app:assembleDebugAndroidTest
```

安装上述两个 APK，通过「管理 IPA 应用包」导入同一份 `Pulse.ipa`。手动运行时，读数应自动前进，点按「暂停」后停住，「归零」后显示 00:00.00，「继续」后恢复。也可以在导入后自动检查。

```sh
adb shell am instrument -w -r -e userspace true -e userspaceIpa org.hakios.pulse -e userspaceMotion true com.hakios.vm.test/com.hakios.vm.LayerReplayTest
adb logcat -d -s HakiOSUserspace
```

`userspaceMotion` 仅适用于已登记的开发应用。测试在首帧后继续采样约 10 秒，要求没有点按或拖动且至少有三个不同的整帧 CRC32。日志中的 `frames` 统计刷新总数，`changes` 统计包括首帧在内的像素更新次数，`distinct` 统计不同校验值的数量。静态应用应在该模式下失败，验证它们时省略此参数。

### 检查单指滚动

[Swatch 色彩手册](../tools/android/fixtures/Swatch.m)有一排横向色卡，嵌在纵向滚动列表里。每张色卡和每一行都可点按。先生成运行时，再在仓库根目录构建和登记该开发应用。如需保留其他应用，登记时一并传入相应的 IPA。

```sh
python3 tools/android/fixtures/build_orbit.py --app Swatch out/userspace/Swatch.ipa
python3 tools/userspace/catalog.py out/userspace/runtime out/userspace/Swatch.ipa --viewport 360x580
cd apk/com.hakios.vm
./gradlew -PhakiosUserspaceRuntime="$PWD/../../out/userspace/runtime" :app:assembleDebug
```

安装 APK 后，导入同一份 `Swatch.ipa` 并从应用包列表启动。横拖顶部色卡应只移动色卡，向上拖动同一区域应滚动外层列表。快速滑动后松手，内容应继续滑行。按住列表即可停止。在顶部下拉或底部上拉后松手，内容应回到边界。到达底部后点按「青黛」，固定标题栏应显示 `#34455A`。回到顶部时，色卡应保留横向位置。Swatch 使用 `NSUserDefaults` 保存选中的颜色。重新打开后标题栏应显示上次选择，两个滚动区回到起点。

也可以使用[端到端测试](../tools/userspace/check_scroll.py)。在已连接的 Android 测试设备上，打开尚未保存过颜色的 Swatch 测试副本，保持窗口在前台。在安装了 Pillow 的主机上，从仓库根目录执行以下命令。

```sh
python3 tools/userspace/check_scroll.py
```

脚本通过 ADB 读取窗口位置，发送按下、移动、松手和快速滑动操作。它比较拖动中、松手后和静止时的截图，检查上下边界、横纵向惯性、按下中断、嵌套列表位置及点按结果。输出中的移动距离是松手后两次采样间的位移，受设备速度和截图耗时影响。测试期间请勿切换窗口。退出后可在 `HakiOSUserspace` 日志中查看 `taps` 和 `moves`，分别表示点按输入次数和合并后发送的移动事件数。中断滑行的那次点按也计入 `taps`。

测试最后选中「松石」。退出并重新启动 Swatch，或在专用测试设备上执行 `adb shell am force-stop com.hakios.vm` 后从 HakiOS 再次启动 Swatch。保持窗口在前台，执行以下命令检查标题栏的 `#379880` 和两个滚动区的起点。重复首次运行测试前，可在应用包列表底部清除 Swatch 测试数据。

```sh
python3 tools/userspace/check_scroll.py --restored
```

可在仓库根目录单独验证减速率、不同刷新间隔下的位移、越界阻力和回弹收敛，无需 Android 或 iOS 镜像。

```sh
mkdir -p out/userspace
cc -std=c11 -Wall -Wextra -Werror tools/userspace/test_scroll_motion.c -lm -o out/userspace/check-motion
out/userspace/check-motion
```

### 检查软键盘与输入框

[Postcard 旅行明信片](../tools/android/fixtures/Postcard.m)使用两个独立的单行输入框。先生成新版运行时，再在仓库根目录执行以下命令。要保留其他开发应用，登记时一并传入它们的 IPA。

```sh
python3 tools/android/fixtures/build_orbit.py --app Postcard out/userspace/Postcard.ipa
python3 tools/userspace/catalog.py out/userspace/runtime out/userspace/Postcard.ipa --viewport 360x580
cd apk/com.hakios.vm
./gradlew -PhakiosUserspaceRuntime="$PWD/../../out/userspace/runtime" :app:assembleDebug
```

安装 APK 并导入登记的 `Postcard.ipa`，从应用包列表启动。首次打开时点按「旅行地点」，编辑栏应显示「杭州」。修改地点后切换到「一句话」，预览应随文字更新。该示例拒绝井号、超过 24 个 UTF-16 代码单元的内容和空白字段的回车提交。键盘完成键结束编辑，点「保存明信片」后，应用通过 `NSDocumentDirectory` 定位文稿目录，原子写入 `Postcard.json`。写入成功后状态变为「已保存」。再次启动时，应用会从文件恢复地点和留言。示例不发送内容。

在启用了屏幕键盘的 Android 测试设备上，使用尚未保存过明信片的测试副本，保持刚打开的 Postcard 窗口在前台。在装有 Pillow 的主机上，从仓库根目录运行[自动检查](../tools/userspace/check_keyboard.py)。

```sh
python3 tools/userspace/check_keyboard.py
```

测试使用 ADB 发送按键和点按，读取 Android 界面树、键盘状态和截图，检查中文初始值、删除和中间编辑、切换字段后的内容、输入校验、收起与重开键盘、视口恢复、预览和保存按钮。测试期间请勿切换应用。

保存测试通过后退出并重新启动 Postcard。也可在专用测试设备上先执行 `adb shell am force-stop com.hakios.vm`，再打开 HakiOS 并启动同一应用。保持窗口在前台，运行以下命令检查保存状态和两个字段的实际内容。

```sh
python3 tools/userspace/check_keyboard.py --restored
```

若要重复首次启动测试，可在应用包列表底部清除 Postcard 的测试数据。

## 镜像和兼容性边界

- 构建时读取 iOS 16.5（20F66）的 dyld、ARM64 共享缓存和三份字体文件（SFUI、Helvetica、PingFang）。APK 仅携带文件索引、摘要和需要适配的指令位置，不携带 Apple 系统文件。当前索引要求 HakiOS 生成的连续 zlib 资源分支及 v2 重定位表。
- 文件偏移随构建变化。即使系统版本相同，整盘 SHA-256 不一致也会拒绝运行。镜像变化后，用新目录重新生成索引和 APK。
- [Android 端](../apk/com.hakios.vm/app/src/main/java/com/hakios/vm/UserspaceCache.kt)检查分块表、长度和每个原始文件的 SHA-256，在临时副本内将线程指针读取适配到运行时的 x18，并按零偏移解析 v2 指针链。原始 APFS 文件保持只读。
- [运行时补丁](../tools/userspace/ios16.patch)选择 arm64 缓存和 dyld v0 动态配置，读取动态链接器的 `__all_image_info` 段信息，支持当前任务通过 `TASK_DYLD_INFO` 查询和 `proc_info` 更新它。缺少 IOKit 注册表时，补丁提供 UIKit 初始化所需的 `IOSurfaceRoot` 服务条目。此条目不提供 GPU 加速。为避免连续重绘时临时快照占满存储空间，补丁让不超过 16 MiB 的 `vm_copy` 请求使用内存复制路径。该调整作用于此后端的所有此类请求。运行时尚未完整模拟 iOS 16.5 的设备身份与所有系统调用。
- 已在没有 `/dev/kvm` 的 API 35 ARM64 Android 模拟器、4 KiB 宿主页上验证。尚未覆盖 Android 真机、16 KiB 宿主页或其他 iOS 版本。仅使用自己信任的镜像，用户空间进程与应用使用同一 Android UID。

## 源码和许可

ikernel 基于 iDroid 提交 `b0ccb2d2b7c7880657cec43f5c7a2874ae032ad5`，版权归 iDroid 作者，适用 [GPL-3.0-or-later](../tools/userspace/LICENSE.iDroid)。本地补丁采用相同许可。生成的 APK 在 `assets/userspace` 中保留许可证、补丁和源码版本。仓库未提交编译后的 ikernel 或 iOS 镜像。此流程用于本地实验，对外分发前还需核对完整对应源码和第三方组件的分发条件。
