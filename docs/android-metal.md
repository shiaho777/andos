# Android 端的 Metal → Vulkan 自检

在带有 Metal 宿主的调试构建中打开「高级选项」，选择「Metal → Vulkan 宿主自检」。无需 KVM 或系统镜像。它会在应用私有目录启动独立的图形进程，执行计算和离屏绘制，读回结果并退出。自检不会改动 iOS 镜像、用户数据盘或启动时的渲染选择。

本自检由 Android 客户端直接提交 RGFX 命令。[iOS 客体与 Android 联合测试](reims-vgpu.md)另行验证 XNU 客户端、显式创建 Metal 设备、命令队列和客体端的计算与像素回读。该实验通过 ADB 同步内存，APK 内的虚拟机还需接入本机共享内存和显示同步。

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

## 验证

在选定设备上安装同一构建的主 APK 和测试 APK，然后运行以下命令。

```sh
adb install -r -t app/build/outputs/apk/debug/app-debug.apk
adb install -r -t app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
adb shell am instrument -w -r -e metal true com.hakios.vm.test/com.hakios.vm.LayerReplayTest
adb logcat -d -s HakiOSMetal:I
```

测试启动两个独立会话，每次使用新的缓存目录。[自检程序](../tools/reims/host_check.cpp)检查宿主 UID、协议版本、共享区域大小和映射范围，创建上下文、提交队列和完成队列。它加载由 Xcode 针对 iOS 16.5 编译的 [Metal 着色器](../tools/reims/check.metal)，收到对应的命令完成事件后检查以下内容。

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

在 API 35 ARM64 模拟器上，Apple M4 Pro 宿主通过了计算及绘制测试。SwiftShader 也报告 Vulkan 1.3，但缺少 `shaderInt64` 等特性，且最大计算工作组调用数为 256，运行时拒绝创建该设备。实机仍需分别验证驱动兼容性和性能。
