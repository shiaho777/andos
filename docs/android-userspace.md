# 在 Android 上运行 iOS 用户空间自检

这个实验在 ARM64 Android 上直接运行动态链接的 iOS 16.5 Mach-O 程序。它使用 HakiOS 的系统镜像和独立的 [iDroid ikernel](https://github.com/tiann/iDroid/tree/b0ccb2d2b7c7880657cec43f5c7a2874ae032ad5/kernel) 进程，不启动 QEMU、TCG、KVM 或 XNU。默认构建不含这个后端。

手动运行时可选择内置示例，也可从应用包列表运行匹配的示例包或[已登记的开发应用](#登记开发应用)。默认自动测试会依次启动以下两个示例。

| 应用 | 窗口尺寸 | 可验证的行为 |
|---|---|---|
| [Atlas](../tools/userspace/Atlas.m) | 336 × 392 点 | 读取中文路线，显示 4.15 公里，切换「开始徒步」和「结束徒步」 |
| [Orbit](../tools/android/fixtures/Orbit.m) | 375 × 812 点 | 点按「Tap to launch」，背景从靛蓝变成青绿，按钮变为「In orbit」。再次点按恢复 |

无 KVM 运行使用临时目录，退出后清除应用数据。常规安装、持久化和 SpringBoard 仍走 XNU 虚拟机。

## 程序与窗口如何启动

1. Android 校验内置示例或已登记的开发应用。使用导入包时，选中和解压前分别核对文件摘要，只解压 `Payload` 下的应用目录。
2. [C 自检程序](../tools/userspace/probe.c)通过 dyld 加载共享缓存中的 libSystem，用 BSD 文件接口写入并读回随机字符串，再让 pthread 工作线程向主线程发送 Mach 消息。Android 核对退出码、阶段输出和随机值。
3. 每个应用由独立进程运行。应用的 `main` 仍调用 UIKit 的 `UIApplicationMain`。Android 校验独立的 [HakiOSWindow.dylib](../tools/userspace/UIKitMain.m)，将它放到临时 iOS 根目录，仅为所选应用进程加载。该库负责在缺少 backboardd 的环境中接管窗口启动。它在主屏幕尺寸为空时提供指定的逻辑尺寸和 2 倍缩放，调用 iOS 16.5 的私有接口 `UIApplicationInstantiateSingleton` 创建 UIApplication，并根据应用传入的类名构造委托。
4. 委托在 `application:didFinishLaunchingWithOptions:` 内创建 UIWindow，设置根控制器并显示窗口。兼容入口检查窗口和控制器，驱动主线程的 CFRunLoop，退出时调用委托已实现的失活、转入后台和终止回调。Android 核对窗口尺寸、包标识、请求随机值及进程的退出记录。

[Atlas 界面](../tools/userspace/AtlasView.m)由 Core Graphics、UILabel 和 UIButton 绘制。应用从 NSBundle 读取[路线数据](../tools/userspace/route.json)，在 NSOperationQueue 上合计距离，使用 Foundation 原子写入 JSON 报告并读回。Android 另行核对请求值、应用标识和「江湾 → 竹林 → 山顶 · 4150 米」。

Orbit 与虚拟机安装测试使用同一个[构建脚本](../tools/android/fixtures/build_orbit.py)。IPA 内不链接 HakiOS 窗口运行库。两个后端可以共享同一份包，虚拟机内仍由系统 UIKit 启动应用。

## 显示和输入

进程在首帧和每次点按后用 CALayer 离屏绘制整个窗口，原子写入一张 PNG。Android 校验格式、尺寸和长度，读取后删除帧文件，按比例显示画面。点按位置映射回图像像素后通过标准输入传给同一进程。UIKit 使用窗口的 `hitTest:withEvent:` 找到控件，触发 `UIControlEventTouchUpInside`，分别覆盖 Atlas 的 UIAction 和 Orbit 的 target-action 回调。

两个示例各自动检查四帧。首帧必须包含标题和按钮，点按按钮外部后画面应保持不变，点按按钮后应出现对应的颜色与文字变化，再次点按后应逐像素恢复。手动入口随后显示该窗口。开发应用直接显示首帧，程序不会模拟点按。当前只支持单窗口和单击，尚未实现系统窗口服务、场景管理、连续动画显示或完整的触摸事件分发。

## 本机构建

使用 macOS、Xcode、项目的 iPhoneOS 16.5 SDK、Android SDK 中的 NDK 28.2.13676358 和 CMake 3.22.1。APK 本身还需要项目 Gradle 配置中的 NDK。用自己有权使用的文件[生成系统镜像](android-install.md#准备文件)。在仓库根目录执行以下命令，输出目录应尚不存在。

```sh
python3 tools/userspace/build.py userland/system.apfs out/userspace/runtime
cd apk/com.hakios.vm
./gradlew -PhakiosUserspaceRuntime="$PWD/../../out/userspace/runtime" :app:assembleDebug :app:assembleDebugAndroidTest
```

[构建工具](../tools/userspace/build.py)会下载并校验固定版本源码。离线构建可在第一条命令中加入 `--archive /path/to/iDroid.tar.gz`，也可用 `--ndk`、`--cmake`、`--sdk` 指定工具目录。旧版运行时目录缺少 `HakiOSWindow.dylib`，升级时请在新目录生成运行时，并相应调整 Gradle 参数。只传用户空间运行时参数时，APK 不含 QEMU。可以与现有的 `hakiosQemuRuntime` 参数一起使用。

## 登记开发应用

**只登记你自己构建且信任的文件。** 用户空间进程和 HakiOS 共享 Android 权限，能访问 HakiOS 应用内数据。登记记录只能确认文件与构建者选中的版本一致，无法隔离应用。

在仓库根目录生成运行时后、构建 APK 前运行[登记工具](../tools/userspace/catalog.py)。已有包含 `HakiOSWindow.dylib` 的运行时可以复用。以下命令使用单独构建的 IPA，应用代码无需链接 HakiOS。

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

安装 `app/build/outputs/apk/debug/app-debug.apk`。从文件选择器导入**构建时使用的同一份** `system.apfs`，再点「无 KVM · 运行示例应用（实验）」并选择 Atlas 或 Orbit。手机需在已安装系统镜像之外留出约 2.7 GiB 临时空间。无需 root。在窗口内点按按钮切换状态，点「返回 HakiOS」查看自检结果。切到后台或连续 120 秒没有点按时，窗口也会关闭。

### 从 IPA 应用包列表启动

1. 将登记时使用的原始开发包、构建目录中的 `assets/userspace/Orbit.ipa` 或 `assets/userspace/Atlas.ipa` 复制到手机。也可使用之前用于虚拟机安装测试的同版本 Orbit。
2. 在首页点「管理 IPA 应用包」，选择文件并确认导入，再点「核对并运行 · 无 KVM（实验）」。此操作不会安排虚拟机安装或改动已有的安装计划。
3. 验证通过后运行导入的副本。退出后临时系统目录会被删除，应用包仍保留在列表中。

按钮按应用标识显示。开发应用须确认共享权限提示并匹配登记时的完整文件摘要。内置示例的导入包则会检查整个归档的条目数、每个条目的完整路径、大小和解压内容的 SHA-256。允许 ZIP 时间戳、排列顺序和压缩方式不同。主程序、资源或签名发生变化，即使包名和版本号相同也会拒绝运行。此时可用当前构建输出的 IPA 再试。校验失败会直接报告错误。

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

示例测试要求两个应用各完成四帧校验并退出。日志应包含两组 `UIKit window` 和 `UIKit shutdown` 记录，每组随机值一致。测试结果须为 `INSTRUMENTATION_CODE: -1` 且临时工作目录已删除。测试读取已安装的 APFS 文件，在应用私有临时目录创建独立根目录，全程不挂载或修改 XNU 虚拟机的数据盘。每帧最多等待 15 秒，关闭输入后最多等待 30 秒让进程退出，镜像校验和解压时间另计。如果系统在运行中强行结束应用，下次自检会先删除残留目录。

## 镜像和兼容性边界

- 构建时读取 iOS 16.5（20F66）的 dyld、ARM64 共享缓存和三份字体文件（SFUI、Helvetica、PingFang）。APK 仅携带文件索引、摘要和需要适配的指令位置，不携带 Apple 系统文件。当前索引要求 HakiOS 生成的连续 zlib 资源分支及 v2 重定位表。
- 文件偏移随构建变化。即使系统版本相同，整盘 SHA-256 不一致也会拒绝运行。镜像变化后，用新目录重新生成索引和 APK。
- [Android 端](../apk/com.hakios.vm/app/src/main/java/com/hakios/vm/UserspaceCache.kt)检查分块表、长度和每个原始文件的 SHA-256，在临时副本内将线程指针读取适配到运行时的 x18，并按零偏移解析 v2 指针链。原始 APFS 文件保持只读。
- [运行时补丁](../tools/userspace/ios16.patch)选择 arm64 缓存和 dyld v0 动态配置，读取动态链接器的 `__all_image_info` 段信息，支持当前任务通过 `TASK_DYLD_INFO` 查询和 `proc_info` 更新它。缺少 IOKit 注册表时，补丁提供 UIKit 初始化所需的 `IOSurfaceRoot` 服务条目。此条目不提供 GPU 加速。运行时尚未完整模拟 iOS 16.5 的设备身份与所有系统调用。
- 已在没有 `/dev/kvm` 的 API 35 ARM64 Android 模拟器、4 KiB 宿主页上验证。尚未覆盖 Android 真机、16 KiB 宿主页或其他 iOS 版本。仅使用自己信任的镜像，用户空间进程与应用使用同一 Android UID。

## 源码和许可

ikernel 基于 iDroid 提交 `b0ccb2d2b7c7880657cec43f5c7a2874ae032ad5`，版权归 iDroid 作者，适用 [GPL-3.0-or-later](../tools/userspace/LICENSE.iDroid)。本地补丁采用相同许可。生成的 APK 在 `assets/userspace` 中保留许可证、补丁和源码版本。仓库未提交编译后的 ikernel 或 iOS 镜像。此流程用于本地实验，对外分发前还需核对完整对应源码和第三方组件的分发条件。
