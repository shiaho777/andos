# Android 端的 Metal → Vulkan 启动与自检

要在 Android 本机运行 iOS 桌面，请先按下文构建包含 `springboard.bin` 的 APK，再按[用 Metal 启动 iOS](#用-metal-启动-ios)准备系统盘。此功能仍在实验中。

在带有 Metal 宿主的调试构建中打开「高级选项」，选择「Metal → Vulkan 宿主自检」。无需 KVM 或系统镜像。它会在应用私有目录启动独立的图形进程，执行计算和离屏绘制，读回结果并退出。自检不会改动 iOS 镜像、用户数据盘或启动时的渲染选择。

带有客体测试镜像的构建还提供「iOS Metal 计算与显示自检」。该入口使用导入的 iOS 16.5 系统盘，在 Android 本机启动 QEMU 和 XNU，运行真实的 Metal 测试程序。它只读挂载系统盘，不接入用户数据盘。自检优先使用 KVM，不可用时使用 TCG。正常启动 iOS 的要求保持原样。

## 在 Apple Silicon 上构建

使用安装了 Metal Toolchain 的 Xcode、Android SDK、NDK、Rustup、Git 和 Python 3。已测试 Xcode 26.3、NDK 28.2.13676358、Rust 1.99.0。以下命令从仓库根目录运行。

```sh
rustup toolchain install 1.99.0 --profile minimal --target aarch64-linux-android
runtime="$PWD/apk/com.hakios.vm/app/build/metal-runtime"
python3 -B tools/reims/build_host.py \
  --ndk "$HOME/Library/Android/sdk/ndk/28.2.13676358" \
  --out "$runtime"
cd apk/com.hakios.vm
./gradlew -PhakiosMetalRuntime="$runtime" :app:assembleDebug :app:assembleDebugAndroidTest
```

输出目录需要是新目录。只做宿主实验时可以省略 QEMU。需要同时运行虚拟机时按原构建配置传入 `-PhakiosQemuRuntime` 和客体相关选项。省略 `-PhakiosMetalRuntime` 即恢复默认构建。

[构建工具](../tools/reims/build_host.py)校验源包摘要，在临时目录里按顺序应用 [iDroid 的补丁](https://github.com/tiann/iDroid/tree/b0ccb2d2b7c7880657cec43f5c7a2874ae032ad5/gpu/patches)，从锁定的 Cargo 依赖编译共享库和编译助手，检查 ELF 的 16 KiB 页对齐。可用 `--archives 目录` 指定本地源包 [iDroid.tar.gz](https://codeload.github.com/tiann/iDroid/tar.gz/b0ccb2d2b7c7880657cec43f5c7a2874ae032ad5)、[reims-vgpu.tar.gz](https://codeload.github.com/steelbrain/reims-vgpu/tar.gz/abc5591f05303feed659d4236edfdef15c03aec7) 和 [metal2vulkan.tar.gz](https://codeload.github.com/steelbrain/metal2vulkan/tar.gz/88dec0fc4b5921f9caf891d4cd4775571c7bed53)。首次构建仍需获取 Rust 依赖。

包内 `assets/reims/build.json` 记录来源、版本和各生成文件的摘要。上游项目的许可文本位于 `assets/reims/licenses/`。该构建供本地开发验证使用，对外分发前需另行核对所有依赖及源码交付要求。

## 构建 Android 本机的客体自检

需要带有当前 [XNU 客户端](../xnu/files/iokit/Kernel/MiniReims.h)的内核、一个包含 `assets/qemu/ios.bin` 的本地 HakiOS APK，以及按原有方式准备的 Android QEMU 运行时。构建脚本从已有 APK 提取 init 和最小环境，为测试单独编译启动程序、客体驱动和探针，打包 `assets/reims/guest.bin`。脚本不会将 iOS 系统盘打入包内。指定实际的运行时目录和源 APK 路径，从仓库根目录执行。

```sh
kernel="$PWD/xnu-src/xnu-8796.121.2/BUILD/obj/DEVELOPMENT_ARM64_BCM2837/mach.development.bcm2837"
source_apk="$PWD/apk/com.hakios.vm/app/build/outputs/apk/p2-01/hakios-metal-host-debug.apk"
runtime="$(mktemp -d)/metal"
python3 -B tools/reims/build_host.py \
  --ndk "$HOME/Library/Android/sdk/ndk/28.2.13676358" --out "$runtime" \
  --guest-kernel "$kernel" --guest-apk "$source_apk"
cd apk/com.hakios.vm
./gradlew -PhakiosMetalRuntime="$runtime" -PhakiosQemuRuntime="$QEMU_RUNTIME" \
  -PhakiosQemuKernel="$kernel" :app:assembleDebug :app:assembleDebugAndroidTest :app:testDebugUnitTest
```

需同时更新使用 HakiOS 控制区协议版本 4 的 XNU 内核、客体驱动和 Metal 控制程序。需用本仓库新版 EFI 加载器，它识别 `opt/hakios/reims`。如常规 iOS 启动需要 GLES，沿用原有的 `-PhakiosGuestGpuRegistry` 参数。省略两个 `--guest-*` 参数将只构建宿主自检。

要在 Android 本机启动 SpringBoard，或运行 [HVF 联合测试](reims-vgpu.md#用-android-vulkan-绘制-springboard)，还需添加 `--springboard-root "$PWD/userland/root"`，生成单独的 `assets/reims/springboard.bin`。

### 共享内存和完成通知

[Android 宿主适配](../tools/reims/android-region.patch)在本机测试时用应用私有目录下的稀疏文件承载 GPU 区域。只做宿主自检或使用 [HVF 联合测试](reims-vgpu.md)时，继续使用原有内存文件。[控制程序](../tools/reims/vm_bridge.hpp)通过同 UID 的本地套接字取得宿主文件描述符，比对文件系统设备号、inode、所有者及权限。每个活跃会话单独连接宿主并核对共享文件身份。附属连接在独立线程等待该会话的完成通知，更新对应的唤醒计数。进程退出时，控制程序等待宿主关闭上下文和通知线程结束，清零唤醒计数后才确认关闭。Android 与客体直接读写同一组数据页，运行阶段无需 ADB 转发。

[QEMU 启动器](../apk/com.hakios.vm/app/src/main/java/com/hakios/vm/QemuLauncher.kt)让虚拟机暂停启动，先用 QMP 核对两个内存设备的地址和大小，再删除共享文件的目录项并恢复运行。数据区跳过宿主保留的前 4 MiB，客体任务只映射授权的块。检测失败或超时会结束本次测试，清理子进程和临时目录。

| 区域 | 客体物理起点 | 大小 |
| --- | --- | --- |
| 控制消息 | `0x2f0000000` | 2 MiB |
| GPU 数据 | `0x300400000` | 宿主报告的区域大小减 4 MiB |

客体自检通过 [iOS 默认设备发现流程](reims-vgpu.md#ios-如何发现默认设备)加载 Metal 驱动。它要求两次调用 `MTLCreateSystemDefaultDevice()` 返回同一设备，并核对加速器注册表 ID。每次自检有三个 Metal 客户端。父进程保留已提交命令的队列和缓冲区，两个子进程依次运行，第一个直接退出，第二个正常退出。自检核对各自的队列创建、唤醒和关闭日志，确认第二个子进程复用第一个子进程的槽位，且父进程仍能继续使用原队列。三个进程还会传递同一个 [Metal 共享事件](reims-vgpu.md#跨进程-metal-共享事件)。创建者退出后，另两个进程必须读到值 7，父进程还要收到 GPU 把值推进到 19 的通知。详见[会话管理和容量测试](reims-vgpu.md#实验中的内存与同步)。

三个进程还会读写[同一张 IOSurface 纹理](reims-vgpu.md#跨进程-iosurface-纹理)。客体在两个子进程退出后分别检查图像、版本号和行尾填充，父进程复用旧纹理回读最新画面。Android 按顺序核对初始图案、两次写回和 GPU 回读记录。IOSurface 在客体内使用像素复制，GPU 数据区的共享映射仍保持原样。

### 验证显示输出

自检将两张 IOSurface 提交给 [iOS 显示驱动](reims-vgpu.md#双图层显示)，先显示底图，再叠加第二个图层。QEMU 和常规启动一样，把客体内存开头的 128 MiB 映射到应用私有的临时文件，启动前删除文件名。Android 从加载器报告的地址映射帧缓冲，用现有的 [SharedScanout](../apk/com.hakios.vm/app/src/main/java/com/hakios/vm/SharedScanout.kt) 读取画面。

[显示校验](../apk/com.hakios.vm/app/src/main/java/com/hakios/vm/MetalPanel.kt)要求两次提交均已完成，复制前后帧序号都为 4，并检查最终画面全部 563 × 1218 个像素。通过后，应用显示刚刚校验过的位图。背景左绿右红，中央矩形左红右绿。日志包含 `Verified Metal panel 563x1218 with two layers`。

API 35 ARM64 模拟器启用硬件 Vulkan、TCG 执行客体时，已验证连续启动、异步通知、缓冲区填充、计算、绘制和双图层显示。尚未在提供 KVM 的 Android 真机上验证。

## 用 Metal 启动 iOS

使用上面的 `--springboard-root` 构建选项。在单独的工作目录按项目说明运行 `make fetch` 和 `SHARE=1 make images`，保留原有系统盘和用户数据。导入更新后的 `userland/system.apfs`，在提供 KVM 的设备上打开「高级选项」，点「使用 Metal 启动 iOS（实验）」。普通启动的自动选择和手动软件渲染保持原样。

系统盘应包含 iOS 16.5 20F66 的 QuartzCore、MPSImage 和 SiriUICore 三个框架的 `default.metallib`。前两个库用于启动渲染器，SpringBoard 初始化 Siri 界面时还会加载第三个库。旧盘仅缺 SiriUICore 时仍能进入桌面，但会有 6 次管线创建失败。旧盘可继续普通启动。系统盘内容变化会改变 SHA-256，新镜像使用独立的用户数据盘。同一系统镜像的普通启动与 Metal 启动共用数据盘。

QEMU 与 Android Vulkan 宿主在同一台设备上运行。加载器从 `opt/hakios/reims` 获取启动开关。Metal 控制区和数据区与只读系统盘映射可同时使用，系统盘映射失败时重试 VirtIO 块设备。Android 从共享帧缓冲读取 iOS 合成的结果，沿用现有的输入、网络、暂停和保存流程。启动器只有在确认原生 Metal 启动参数、加速渲染器、GPU 完成通知、SpringBoard 启动和首帧输出后才报告就绪。

### 在调试构建中验证桌面

安装下节的两个调试 APK，导入新版系统盘后执行。测试启动完整的 iOS 服务，连接临时数据盘，结束时删除该盘。设备不提供 KVM 时，只有测试入口可使用 TCG，首次启动可能需要数分钟。脚本等待多个显示更新和足够的彩色像素，截图后请求保存，检查 iOS 的保存应答。测试还会读取完整宿主日志，缺少启动记录或出现 `pipeline refused:` 都会使测试失败。图标和小组件内容需结合截图人工判断。

```sh
adb shell am instrument -w -r -e metal springboard com.hakios.vm.test/com.hakios.vm.LayerReplayTest
adb exec-out run-as com.hakios.vm cat cache/springboard.png > springboard.png
adb logcat -d -s HakiOS:I HakiOSMetal:I
```

在 Apple M4 Pro 上使用 API 35 ARM64 Android 模拟器和硬件 Vulkan 实测，Android 内的 QEMU 以两个 TCG 虚拟 CPU 启动 iOS 16.5，无需 ADB 转发图形命令。加入 SiriUICore 着色器库的这次测试中，SpringBoard 约 306 秒后报告启动完成。Android 收到 21 帧 563 × 1218 的画面，截图中可见桌面图标和底栏。临时数据盘保存了 11,079 个条目，客体返回 `apk-state: saved`。测试没有重新挂载该盘验证恢复。

使用同一调试构建对照两份系统盘，旧盘中 SiriUICore 的六个管线描述符都缺少顶点和片段函数。加入 `System/Library/PrivateFrameworks/SiriUICore.framework/default.metallib` 后，宿主接受了这些请求。[宿主日志补丁](../tools/reims/pipeline-label.patch)会在没有片段函数名时依次尝试管线标签和顶点函数名，便于定位类似问题。

本次没有管线被拒绝，天气和日历小组件仍显示为白块。系统盘上有两个小组件扩展和 `chronod` 程序，启动镜像缺少 `com.apple.chronod` 的服务配置，launchd 多次报告找不到该任务。客体还报告了 `IOSurfaceSharedEventAddEventListener failed`。这两项与小组件的关系仍待验证。模拟器未提供 KVM，真机启动、交互和性能仍待验证。

## 验证

在选定设备上安装同一构建的主 APK 和测试 APK，然后运行以下命令。

```sh
adb install -r -t app/build/outputs/apk/debug/app-debug.apk
adb install -r -t app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
adb shell am instrument -w -r -e metal true com.hakios.vm.test/com.hakios.vm.LayerReplayTest
adb logcat -d -s HakiOSMetal:I
```

安装本机客体测试构建并导入 iOS 系统盘后，可以在高级选项中启动客体自检。下面的命令会连续启动两次，检查启动参数、默认设备、队列创建和唤醒，以及 iOS 程序报告的计算结果、像素和保护值。日志会记录本次使用的 CPU 加速方式。

```sh
adb shell am instrument -w -r -e metal guest com.hakios.vm.test/com.hakios.vm.LayerReplayTest
adb logcat -d -s HakiOSMetal:I
```

独立宿主测试也启动两个独立会话，每次使用新的缓存目录。[自检程序](../tools/reims/host_check.cpp)检查宿主 UID、协议版本、共享区域大小和映射范围，创建上下文、提交队列和完成队列。它加载由 Xcode 针对 iOS 16.5 编译的 [Metal 着色器](../tools/reims/check.metal)，收到对应的命令完成事件后检查以下内容。

| 检查 | 期望 |
| --- | --- |
| 缓冲区填充和计算 | 32 组、每组 32 个线程，1,024 个无符号整数与 CPU 参考逐项一致 |
| 离屏绘制和纹理复制 | 全屏三角形覆盖 64 × 16 的 RGBA8 纹理，每行左 32 个像素为红色，右 32 个为绿色 |
| 写入范围 | 共享块末尾的 2,048 个 32 位值保持 `0x5a5a5a5a` |

判定通过需要两次回读均匹配并返回 `INSTRUMENTATION_CODE: -1`。大型计算着色器可能由独立助手编译，本测试的小型着色器没有覆盖该路径。后端可能报告 SIMD 访问顺序、非正规浮点数和颜色转换精度差异。这里只验证上述整数和纯色样本。

在已知达不到运行要求的设备上，改用以下负向测试。它要求宿主明确报告 Vulkan 能力不足，随后验证软件渲染像素。进程崩溃、文件缺失、超时均会使负向测试失败。

```sh
adb shell am instrument -w -r -e metal unsupported com.hakios.vm.test/com.hakios.vm.LayerReplayTest
```

在 API 35 ARM64 模拟器上，Apple M4 Pro 宿主通过了计算及绘制测试。宿主和客体自检都能连续运行两次，但退出时宿主仍报告 `quiesced (not clean)`。SwiftShader 也报告 Vulkan 1.3，但缺少 `shaderInt64` 等特性，且最大计算工作组调用数为 256，运行时拒绝创建该设备。实机仍需分别验证驱动兼容性和性能。
