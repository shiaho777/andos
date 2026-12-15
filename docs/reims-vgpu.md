# reims-vgpu 接入实验

**建议复用 reims 的用户态 Metal 驱动，单独实现 HakiOS 的 XNU 客户端和虚拟机传输层。** 在 HakiOS 的 iOS 16.5 上，驱动可以通过 `NSBundle` 显式加载。系统能找到 `IOAcceleratorES`，但它没有发布 Metal 插件名，也不接受 IOGPU 和 RGFX 客户端。当前应用仍然拿不到 Metal 设备。

## 如何复现

在 Apple Silicon Mac 上使用 Xcode、Git、Python 3、项目的 iOS 16.5 SDK 和 Android NDK。实测环境为 Xcode 26.3、iPhoneOS 26.2 SDK 和 NDK 28.2.13676358。准备好含 `assets/qemu/ios.bin` 的 HakiOS APK 和本地 `userland/system.apfs`。在项目根目录运行以下命令，按实际位置调整 APK 路径。

```sh
work=$(mktemp -d)
python3 -B tools/reims/probe.py \
  --apk apk/com.hakios.vm/app/build/outputs/apk/p1-03/hakios-installer-debug.apk \
  --system-disk userland/system.apfs \
  --ndk "$HOME/Library/Android/sdk/ndk/28.2.13676358" \
  --out "$work/result"
```

[探测工具](../tools/reims/probe.py) 默认下载两个固定版本的源码包，核对 SHA-256 后在临时目录中应用 iDroid 的 Android 适配。离线运行可加 `--archives 目录`，其中放入相同的 [iDroid.tar.gz](https://codeload.github.com/tiann/iDroid/tar.gz/b0ccb2d2b7c7880657cec43f5c7a2874ae032ad5) 和 [reims-vgpu.tar.gz](https://codeload.github.com/steelbrain/reims-vgpu/tar.gz/abc5591f05303feed659d4236edfdef15c03aec7)。如果项目 SDK 放在其他位置，可指定 `--sdk16 路径`。

工具从 APK 取出内核和启动文件，在临时启动盘中加入驱动、[测试程序](../tools/reims/probe.m)和只运行该程序的启动脚本。它调用项目的 [Hypervisor.framework 启动器](../tools/hvf-boot/xnu_boot.c)，只读挂载系统盘，测试完成后退出。不写回 APK、不启动 SpringBoard、不连接 Android 的用户数据盘。输出目录必须是新目录，保留串口日志 `guest.log` 及宿主目标文件 `gpu-host.o`。

## 测到了什么

两次完整测试分别使用本地归档和在线下载的源码，得到了相同的结果。测试内核的 SHA-256 为 `42fdfebc7fbe07707c0eca35790c4b234b69e90426f38c0cba74867c5fb3d1f0`，系统盘为 `f81c1d9c1c8a944432bf2a4fcb08224df3f165c1853d525e867a4cd0b107d883`。

```text
reims: begin
reims: class=RgfxMetalDevice parent=IOGPUMetalDevice
reims: plugin=absent IOGPU=0xe00002c7
reims: RGFX=0xe00002c7
reims: default=nil
reims: probe finished
```

| 验证项 | 结论 |
| --- | --- |
| 客体编译与链接 | 75 个 C++ 和 Objective-C++ 编译单元通过，用新 SDK 的头文件编译，按项目 16.5 SDK 严格链接 arm64。 |
| 客体加载 | 驱动放在临时盘的 `/redwood/lib/reims-graphics.bundle`。确认主类继承 `IOGPUMetalDevice` 和 `_MTLDevice`，并检查驱动及父类有 `initWithAcceleratorPort:` 方法。尚未成功初始化设备。 |
| 服务与客户端 | `IOAcceleratorES` 的 `MetalPluginName` 缺失。对类型 1 和 `RGFX` 调用 `IOServiceOpen` 均返回 `kIOReturnUnsupported`。 |
| Android 宿主 | NDK 以 API 33 为目标成功编译 iDroid 的 `gpu-host.cpp`，得到 AArch64 ELF 目标文件。未链接或运行 Rust 后端、编译助手，也未测试 Android Vulkan 绘制。 |

退出码 0 表示驱动加载及诊断完成。是否能使用 Metal 要另看 `default` 和客户端返回值。后续内核接受 RGFX 时，探针还会查询功能字及选择器版本。

## 为什么不能直接装入 APK

1. **系统版本与 CPU 架构。** [iDroid 的构建脚本](https://github.com/tiann/iDroid/blob/b0ccb2d2b7c7880657cec43f5c7a2874ae032ad5/scripts/build-gpu.sh#L58-L114) 默认使用 arm64e 和 iOS 27.0。实验改用 arm64 和 16.5，并调整插件的最低版本和平台。16.5 缺少 `MTLTensorDomain` 与 `MTLLogStateErrorDomain`。这两处只用于已明确拒绝的接口，[兼容头](../tools/reims/domains.h)为其提供本地错误域字符串。新 GPU 的特性声明仍需按 iPhone X 和实际后端逐项核对。
2. **内核接口。** [HakiOS 的显示驱动](../xnu/files/iokit/Kernel/MiniIOMobileFramebuffer.cpp) 在 `publishAccelerator` 中发布名为 `sgx` 的空服务。[reims 的初始化路径](https://github.com/steelbrain/reims-vgpu/blob/abc5591f05303feed659d4236edfdef15c03aec7/guest/bundle/src/RgfxMetalDevice.mm) 先调用 IOGPU 父类，再打开 RGFX。需要同时处理基础配置、设备信息、功能协商、上下文及队列。只设置插件名会让系统尝试初始化一个尚不可用的设备。
3. **地址空间。** [iDroid 的协议](https://github.com/tiann/iDroid/blob/b0ccb2d2b7c7880657cec43f5c7a2874ae032ad5/kernel/gpu_link.h) 在 Android 进程之间传递 Unix 套接字消息和文件描述符。完整虚拟机中的 XNU 无法直接使用这些宿主描述符。需要在宿主侧持有它们，在客体侧只暴露已授权的共享页和偏移量。[HakiOS 的 GLES 环形队列](../xnuloader/bootstub/hkgpu.h) 有 6 个槽，共 960 KiB。[现有解码器](../apk/com.hakios.vm/app/src/main/cpp/guest_gpu.c) 不识别 RGFX 命令。iDroid 自带的 Adreno 840 记录中，协议版本为 3，共享区域为 1 GiB。这是样本的地址窗口，不能据此推定所有设备都要预分配 1 GiB 物理内存。
4. **显示和同步。** [iDroid 的宿主](https://github.com/tiann/iDroid/blob/b0ccb2d2b7c7880657cec43f5c7a2874ae032ad5/gpu/host/gpu-host.cpp) 还管理 IOSurface、共享事件和显示缓冲区。现有 GLES 自检无法验证 Vulkan 的扩展、特性、队列和内存要求。应以 [iDroid 锁定的源码和补丁](https://github.com/tiann/iDroid/blob/b0ccb2d2b7c7880657cec43f5c7a2874ae032ad5/gpu/sources.lock) 构建并实际创建设备，记录拒绝原因。未通过时保留现有 GLES 和软件渲染路径。

## 后续接入的验收顺序

1. 独立运行 Android 宿主，验证真实 Vulkan 设备、命令提交、编译助手和回读。设备记录只用于测试握手。
2. 在隔离测试启动中实现 IOGPU 和 [RGFX 客户端协议](https://github.com/steelbrain/reims-vgpu/blob/abc5591f05303feed659d4236edfdef15c03aec7/guest/kext/src/RgfxUserClientABI.hpp)。校验选择器版本、页对齐、偏移范围、对象归属，处理断线、进程退出和等待超时。握手成功后才发布插件信息，并在系统扩展目录提供对应驱动。
3. 在客体中让 `MTLCreateSystemDefaultDevice()` 返回真实设备。先验证计算结果及离屏渲染像素，再测试跨进程纹理、共享事件、IOSurface 和显示。覆盖后台恢复及宿主退出，最后按[现有基准](android-benchmarks.md)比较帧时间、内存和触摸延迟。

本实验不向 APK 分发第三方驱动。集成时要分别核对 [HakiOS 的目录许可](../LICENSE)、[reims-vgpu 的许可](https://github.com/steelbrain/reims-vgpu/blob/abc5591f05303feed659d4236edfdef15c03aec7/LICENSE) 和 [iDroid 的 GPU 实现](https://github.com/tiann/iDroid/blob/b0ccb2d2b7c7880657cec43f5c7a2874ae032ad5/gpu/README.md)，保留组件边界和相应的源码及构建说明。
