# Android 软件渲染

启动页显示本次启动将使用的渲染方式。点击「兼容性自检」可查看驱动名称、版本和失败阶段。

- 硬件 OpenGL ES 3 通过命令队列、着色器和像素回读测试时，默认使用 GPU。缺少可选的硬件缓冲导入能力时，仍可使用 EGL 输出。
- 检测到 SwiftShader、llvmpipe 等软件驱动，或 GPU 自检失败、GLES 版本不足、构建缺少 GPU 翻译组件时，应用自动选择软件渲染。
- 若自检通过但实际运行出现显示问题，可在启动页勾选「使用软件渲染」后重新启动。选择只影响下一次启动的显示路径，不会创建新的数据盘。运行中的会话需先保存并退出。

软件渲染的刷新率目标上限为 30 Hz，实际帧率取决于 CPU 负载。部分透明和模糊效果会有差异。APK 需要 ARM64 运行时和自行导入的 iOS 系统镜像。没有 KVM 且 QEMU 提供 TCG 时，点[「模拟启动 iOS · TCG」](android-install.md#无-kvm-时模拟启动-ios)，再选「软件启动」。

## 工作方式

QEMU 通过 `opt/hakios/software-rendering` 向随包的 EFI 引导程序传入 `1`。引导程序在内存中将 `gl=1` 和 `apk_gpu_events=1` 改为 `0`，保留共享显示、触摸、Wi-Fi 和磁盘配置。构建时请一并更新 `loader.efi`。旧版引导程序会忽略该选项。

iOS 的 CoreAnimation 直接用 CPU 绘制。XNU 把各图层合成至共享帧缓冲区，安卓端从行尾读取帧序号。只在序号为非零偶数、不同于上次显示且复制前后保持一致时才更新画面。两个位图交替使用，逐行忽略填充字节并将 BGRX 转为 RGBA。应用进入后台后停止读取。

## 验证

安装相同构建的调试 APK 与测试 APK 后运行以下命令。

```sh
adb shell am instrument -w -r -e launcher true com.hakios.vm.test/com.hakios.vm.LayerReplayTest
adb shell am instrument -w -r -e software true com.hakios.vm.test/com.hakios.vm.LayerReplayTest
```

第一项检查设备自检、模式选择和启动条件。第二项使用 563 × 1218 的共享内存测试帧，检查写入中的帧、颜色、行跨度、双缓冲复用、暂停与恢复，并从 Android 屏幕回读像素。随后用[连续帧测试](android-metal.md#验证-metal-显示刷新率)核对软件渲染的 30 帧上限和 Metal 的逐帧显示策略。

在支持 KVM 的设备上分别启动两种模式，检查会话面板中的渲染方式、锁屏和触摸响应。使用软件渲染时，客户机串口应出现 `CoreAnimation keeps its software renderer`。保存退出后切换模式，确认用户数据仍可读取。
