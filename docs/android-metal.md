# Android 端的 Metal → Vulkan 启动与自检

要在 Android 本机运行 iOS 桌面，请先按下文构建包含 `springboard.bin` 的 APK，再按[用 Metal 启动 iOS](#用-metal-启动-ios)准备系统盘。此功能仍在实验中。

在带有 Metal 宿主的调试构建中打开「高级选项」，选择「Metal → Vulkan 宿主自检」。无需 KVM 或系统镜像。它会在应用私有目录启动独立的图形进程，执行计算和离屏绘制，读回结果并退出。自检不会改动 iOS 镜像、用户数据盘或启动时的渲染选择。

带有客体测试镜像的构建还提供「iOS Metal 计算与显示自检」。该入口使用导入的 iOS 16.5 系统盘，在 Android 本机启动 QEMU 和 XNU，运行真实的 Metal 测试程序。它只读挂载系统盘，不接入用户数据盘。自检优先使用 KVM，不可用时使用 TCG。正常启动 iOS 的要求保持原样。

## 复用着色器和 Vulkan 管线缓存

[MetalHost](../apk/com.hakios.vm/app/src/main/java/com/hakios/vm/MetalHost.kt) 只给图形宿主设置 `HAKIOS_REIMS_CACHE`，指向应用私有的 `code_cache/hakios-metal-v9`。自检和常规启动共用该目录。套接字、GPU 共享文件、日志及临时文件仍在每次运行单独创建的工作目录中，退出后清理。持久目录不可用时，图形宿主仍可使用临时目录。清除应用缓存后，首次启动需要重新编译。

[Android 后端](../tools/reims/android-shader-cache.patch)为翻译结果和渲染描述符记录设置了 256 MiB 的两代缓存。运行时按着色器内容、特化参数、设备配置和翻译器版本查找记录。修改翻译语义且上游版本号未变时，需一并更新 `hakios-metal-v9` 的目录版本。[Vulkan 管线缓存](../tools/reims/android-pipeline-cache.patch)另保留至多两个驱动版本的数据文件，单份数据上限为 64 MiB。运行时按驱动返回的缓存头区分文件，校验失败时重新编译。这些阈值用于运行时回收，临时写入和待清理的文件可能额外占用空间。

在装好同一构建的主 APK 和测试 APK 后，可单独运行[缓存自检](../apk/com.hakios.vm/app/src/androidTest/java/com/hakios/vm/MetalCacheChecks.kt)。测试在隔离目录中连续执行冷启动、复用、缓存损坏后重建、再次复用和目录不可用五次绘制，同时核对计算结果、像素和会话清理。该测试不会改写常规启动的缓存。

```sh
adb shell am instrument -w -r -e metal cache com.hakios.vm.test/com.hakios.vm.LayerReplayTest
adb logcat -d -s HakiOSMetal:I | grep 'shader cache'
```

每次宿主正常退出后记录一行统计。以下为 API 35 ARM64 模拟器上同一自检首次与第二次运行的结果。

```text
shader cache translated=3 loaded=0 renderRecords=0 writtenBytes=25597
shader cache translated=0 loaded=3 renderRecords=1 writtenBytes=0
```

`translated` 是本次新翻译的模块数，`loaded` 是从缓存读取的模块数，`renderRecords` 是读取的渲染描述符记录数，`writtenBytes` 是写入缓存的字节数。同一进程内也会重复使用模块，判断跨进程复用时需对照两次启动和新翻译数量。个别管线仍可能需要首次编译，详见 [BGRA8 首次绘制](reims-vgpu.md#bgra8-首次绘制)。

## 大型计算着色器

当计算内核的入口权重超过 39,014 时，[翻译器](../tools/reims/kernel-expressions.patch)会在每个基本块内查找结果类型、操作和输入都相同的纯计算及图像尺寸等查询，复用先前结果，再移除无用指令。它不会合并内存读取、纹理取样或同步操作。优化后仍超过阈值的内核继续由独立进程在时间和内存限制内编译。翻译缓存的语义版本已更新为 2471。

在 Android 15 ARM64 模拟器上，用包含三次镜像采样的原始 `hakios_indirect` 内核复测，入口权重由 46,548 降到 34,806。优化前也曾通过独立编译器完成运行。优化后该内核可在图形宿主内编译，冷启动和重启均通过 152 张纹理的结果核对，重启时新翻译数为零。首次编译仍可能等待数十秒。入口权重衡量编译规模，不能据此推算帧率或编译耗时。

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

新版客体驱动会从系统盘读取 QuartzCore 和 RenderBox 的 `default.pipelinelib`。请保留两套库的 `pipelines.desc`、`functions` 和同级框架中的 `default.metallib`。用[管线库专项测试](reims-vgpu.md#验证-metal-管线库)核对描述符和回退行为。RenderBox 的[双平面颜色附件读取](reims-vgpu.md#renderbox-双平面颜色附件)需要同时更新 APK 内的 Vulkan 后端和客体驱动。系统盘已有这两个框架的完整管线库和着色器时，无需为此项更新重新生成系统盘。FitnessWidget 还会读取 ActivityRingsUI 的 `ARUIPrecompiledPipeline.pipelinelib/pipelines.desc`。这个库直接引用框架自己的着色器。桌面测试会检查宿主日志中的 `rt-refused-metal`，以识别命令缓冲区已完成但部分绘制被拒绝的情况。

### 共享内存和完成通知

[Android 宿主适配](../tools/reims/android-region.patch)在本机测试时用应用私有目录下的稀疏文件承载 GPU 区域。只做宿主自检或使用 [HVF 联合测试](reims-vgpu.md)时，继续使用原有内存文件。[控制程序](../tools/reims/vm_bridge.hpp)通过同 UID 的本地套接字取得宿主文件描述符，比对文件系统设备号、inode、所有者及权限。每个活跃会话单独连接宿主并核对共享文件身份。附属连接在独立线程等待该会话的完成通知，更新对应的唤醒计数。进程退出时，控制程序等待宿主关闭上下文和通知线程结束，清零唤醒计数后才确认关闭。Android 与客体直接读写同一组数据页，运行阶段无需 ADB 转发。

[QEMU 启动器](../apk/com.hakios.vm/app/src/main/java/com/hakios/vm/QemuLauncher.kt)让虚拟机暂停启动，先用 QMP 核对两个内存设备的地址和大小，再删除共享文件的目录项并恢复运行。数据区跳过宿主保留的前 4 MiB，客体任务只映射授权的块。检测失败或超时会结束本次测试，清理子进程和临时目录。

| 区域 | 客体物理起点 | 大小 |
| --- | --- | --- |
| 控制消息 | `0x2f0000000` | 2 MiB |
| GPU 数据 | `0x300400000` | 宿主报告的区域大小减 4 MiB |

客体自检通过 [iOS 默认设备发现流程](reims-vgpu.md#ios-如何发现默认设备)加载 Metal 驱动。它要求两次调用 `MTLCreateSystemDefaultDevice()` 返回同一设备，并核对加速器注册表 ID。每次自检有三个 Metal 客户端。父进程保留已提交命令的队列和缓冲区，两个子进程依次运行，第一个直接退出，第二个正常退出。自检核对各自的队列创建、唤醒和关闭日志，确认第二个子进程复用第一个子进程的槽位，且父进程仍能继续使用原队列。三个进程还会传递同一个 [Metal 共享事件](reims-vgpu.md#跨进程-metal-共享事件)。创建者退出后，另两个进程必须读到值 7，父进程还要收到 GPU 把值推进到 19 的通知。随后用另一个事件执行[跨队列等待](reims-vgpu.md#跨队列等待)，先提交两个命令，再由另一条队列发出信号，核对 4,096 字节回读结果。更新 APK 时需重新生成包含这项测试的 `guest.bin`。详见[会话管理和容量测试](reims-vgpu.md#实验中的内存与同步)。

三个进程还会读写[同一张 IOSurface 纹理](reims-vgpu.md#跨进程-iosurface-纹理)。客体在两个子进程退出后分别检查图像、版本号和行尾填充，父进程复用旧纹理回读最新画面。Android 按顺序核对初始图案、两次写回和 GPU 回读记录。IOSurface 在客体内使用像素复制，GPU 数据区的共享映射仍保持原样。

提交叠加层绘制后，父进程会在等待命令完成前通过 [IOSurface 只读锁](reims-vgpu.md#cpu-等待-metal-写回)检查全部 1,024 个 BGRA 像素。日志应在两次图层交换之前出现一次 `reims: IOSurface CPU lock verified 1024 BGRA pixels before completion wait`。请同步重建内核、Metal 客体驱动、自检镜像和 APK。

跨队列等待期间，另一个只使用 CPU 的子进程会改写第二张 IOSurface。Android 依次核对等待、子进程退出、CPU 图案、队列恢复和[局部写回](reims-vgpu.md#等待期间的局部写回)。成功时日志包含 `reims: IOSurface partial blits, peer pixels and padding verified`。另两个子进程更新[四张双平面视频图像](reims-vgpu.md#nv12-和-p010-双平面写回)。自检还要验证亮度和色度分别作为渲染附件时不会覆盖另一平面，检查 CPU 局部更新，并用 GPU 回读全部八个平面。成功日志须包含 `reims: IOSurface NV12 and P010 luma, chroma and peer data verified across 8 planes`。

随后执行[双平面视频采样](reims-vgpu.md#双平面视频采样)，检查 8 位和 10 位的 4:2:0、4:2:2、4:4:4 纹理在 RGB、原始分量和 sRGB 三种视图中的直接读取、最近邻、双线性、混合过滤、各向异性、双三次采样和[四点读取](reims-vgpu.md#四点读取)。各向异性测试需要 Vulkan 设备支持 `samplerAnisotropy`，本次模拟器报告的上限为 16。[参数缓冲区测试](reims-vgpu.md#参数缓冲区中的双三次采样)还会比较同一纹理的两种绑定方式。对 [RGBA8 和 BGRA8 的 sRGB 纹理](reims-vgpu.md#rgba8-和-bgra8-的-srgb-双三次采样)，两种绑定方式还要分别与 CPU 在线性空间计算的结果比较。[间接四点读取](reims-vgpu.md#参数缓冲区中的四点读取)会逐项核对相邻四个像素的通道值和顺序。[条件选择测试](reims-vgpu.md#按像素选择参数缓冲区纹理)让相邻像素使用不同纹理，验证采样时的格式和四点读取结果。[分支测试](reims-vgpu.md#分支汇合后的纹理采样)在部分像素改用第三张纹理，汇合后继续采样。成功日志须依次包含以下六行。

```text
reims: 2048 RGBA8 and BGRA8 sRGB bicubic samples verified against linear-light reference
reims: 38912 argument buffer bicubic samples matched 152 direct textures
reims: 77824 argument buffer bicubic gathers matched 152 direct textures
reims: 58368 argument buffer bicubic selections matched 152 direct textures
reims: 77824 argument buffer texture branch results matched 152 direct textures
reims: 116736 mirrored bicubic gathers verified across 152 direct and indirect textures
reims: IOSurface 144 YCbCr, code and sRGB textures verified across 18432 reads, 18432 nearest, 36864 linear, 73728 mixed, 73728 anisotropic, 36864 bicubic samples and 73728 gathers
```

其中[镜像重复寻址](reims-vgpu.md#镜像重复寻址的四点读取)分别验证直接绑定和参数缓冲区的结果。如果报告 `mirror texture`，可按纹理序号、像素和分量定位。日志依次打印直接绑定读数、间接绑定读数和 CPU 参考值。

最后运行 [AVC 解码与 Metal 回读](reims-vgpu.md#avc-解码与-metal-回读)。Android 端须提供能向 AImageReader 输出可读 YUV 420 888 的 H.264 解码器。这项单路自检与[双路 VideoToolbox 测试](reims-vgpu.md#通过系统媒体服务解码)分开运行。宿主依次打开和关闭四个会话，分别解码 6、6、6、2 帧，每帧 25,344 字节。第一组使用微秒时间戳，后三组使用帧编号，由客体恢复 [Core Media 样本](reims-vgpu.md#core-media-样本)的原始时间。最后两组验证[进程内 VideoToolbox 会话](reims-vgpu.md#进程内-videotoolbox-会话)的回调与图像生命周期。请同步更新 APK、客体驱动、`video.metallib` 和 `guest.bin`。成功时客体依次输出以下三行。

```text
reims: IOSurface AVC verified 6 timestamps, 152064 NV12 bytes and 101376 Metal pixels
reims: IOSurface Core Media verified 6 AVCC samples, exact PTS, retained pixels and BT.709
reims: IOSurface VideoToolbox verified 6 retained frames, 2 synchronous handlers and suppressed output
```


### 排查宿主通信故障

如果虚拟机提前退出，先在启动界面查看失败原因，再执行 `adb logcat -d -s HakiOSMetal`。结束会话时，Android 会保留通信日志前 48 行及后续的错误行。搜索 `reims rpc failure=` 可定位失败的请求。

| 标记 | 含义 |
| --- | --- |
| `send_timeout`、`reply_timeout` | 发送请求或等待回复超时 |
| `closed` | 接收时连接已关闭 |
| `truncated` | 数据或附带的文件描述符被套接字截断 |
| `length` | 回复头不完整，或实际长度与声明长度不同 |
| `send`、`receive` | 其他收发错误，查看同一行的 `errno` |

同一行还会记录客户端编号、操作码、方法编号、请求耗时（`elapsed_ms`）和收发字节数。如果通信进程和宿主在同一轮退出时都出错，应用优先报告已检测到的通信错误。普通请求的发送与接收各有 25 秒超时，等待 GPU 完成通知的专用连接在绑定后允许一直等待。若只看到画面停顿，不能据此推断通信超时。

### 等待设备释放内存块

Android 本机的通信进程依次转交请求。若释放内存块的请求（`selector=0x102`）一直等待设备回复，后面的请求也无法处理。在一次 TCG 桌面保存测试中，该请求等了约 27 秒，随后通信进程报告 `reply_timeout`，退出时仍有两条活动连接。

现在，宿主先从客户端的分配记录中移除该块，再向设备请求释放。如果第一轮等待（通常为 200 毫秒）结束后尚未收到回报，宿主保留请求序号、偏移和长度，让通信进程继续转交请求。只有同一序号的成功回报才能触发清零和重新分配。设备拒绝释放或尚未回复期间，该块始终不在可分配列表里。这条路径只处理普通客户端的内存释放，IOSurface 共享块仍按原有规则管理。

可在完整的宿主日志中查找 `deferred release at` 和 `deferred release completed`。注入一秒回报延迟的测试确认了等待期间不能复用、收到成功回报后可以复用且内容已清零。另一次测试让存活的 GPU 缓冲区继续引用该块，设备拒绝释放，后续分配没有复用它。

### 进程退出时仍有命令等待

[跨进程自检](reims-vgpu.md#进程在等待共享事件时退出)让第一个子进程带着等待值 19 的命令退出，第二个子进程负责发出信号。通信程序可以关闭原会话，宿主继续保留 GPU 资源。APK 同时检查客体输出、会话记录和宿主日志。日志中应先有 `deferring close`，后有同一客户端和上下文的 `deferred close completed`。缺少成功回报或出现 `its close was answered` 时自检失败。

API 35 ARM64 模拟器在 TCG 下连续两次完成该测试。两次关闭都涉及两个队列和六个内存块。设备确认之前始终保留原上下文，若共享事件长期没有进展，这些资源会继续占用。宿主收到退出请求时，会[清理遗留的共享事件](#退出时清理遗留的共享事件)。

### 验证显示输出

自检将两张 IOSurface 提交给 [iOS 显示驱动](reims-vgpu.md#双图层显示)，先显示底图，再叠加第二个图层。QEMU 和常规启动一样，把客体内存开头的 128 MiB 映射到应用私有的临时文件，启动前删除文件名。Android 从加载器报告的地址映射帧缓冲，用现有的 [SharedScanout](../apk/com.hakios.vm/app/src/main/java/com/hakios/vm/SharedScanout.kt) 读取画面。

[显示校验](../apk/com.hakios.vm/app/src/main/java/com/hakios/vm/MetalPanel.kt)要求两次提交均已完成，复制前后帧序号都为 4，并检查最终画面全部 563 × 1218 个像素。通过后，应用显示刚刚校验过的位图。背景左绿右红。第二次提交只更新中央矩形，保留上一帧背景。矩形上下两段左红右绿，第二段露出背景，第三段叠加半透明蓝色。请同步重建 XNU、客体自检、着色器和 APK。日志包含 `Verified Metal panel 563x1218 with two layers`。

API 35 ARM64 模拟器启用硬件 Vulkan、TCG 执行客体时，已验证连续启动、异步通知、缓冲区填充、计算、绘制和双图层显示。尚未在提供 KVM 的 Android 真机上验证。

### 验证双平面视频图层

Metal 启动时，显示驱动可以直接合成双平面 YCbCr 图层。更新 XNU 内核，按[客体自检](#构建-android-本机的客体自检)的步骤给 `build_host.py` 增加 `--video-panel-test`，安装配套的调试 APK 和测试 APK。导入系统盘后运行以下命令。

```sh
adb shell am instrument -w -r -e metal video-panel com.hakios.vm.test/com.hakios.vm.LayerReplayTest
adb exec-out run-as com.hakios.vm cat cache/video-panel-0.png > video-panel-0.png
adb exec-out run-as com.hakios.vm cat cache/video-panel-1.png > video-panel-1.png
```

测试 APK 分别提供最近邻和双线性两种缩放配置。两份镜像使用与主 APK 的 `guest.bin` 相同的内核和内存盘。测试先核对源镜像摘要，再分别启动 iOS。每次运行都在[双图层显示](reims-vgpu.md#双图层显示)之后追加第三次交换，把四张 54 × 18 的 IOSurface 同时交给显示驱动。每张图的一个平面来自其他进程，另一个平面由 Metal 提交到 Vulkan 绘制。右半屏两张图从 (1, 1) 开始裁切至 52 × 16。

| 位置 | 像素格式 | 范围 | 颜色矩阵 | Metal 写入 |
| --- | --- | --- | --- | --- |
| 左上 | NV12 `420v` | 视频 | 默认 BT.601 | 色度 |
| 右上 | P010 `x420` | 视频 | BT.709 | 亮度 |
| 左下 | NV12 `420f` | 全范围 | BT.2020 | 亮度 |
| 右下 | P010 `xf20` | 全范围 | BT.601 | 色度 |

[Android 验证程序](../apk/com.hakios.vm/app/src/androidTest/java/com/hakios/vm/MetalVideoPanel.kt)要求复制前后显示序号均为 6，使用浮点参考公式生成预期颜色。每个像素必须不透明，RGB 各通道误差上限为 2。API 35 ARM64 模拟器上使用 TCG 和硬件 Vulkan，两次均通过 563 × 1218 个像素的校验，最大通道误差均为 1。普通自检仍然只提交两帧。该测试使用静态图案，尚未验证真机视频播放的帧率或功耗。

### 验证连续解码和透明图层

同一个 `--video-panel-test` 构建还会在测试 APK 中生成 `video-play.bin`，启动参数为 `hk_video_play=1`。安装配套 APK 并导入系统盘后运行以下命令。

```sh
adb shell am instrument -w -r -e metal playback com.hakios.vm.test/com.hakios.vm.LayerReplayTest
adb exec-out run-as com.hakios.vm cat cache/video-play.png > video-play.png
```

[客体自检](../tools/reims/probe.m)把六个 H.264 样本交给 Core Media 解码桥。每帧先通过 Metal 读取解码得到的 NV12 IOSurface，再把同一张表面提交给显示驱动，按 BT.709 最近邻放大到全屏。透明图层来自先前的 Metal 绘制，包含不透明、全透明和半透明区域。

| 显示序号 | 视频帧 | 提交内容 |
| --- | --- | --- |
| 6、8 | 0、1 | 更新视频，保留居中的图层 |
| 10 | 1 | 只把图层移动到底部 |
| 12 | 2 | 更新视频，保留底部图层 |
| 14 | 2 | 只清除图层 |
| 16 | 3 | 更新视频，保持无叠加 |
| 18、20 | 4、5 | 同时更新视频和顶部图层，再只更新视频 |

[Android 验证程序](../apk/com.hakios.vm/app/src/androidTest/java/com/hakios/vm/MetalPlayback.kt)按显示序号抓取八次画面，复制前后序号必须一致。程序根据编码前的色块、色度插值和预乘透明度独立计算期望值。API 35 ARM64 模拟器使用 TCG 时，八次合计 5,485,872 个像素均不透明，RGB 各通道最大误差为 1。每次提交后客体留出 500 毫秒供测试读取画面，结果仅验证合成正确性，未测量实时播放帧率。

Metal 桌面还支持[通过系统媒体服务读取 HEVC Main 视频](reims-vgpu.md#用-metal-读取-hevc-视频)。HEVC 和 H.264 共用两路解码名额。以下画中画测试使用两路 H.264，不要求设备支持 HEVC。

### 验证双视频画中画

使用同一组 `--video-panel-test` 构建产物。设备要能同时打开两个支持可读 YUV 输出的 AVC 解码器。测试 APK 中的 `video-dual-0.bin` 和 `video-dual-1.bin` 使用 `hk_video_dual=1`，分别选择最近邻和双线性缩放。以下命令会依次运行两种模式，并导出显示序号 8 的画面。

```sh
adb shell am instrument -w -r -e metal dual-playback com.hakios.vm.test/com.hakios.vm.LayerReplayTest
adb exec-out run-as com.hakios.vm cat cache/video-dual-0.png > video-dual-0.png
adb exec-out run-as com.hakios.vm cat cache/video-dual-1.png > video-dual-1.png
```

[客体测试](../tools/reims/dual_playback.h)通过同一条 Metal 连接同时打开两个 Android MediaCodec 解码器，分别向两张 NV12 IOSurface 输出 176 × 96 视频。底层使用 BT.601，首帧时间戳为 10 毫秒，间隔 40 毫秒。小窗使用 BT.709，首帧时间戳为 20 毫秒，间隔 50 毫秒。每帧都检查时间戳、两平面数据、行尾填充和 Metal 读取的全部像素，再把同一张表面交给显示驱动。

| 显示序号 | 底层帧 | 小窗帧 | 操作 |
| --- | --- | --- | --- |
| 6、8、10 | 0、0、1 | 0、1、1 | 居中显示，依次单独更新小窗、底层 |
| 12、14 | 1、2 | 1、1 | 将小窗移出左下边界一部分，再更新底层 |
| 16、18 | 2、3 | 2、2 | 小窗改为全屏，底层在完全遮挡时更新 |
| 20、22 | 3、3 | 2、无 | 将小窗移到右上角，再关闭第二路并清除小窗 |
| 24、26 | 4、5 | 无 | 第一路继续解码并显示 |

在 API 35 ARM64 模拟器的 TCG 和 Vulkan 环境中，两次运行共检查 22 次显示提交、15,086,148 个像素，RGB 各通道最大误差为 1。宿主检查两个实例交错输出及关闭的顺序。每次提交后保留 500 毫秒用于读取画面。该测试使用固定样本，未测量真机实时帧率、功耗或音视频同步。经 iOS 媒体服务的双路解码由[另一项测试](reims-vgpu.md#通过系统媒体服务解码)单独覆盖。

## 用 Metal 启动 iOS

使用上面的 `--springboard-root` 构建选项。在单独的工作目录按项目说明运行 `make fetch` 和 `SHARE=1 make images`，保留原有系统盘和用户数据。导入更新后的 `userland/system.apfs`，在提供 KVM 的设备上打开「高级选项」，点「使用 Metal 启动 iOS（实验）」。KVM 普通启动的自动选择和手动软件渲染保持原样。没有 KVM 且 QEMU 支持 TCG 时，在主页点[「模拟启动 iOS · TCG」](android-install.md#无-kvm-时模拟启动-ios)，再选「Metal 启动」。

系统盘应包含 iOS 16.5 20F66 的 QuartzCore、MPSImage、SiriUICore、RenderBox、ActivityRingsUI 和 VectorKit 六个框架的 `default.metallib`。若要验证活动圆环，需更新系统盘和客体驱动，保留 `System/Library/PrivateFrameworks/ActivityRingsUI.framework/default.metallib`（50,648 字节）。SpringBoard 初始化 Siri 界面时会加载 SiriUICore，小组件服务使用 RenderBox。缺少 RenderBox 时，服务会反复崩溃，因此新版 Metal 启动镜像会提前提示更新系统盘。旧盘可继续普通启动。系统盘内容变化会改变 SHA-256，新镜像使用独立的用户数据盘。同一系统镜像的普通启动与 Metal 启动共用数据盘。

MapKit 的地图快照服务还会读取 VectorKit 的 `metal_libraries/AlloyCommonLibrary.metallib`。旧盘遗漏了这两份 VectorKit 着色器时，宿主可能在 `newLibraryWithData:error:` 收到空数据，报 `Container(Truncated { need: 4, have: 0 })`。保留原盘，按[系统盘构建说明](reims-vgpu.md#用-android-vulkan-绘制-springboard)重新生成并导入镜像。仅更新 APK 无法补齐资源。可用[管线专项测试](reims-vgpu.md#vectorkit-地图快照着色器)核对库文件和清屏像素。

QEMU 与 Android Vulkan 宿主在同一台设备上运行。加载器从 `opt/hakios/reims` 获取启动开关。Metal 控制区和数据区与只读系统盘映射可同时使用，系统盘映射失败时重试 VirtIO 块设备。Android 从共享帧缓冲读取 iOS 合成的结果，沿用现有的输入、网络、暂停和保存流程。启动器只有在确认原生 Metal 启动参数、加速渲染器、GPU 完成通知、SpringBoard 启动和首帧输出后才报告就绪。

### 通过 VideoToolbox 解码 H.264 和 HEVC

使用上述 Metal 桌面镜像时，应用可直接用 `VTDecompressionSessionCreate` 创建 H.264 会话。系统的 `mediaserverd` 会尝试使用 Android MediaCodec。每条连接最多同时使用两个 Android 解码器，H.264 和 [HEVC Main](reims-vgpu.md#用-metal-读取-hevc-视频) 共用名额。10 位纹理采样与视频解码能力独立，当前 HEVC 解码只支持 8 位。完整桌面的[跨进程测试](reims-vgpu.md#通过系统媒体服务解码)使用 Apple Silicon 上的 HVF 和 Android Vulkan 宿主。APK 本机的最小客体自检单独验证进程内解码。

本地 H.264 MP4 可以通过 `AVAssetReader` 读取，再通过 `CVMetalTextureCache` 将 NV12 图像交给 Metal。重建带 `--springboard-root` 的运行时并打包后，使用[MP4 轨道和区间读取测试](reims-vgpu.md#从-mp4-读取-metal-纹理)核对媒体服务和纹理回读。这项检查只覆盖本地文件的解码与读取。

使用 `AVPlayer` 播放本地 H.264 文件时，应用可以获取 `AVPlayerLayer` 的就绪状态并读取 `AVPlayerItemVideoOutput` 的像素。运行[播放器测试](reims-vgpu.md#用-avplayer-播放本地-mp4)检查正常速率播放、暂停、精确跳转和片尾通知。该测试使用无声视频。

要检查应用窗口中的实际画面，可以[构建并安装 Prism](android-install.md#验证传输和安装)，或在 Apple Silicon 上运行[前台播放测试](reims-vgpu.md#验证前台应用中的-avplayerlayer)。后者由 HVF 启动 iOS，通过 Android 完成解码和 Vulkan 渲染，逐帧核对显示缓冲中的颜色。

要检查单帧 Metal 绘制和透明 UIKit 窗口的合成，请运行 [Luma 前台图层测试](reims-vgpu.md#在前台应用中验证-cametallayer)。它同时检查图层交换中的 IOSurface 编号和最终屏幕的像素。

### 在调试构建中验证桌面

按[验证](#验证)一节安装两个调试 APK，导入新版系统盘后执行。测试启动完整的 iOS 服务，连接临时数据盘，结束时删除该盘。没有 KVM 时，桌面测试会使用 TCG，首次启动可能需要数分钟。`springboard` 检查桌面显示和保存，最多等待 15 分钟。桌面测试都会检查 iOS 的保存应答和完整宿主日志。缺少启动记录或出现 `pipeline refused:` 都会使测试失败。

```sh
adb shell am instrument -w -r -e metal springboard com.hakios.vm.test/com.hakios.vm.LayerReplayTest
adb exec-out run-as com.hakios.vm cat cache/springboard.png > springboard.png
adb logcat -d -s HakiOS:I HakiOSMetal:I
```

将命令中的 `-e metal springboard` 换成 `-e metal widgets` 可验证小组件，最多等待 20 分钟。此测试针对首次启动的 563 × 1218 浅色桌面，先定位日历卡片，再检查日期、日程、天气背景和文字的像素特征。连续三帧符合条件才会截图并请求保存。测试还会检查 `chronod` 创建显示表面的记录和小组件异常退出记录。实际文字内容仍需结合截图人工判断。

使用同一调试构建对照两份系统盘，旧盘中 SiriUICore 的六个管线描述符都缺少顶点和片段函数。加入 `System/Library/PrivateFrameworks/SiriUICore.framework/default.metallib` 后，宿主接受了这些请求。[宿主日志补丁](../tools/reims/pipeline-label.patch)会在没有片段函数名时依次尝试管线标签和顶点函数名，便于定位类似问题。

### 验证 Metal 显示刷新率

[Android 显示端](../apk/com.hakios.vm/app/src/main/java/com/hakios/vm/PanelScanout.kt)在每次 `Choreographer` 回调中检查 Metal 画面的序号。有新画面才复制像素，跳过写入中和重复的帧，复制期间序号发生变化则丢弃本次结果。软件渲染保留每秒 30 帧的目标上限。手动暂停或进入后台时停止读取，恢复时立即重新安排下一次检查。

Metal 启动时沿用 Android 屏幕刷新率。显示端在恢复或收到当前屏幕的模式变更通知时，通过共享控制区向 XNU 请求更新刷新率。内核在应用新模式后写回应答。若启动镜像明确指定了 `fb_hz`，加载器会保留这个设置，内核不会接受动态切换。

安装同一构建的调试 APK 和测试 APK 后执行以下命令。第二项需要导入 iOS 系统镜像，并使用允许动态刷新率的 Metal 桌面构建。

```sh
adb shell am instrument -w -r -e software true com.hakios.vm.test/com.hakios.vm.LayerReplayTest
adb shell am instrument -w -r -e metal refresh com.hakios.vm.test/com.hakios.vm.LayerReplayTest
adb logcat -d -s HakiOSReplay:I HakiOSMetal:I | grep -E 'Panel .*ticks=|XNU applied panel refresh'
```

[连续帧测试](../apk/com.hakios.vm/app/src/androidTest/java/com/hakios/vm/PanelRefreshChecks.kt)在连续 120 次屏幕回调中更新 563 × 1218 共享画面右下角的像素，检查帧序和颜色。日志中的 `copies` 是交给 ImageView 的帧数，`draws` 是其中进入 `onDraw` 的次数，`elapsedNs` 是产生这 120 帧的时间。该测试独立于 iOS 的产帧速度。

桌面测试识别 SpringBoard 图标后，先检查当前刷新率，再请求 90 Hz（当前为 90 Hz 时改为 60 Hz），最后模拟当前屏幕的变更回调，恢复原刷新率。每一步都检查 XNU 回写的实际值，结束前还要收到保存应答。测试期间 Android 屏幕保持原来的物理刷新率。

在 API 35 的 ARM64 模拟器上，60 Hz 屏幕产生 120 次回调耗时约 2 秒。标准版和 Metal 版的连续帧测试结果相同，软件模式复制并绘制了 60 帧，Metal 模式复制并绘制了 120 帧。另用 Metal 版和四核 TCG 启动 iOS 桌面，XNU 依次确认 60、90、60 Hz，随后返回 `apk-state: saved`。这些结果不能用于推算高刷新率真机上的应用帧率。

### 从 IPA 列表启动独立 Metal 应用

用 [Luma 源码](../tools/android/fixtures/Luma.m)构建带有 `default.metallib` 的独立 IPA。需要 Xcode Metal 工具链和 iOS 16.5 SDK。使用含 Metal 桌面镜像的 APK 即可，此流程不依赖测试 APK 的 Luma 渲染服务。

```sh
work=$(mktemp -d)
python3 -B tools/android/fixtures/build_orbit.py --app Luma "$work/Luma.ipa"
adb push "$work/Luma.ipa" /sdcard/Download/Luma.ipa
```

1. 在「管理 IPA 应用包」里选择下载目录中的 `Luma.ipa`。预览应标出「需要 Metal」。导入后点「下次启动时安装」，勾选「安装成功后自动打开」并安排安装。
2. 回到主页启动 iOS，在「应用需要 Metal」对话框中点「Metal 启动」。Luma 打开时应显示日落。分别点 Dawn 和 Night，确认太阳位置、天空和山体颜色变化，状态行显示 `670 × 730 / BGRA8`。
3. 按 Android 返回键，点「保存并退出」。在「管理 IPA 应用包」中打开「查看 iOS 已安装应用」，核对 Luma 仍有 Metal 标记。点「下次启动时打开」，再次选择「Metal 启动」，核对场景可切换。

在 Android 15 ARM64 模拟器上使用四核常速 TCG 和 iOS 16.5，首次进入桌面耗时约 245 秒。iOS 收到 21,773 字节的 IPA，安装并请求打开 Luma 2.1。保存后删除 HakiOS 中的 IPA 副本，标准版仍能从存档识别 Metal 要求，并提示缺少 Metal 启动镜像。切回 Metal 版重启，约 85 秒进入桌面，收到 `apk-install: open-requested org.hakios.luma result=10`，未重新传入 IPA。

两次启动都创建了 670 × 730 的 BGRA 表面。每次都在日落、黎明和夜景中分别检查边框、天空、太阳和山体的 12 处像素，每处采样 3 × 3，RGB 各通道误差不超过 3。两代存档的 CRC 校验均通过，Luma 的应用目录保持不变。常速启动期间仍有其他桌面扩展超时。这次只验证了 Luma 使用的绘制路径。

详见[需要 Metal 的应用](android-install.md#打开需要-metal-的应用)。若要验证跨进程共享纹理和事件，使用下方单独的测试镜像。

### 在 Android 本机验证跨进程 Metal 显示

按[客体自检](#构建-android-本机的客体自检)的步骤构建，在 `build_host.py` 的 `--guest-kernel` 和 `--guest-apk` 参数后加上 `--springboard-root "$PWD/userland/root" --luma-test`。使用当前 XNU 内核和 iOS 16.5 SDK。构建工具从同一份 SpringBoard 启动镜像生成带 Luma 和按需渲染服务的测试镜像，沿用内核和启动参数。只有 Android 测试 APK 包含 `luma.bin`。测试启动前会核对主 APK 中 SpringBoard 镜像的 SHA-256 记录，两个 APK 需配套安装。

导入系统盘后运行以下命令。QEMU 和 Vulkan 宿主都在 Android 内运行。测试使用临时数据盘，最多等待 20 分钟。

```sh
adb shell am instrument -w -r -e metal luma com.hakios.vm.test/com.hakios.vm.LayerReplayTest
for i in 0 1 2 3 4 5; do
  adb exec-out run-as com.hakios.vm cat "cache/luma-$i.png" > "luma-$i.png"
done
for log in guest.log luma-bridge.log luma-host.log; do
  adb exec-out run-as com.hakios.vm cat "cache/qemu/$log" > "$log"
done
```

[Luma](../tools/android/fixtures/Luma.m) 启动时先显示黎明。Android 在画面中找到窗口背景、天空和星形后，通过虚拟触屏依次点选 Night、Sunset、Dawn、Night 和 Sunset。每次点击都要等到上一帧显示后才会发出，避免启动动画遮住中间帧。应用和渲染服务通过 NSXPC 共享一张纹理和一个事件。服务在后五帧绘制前逐次回读应用写入的星形，最后一帧由应用在服务退出后完成。

[显示检查](../apk/com.hakios.vm/app/src/sharedTest/java/com/hakios/vm/LumaEvidence.kt)按顺序识别 Android 收到的六帧 563 × 1218 图像，逐帧检查场景颜色和星形的 180 个像素。两轮相同场景中，除去星形的新旧位置，502 × 547 画布上的其余像素必须一致。测试还会核对两个 GPU 客户端、纹理和事件的导入与释放记录、五次回读及保存应答。

在 API 35 ARM64 模拟器上，双核 TCG 与 Android Vulkan 宿主完成了一次 iOS 16.5 冷启动测试。客体记录了五次按下和松开，Android 依次捕获星形中心横坐标为 222、192、162、132、102、72 的六帧。退出时收到 `apk-state: saved`，测试前后系统盘摘要一致。日志中的两次 `PBGRAXm_A2Xghfc` 加载失败对应[通用 BGRA8 管线缓存未命中](reims-vgpu.md#bgra8-首次绘制)。本次使用慢速客体时钟，未验证 KVM 真机或持续帧率。

### 暂停和恢复 Metal 虚拟机

新版 [Android 启动器](../apk/com.hakios.vm/app/src/main/java/com/hakios/vm/QemuLauncher.kt) 先用 QMP 停止虚拟 CPU，再请求 [Metal 通信进程](../tools/reims/vm_bridge.hpp) 停止扫描共享内存。切到后台时沿用原有的存档流程，在保存请求结束后暂停。通信主线程在一轮共享内存扫描结束后检查控制管道，收到暂停请求即确认暂停，随后阻塞在控制管道上。正常运行时，空闲扫描的等待时间仍为 500 微秒。等待 GPU 完成通知的线程保留连接，Vulkan 宿主可以继续处理已经提交的命令。

恢复时，启动器先等通信主线程应答，再让 QEMU 继续执行。暂停应答最多等 30 秒，给已发出的宿主请求留出时间。恢复应答最多等 5 秒。超时、通信进程退出或应答错误都会结束本次运行。升级时重新构建 Metal 运行时和 APK。旧版通信进程没有在启动消息中声明 `pause=1`，启动器只暂停 QEMU。

使用上节的两份调试 APK 和已导入的系统盘，执行以下测试。

```sh
adb shell am instrument -w -r -e metal luma-pause com.hakios.vm.test/com.hakios.vm.LayerReplayTest
adb exec-out run-as com.hakios.vm cat cache/qemu/luma-bridge.log | grep -E 'paused|resumed'
adb logcat -d -s HakiOS:I HakiOSMetal:I | grep -E 'paused|resumed|Luma presented'
```

测试在 Luma 显示第一帧后调用手动暂停，在第三帧后调用切到后台时的保存和暂停入口。每次都用 QMP 的 `query-status` 核对暂停与运行状态，并检查暂停四秒前后显示序号不变。每对 `reims vm paused` 与 `reims vm resumed` 日志中的 `scans` 必须相等，两次暂停之间必须继续扫描。恢复后通过触屏切换场景，沿用六帧像素、共享事件和纹理回读检查。客体在中途和退出时都要返回 `apk-state: saved`。这项测试没有模拟 Android 回收应用进程。

API 35 ARM64 模拟器上，TCG 运行 iOS 16.5 时得到以下记录。用通信进程主线程的 `/proc/<pid>/wchan` 和 `/proc/<pid>/status` 交叉检查。两段暂停期间的采样均显示 `pipe_read`，主动上下文切换次数保持不变。

| 触发方式 | 暂停时长 | 显示序号 | 共享内存扫描次数 | 主线程主动上下文切换次数 |
| --- | ---: | --- | --- | --- |
| 手动暂停 | 4,001 毫秒 | 586 → 586 | 376,065 → 376,065 | 376,055 → 376,055 |
| 保存并暂停 | 4,003 毫秒 | 670 → 670 | 388,355 → 388,355 | 388,346 → 388,346 |

两次恢复后均成功切换场景，六帧显示和五次纹理回读通过。这些计数只反映通信主线程的行为，未测量整机功耗或 KVM 真机表现。

### Metal 连接中断后重新启动

运行 iOS 时，如果 Vulkan 宿主或 Metal 通信进程提前退出、控制通道异常或健康检查超时，启动器会结束旧虚拟机，释放共享内存，清理本次会话的临时目录。回到 Android 界面后可以重试 Metal、切换渲染方式或取消。重启需要用户点选，之前的 IPA 传输、安装、打开和卸载请求都不会重放。

- 如果普通启动会使用 GLES，勾选「仅本次普通启动使用软件渲染」后点「普通启动」，即可绕过两种 GPU 后端。保持未勾选时沿用 GLES。
- 如果普通启动已使用软件渲染，对话框直接提供「软件启动」。
- 「重试 Metal」始终使用 Metal。对话框里的选择不会改变高级选项中的软件渲染设置。

两种启动方式都会重新计算系统镜像的 SHA-256，并在重置命令区前核对原数据盘的路径、文件标识、大小和修改时间。如果镜像已切换、数据盘缺失或发生变化，本次重启会取消。iOS 重新引导后从数据盘读取最近一次有效的存档。内存中的应用状态、GPU 资源和未保存的更改会丢失。没有有效存档时，iOS 按首次启动处理。

使用带 `--luma-test` 的两份调试 APK 验证两种中断。每条命令单独运行，分别完成两次 iOS 引导。

```sh
adb shell am instrument -w -r -e metal host-restart com.hakios.vm.test/com.hakios.vm.LayerReplayTest
adb shell am instrument -w -r -e metal bridge-restart com.hakios.vm.test/com.hakios.vm.LayerReplayTest
```

[中断测试](../apk/com.hakios.vm/app/src/androidTest/java/com/hakios/vm/MetalLossCheck.kt)使用临时数据盘。第一次启动时安装 Luma，显示第一帧并保存暂停。在共享事件仍由两个进程使用时，测试结束自己启动的 Vulkan 宿主或通信进程。它检查 QEMU、通信进程和宿主均已退出，旧目录已移除，然后点选恢复对话框中的「重试 Metal」。

第二次启动使用常规 Metal 桌面镜像，核对 iOS 返回的 `apk-install: restored org.hakios.luma`、桌面画面和保存结果。测试检查没有重新传输 IPA，Luma 的应用容器标识保持不变，存档代数增加。用以下命令保留最近一次测试的两次启动记录。

```sh
adb exec-out run-as com.hakios.vm cat cache/before-loss.png > before-loss.png
adb exec-out run-as com.hakios.vm cat cache/before-loss.log > before-loss.log
adb exec-out run-as com.hakios.vm cat cache/springboard.png > recovered.png
adb exec-out run-as com.hakios.vm cat cache/qemu/guest.log > recovered.log
```

在 API 35 ARM64 模拟器上，使用同一对 APK、同一份 iOS 16.5 系统镜像和两份独立的临时数据盘复测。两次都在 QEMU 仍存活时确认目标进程已退出。Vulkan 宿主处理了退出请求并返回 0，因此判断中断时还要看它是否在客体运行期间退出。

| 中断的进程 | 退出码 | 重启后收到的桌面帧数 | Luma 注册 | 存档代数 |
| --- | ---: | ---: | --- | --- |
| Vulkan 宿主 | 0 | 84 | 已恢复 | 1 → 2 |
| Metal 通信进程 | 143 | 90 | 已恢复 | 1 → 2 |

两次测试均使用 TCG。恢复对话框的按钮、勾选状态以及再次打开时的默认选择另由 `-e launcher true` 检查。

### 检测进程存活但通信中断

重新构建 Metal 运行时和 APK 后，[Android 控制器](../apk/com.hakios.vm/app/src/main/java/com/hakios/vm/MetalBridgeControl.kt)和[通信进程](../tools/reims/vm_bridge.hpp)会协商健康检查。启动器通过 `HAKIOS_REIMS_WATCH` 请求此能力，通信进程在 `pause=1` 后返回 `watch=宿主进程号,通信进程号`。宿主进程号取自当前 Unix 套接字的对端凭据。只有双方都支持时才会发送检查命令，旧版暂停协议仍可使用。

启动和恢复后，启动器发送一个 `H`。通信主线程在一轮扫描结束时读到命令，使用设备连接调用 `kRgfxAccelMethodFeatures`，检查返回的选择器版本后才应答。启动器在收到应答至少 5 秒后再请求一次，等待期间继续处理输入和保存。暂停请求与尚未返回的检查按发送顺序确认。暂停后不再检查，恢复时重新计时。

- 宿主不回复设备查询时，通信进程会报告 `reply_timeout`。若通信进程本身卡住，启动器在发出请求 35 秒后仍未收到应答时报告无响应。
- 旧版通信进程只回复 `H`，覆盖通信主线程和宿主的请求处理路径。新版通信进程还检查已经提交到 Vulkan 的工作。
- 正常退出和强制退出请求都无效时，启动器核对进程的父进程、会话工作目录及可执行文件，仍存活且身份匹配才会发送 `SIGKILL`。没有确认旧进程已退出时，不显示重启对话框。

以下两项测试分别运行。第一项只需要打包 Vulkan 宿主和通信程序，第二项还需要 `--luma-test` 和系统盘。

```sh
adb shell am instrument -w -r -e metal stalls com.hakios.vm.test/com.hakios.vm.LayerReplayTest
adb shell am instrument -w -r -e metal bridge-stall com.hakios.vm.test/com.hakios.vm.LayerReplayTest
```

[独立测试](../apk/com.hakios.vm/app/src/androidTest/java/com/hakios/vm/MetalStallChecks.kt)先确认健康检查、暂停和恢复命令可以连续执行，再用 `SIGSTOP` 分别冻结本次启动的通信进程和宿主，检查进程状态为停止且两者仍然存活。API 35 ARM64 模拟器上，从冻结到发现通信进程无响应耗时 35,076 毫秒，发现宿主无响应耗时 25,386 毫秒。两次均确认子进程退出和目录清理。耗时不含清理阶段。

`bridge-stall` 在 Luma 显示首帧后保存并暂停 iOS。QMP 确认恢复运行后，测试立即冻结通信进程。API 35 ARM64 模拟器的 TCG 测试中，暂停和恢复时的扫描计数均为 531,007。冻结后 QEMU 和宿主仍在运行。约 41 秒后，测试确认三个旧进程都已退出、会话目录已删除，并在恢复对话框选择软件启动。重启后收到 15 帧桌面画面，Luma 的注册和容器保留，存档从第 1 代更新到第 2 代。该测试在存档写入完成后注入故障。

### 跨队列长等待

Android 本机运行时，[XNU 客户端](../xnu/files/iokit/Kernel/MiniReims.h)按会话检查共享内存中的完成计数。连续 64 次等待超时后，检查间隔从 2 毫秒增加到 4 毫秒。连续超时达到 96 次和 128 次时，间隔分别增加到 8 毫秒和 16 毫秒。收到完成通知后恢复 2 毫秒。同一客户端再次提交控制命令或通知队列有新工作时，内核会唤醒处于较长等待中的线程并重置间隔。其他进程独立发出的信号可能需要等到下次检查才会被发现。HVF 转发路径保持原有的检查频率。

按[客体自检](#构建-android-本机的客体自检)的步骤重新编译内核和运行时，给 `build_host.py` 增加 `--long-wait-test`。安装同次构建的调试 APK 和测试 APK，导入系统盘后执行以下命令。

```sh
adb shell am instrument -w -r -e metal long-wait com.hakios.vm.test/com.hakios.vm.LayerReplayTest
```

测试 APK 的 `long-wait.bin` 复用 `guest.bin` 的内核与内存盘，只增加 `hk_queue_test=1 hk_reims_stats=1` 两个启动参数。[测试程序](../apk/com.hakios.vm/app/src/androidTest/java/com/hakios/vm/MetalStallChecks.kt)核对源镜像摘要。只有本次测试把启动限时从 150 秒延长到 300 秒，通信和 Vulkan 队列超时照常生效。

[客体探针](../tools/reims/probe.m)在消费者队列先后提交拷贝和填充，等待共享事件达到 31。每半秒检查两个命令仍在等待、事件值为 0，且输出缓冲区 4,096 字节全部保留初值。135 秒后生产者队列发出信号，测试核对拷贝、填充顺序和 IOSurface 回读。开启统计时，内核会在结束连续至少 512 次超时的空闲期时输出计数。短等待和普通启动不输出这项日志。

在同一台 API 35 ARM64 模拟器上使用 TCG 各运行一次。对照内核保留计数逻辑，恢复固定 2 毫秒间隔并移除提交时的额外唤醒。两次测试的客体内存盘、启动参数、原生库及 Android 反汇编一致。

| XNU 完成通知检查策略 | Android 观测的等待时长 | 连续空闲等待超时次数 | 信号后的回读 |
| --- | ---: | ---: | --- |
| 固定 2 毫秒 | 135,354 毫秒 | 38,467 | 通过 |
| 逐步延长到 16 毫秒 | 135,118 毫秒 | 7,423 | 通过 |

本次空闲等待超时次数减少约 80.7%。测试要求在 Android 上观察到至少 130 秒的等待，且只记录一次长空闲期，计数范围为 512 至 9,500。对照内核在回读后因超过计数上限未通过该项检查。以上数字只反映本次完成线程的定时等待，不衡量整机 CPU 占用或功耗。尚未在 KVM 真机上复测。

### 检测 Vulkan 队列停顿

当宿主仍能回答查询时，启动器通过 `HAKIOS_REIMS_WATCH=2` 请求队列进度。Android 宿主的设备查询可额外返回第 4 个值，原有 3 值调用不变。[运行时补丁](../tools/reims/android-queue-progress.patch)在提交和完成时更新一个原子值。已提交批次全部完成时返回 0，否则返回已确认完成的时间线值加 1。追加新任务不会掩盖旧任务的停顿。查询路径不获取完成线程的锁，也不调用 Vulkan。

- 通信进程发现队列空闲或进度变化就回复 `H`，连续两次读到同一个非零值时回复 `B`。
- 从首次 `B` 开始，连续 120 秒收到 `B` 后，启动器结束旧会话并提供[重新启动选项](#metal-连接中断后重新启动)。收到 `H`、暂停或相邻应答间隔超过 10 秒都会重新计时。
- 当前宿主把多个 Metal 客户端的工作提交到一条 Vulkan 队列。等待其他进程设置共享事件的命令在就绪前留在提交端。静止画面、尚未提交的等待以及某个客户端自身停止提交，都不会单独触发此超时。无法区分持续超过两分钟的单批计算、驱动停顿和完成线程停顿。

使用新目录构建独立测试宿主，按[构建工具](../tools/reims/build_host.py)的常规流程打包并安装调试 APK 和测试 APK。测试宿主不能与 `--guest-kernel` 一起构建。

```sh
runtime="$(mktemp -d)/metal"
python3 -B tools/reims/build_host.py --queue-stall-test \
  --ndk "$HOME/Library/Android/sdk/ndk/28.2.13676358" --out "$runtime"
cd apk/com.hakios.vm
./gradlew -PhakiosMetalRuntime="$runtime" :app:assembleDebug :app:assembleDebugAndroidTest
adb install -r -t app/build/outputs/apk/debug/app-debug.apk
adb install -r -t app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
adb shell am instrument -w -r -e metal queue-stall com.hakios.vm.test/com.hakios.vm.LayerReplayTest
```

[测试补丁](../tools/reims/test-queue-stall.patch)只用于独立测试宿主。测试在独立会话目录创建 `hold-queue` 并启动计算和绘制检查。宿主从该会话的后续提交中去掉进度信号，避免后一个信号跨过较低的时间线值。测试等到 Vulkan 确认提交成功才开始计时，持续检查宿主和通信进程存活，要求收到队列停顿错误，并核对进程和临时目录清理结果。

API 35 ARM64 模拟器上，测试宿主提交了进度值为 1 和 2 的批次。启动器在 128,812 毫秒后报告队列停顿。宿主退出时仍有一个连接，记录了 `shutdown timeout` 和 `quiesced (not clean)`。测试确认两个子进程都已退出，会话目录也已删除。这里测量的是完成信号缺失时的处理，未模拟物理 GPU 故障。

常规构建不包含故障注入。用 `-e metal true` 运行宿主自检时，[共享事件测试](../tools/reims/host_check.cpp)在事件值为 7、命令等待 19 时检查队列进度为 0。两轮自检共检查四次等待，计算、绘制、像素回读和设备释放均通过。导入系统盘后，`-e metal guest` 在 TCG 下两次启动 iOS，跨队列等待、IOSurface 回读和设备释放均通过。尚未在 KVM 真机上验证。

### 保存期间 Metal 通信中断

[客体存档程序](../userland/src/var_store.c)在加载和保存前都按代数从新到旧检查两个槽位。文件头、条目结构和正文 CRC 均通过后，这份存档才会作为保留版本。保存时先清空另一个槽位的文件头并刷盘，再写正文并刷盘，最后写新文件头并刷盘。选择槽位时出现读盘错误、两个有效文件头对应的正文都损坏或代数无法递增时，程序拒绝写入。每次保存会额外读取和校验已有存档，耗时取决于存档大小。

Android 按请求编号核对本次保存结果。连接中断后，如果只收到了上一次保存的应答，恢复对话框会提示本次保存未收到确认。新文件头可能已经写入，重启时以客体校验结果为准。重新构建普通启动镜像和 Metal 运行时才能更新两条启动路径上的存档程序。

在 macOS 仓库根目录运行[模拟磁盘测试](../tools/android/var_store_test.c)，检查两个槽位顺序、写入和刷盘失败、读盘失败、代数上限及连续轮换。

```sh
work=$(mktemp -d)
clang -std=c11 -O2 -ffunction-sections -fdata-sections -fno-builtin -Wl,-dead_strip \
  -Iuserland/src -Iuserland/libmini tools/android/var_store_test.c -o "$work/store_test"
"$work/store_test"
```

使用带 `--luma-test` 的两份调试 APK 和系统盘运行[中断测试](../apk/com.hakios.vm/app/src/androidTest/java/com/hakios/vm/MetalSaveCheck.kt)。

```sh
adb shell am instrument -w -r -e metal save-loss com.hakios.vm.test/com.hakios.vm.LayerReplayTest
```

测试在临时数据盘中保存第 1 代，暂停 QEMU 后在另一个槽位写入文件头正确、正文 CRC 错误的第 2 代。恢复运行并再次请求保存。测试检测到目标槽位头已清空、正文 2 MiB 处已改写、32 MiB 处尚未改写，并确认请求编号为 2、应答编号仍为 1 后，结束 Metal 通信进程。旧虚拟机退出后再核对上述条件，并将第 1 代文件头块和正文的 SHA-256 与故障前比对。

API 35 ARM64 模拟器上使用 TCG 运行 iOS 16.5 时，客体检测到槽位 1 的正文 CRC 与头部相差一位，改用槽位 0 的第 1 代作为保留版本。中断后以软件渲染重新启动，读取了包含 11,506 个条目的第 1 代存档，恢复了 Luma 注册，应用容器标识不变。桌面显示 16 帧后，客体向槽位 1 写入了可校验的第 2 代。槽位 0 的摘要在中断前后和第 2 代保存后均一致。该测试没有切断物理设备电源，也未在 KVM 真机上复测。

### 从 Metal 切换到软件渲染

下面的测试也需要 `--luma-test`。它在 Vulkan 宿主退出后使用设备的图形检测结果打开恢复对话框，选择软件渲染，再用同一数据盘和常规 `ios.bin` 启动。若构建时指定了 `-PhakiosGuestGpuRegistry` 且 GLES 自检通过，测试会先勾选单次软件渲染选项。

```sh
adb shell am instrument -w -r -e metal host-fallback com.hakios.vm.test/com.hakios.vm.LayerReplayTest
```

检查第二次启动的 `guest.log`。在测试使用的 60 Hz 屏幕配置下，启动参数应包含 `fb_hz=30`，没有 `hk_reims`。带 GLES 的镜像还应显示 `gl=0 apk_gpu_events=0`（两项可不相邻），以及 `gl=0: CoreAnimation keeps its software renderer`。测试还会核对 Luma 的注册记录、应用容器、桌面画面和再次保存结果。恢复应用注册并不保证依赖 Metal 的应用可以在软件渲染下运行。

在 API 35 ARM64 模拟器上，用同一份 iOS 16.5 系统镜像分别测试了两种构建。两次重启后均只观察到新的 QEMU 子进程，系统盘 SHA-256 保持不变。均未重新传输 IPA，Luma 原容器和注册记录保留，存档从第 1 代更新到第 2 代。

| 普通启动的默认渲染方式 | 恢复操作 | 保存前收到的桌面帧数 |
| --- | --- | ---: |
| 软件渲染 | 点「软件启动」 | 20 |
| GLES | 勾选单次软件渲染后点「普通启动」 | 19 |

两次均使用调试版 TCG 引导。第一次截图时天气小组件仍为空白，第二次显示「No weather data」。本测试不验证小组件内容、存档写入中断或 KVM 真机。

### 天气和日历小组件

系统盘包含小组件扩展和 `chronod`，精简启动镜像可能缺少相应的 launchd 配置。[构建脚本](../userland/build-disk-boot.sh)在 Metal 桌面镜像中补齐缺失的 `chronod`、`weatherd` 和 `maild` 按需任务。首次启动时系统还会枚举邮件等扩展，缺少 `maild` 会导致邮件扩展退出。脚本保留已有任务，沿用原来的优先级调整。普通启动和计算自检不添加这些任务。

桌面和地图小组件还会查询睡眠、地理和导航服务。Metal 桌面镜像为 `sleepd`、`geod` 和 `navd` 补齐按需任务。首次查询对应的 Mach 服务时，launchd 才启动进程。构建脚本保留已有配置，不添加定时启动或常驻任务。Android 和 HVF 的小组件测试都会检查这三个进程的 `userabort` 记录。

如果旧镜像反复出现 `com.apple.sleepd.sleepserver`、`com.apple.geod` 或 `com.apple.navigationService` 的 `failed lookup`，请重新构建 Metal 桌面启动镜像和 APK。已有的 iOS 16.5 系统盘包含上述程序和四个着色器库时，可以继续使用。

在 [HVF 联合测试](reims-vgpu.md#用-android-vulkan-绘制-springboard)中，缺少 RenderBox 着色器时 `chronod` 会退出。补齐后，局部刷新仍可能留下旧画面。四张失败截图中，日历文字都在横坐标 768 处截断，对应 750 像素宽的合成表面上的横坐标 512。

Metal 桌面启动镜像为 `backboardd` 设置 `CA_DISABLE_DIRTY_REGIONS=1`，让窗口服务器重绘整帧。已有的同名环境变量优先。此修改只需重新构建 Metal 启动镜像和 APK，已含四个着色器库的系统盘可继续使用。全帧重绘增加了绘制开销。API 35 模拟器的静止桌面日志样本中，每个渲染通道的绘制调用从约 8 次增加到约 78 次。

新版镜像三次单独的 HVF 冷启动都通过了连续三帧检查，其中一次还验证了日程文字末尾。天气显示“No weather data”，日历显示日期和“No events today”。与 Android 本机 QEMU 同时运行的另一次测试出现了扩展启动超时和空白卡片。全帧重绘无法解决扩展启动超时。该测试不验证在线天气预报、定位或账户同步。

在 Apple M4 Pro 的 API 35 ARM64 Android 模拟器上，双核 TCG 运行 iOS 16.5 约 215 秒后进入桌面。`springboard` 测试收到 35 帧，临时数据盘保存了 11,092 个条目，客体返回 `apk-state: saved`。测试未重新挂载数据盘验证恢复。

### 常速 TCG 下的扩展启动

[Android 桌面测试](../apk/com.hakios.vm/app/src/main/java/com/hakios/vm/MetalStartup.kt)在没有 KVM 时使用 TCG。常速 Metal 测试在 Android 报告至少 4 个可用处理器、构建参数 `hakiosGuestCpuCap` 至少为 4 时使用 4 个虚拟 CPU，其他情况使用 2 个。要在同一设备上复测双核，可以给 Gradle 构建命令加上 `-PhakiosGuestCpuCap=2`。这个参数也会限制该构建的 KVM 核数。1/3 时钟和常速 Metal 共用上述核数规则。1/10 时钟和软件渲染恢复测试使用双核 TCG。

TCG 的 Metal 桌面测试成功保存后，会在串口日志中核对 XNU 的 `GenericARMPE` 记录，确认所有请求的 CPU 均已运行。运行[安装并打开 Orbit](android-install.md#安装到-ios)后，用下面的命令查看首次启动和重启的结果。

```sh
adb logcat -d -s HakiOSMetal:I | grep 'TCG desktop cpus=' | tail -2
```

`extensionCheckIns` 和 `extensionTimeouts` 分别统计 launchd 记录的注册成功和启动超时次数。每次启动独立计数，同一个扩展重试时可能产生多条记录。扩展超时后可以重新注册，测试退出时也可能有扩展仍在启动。要判断天气和日历是否实际显示内容，请运行下方的 `widgets` 像素测试。

在 Apple M4 Pro 的 API 35 ARM64 模拟器上，用同一份 iOS 16.5 系统盘、SpringBoard 启动镜像、QEMU 和 Vulkan 库测试 Orbit 2.1。每轮从新数据盘开始。下表按首次启动到保存期间的串口记录统计，桌面启动耗时取 Android 端的 `systemShellDidFinishLaunching`。

| 虚拟 CPU | 桌面启动耗时 | 注册成功次数 | 超时次数 | 天气首次注册前超时 | 日历首次注册前超时 |
| --- | ---: | ---: | ---: | ---: | ---: |
| 双核基线 | 173.9 秒 | 33 | 12 | 2 | 1 |
| 四核第一轮 | 196.8 秒 | 34 | 2 | 0 | 0 |
| 四核第二轮 | 197.2 秒 | 35 | 3 | 0 | 0 |
| 四核第三轮 | 198.5 秒 | 35 | 2 | 0 | 0 |

这三轮四核测试中，桌面启动慢了约 23 至 25 秒，扩展超时次数减少。首次启动时图书和新闻扩展仍会超时，后来都重新注册成功。三轮均通过安装、打开、触控、保存和重启后的注册检查。重启期间分别记录到 2、0、5 次超时，双核基线为 5 次。重启测试确认应用注册和桌面后就退出，未等所有扩展完成。样本中的扩展启动顺序和总次数不同，不能据此推算其他设备的超时率或 KVM 性能。

### 无 KVM 时的桌面测试时钟

无 KVM 设备可以在[模拟启动对话框](android-install.md#无-kvm-时模拟启动-ios)中为本次 Metal 启动选择 1/3 时钟。它给小组件扩展更多时间完成加载。即使日志中已有扩展注册记录，桌面也可能仍在显示白色占位。检查实际内容可在安装同一版本的两个调试 APK 后运行以下命令。

```sh
adb shell am instrument -w -r -e metal widgets-tcg com.hakios.vm.test/com.hakios.vm.LayerReplayTest
adb exec-out run-as com.hakios.vm cat cache/springboard.png > widgets-tcg.png
```

此测试使用独立临时盘，要求设备无可用 KVM。它使用与主页选项相同的 CPU 和时钟配置，并复用 `widgets` 的连续三帧像素、进程异常退出、管线和保存检查。启动器通过 QEMU 的 `opt/hakios/tcg-widget-clock` 传入 `3`，由 EFI 加载器将 62.5 MHz 计数器的时间基准设为 187.5 MHz。启动器会用串口记录核对实际时间基准，若缺失或与所选模式不符则停止启动。自行构建时需同步更新 APK 中的 `loader.efi`。系统盘无需更改。

在 Android 15 ARM64 模拟器上用同一份 iOS 16.5 系统盘测试，每次均从空白数据盘启动。下表时间从 Android 记录的 QEMU 启动时刻算起。主页一行取自全屏截图采样，其余两行由测试直接检查显示帧。

| 入口 | 虚拟 CPU | iOS 时钟 | 桌面就绪 | 确认两张卡片显示内容 | 扩展启动超时 |
| --- | ---: | ---: | ---: | ---: | ---: |
| `widgets` | 2 | 1/10 | 185 秒 | 270 秒 | 0 |
| 主页勾选慢速时钟 | 4 | 1/3 | 224 秒 | 283 秒 | 0 |
| `widgets-tcg` | 4 | 1/3 | 197 秒 | 232 秒 | 1 |

三次均显示日期、「No events today」和「No weather data」，并成功保存。最后一次有一个 TV 扩展启动超时。主页测试保存后，取消勾选慢速时钟，常速启动约 85 秒后进入桌面，读回第 1 代存档，连续三次全屏采样均可见两张卡片的内容。再次保存后两代数据都通过 CRC 校验。这些记录没有验证实时天气数据、其他小组件或真机性能。核数和缓存状态有差异，无法单独推算时钟对启动耗时的影响。

双核 TCG 同时启动多个扩展时，iOS 的 launchd 可能在约 5 秒后终止尚未完成注册的扩展，日志中会出现 `killing extension hanging on launch`。Android 的 `-e metal widgets` 和 `-e metal luma` 测试在没有 KVM 时使用慢速客体时钟，给扩展和前台应用留出足够的模拟执行时间。[安装并打开 Orbit 的测试](android-install.md#安装到-ios)和重启核对注册均使用常速时钟。超时和保存检查仍按 Android 时钟执行。默认的桌面启动、`springboard` 测试、计算自检、KVM 和 HVF 均保持原来的时钟。

`widgets` 和 `luma` 测试通过 QEMU 的 `opt/hakios/tcg-widget-clock` 传入原有的 `1`。对本项目使用的 62.5 MHz 虚拟计数器，EFI 加载器向 XNU 提供 625 MHz 的时间基准。每个客体秒约对应 10 个 Android 秒，动画、系统计时和服务等待都会变慢。启动器会核对加载器的 `TCG widget clock: timebase 625000000 Hz` 记录，配置不匹配时报告错误。此模式只用于验证功能，不能据此评估启动性能、时钟同步或真机表现。

在上述 API 35 模拟器上，补齐睡眠、地理和导航服务之前，两次双核 TCG 冷启动的串口日志分别记录了以下事件。次数按日志行统计，同一个扩展可能多次启动。

| 客体时钟 | 扩展注册成功 | 启动超时终止 | 日历 | 天气 |
| --- | ---: | ---: | --- | --- |
| 原速 | 0 | 84 | 5 次超时 | 6 次超时 |
| 1/10 速 | 34 | 0 | 首次启动后 0.073 个客体秒注册 | 首次启动后 2.141 个客体秒注册 |

仅启用慢速时钟时，天气已注册，但卡片在 20 分钟内仍然空白。日志中有 1,173 条睡眠服务、359 条地理服务和 356 条导航服务的查询失败记录。

补齐三个按需任务后，使用相同系统盘连续两次冷启动，Android 本机 QEMU 的 `widgets` 测试均通过。下表按 Android 时钟计算从 QEMU 启动到各阶段的时间。

| 冷启动 | 进入桌面 | 连续三帧内容完整 | 确认时的帧号 | 临时盘保存条目 |
| --- | ---: | ---: | ---: | ---: |
| 第一次 | 226 秒 | 320 秒 | 185 | 11,387 |
| 第二次 | 192 秒 | 301 秒 | 210 | 11,388 |

两张截图中天气均显示“No weather data”，日历显示日期和“No events today”。两次均记录到 34 次扩展注册、零次启动超时和 `apk-state: saved`。日志显示 `sleepd` 和 `geod` 按需启动，未见 `navd` 启动或上述三项查询失败。测试在保存后结束，未验证导航、在线天气及数据恢复，也没有单独测量每个服务对加载的影响。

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

宿主测试连续启动两个会话。每次分配新的工作目录，两个会话共用着色器缓存。[自检程序](../tools/reims/host_check.cpp)检查宿主 UID、协议版本、共享区域大小和映射范围，创建上下文、提交队列和完成队列。它加载由 Xcode 针对 iOS 16.5 编译的 [Metal 着色器](../tools/reims/check.metal)，收到对应的命令完成事件后检查以下内容。

| 检查 | 期望 |
| --- | --- |
| 缓冲区填充和计算 | 32 组、每组 32 个线程，1,024 个无符号整数与 CPU 参考逐项一致 |
| 离屏绘制和纹理复制 | 全屏三角形覆盖 64 × 16 的 RGBA8 纹理，每行左 32 个像素为红色，右 32 个为绿色 |
| 写入范围 | 共享块末尾的 2,048 个 32 位值保持 `0x5a5a5a5a` |

仪器测试还会在每次回读后启动两个客户端，分别留下一个无人发信号的共享事件。判定通过需要两次回读均匹配，两个会话均回收等待中的上下文并正常退出，并返回 `INSTRUMENTATION_CODE: -1`。大型计算着色器可能由独立助手编译，本测试的小型着色器没有覆盖该路径。后端可能报告 SIMD 访问顺序、非正规浮点数和颜色转换精度差异。这里只验证上述整数和纯色样本。

在已知达不到运行要求的设备上，改用以下负向测试。它要求宿主明确报告 Vulkan 能力不足，随后验证软件渲染像素。进程崩溃、文件缺失、超时均会使负向测试失败。

```sh
adb shell am instrument -w -r -e metal unsupported com.hakios.vm.test/com.hakios.vm.LayerReplayTest
```

在 API 35 ARM64 模拟器上，Apple M4 Pro 宿主通过了计算及绘制测试。宿主和客体自检都能连续运行两次，每次均记录了设备释放和正常退出。SwiftShader 也报告 Vulkan 1.3，但缺少 `shaderInt64` 等特性，且最大计算工作组调用数为 256，运行时拒绝创建该设备。实机仍需分别验证驱动兼容性和性能。

## 核对 Vulkan 宿主退出

更换版本时，请按上面的构建命令在新目录生成 Metal 运行时，并重新打包 APK。旧版宿主直接调用 `rvg_quiesce_for_exit`，仍持有图形设备时该调用会返回 `false`。即便计算和绘制都通过，旧版也会输出 `quiesced (not clean)` 并以 0 退出。仅凭这条记录无法判断 GPU 是否超时。

[宿主补丁](../tools/reims/host-shutdown.patch)让宿主收到 SIGTERM 后停止处理新连接，关闭现有连接的收发，并让服务线程继续处理客户端清理所需的完成通知。连接和遗留的事件端口都清理完毕后，宿主停止并等待服务线程退出，释放图形设备，输出统计数据，再调用 `rvg_quiesce_for_exit`。就绪后的宿主应以 0 退出，日志按顺序各出现一次以下记录。

```text
gpu-host: device released
gpu-host: quiesced (clean)
```

客户端和事件端口清理共用 1 秒限时。若超时，宿主会记录 `shutdown timeout`、活动连接数和事件清理状态，跳过设备释放，执行退出前的最后等待并以非零状态退出。这样仍在工作的线程不会访问已释放的设备。最后一个设备的释放可能等待 5 秒，退出前的等待上限为 2.5 秒。Android 给宿主 10 秒，超过时强制停止并报错。HVF 转发测试给转发器和宿主合计 12 秒。两条路径都会检查退出码和上述两条记录。设备初始化失败时仍报告原始错误。

API 35 ARM64 模拟器上另做了 10 轮连接测试，每轮保持 8 个上下文和 16 条连接打开，同时请求状态转储和退出。每轮均确认 8 个上下文关闭、16 条连接断开和设备释放。用临时构建把客户端清理延迟至 1.85 秒时，宿主报告 16 条连接超时，未输出设备释放记录，退出码为 1。

同一模拟器上的 TCG 桌面测试在显示 136 帧后通过了保存和退出检查。客体日志包含 `apk-state: saved`。截图时天气和日历仍显示白色占位，验证小组件内容需单独运行[HVF 转发测试](reims-vgpu.md)。这次桌面测试没有观察到延迟释放，该分支的验证来自前述注入延迟的测试。

### 退出时清理遗留的共享事件

虚拟机突然中断时，XNU 可能来不及通知宿主释放事件名称。只要名称仍被持有，已经退出的客户端就可能一直等待其他进程发信号，设备也无法确认上下文回收。[退出补丁](../tools/reims/host-event-shutdown.patch)在 SIGTERM 后停止分配新端口，逐一释放还存在的名称及显示端引用。若事件正在导出，导出请求返回后会检查端口是否仍存在，及时释放刚登记的名称。正常运行时仍允许其他客户端导入已退出进程创建的事件。

[检查程序](../tools/reims/host_check.cpp)的 `--abandon-event` 模式创建值为 7 的事件，提交等待值 19 的缓冲区填充。确认设备取走命令且 100 毫秒内未完成后，客户端断开连接，不发送释放通知。执行以下仪器测试可以验证这条路径。日常应用内的离屏自检不执行这个故障场景。

```sh
adb shell am instrument -w -r -e metal true com.hakios.vm.test/com.hakios.vm.LayerReplayTest
```

[Android 检查](../apk/com.hakios.vm/app/src/main/java/com/hakios/vm/MetalHost.kt)要求两条不同客户端的 `deferring close` 都出现在 `shutdown: releasing 2 shared event ports` 之前。之后每个上下文都要有匹配的 `deferred close completed`，再由宿主报告设备释放和正常退出。上下文的回收次序可以不同。

在 API 35 ARM64 模拟器上，旧宿主留下一个等待就出现退出超时。新宿主在一次保留 8 个客户端的测试中释放全部 8 个事件，随后完成 8 个上下文的回收。临时测试构建把事件导出暂停 300 毫秒，期间请求退出，确认补做释放。另一次把退出清理延迟 1.7 秒，宿主按时报告 `event cleanup pending`，跳过设备释放并以状态码 1 退出。
