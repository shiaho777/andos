# HakiOS Android 性能基准

在项目根目录运行 `python3 -B tools/android/benchmark.py`。工具使用 Python 3.9 以上版本和 PATH 中的 adb。采集时用 `--serial` 指定设备。每次采集使用新的目录，避免覆盖基线。

## 先测宿主

安装同一次构建、使用同一签名的主 APK 与测试 APK。Gradle 对应任务为 `:app:assembleDebug` 和 `:app:assembleDebugAndroidTest`。完整回放需要带有 GPU 组件的主 APK。仅验证宿主时无需导入系统镜像。测试会启动 Android instrumentation，请先保存并关闭 HakiOS。

```sh
python3 -B tools/android/benchmark.py replay logs/base --serial "$SERIAL"
python3 -B tools/android/benchmark.py replay logs/next --serial "$SERIAL" --baseline logs/base
python3 -B tools/android/benchmark.py analyze logs/next --baseline logs/base
```

- `composition.txt` 记录 18 种合成负载，包括静止、移动、遮挡和不同密度的局部更新。每项预热 12 帧，测量 80 帧。分别统计调用提交耗时和从调用开始到 glFinish 返回的耗时。后者包含 CPU 工作和等待。
- `mixed.txt` 和 `dense.txt` 分别记录混合图层与密集 CPU 更新。客户机画面均为 563 × 1218。回放验证最终画面的像素。帧率使用 SurfaceFlinger 实际上屏时间，剔除预热帧，按就绪时间去重，同一次刷新只计一次。没有可靠时间戳、刷新周期变化、采样窗口缺失或测试中断时，工具会报错。
- `publish_to_ack` 为发布到宿主确认的时间。实际显示的帧间隔见 `interval`。估算漏刷新比例使用各间隔四舍五入到的刷新周期数，每个间隔最少计一个周期。空闲期不跨手势累计。80 帧的 P99 对单个慢帧很敏感。
- `report.json` 保存指标和环境。`comparison.json` 的差值为当前值减基线。工具拒绝比较不同设备配置、分辨率、渲染器、场景或刷新率。记录主 APK 的 SHA-256，允许跨 APK 比较。尽量统一亮度、温度、供电和后台负载，并重复多次。

在支持目标频率的测试设备上，可加入刷新率切换。该选项临时修改 Android 的最低及最高刷新率设置，测试退出时在 finally 中恢复原值。强制终止测试进程可能跳过恢复。默认回放不改设置。

```sh
python3 -B tools/android/benchmark.py replay logs/rates --serial "$SERIAL" --refresh-cycle 60 90 120 60
```

每个频率均须同时出现在 Android 窗口和共享区。耗时包括写入设置与轮询，轮询间隔约 25 毫秒。若要验证客户机收到切换后的首个 VSync，另用 `tools/android/apk-display-boot.py` 的 `--vsync-timing`。一组回放只测恢复设置后的上屏帧率。

## 冷启动

```sh
python3 -B tools/android/benchmark.py cold logs/cold --serial "$SERIAL"
```

`cold` 要求应用进程已退出，读取 Android Activity Manager 返回的 COLD 状态和 TotalTime，单位毫秒。这个值只覆盖 Android 主界面的初次显示。工具不会强制停止现有应用。冷启动后如需继续回放，先正常关闭应用。

## 测量运行中的 iOS

使用调试版，先启动 iOS，保持 HakiOS 在前台，等待后台初始化结束。先手工进入下表所列画面。工具会向设备发送真实滑动或点击，使用测试数据，避免在采集中切换窗口。将下列坐标替换成当前客户机有效显示区域的左、上、右、下边缘，排除黑边和宿主按钮。

| 参数 | 开始画面 | 测量 |
|---|---|---|
| home | 有相邻页面的主屏幕 | 左右翻页 |
| settings | 设置列表中间 | 上下滚动 |
| switcher | 有多个应用卡片的切换器 | 横向切换卡片，同时采集内存 |
| soak | 主屏幕 | 默认循环 1800 秒，比较前后各 10% 手势 |
| touch | 主屏幕 | 关联 Android 输入、XNU 收取、SpringBoard 提交与候选上屏帧 |
| guest-launch | 主屏幕，指定应用已退出 | 点击图标，测量松手到第一张候选响应帧 |

```sh
python3 -B tools/android/benchmark.py home logs/home --serial "$SERIAL" --viewport 12 220 1068 2320 --gestures 10
python3 -B tools/android/benchmark.py soak logs/soak --serial "$SERIAL" --viewport 12 220 1068 2320 --seconds 1800
python3 -B tools/android/benchmark.py guest-launch logs/icon --serial "$SERIAL" --viewport 12 220 1068 2320 --icon 610 1450
```

普通滑动场景默认交替执行 10 次 450 毫秒手势。每个手势独立抓取前后两个 SurfaceFlinger 窗口，包含结束后约 100 毫秒的滚动。只统计窗口内的新增帧。若屏幕层切换、相邻窗口无交集或新增帧不足，需检查设备的时间戳支持和当前画面。

`touch` 和 `guest-launch` 需要构建时启用 `-PhakiosApkLatency=true`，并使用匹配的内核及客户机组件。额外的 `-PhakiosGuestTiming=true` 会开启更多客户机日志，对比时应保持配置一致。图标点击的候选帧要求客户机先收到抬手事件，再提交可关联的画面。它可能属于启动动画，无法凭该时间戳证明指定应用已完成首次绘制。应用是否已退出需要在测试前确认。原始数据可能包含设备信息和调试日志，保留在本地。

`resources.json` 在采集前后、长时间滑动时每隔约 15 秒采样。记录应用和 QEMU 的 PSS、系统热状态、电池温度、CPU 各策略中的最高当前频率及最高频率上限。缺失数据用 null 表示。只有持续放电至少 60 秒且电量计数确实减少时，才以电荷差、平均电压和时间估算整机平均功耗。模拟器传感器数据仅用于验证采集流程。
