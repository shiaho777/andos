# 在 Android 上运行 iOS 用户空间自检

这个实验在 ARM64 Android 上直接运行动态链接的 iOS 16.5 Mach-O 程序。它使用 HakiOS 的系统镜像和独立的 [iDroid ikernel](https://github.com/tiann/iDroid/tree/b0ccb2d2b7c7880657cec43f5c7a2874ae032ad5/kernel) 进程，不启动 QEMU、TCG、KVM 或 XNU。默认构建不含这个后端。

当前入口运行两个随 APK 构建的程序。第一个是 [C 自检程序](../tools/userspace/probe.c)，第二个是使用 Objective-C、Foundation 和 UIKit 的 [Atlas 应用](../tools/userspace/Atlas.m)。它们在同一个临时系统目录中分别启动。

1. iOS 的 dyld 加载程序，进程枚举到共享缓存里的 `/usr/lib/libSystem.B.dylib`。
2. 程序分配内存，用 BSD 文件接口写入、读回、比对并删除一次性的随机字符串。
3. 主线程分配 Mach 接收权，pthread 工作线程发送带有指定消息号和内容的消息。主线程核对消息、回收线程、释放接收权。
4. Android 核对第一个进程的退出码、三项输出和本次随机字符串，随后启动 Atlas。

这个入口尚不运行 SpringBoard 或自行导入的 IPA。现有的安装和打开应用功能仍使用 XNU 虚拟机。通过自检只能确认这组系统接口在当前设备上可用。

## Atlas 的验证范围

构建工具为 Atlas 生成二进制 `Info.plist`，将主程序与[中文路线数据](../tools/userspace/route.json)一起签名，打包为 `assets/userspace/Atlas.ipa`。运行时复用应用包导入校验，另行核对包标识和构建记录中的 SHA-256，只将 `Payload` 下的应用目录解压到本次自检的临时根目录。自检不读写手机上的 IPA 库。

Atlas 从 `NSBundle.mainBundle` 读取标识和资源，使用 `NSJSONSerialization` 解析路线，通过 Objective-C 运行时查找路线类，并在 `NSOperationQueue` 上合计距离。它用 Foundation 原子写入 JSON 报告，再读回比对。Android 核对程序退出码、各阶段输出和报告中的应用标识、随机请求值、中文站点顺序与总距离。界面应显示「江湾 → 竹林 → 山顶 · 4150 米」。

[Atlas 界面](../tools/userspace/AtlasView.m)在 iOS 进程里创建 336 × 392 点的 UIView，用 Core Graphics 绘制地图，UILabel 显示中文站点，UIButton 切换徒步状态。每次点按后，Atlas 用 CALayer 离屏绘制一张 672 × 784 像素的 PNG，原子写入临时目录。Android 校验格式和尺寸，读取后删除文件，按比例显示画面，并通过标准输入把点按位置送回同一进程。UIKit 用 `hitTest:withEvent:` 找到控件，再触发 `UIControlEventTouchUpInside`。这一流程只处理单击，尚未实现 `UIApplicationMain`、系统窗口合成或完整的触摸事件分发。

自检先检查首帧标题和按钮，再依次点按地图、开始徒步、结束徒步。地图点按后画面应保持不变，开始后按钮变为橙色且右上角文字改变，结束后应逐像素恢复首帧。四帧都通过校验后，手动入口才显示卡片。

## 本机构建

使用 macOS、Xcode、项目的 iPhoneOS 16.5 SDK、Android SDK 中的 NDK 28.2.13676358 和 CMake 3.22.1。APK 本身还需要项目 Gradle 配置中的 NDK。用自己有权使用的文件[生成系统镜像](android-install.md#准备文件)。在仓库根目录执行以下命令，输出目录应尚不存在。

```sh
python3 tools/userspace/build.py userland/system.apfs out/userspace/runtime
cd apk/com.hakios.vm
./gradlew -PhakiosUserspaceRuntime="$PWD/../../out/userspace/runtime" :app:assembleDebug :app:assembleDebugAndroidTest
```

[构建工具](../tools/userspace/build.py)会下载并校验固定版本源码。离线构建可在第一条命令中加入 `--archive /path/to/iDroid.tar.gz`，也可用 `--ndk`、`--cmake`、`--sdk` 指定工具目录。旧版运行时目录缺少 UIKit 字体索引或新版 `Atlas.ipa`，升级时请在新目录生成运行时，并相应调整 Gradle 参数。只传用户空间运行时参数时，APK 不含 QEMU。可以与现有的 `hakiosQemuRuntime` 参数一起使用。

## 在手机上验证

安装 `app/build/outputs/apk/debug/app-debug.apk`。从文件选择器导入**构建时使用的同一份** `system.apfs`，再点「无 KVM 自检 · 运行 Atlas（实验）」。手机需在已安装系统镜像之外留出约 2.7 GiB 临时空间。无需 root。在卡片上点「开始徒步」和「结束徒步」切换状态，点「返回 HakiOS」查看自检结果。切到后台或连续 120 秒没有点按时，卡片也会关闭。要重复自动验证，可在同一个 Android 项目目录执行以下命令。

```sh
adb install -r -t app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
adb shell am instrument -w -r -e userspace true com.hakios.vm.test/com.hakios.vm.LayerReplayTest
adb logcat -d -s HakiOSUserspace
```

自动测试完成四帧校验后直接退出，不等待手动点按。要求 `INSTRUMENTATION_CODE: -1` 且临时工作目录已删除。测试读取已安装的 APFS 文件，在应用私有临时目录创建独立根目录，全程不挂载或修改 XNU 虚拟机的数据盘。每帧最多等待 15 秒，关闭输入后最多等待 30 秒让进程退出，镜像校验和解压时间另计。如果系统在运行中强行结束应用，下次自检会先删除残留目录。

## 镜像和兼容性边界

- 构建时读取 iOS 16.5（20F66）的 dyld、ARM64 共享缓存和三份字体文件（SFUI、Helvetica、PingFang）。APK 仅携带文件索引、摘要和需要适配的指令位置，不携带 Apple 系统文件。当前索引要求 HakiOS 生成的连续 zlib 资源分支及 v2 重定位表。
- 文件偏移随构建变化。即使系统版本相同，整盘 SHA-256 不一致也会拒绝运行。镜像变化后，用新目录重新生成索引和 APK。
- [Android 端](../apk/com.hakios.vm/app/src/main/java/com/hakios/vm/UserspaceCache.kt)检查分块表、长度和每个原始文件的 SHA-256，在临时副本内将线程指针读取适配到运行时的 x18，并按零偏移解析 v2 指针链。原始 APFS 文件保持只读。
- [运行时补丁](../tools/userspace/ios16.patch)选择 arm64 缓存和 dyld v0 动态配置，读取动态链接器的 `__all_image_info` 段信息，支持当前任务通过 `TASK_DYLD_INFO` 查询和 `proc_info` 更新它。缺少 IOKit 注册表时，补丁提供 UIKit 初始化所需的 `IOSurfaceRoot` 服务条目。此条目不提供 GPU 加速。运行时尚未完整模拟 iOS 16.5 的设备身份与所有系统调用。
- 已在没有 `/dev/kvm` 的 API 35 ARM64 Android 模拟器、4 KiB 宿主页上验证。尚未覆盖 Android 真机、16 KiB 宿主页或其他 iOS 版本。仅使用自己信任的镜像，用户空间进程与应用使用同一 Android UID。

## 源码和许可

ikernel 基于 iDroid 提交 `b0ccb2d2b7c7880657cec43f5c7a2874ae032ad5`，版权归 iDroid 作者，适用 [GPL-3.0-or-later](../tools/userspace/LICENSE.iDroid)。本地补丁采用相同许可。生成的 APK 在 `assets/userspace` 中保留许可证、补丁和源码版本。仓库未提交编译后的 ikernel 或 iOS 镜像。此流程用于本地实验，对外分发前还需核对完整对应源码和第三方组件的分发条件。
