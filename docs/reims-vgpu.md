# reims-vgpu 接入实验

**iOS 16.5 客体已通过 Metal 命令队列完成计算和绘制，并把两张纹理提交到 iOS 帧缓冲。** 本文介绍在 Apple Silicon 的 Hypervisor.framework 中启动 XNU，通过 ADB 连接 Android 的测试方式。[APK 本机自检](android-metal.md)直接在 Android 上运行 QEMU 和 Vulkan 宿主，使用共享内存。两种自检都通过 `MTLCreateSystemDefaultDevice()` 获取设备。APK 虚拟机的默认渲染路径保持原样。

## 用 Android Vulkan 绘制 SpringBoard

在 Apple Silicon 上运行 XNU 和 iOS 的 launchd、backboardd、SpringBoard，Android 端运行 Vulkan 宿主。HVF 通过 ADB 转发 Metal 命令，XNU 将渲染结果送到显示缓冲，测试工具从中保存主屏幕截图。Android 应用的普通启动仍用原来的渲染选项。也可以使用[本机 Metal 启动入口](android-metal.md#用-metal-启动-ios)。

1. 在独立的构建目录按项目说明准备 iOS 16.5 20F66 系统文件。运行 `make fetch` 和 `SHARE=1 make images`。已有镜像请先保留原件。新版文件清单保留 QuartzCore、MetalPerformanceShaders 内的 MPSImage 和私有框架 SiriUICore、RenderBox、ActivityRingsUI 和 VectorKit 的 `default.metallib`，还保留 VectorKit 的 `metal_libraries/AlloyCommonLibrary.metallib`。测试会在启动前检查所需的库。`--widgets` 和 `--pipelines` 需要 ActivityRingsUI，`--pipelines` 还需要两份 VectorKit 库。普通 `--springboard` 可继续使用已有的四库系统盘。
2. 按 [Android 客体镜像构建说明](android-metal.md)构建，在 `build_host.py` 的两个 `--guest-*` 参数后加上 `--springboard-root "$PWD/userland/root"`。生成的 `assets/reims/springboard.bin` 包含独立的系统启动环境和签名驱动，沿用原有的 launchd 配置并补齐桌面所需的按需服务。使用生成的运行时构建调试 APK。
3. 在仓库根目录运行以下命令，替换设备序列号和实际 APK 路径。

```sh
work=$(mktemp -d)
python3 -B tools/reims/probe.py --springboard \
  --apk apk/com.hakios.vm/app/build/outputs/apk/debug/app-debug.apk \
  --ndk "$HOME/Library/Android/sdk/ndk/28.2.13676358" \
  --system-disk userland/system.apfs --android emulator-5574 \
  --out "$work/board"
open "$work/board/springboard.ppm"
```

脚本先用独立队列测试核对共享内存引用和分段提交的完成序号，并检查越界引用和错误序号会被拒绝。随后核对启动镜像和四个着色器库的 SHA-256，使用 APK 内的内核和启动盘。HVF 使用自身的启动参数和单个虚拟 CPU。驱动将 Apple GPU 能力限制到第三代，避开当前 Vulkan 后端不支持的像素顺序功能。验收会检查两个系统进程创建的 IOSurface、加速渲染器、Vulkan 绘制和命令完成状态。读到连续三帧有足够彩色像素的画面后，工具保存 1125 × 2436 的截图并检查颜色数量。该条件可排除黑屏和灰度锁屏，界面内容仍需人工核对。

验证小组件时，将命令中的 `--springboard` 换为 `--widgets`。测试最多等待 180 秒，直到天气和日历连续三帧显示内容，并且 FitnessWidget 的空环和填充圆环都已完成回读。脚本还会检查 `chronod` 创建了 IOSurface，并检查小组件相关进程的异常退出记录。此项针对 iOS 16.5 首次启动的默认浅色桌面布局，检查蓝色天气背景、浅色文字和日历各行的像素特征。日程文字必须延伸到卡片右侧，避免将截断的文字判为完整。首屏图标出现后，小组件可能仍需数十秒才能加载。

等待时若有新帧，每隔约 30 秒保存一张 `widgets-pending.ppm`，供超时后排查。若卡片一直空白，检查 `guest.log` 中的 `killing extension hanging on launch`。若文字被截断，确认已重新构建 Metal 启动镜像，启用了[全帧重绘](android-metal.md#天气和日历小组件)。若两张卡片均已显示，查看终端或 `guest.log` 中的 `[timeout] ActivityRingsUI readbacks`。`empty=0` 或 `filled=0` 表示还未收到对应的回读完成通知。通过后查看 `springboard.ppm` 核对文字。HVF 使用客体时钟，显示的日期可能与宿主不同。

测试在截图后结束虚拟机。转发器与 Vulkan 宿主都必须以 0 退出，且 `android.log` 中应依次出现 `gpu-host: device released` 和 `gpu-host: quiesced (clean)`。旧版宿主需[重新构建并打包](android-metal.md#核对-vulkan-宿主退出)。可在输出目录的 `guest.log` 和 `android.log` 核对。此项未覆盖 Android 本机 KVM 启动、交互、长时间运行或正常关机。

## 验证绘制失败和队列恢复

把上面的 `--springboard` 换为 `--draw-error`，并使用新的输出目录。测试会在同一条 Metal 队列上将 RGBA8 管线绑定到 BGRA8 颜色附件。第一次直接绘制，第二次在绘制前绑定顶点缓冲区，覆盖宿主批处理路径。两次提交都应失败，随后正常绘制并读回像素。

| 主队列序号 | 宿主记录 | iOS 侧检查 |
|---|---|---|
| 3、4 | 各一次 `status=3 error=1` | 每次完成回调只执行一次，回调和等待结束后都能读到 `MTLCommandBufferStatusError` 和 `MTLCommandBufferErrorInternal` |
| 5 | `status=0 error=0` | 核对 1,024 个像素和 2,048 个保护字 |

[宿主补丁](../tools/reims/draw-error.patch)通过现有命令缓冲区记录绘制失败，保留已有错误。它不回滚已经编码的命令，也不重试被拒绝的绘制。只有此测试允许两次 `Draw-AttachmentFormats` 拒绝。普通探针、管线库和桌面验收遇到运行时拒绝就会失败，即使之后能显示画面。Apple GPU 上 QuartzCore 的 BGRA 专用管线回退仍按下文单独检查。

## 验证 Metal 管线库

将上面的 `--springboard` 换成 `--pipelines`，另选一个新输出目录。该命令编译当前源码中的客体驱动和[管线库测试](../tools/reims/pipeline_test.h)，沿用 APK 中的 Android Vulkan 宿主。测试读取 iOS 16.5 20F66 系统盘中的三套管线库。启动桌面时则使用 APK 内的驱动，修改驱动后需重新打包。

| 框架 | 渲染描述符 | 内嵌 Metal 函数库 | 测试实际创建的管线 |
|---|---:|---:|---|
| QuartzCore | 1,079 | 451 | `PBGRAXm_A2Xhf` 和 22 至 24 条通用管线 |
| RenderBox | 15 | 7 | `34105000000000:1`、`34121e00000000:1` |
| ActivityRingsUI | 7 | 0 | 全部 7 个，包括 `ARUIRingsFillState` |

[加载器](../tools/reims/pipeline_library.mm)按长度和 SHA-256 核对 `pipelines.desc`，仅接受表中的三个版本。QuartzCore 和 RenderBox 的 `default.pipelinelib` 还需要核对配套的 `functions`。ActivityRingsUI 的 `ARUIPrecompiledPipeline.pipelinelib` 没有这个文件，所有函数直接来自框架的 `default.metallib`。

描述文件内的函数名、管线名、函数定义和渲染描述符分别位于第 1、3、5、7 号表，编号从零开始。客体 Metal 框架负责解码渲染描述符。驱动按函数引用查找同目录框架的 `default.metallib` 或读取 `functions` 中对应的 MTLB。两份 `functions` 文件中，MTLB 按函数定义的顺序紧密排列，RenderBox 的三个 `uber_vertex` 变体没有内嵌库，需要从描述文件读取整数常量进行特化。禁用运行时编译时，驱动拒绝缺少现成实现且尚未缓存的特化请求。Vulkan 后端仍需翻译 Metal 程序。

测试遍历全部 1,101 个名称，检查顶点和片元函数类型、颜色附件以及重复读取时的描述符独立性。表中最后一列列出了实际创建的状态。测试还检查文件缺失、长度正确但摘要错误、名称不存在、请求计算管线、禁止特化和 QuartzCore 通用管线的回退。成功时 `guest.log` 会出现 `reims: pipeline libraries verified`。这项测试没有逐条绘制全部管线。

### VectorKit 地图快照着色器

`--pipelines` 启动前会核对 `System/Library/PrivateFrameworks/VectorKit.framework` 内两份库的 SHA-256。客体用 `newLibraryWithData:error:` 加载它们，检查函数名唯一性，按名称取得每个函数并核对所属设备和各类型数量。

| 库 | 字节数 | 顶点函数 | 片元函数 | 计算函数 |
|---|---:|---:|---:|---:|
| `default.metallib` | 2,466,580 | 141 | 166 | 2 |
| `metal_libraries/AlloyCommonLibrary.metallib` | 46,569 | 5 | 8 | 0 |

[客体测试](../tools/reims/pipeline_test.h)用第二份库的 `Clear::clear_vertex` 和 `Clear::clear_fragment` 创建管线。测试先将 64 × 16 的 RGBA8 纹理清为不透明黑色，再用全屏三角形绘制从 (8, 2) 开始的 48 × 12 裁剪区。读回时，区内 576 个像素的 RGBA 应为 (255, 64, 191, 255)，区外 448 个像素应保持黑色。成功时 `guest.log` 记录 `VectorKit clear verified across 1024 pixels`。这里只执行了这一对函数的绘制，其余函数只验证加载和查找。

在 `--springboard` 测试中，日志必须确认 QuartzCore 创建了命名管线。`--widgets` 还要求 RenderBox 创建命名管线、FitnessWidget 向 launchd 报到，并检查天气、日历和活动圆环的像素。即使命令缓冲区返回成功，宿主报告 `rt-refused-metal` 或缺少管线状态也会让测试失败。

### QuartzCore 通用管线

QuartzCore 有 24 条管线使用 `fixed_vert_lph_gen` 和 `fixed_frag_lph_cpf`，每种格式各有双附件和三附件版本。在 Apple M4 Pro 上通过 API 35 ARM64 模拟器测试时，预编译第一条通用管线会让下一次创建请求超过客体的 10 秒等待时间。[Vulkan 宿主补丁](../tools/reims/quartz-on-demand.patch)保留创建状态时的着色器翻译和验证，让运行时在第一次绘制时创建这对着色器的 Vulkan 管线。其他着色器仍按原流程预编译。更新时需重新打包宿主和客体。

`--pipelines` 对 24 条通用管线逐一请求 Metal 状态。其中 22 条必须成功，包括格式 551 和 553 各自的双附件和三附件版本。BGRA8（80）的两个版本由 [Vulkan 宿主](../tools/reims/quartz-cache.patch)根据设备和缓存状态分别决定。

`--springboard` 和 `--widgets` 要求日志中出现桌面启动实际请求的 9 条非 BGRA8 通用管线的创建记录，包括 `P0551Xm_A2Xghfc`，另须核对 BGRA8 双附件版的处理结果。只有 BGRA8 且宿主确认缓存不可用时才允许出现 `Metal failed to load render pipeline`。特化版本构建失败仍会中止测试。

### BGRA8 首次绘制

API 35 ARM64 模拟器在 Apple M4 Pro 上使用 KosmicKrisp。跟踪 `PBGRAXm_A2Xghfc` 的首次绘制时，带输入附件和不带输入附件的两次 `vkCreateGraphicsPipelines` 在 180 秒的观察期内均未返回，客体等待上限为 10 秒。禁用 Vulkan 编译优化也未能让桌面在时限内启动。

客体会把双附件版和三附件版都交给宿主。`android.log` 中的 `QuartzCore BGRA attachments=2` 或 `attachments=3` 记录对应决策。

| 模式 | 行为 |
|---|---|
| `on-demand` | 非 Apple GPU 与其他通用管线一样，在首次绘制时编译 |
| `cached` | Apple GPU（Vulkan 厂商 ID `0x106b`）可直接使用已有管线，或驱动无需编译即可创建所需的主图形管线 |
| `miss` | Apple GPU 需要编译或仍在创建管线，让 QuartzCore 选择特化版本 |

[运行时](../tools/reims/pipeline-cache.patch)查询时设置 `VK_PIPELINE_CREATE_FAIL_ON_PIPELINE_COMPILE_REQUIRED_BIT`，检查默认光栅状态下的拓扑、输入附件和纹理缓冲区变体。其他 Vulkan 错误仍会导致测试失败。[宿主](../tools/reims/host-cache.patch)只识别专用的缓存未命中标记，记录 `render pipeline requires compilation` 并在向客体回复前清除该标记。更新时需一起重新构建宿主、客体驱动和 APK。

本次模拟器冷启动中两个版本均为 `miss`，22 条通用管线成功创建，另外两条回退。临时测试构建在同一设备上强制使用 `on-demand` 时，24 条管线均成功创建 Metal 状态。该测试没有验证非 Apple GPU 上的实际首次绘制，也没有验证这两条通用管线的完整像素输出。运行 `python3 -B tools/reims/test_bgra.py` 可离线检查两种附件数量的决策、创建与回退记录是否相符。

### 跨会话复用

Android 本机宿主会[保留翻译和管线缓存](android-metal.md#复用着色器和-vulkan-管线缓存)。HVF 联合测试默认使用一次性目录。一次对照实验中，给两个独立 Android 图形宿主传入同一个起初为空的 `HAKIOS_REIMS_CACHE` 目录，分别启动 SpringBoard 并检查实际显示帧。

| 运行 | 新翻译模块 | 从缓存加载模块 | 读取渲染记录 | 提交显示帧 |
| --- | ---: | ---: | ---: | ---: |
| 首次 | 119 | 113 | 0 | 50 |
| 再次 | 8 | 195 | 80 | 70 |

两次启动的绘制工作量不同，帧数仅用于确认持续显示。两次 `PBGRAXm_A2Xghfc` 都返回 `miss`，QuartzCore 均使用特化管线。保存已编译的管线不会生成驱动从未编译过的 BGRA8 通用管线。

### 扩展色域 sRGB 颜色附件

[XR sRGB 补丁](../tools/reims/xr-srgb-fetch.patch)让 Vulkan 用无符号整数附件保存颜色编码。清屏时按格式打包，片元函数通过输入附件原位读取后，按通道解包并把带符号的 sRGB 色值还原为线性值。透明度单独解码。着色器在每次写入时量化，连续绘制的精度可能与 Metal 在片上保留半精度值的结果不同。

| Metal 格式 | Vulkan 图像 | 透明度 |
|---|---|---|
| 551 · `RGB10A8_2P_XR10_sRGB` | `R32G32_UINT` | 第二个字的低 8 位 |
| 553 · `BGRA10_XR_sRGB` | `R16G16B16A16_UINT` | 第四个分量的高 10 位 |
| 555 · `BGR10_XR_sRGB` | `R32_UINT` | 固定为 1 |

[XR sRGB 采样补丁](../tools/reims/xr-srgb-sampling.patch)允许上述三种格式的渲染目标同时声明 `MTLTextureUsageShaderRead`。运行时根据纹理所在的着色器阶段、槽位和格式选择管线变体，使用无符号整数图像读取编码值。线性采样先解码各个相邻像素，再对线性值插值。计算着色器的 `read` 可以直接读取指定坐标的像素。

此路径限于单采样 2D 纹理。551 需要私有存储，并声明渲染目标或着色器写入用途。553 和 555 支持共享或私有存储，也可以单独声明着色器读取用途。着色器访问需要默认通道顺序并直接绑定纹理槽。数组、间接资源访问、堆纹理、固定功能混合及 IOSurface 导入仍未覆盖。更新后需重新构建 Vulkan 宿主、测试着色器库和 APK。

`--pipelines` 对每种格式创建两个同格式的颜色附件，外加一个 `R32Float` 输出。[测试着色器](../tools/reims/xr_fetch.metal)保留顶部两行的清屏色，绘制其余 14 行，再轮流读取两个附件的八个通道。[客体](../tools/reims/xr_fetch_test.h)对照量化后的参考值，每种检查 128 个清屏像素和 896 个绘制像素，绝对误差上限为 0.00012。测试覆盖负值、接近零的值、超过 1 的值以及透明度。它验证了这些格式的读写，QuartzCore 自带的着色器另行检查管线状态创建。

每种格式还会在下一个命令缓冲区重用这两个纹理。片元函数在四个像素中心的中点采样，右侧和底部按边缘值延拓。计算函数按整数坐标读取。客体分别核对 1,024 个四点平均值和 1,024 个单点值，沿用上述误差上限。即使命令报告完成，测试也会检查像素和宿主的翻译拒绝记录。

### XR sRGB 着色器写入

[写入补丁](../tools/reims/xr-srgb-write.patch)允许上述三种格式声明 `MTLTextureUsageShaderWrite`，可同时声明 `MTLTextureUsageShaderRead` 和 `MTLTextureUsageRenderTarget`。运行时按每个槽的访问方式选择图像视图。计算或片元函数写入时，通过 Vulkan 存储图像把浮点颜色编码为对应的整数格式。采样时仍按原来的读取路径解码。同一张纹理的 `access::read_write` 支持计算着色器读取并更新自己负责的像素。

创建可写纹理要求设备支持对应整数格式的 `VK_FORMAT_FEATURE_STORAGE_IMAGE_BIT`。缺少此能力时拒绝创建，原有的渲染目标与采样用途仍可单独使用。纹理格式缓存按存储模式区分条目，避免共享纹理复用私有纹理的结果。

`--pipelines` 和下方的原生 Metal 程序共用[写入测试](../tools/reims/xr_write_test.h)及[着色器](../tools/reims/xr_write.metal)。计算函数写入第一张纹理，再原位交换颜色通道。片元函数采样这张纹理，将通道恢复原序写入第二张纹理，并输出一个通道到独立的 `R32Float` 附件。每种格式在三个阶段各回读 1,024 个 RGBA 像素，另核对 1,024 个附件值。输入覆盖负值、高于 1 的颜色和透明度量化。写入 0.5 的透明度时，551、553、555 的期望回读值分别是 128/255、0.5、1。绝对误差上限为 0.00012。

### XR sRGB 纹理上传与回读

[传输补丁](../tools/reims/xr-srgb-transfer.patch)让 553 和 555 沿用常规纹理的字节传输路径。553 每像素占 8 字节，按蓝、绿、红、透明度排列，每个分量占 16 位的高 10 位。555 每像素占 4 字节，从低位起依次存放蓝、绿、红各 10 位。拷贝直接保留编码值，只有着色器访问时才做颜色转换。551 在 Metal 上使用两个平面，Vulkan 图像的字节布局不同，仍不开放共享存储。

[传输测试](../tools/reims/xr_transfer_test.h)在原生 Metal 和 Android 的 `--pipelines` 模式下执行以下步骤。

1. 对 128 × 32 的共享只读纹理调用 `replaceRegion`，填充第 1 层 mip 的 64 × 16 像素，再从 (5, 3) 开始覆盖 37 × 9 像素。用 `getBytes` 核对整层数据，包含覆盖范围外的像素。
2. 通过 blit 把这一层拷贝到私有只读纹理，再经过共享缓冲区拷贝到可读写的共享纹理。检查缓冲区开头 256 字节、每行有效数据和 768 字节行距内的填充。
3. 计算着色器读取私有纹理，并对共享纹理执行原位通道交换。每种格式核对 1,024 个线性 RGBA 值，包含负值和高于 1 的颜色。命令完成后，再用 `getBytes` 逐字节核对 GPU 写回的编码。

### XR sRGB 跨 mip 层采样

[三线性过滤补丁](../tools/reims/xr-srgb-mip.patch)支持上述三种格式的常量采样器和直接绑定到槽位的运行时采样器。计算和渲染编码器将运行时采样器的 `lodMinClamp` 和 `lodMaxClamp` 作为两个浮点数传入着色器，保留小数边界。着色器把采样层级转为半精度，限制到采样器和纹理允许的范围，再把小数部分向下截到 1/64。每层先对解码后的颜色做双线性过滤，再按权重混合两层结果。这个过程会产生浮点舍入误差。

`--pipelines` 使用[共享测试](../tools/reims/xr_mip_test.h)逐层绘制从 64 × 64 到 1 × 1 的七层纹理。红、绿随行列交替，蓝色和带透明度格式的 alpha 随层级改变。计算着色器分别用常量采样器和范围为 0.75 至 4.25 的运行时采样器各采样 2,048 次。片元着色器再用同一个运行时采样器绘制 2,048 个像素。CPU 按坐标和层级独立计算期望值，检查层级越界、半精度舍入边界、层间权重及边缘延拓，绝对误差上限为 0.000125。测试使用显式层级，未核对由屏幕导数推算的隐式层级。

在项目根目录可编译并运行[原生 Metal 对照程序](../tools/reims/xr_mip_native.m)。

```sh
xcrun clang -fobjc-arc -Wall -Werror -framework Foundation -framework Metal \
  tools/reims/xr_mip_native.m -o "$TMPDIR/xr-mip-native"
MTL_DEBUG_LAYER=1 "$TMPDIR/xr-mip-native" tools/reims
```

Apple M4 Pro 上，553、555 的七层结果与 CPU 参考一致。551 的多层纹理能创建，但直接读取与过滤采样都未能稳定还原绘制的颜色。因此原生程序默认只验证 551 单层时的层级限制。在最后一条命令末尾加上 `--full-551` 可额外运行 551 七层测试，结果不符时返回失败。Android Vulkan 上的 551 多层混合沿用其他两种 XR sRGB 格式的层级规则，通过了七层 CPU 对照，仍需在能可靠读回该格式的 Apple 设备上复核。

### 五个 Vulkan 输入附件

`Pb3a8Xmw_A3Xghfc` 的前两个颜色附件都是双平面格式 550（`RGB10A8_2P_XR10`），第三个是 `R32Float`。Vulkan 先放三个颜色平面，再放两个透明度平面。原先固定使用四个输入位置，片元着色器读不到第二个透明度平面。没有附件反馈循环的设备会在创建管线时报告 `FramebufferFetch` 错误。

[输入附件补丁](../tools/reims/input-attachments.patch)分别检查每个着色阶段、每个描述符集的输入附件上限，包括启用绑定后更新时的限制，再与颜色附件上限及 Metal 的 8 个位置取最小值。着色器翻译、描述符集、渲染通道和绘制时的绑定使用同一上限。仅提供四个位置的设备仍只能通过这条路径读取前四个位置。`--pipelines` 要求第五个位置也能读取。更新后需重新构建宿主、测试着色器、客体驱动和 APK。

测试分别验证 QuartzCore 的真实命名状态和[同格式的绘制](../tools/reims/xr_fetch_test.h)。[测试着色器](../tools/reims/xr_fetch.metal)先在 64 × 16 的纹理上写入随行列变化的颜色、透明度和像素序号，再在同一渲染通道内读回五个输入，将结果编码到第三张纹理。客体逐像素核对 1,024 个浮点结果。这个测试覆盖了两个透明度平面的绑定和读取，未覆盖 QuartzCore 原始着色器的全部运算或扩展色域的精度。

APK 将附件读取与采样测试打包到 `xr_fetch.metallib`，着色器写入测试打包到 `xr_write.metallib`，避免宿主自检使用的 `check.metallib` 超过单条控制命令的长度限制。默认自检还会加载[视频采样着色器](../tools/reims/video.metal)编译成的 `video.metallib`。仅 `--pipelines` 需要两个 XR 库，测试脚本对加载的每个文件分别核对 SHA-256。

### RenderBox 双平面颜色附件

RenderBox 的 `34121e00000000:1` 会读取颜色附件 0 已有的像素。Metal 格式 542（`RGB8_444_2P`）用一个字节存绿色，另一个平面的两个字节依次存蓝色和红色。渲染期间，运行时使用同尺寸的 RGBA16Float 图像保存各通道。[转换器补丁](../tools/reims/rgb444-fetch.patch)让片元函数从这张图像原位读取当前像素，沿用 Vulkan 输入附件或受支持的片上读取路径以及绘制间的同步。此支持限于单采样、浮点读取且能生成原位读取代码的管线。不具备该能力时仍会拒绝管线，其他双平面格式的限制保持不变。

`--pipelines` 分别验证 RenderBox 命名管线创建和[双平面像素读写](../tools/reims/rgb444_test.h)。后者使用 APK 内的[测试着色器](../tools/reims/check.metal)，需要重新构建 Vulkan 后端、驱动和 APK。第一轮在 64 × 16 的 `444f` IOSurface 上画出左红右绿，再在同一渲染过程中读取原颜色并轮换通道，结果应为左蓝右红。第二轮从两张平面重新加载并再次轮换，结果应为左绿右蓝。每轮完成后，测试锁定 IOSurface，按各自的行跨度比对两个平面的每个像素。两轮都通过时 `guest.log` 出现 `RGB444 fetch and reload verified across 2048 pixels`。

`--widgets` 还会检查 `guest.log` 中的 `RenderBox RGB8_444_2P pipeline created: 34121e00000000:1`，并要求 `android.log` 记录实际写入格式 542 的纹理。Mac HVF 连接 API 35 ARM64 模拟器时，两次冷启动分别记录 10 次和 8 次写入，天气和日历通过了连续三帧的像素检查。

### 活动圆环的索引绘制

用同一份含 ActivityRingsUI 着色器的系统盘对照验证。原加载器会因缺少 `functions` 返回空管线，宿主只打印一次 `a draw with no pipeline state set`，但汇总计数为 `rt-refused-metal 18`。在测试中跟踪命令队列，修复后 12 次使用 180 个索引、3 次使用 6 个索引、3 次使用 42 个索引的绘制都绑定了管线，宿主未再报告拒绝。

### 活动圆环的像素回读

默认首屏显示天气和日历，FitnessWidget 会在后台生成圆环纹理。只有 `--widgets` 会启用[圆环回读](../tools/reims/ring_readback.hpp)。转发器在每个 Metal 会话内跟踪 `ARUIRingsEmptyState` 和 `ARUIRingsFillState`，识别向同一张 BGRA8 纹理提交的三次 180 索引绘制。它跟随扩展自身的纹理到缓冲区复制命令，核对目标缓冲区在共享堆中的范围，等对应的命令缓冲区完成后再取像素。

转发器将完整纹理写入文件并刷新后，才会在成功的队列创建或门铃应答末尾附上一个字节的[累计进度](../tools/reims/widget_capture.h)。两种纹理可以按任意顺序完成，也可以来自不同会话。若天气和日历先满足要求，HVF 会记录 `[widgets] waiting for ActivityRingsUI readbacks`。只要画面保持稳定，收到两种通知即可截图，无需再提交一帧。成功时 `guest.log` 会记录 `[ok] ActivityRingsUI empty and filled readbacks complete`。普通 `--springboard` 不传输这个字节。

输出目录的 `rings.bgra` 按完成顺序保存每次回读。每条记录以一个字节 `E` 或 `F` 开头，后面是 258 × 258 个紧密排列的 BGRA 像素。测试要求两种记录都出现，逐张检查三圈的颜色、透明度、圆心、间隙、背景和六条边缘的抗锯齿覆盖。边缘允许 1.5 像素的偏差，各通道允许 2 个量化级的误差。

| 管线 | 首次启动时的环内 BGRA | 首张纹理的透明度预览 |
|---|---|---|
| 空环 | 38, 38, 38, 38 | `rings-empty-alpha.pgm` |
| 填充 | 0, 0, 0, 255 | `rings-fill-alpha.pgm` |

Mac HVF 连接 API 35 ARM64 模拟器的 Vulkan 宿主，四次冷启动各读回三张空环纹理、一张填充纹理。另用临时转发器将填充通知推迟 6 秒，观察到 `empty=1 filled=0` 后继续等待，最终五份原始记录逐字节一致。完全屏蔽填充通知并在等待时向 HVF 发送 `SIGALRM`，测试按预期报出 `empty=1 filled=0`，未生成 `springboard.ppm`。

该测试覆盖 iOS 16.5 首次启动时的离屏纹理。它没有验证带用户健康数据的彩色圆环或圆环在桌面的最终合成。运行 `python3 -B tools/reims/test_ring_readback.py` 可以离线检查缺帧、截断、缺圈、颜色错误和边缘异常。

## 连接 Android 验证命令队列和回读

准备一个含启动镜像和 [Metal 宿主](android-metal.md)的调试 APK、启用硬件 Vulkan 的 arm64 Android 设备或模拟器，以及包含 [MiniReims](../xnu/files/iokit/Kernel/MiniReims.h) 的 XNU 内核。用 `adb devices` 查看序列号。内核按 [XNU 构建说明](../xnu/README.md)编译，已有旧源码树时可用 `xnu/apply.sh 新目录` 和 `XNU_SRC=新目录` 在独立目录构建。以下示例指定本地内核，若 APK 已包含相同内核可省略 `--kernel`。

```sh
work=$(mktemp -d)
python3 -B tools/reims/probe.py \
  --apk apk/com.hakios.vm/app/build/outputs/apk/p2-01/hakios-metal-panel-debug.apk \
  --kernel xnu-src/xnu-8796.121.2/BUILD/obj/DEVELOPMENT_ARM64_BCM2837/mach.development.bcm2837 \
  --ndk "$HOME/Library/Android/sdk/ndk/28.2.13676358" \
  --android emulator-5574 \
  --out "$work/connected"
```

脚本核对 APK 内三项上游版本、宿主文件和着色器摘要，通过 ADB 把宿主和本次编译的转发程序放入设备临时目录，测试结束后清理。Android 端打开 Vulkan 设备，检查协议和共享区描述符。启动器收到握手后映射 [256 KiB 控制区](../xnu/files/bsd/sys/hakios.reims.h)，并给本次启动加上 `hk_reims=1`。每次请求最多传 16 个标量和 16 KiB 结构数据，超时 10 秒后客户端停止接受请求。

## iOS 如何发现默认设备

[启动程序](../userland/src/disk_stage0.c)检测到测试盘上的 `/redwood/lib/Extensions/reims-graphics.bundle` 后，将所在目录以只读联合挂载方式叠加到 `/System/Library/Extensions`，保留系统原有扩展。[XNU 客户端](../xnu/files/iokit/Kernel/MiniReims.h)只在启动参数、握手版本和共享区大小校验通过后，才向 `IOAcceleratorES` 发布 `MetalPluginName=reims-graphics` 和 `MetalPluginClassName=RgfxMetalDevice`。

[探针](../tools/reims/probe.m)先检查驱动类尚未加载，直接调用 `MTLCreateSystemDefaultDevice()`。它要求系统加载对应的驱动包，返回有名称的 `RgfxMetalDevice`，且设备的 `registryID` 与加速器的 IOKit 注册表 ID 一致。第二次调用必须返回同一设备。

探针还验证同一进程重复打开 RGFX 被拒绝，并查询私有 RGBA8 纹理的大小和对齐。脚本比对 `guest.log` 和 `android.log` 中的三组布局值，检查两个正常退出的进程都用同一个纹理 ID 创建和销毁各自的纹理。API 35 模拟器在 Apple M4 Pro 上的实测输出节选如下，其他 GPU 的布局值可以不同。

```text
reims: plugin=present IOGPU=0x00000000
reims: device=RgfxMetalDevice name=Apple M4 Pro
reims: default=RgfxMetalDevice registry verified
reims: class=RgfxMetalDevice parent=IOGPUMetalDevice
reims: texture size=4096 alignment=128
reims: private texture 64x16 RGBA8
reims: queue created
reims: shared buffer written
reims: IOSurface GPU frame 0 verified
reims: blit verified
reims: event port sent
reims: child abrupt exited
reims: IOSurface CPU frame 1 and padding verified
reims: event survived exporter exit at 7
reims: IOSurface GPU frame 1 verified
reims: peer imported event at 7
reims: child normal exited
reims: IOSurface CPU frame 2 and padding verified
reims: cross-process GPU event notification at 19 verified
reims: parent buffer preserved
reims: 1024 compute results verified
reims: IOSurface GPU frame 2 verified
reims: panel swap 1 layers=1 display=1125x2436 completed
reims: panel swap 2 layers=2 display=1125x2436 completed
reims: 1024 pixels and 2048 guard words verified
reims: two commands waiting before cross-queue signal
reims: child patch exited
reims: IOSurface CPU frame 0 and padding verified
reims: child video exited
reims: child video-full exited
reims: cross-queue wait at 31 and ordered blits verified across 4096 bytes
reims: IOSurface partial blits, peer pixels and padding verified
reims: IOSurface NV12 and P010 luma, chroma and peer data verified across 8 planes
reims: 2048 RGBA8 and BGRA8 sRGB bicubic samples verified against linear-light reference
reims: 38912 argument buffer bicubic samples matched 152 direct textures
reims: 77824 argument buffer bicubic gathers matched 152 direct textures
reims: 58368 argument buffer bicubic selections matched 152 direct textures
reims: 77824 argument buffer texture branch results matched 152 direct textures
reims: 116736 mirrored bicubic gathers verified across 152 direct and indirect textures
reims: IOSurface 144 YCbCr, code and sRGB textures verified across 18432 reads, 18432 nearest, 36864 linear, 73728 mixed, 73728 anisotropic, 36864 bicubic samples and 73728 gathers
reims: IOSurface AVC verified 6 timestamps, 152064 NV12 bytes and 101376 Metal pixels
reims: IOSurface Core Media verified 6 AVCC samples, exact PTS, retained pixels and BT.709
reims: IOSurface VideoToolbox verified 6 retained frames, 2 synchronous handlers and suppressed output
reims: probe finished
reims: listener registration, isolation and port release verified
reims: session limit 8 verified
reims: session reopen and zero fill verified
Verified retained RGBA scanout and premultiplied BGRA overlay across both 1125x2436 frames
Verified IOSurface sharing, NV12 and P010 planes, YCbCr sampling, AVC, Core Media and VideoToolbox decode, deferred context close, cross-queue GPU events, three Metal clients, 32 Vulkan completions and the 8-session limit
```

父进程完成填充后保留队列和缓冲区，依次启动两个子进程。每个子进程独立创建默认 Metal 设备，完成填充、计算和离屏绘制。第一个在队列有命令等待另一进程发出信号时调用 `_exit`，第二个正常退出。脚本检查第一个子进程的宿主上下文退出时仍有计算绘制队列和事件监听队列待回收，第二个子进程复用同一槽位并获得新客户端 ID。父进程检查原有缓冲区，随后在原队列上完成计算和绘制。

三个进程使用相同的 [Metal 着色器](../tools/reims/check.metal)。[Android 转发程序](../tools/reims/relay_queue.hpp)逐个匹配提交与完成记录的对象 ID 和序列号。默认测试检查 32 条成功完成记录，核对三个 Metal 客户端的回读结果、父进程的跨队列等待，以及最后 20 次提交的视频平面回读、颜色采样和三组各六次的解码帧读取。启用 `--pipelines` 时，父进程额外提交两次 RGB444 绘制、一次五输入附件绘制、一次 VectorKit 清屏绘制，以及三种 XR sRGB 格式各自的绘制、跨命令缓冲区读取、跨 mip 层采样和着色器写入。553 和 555 各增加一次传输测试，其中两次上传和两次 CPU 回读通过独立的传输队列完成。脚本按队列 ID 分别核对父进程主队列的 43 条记录、传输队列的 8 条记录、发信号队列的 1 条记录和两个子进程各 3 条记录，共检查 58 条成功完成记录。两个模式都另外检查第一个子进程在退出时留下的一条等待命令。

| 提交 | iOS 端校验 |
| --- | --- |
| 填充 | 在 16 KiB 共享缓冲区中把前 4 KiB 从 `0x5a` 改为 `0xa7`，其他字节保持原值 |
| 计算 | CPU 每隔三个位置改写一个输入，GPU 执行 32 组、每组 32 个线程，1,024 个整数与 CPU 参考结果逐一相同 |
| 绘制及复制 | 全屏三角形覆盖 64 × 16 的 RGBA8 纹理，左半红、右半绿。复制到共享缓冲区的第二个 4 KiB 范围，后续 2,048 个保护值不变 |

运行时对 SIMD 组访问顺序、浮点非正规数和颜色转换给出兼容性提示。上述整数和纯色图案通过，其他着色器的精度仍需单独验证。

## 跨进程共享 Metal 私有纹理

应用用 `newSharedTextureWithDescriptor:` 创建私有纹理，用 `newSharedTextureHandle` 获取句柄，接收方用 `newSharedTextureWithHandle:` 重新打开。每次创建句柄时复制当时的标签。句柄和打开的纹理都可以在创建进程退出后继续使用。应用仍需安排好写入和读取的先后顺序。

[Android 宿主](../tools/reims/host-texture.patch)只在设备提供 `RGFX_FEATURE_EXT_SHARED_TEXTURE_NAMES` 时启用这个接口。一次创建分配一张 Vulkan 纹理，各进程分别获取指向它的视图和自己的资源 ID。跨进程传递的内容是句柄，像素保留在设备上。共享纹理要求 `MTLStorageModePrivate`，需要 CPU 映射或视频平面时请使用下节的 IOSurface 路径。

[客体句柄](../tools/reims/texture_port.hpp)是 `MTLSharedTextureHandle` 的子类。它在 NSXPC 中传递设备注册 ID、标签和 Mach 发送权。普通文件归档无法保存这项权限。[XNU](../xnu/files/iokit/Kernel/MiniReims.h)检查调用进程持有的端口、加速器、对象类型和当前上下文。事件端口不能用来打开纹理，反之亦然。内核最多同时保留 1,024 个纹理名称。最后一个发送权消失时通过独立控制通道注销名称，已有视图按各自的生命周期释放。

重新构建配套的内核和 Metal APK 后，运行下方的 Android 联合自检，或运行 [Android 本机客体自检](android-metal.md#构建-android-本机的客体自检)。[探针](../tools/reims/probe.m)在三个进程中各读回 1,024 个像素。

1. 创建者在进程内用 [NSXPC 匿名连接](../tools/reims/texture_test.h)编解码句柄，核对设备和两次创建时不同的标签。它把解码出的端口发给父进程，绘制红绿两半，确认像素后带着仍在等待事件的命令退出。
2. 父进程在创建者退出后打开纹理，再通过 Mach 发送权交给第二个子进程。后者读回原图，用两次 GPU 拷贝交换左右两半。
3. 父进程在第二个子进程退出后，从原先打开的视图读回交换后的图像。验收核对宿主对同一名称的一次导出、两次导入和一次释放。

此测试覆盖 64 × 16 的 RGBA8 二维私有纹理。跨进程传输直接使用 Mach 端口，NSXPC 编解码另在同一进程内验证。[Luma 跨进程测试](#通过-nsxpc-共享前台应用的画面)另用 670 × 730 的 BGRA8 私有纹理验证独立服务与应用之间的 NSXPC 传输。其他纹理布局和 Android KVM 真机仍待验证。

## 跨进程 IOSurface 纹理

[自检程序](../tools/reims/probe.m)用 `IOSurfaceCreateMachPort` 把同一张图像的发送权传给两个子进程。每个进程用 `newTextureWithDescriptor:iosurface:plane:` 创建自己的 Metal 纹理。图像是 64 × 16 的单平面 RGBA8，每行 256 字节像素后留出 64 字节填充，初值为 `0xab`。

| 阶段 | 检查 |
| --- | --- |
| 初始帧 | 父进程先创建纹理，再用 CPU 写入随坐标变化的图案。父进程和第一个子进程分别用 GPU 回读全部 1,024 个像素 |
| 第一帧 | 第一个子进程把左红右绿的绘制结果复制到共享图像，等命令完成后直接退出。父进程用 CPU 检查像素、填充和版本号，第二个子进程用 GPU 读取该帧 |
| 第二帧 | 第二个子进程交换左右两半后写回。父进程再次检查 CPU 数据和版本号，复用最初的 Metal 纹理从 GPU 回读左绿右红的结果 |

各进程共享 IOSurface 的 CPU 内存，分别持有 GPU 副本。其他进程通过图像版本号判断是否需要刷新副本。这条路径需要配套重建 XNU、客体驱动和自检程序。

### CPU 等待 Metal 写回

[客体驱动](../tools/reims/ios-surface.patch)按队列和命令序号向 XNU 登记待写入的图像。受事件阻挡的命令在解除等待并调度后登记。如果完成回报先到达，写回线程会在复制前补登记。[内核](../xnu/files/iokit/Kernel/MiniIOSurface.cpp)每次登记将版本号加二。只有版本变化恰好对应本次登记时，进程私有副本才沿用当前内容。写回线程直接复制像素，随后通知内核，避免申请一个要等自己完成的 CPU 锁。

有已登记的写入时，普通 `IOSurfaceLock` 等到所有相关队列的写入都已完成，最长等十秒。超时返回 `kIOReturnTimeout`。带 `kIOSurfaceLockAvoidSync` 的请求立即返回 `kIOReturnCannotLock`。失败和只读操作均不改变版本号。这个同步机制不提供 CPU 线程间互斥，直接读取映射内存也不会触发等待。

Android 自检和 HVF 联合测试都在提交绘制后立即用只读锁读取 [BGRA 叠加层](#双图层显示)，检查版本号和全部 1,024 个像素，解锁后才调用 `waitUntilCompleted`。只等命令完成再读取会掩盖过早返回的问题。

HVF 的[会话测试](../tools/reims/session_test.m)还用两条队列登记三笔写入。子进程通过 Mach 端口取得图像，检查非阻塞读写都会失败，然后用普通只读锁等待。父进程分别完成两条队列上的第一笔写入，确认读者仍在等待，写入 1,024 个像素后再完成剩余的一笔。客户端关闭时会清理另一笔尚未完成的写入，随后 CPU 可再次加写锁。`--pipelines` 额外等待一次十秒超时，核对失败后版本号和待写入状态均未变化。

### 等待期间的局部写回

[跨队列等待](#跨队列等待)还使用另一张相同布局的 IOSurface。父进程先将整张图填成 `0x68`，再提交等待事件的命令。第三个子进程只用 CPU 写入随坐标变化的图案和 `0xab` 填充。父进程以只读方式核对版本号、像素和填充后才允许 GPU 继续执行。

| 拷贝来源 | 目标起点 | 宽 × 高 | 预期结果 |
| --- | --- | --- | --- |
| 缓冲区 | (5, 3) | 13 × 7 | 写入与旧副本相同的 `0x68`，覆盖子进程的图案 |
| 带选项参数的缓冲区拷贝 | (57, 14) | 7 × 2 | 写至右下角，保留行尾填充 |
| 纹理 | (14, 7) | 8 × 3 | 红色覆盖与第一块重叠的 4 × 3 区域，并延伸到其右侧 |

旧驱动回写整张图，左上角从子进程写入的 `0xff123400` 变回了 `0x68686868`。现在命令缓冲区记录目标平面和各行的字节范围，完成时只复制这些范围。CPU 取得和释放写锁时各将版本号加一。子进程先写了图案，之后 GPU 登记写入又将版本号加二。这时版本号比父进程副本记录的值多四，驱动会在下次使用纹理时重新加载共享内存，保留拷贝范围以外的图案。自检先核对共享内存的 1,024 个像素和 1,024 字节填充，再用原纹理的 `getBytes` 核对所有像素。

局部写回适用于进程私有副本上有明确范围的二维原始纹理拷贝。若同一命令对同一张图还有无法确定写入范围的操作，例如通过偏移视图写入，则仍按整张图写回。测试用事件确定写入顺序，尚未覆盖同时写入同一像素或零拷贝。

### NV12 和 P010 双平面写回

[视频平面自检](../tools/reims/video_planes_test.h)创建四张 54 × 18 的 IOSurface，使用内核按像素格式推导的布局。亮度平面为 54 × 18，交错色度平面为 27 × 9。NV12 每行 54 字节数据和 10 字节填充。P010 每个分量占 16 位，有效的 10 位在高位，每行 108 字节数据和 20 字节填充。

| 像素格式 | 范围 | 渲染附件 | 清除后应读到的分量值 | 保留的平面 |
| --- | --- | --- | --- | --- |
| `420v` | 视频 | RG8Unorm | Cb 85、Cr 170 | 亮度 |
| `x420` | 视频 | R16Unorm | Y 640 | 色度 |
| `420f` | 全范围 | R8Unorm | Y 96 | 色度 |
| `xf20` | 全范围 | RG16Unorm | Cb 256、Cr 768 | 亮度 |

GPU 等待共享事件期间，两个只使用 CPU 的子进程通过 Mach 端口取得图像，分别写入视频范围和全范围的测试图案。父进程在发信号前检查两个平面，再在渲染后检查共享内存。随后主队列用一条新命令将八个纹理复制到每行 256 字节的缓冲区，核对像素、行尾和缓冲区剩余空间。旧版渲染写回曾把 `420v` 未参与绘制的亮度首字节从 `0x10` 改回零。

在驱动使用进程私有副本时，上表四种直接绑定到单个平面的纹理只写回目标纹理覆盖的行和有效字节。CPU 的 `replaceRegion` 直接更新指定平面上的矩形，后续访问按 IOSurface 版本号刷新副本。测试在同一次写锁内读取纹理、改动另一平面和行尾、替换三个像素，并在解锁后重新读取纹理。

### 双平面视频采样

[宿主补丁](../tools/reims/video-plane-conversion.patch)按 IOSurface 的像素格式区分视频范围和全范围，读取 `IOSurfaceYCbCrMatrix` 选择 BT.601、BT.709 或 BT.2020。未指定时使用 BT.601。[着色器转换器](../tools/reims/video-plane-formats.patch)把两个平面分别绑定为单通道和双通道纹理，按下表的 Metal 格式返回转换后的 RGB、归一化的 Cr、Y、Cb 或经过 sRGB 解码的线性 RGB。三种视图的透明度均为 1。

| 采样 | 位深 | 视频范围 | 全范围 | RGB 转换 | 原始分量 | sRGB 解码 |
| --- | --- | --- | --- | --- | --- | --- |
| 4:2:0 | 8 | `420v` | `420f` | 500 | 540 | 520 |
| 4:2:0 | 10 | `x420` | `xf20` | 505 | 543 | 525 |
| 4:2:2 | 8 | `422v` | `422f` | 502 | 541 | 522 |
| 4:2:2 | 10 | `x422` | `xf22` | 506 | 544 | 526 |
| 4:4:4 | 8 | `444v` | `444f` | 503 | 542 | 523 |
| 4:4:4 | 10 | `x444` | `xf44` | 507 | 545 | 527 |

[sRGB 补丁](../tools/reims/video-plane-srgb.patch)为每个像素保留颜色矩阵运算的整数和。加 512 后右移 10 位，再限制到 0 至 8,192，得到各通道的编码值。着色器使用 metal2vulkan 已有的 513 个 sRGB 曲线节点，每 16 个编码值对应一个区间。每个区间的起始值和增量打包在一个 32 位字中，插值后按最接近的整数舍入，恰好在中间时取偶数。最大编码值使用最后一个区间的右端点。这样可以在过滤前对每个像素独立解码。

这里的双平面 IOSurface 纹理只有一个 mip 层级。[过滤补丁](../tools/reims/video-plane-linear.patch)按放大过滤器（`magFilter`）选择最近邻或双线性采样。即使缩小过滤器（`minFilter`）使用另一种算法，或者采样器启用了 mip 过滤，选择也相同。编译期和运行时采样器均只检查 `MAG_LINEAR`。启用各向异性时也先还原完整像素，避免 Vulkan 分别过滤亮度和色度后再做颜色转换。普通纹理沿用设备采样器。

双线性采样的坐标按亮度平面大小换算到像素坐标，每轴的小数权重四舍五入到 1/256。转换器先重建四个相邻像素各自的色度并执行颜色转换，再混合四个结果。这能保留单个像素的颜色截断效果。如果两次取样落到同一边缘像素，该轴只保留一次取样的权重。

每个像素的二维整数权重为两个方向的权重之积，四项合计 65,536。普通 RGB 视图以 2,048 为满量程，sRGB 视图以 8,192 为满量程。两者的每项乘积均右移 7 位后求和，再四舍五入除以 512。8 位和 10 位原始分量视图分别以 4,080 和 4,092 为满量程，每项乘积右移 4 位后求和，再四舍五入除以 4,096。最后将结果归一化。最近邻采样直接读取目标像素。

[颜色自检](../tools/reims/video_color_test.h)用 12 种 IOSurface 像素格式和 4 种矩阵设置生成 48 张 16 × 8 图像。每张图像依次绑定三种视图，对所有像素执行一次整数坐标读取、一次最近邻采样、两次线性采样、四次混合过滤采样、四次启用各向异性的采样、两次双三次采样和四次四点读取，共 331,776 个四通道结果。[着色器](../tools/reims/video.metal)使用小数坐标覆盖半步舍入和图像边界。线性过滤测试中，编译期采样器使用边缘钳位，运行时采样器使用零边界，线性采样时加上 (1, −1) 像素偏移。混合测试在两类采样器中分别交换放大与缩小过滤器，并显式指定 `level(-1)` 和 `level(3)`。各向异性测试用编译期采样器指定 2 倍和 8 倍上限，用运行时采样器指定 4 倍和 16 倍上限。两类采样器都覆盖显式层级以及横向跨 4 个像素、纵向跨 1 个像素的梯度。原始分量视图在零边界模式仍钳位到边缘。除双三次过滤外，两种 RGB 结果均精确比较，原始分量允许的绝对误差为 0.000002。

在 Apple Silicon 上可以从仓库根目录运行[原生 Metal 对照](../tools/reims/video_native.m)。原生程序和 iOS 自检使用相同的着色器和 CPU 计算公式。macOS 显式提供两个平面的行跨度和偏移，iOS 由内核根据像素格式推导布局。

```sh
work=$(mktemp -d)
xcrun clang -fobjc-arc -Wall -Wextra -Werror -framework Foundation -framework Metal -framework IOSurface \
  tools/reims/video_native.m -o "$work/video-native"
"$work/video-native" tools/reims/video.metal
```

10 位分量存放在 16 位字的高 10 位。Apple M4 Pro 上另测了 24 种运行时采样组合。两个方向的混合过滤分别搭配三种 mip 模式（关闭、最近邻、线性）和四个显式层级（−1、0、1、3），结果均符合放大过滤器的计算值。

在 M4 Pro 上将最大各向异性分别设为 1、2、4、8、16，测试显式层级 −1、0、3 和三个以像素为单位的梯度组合（0.5 × 0.5、4 × 1、4 × 4）。对边缘与零边界采样器分别使用默认和线性 mip 过滤，共 60 组，均通过。

用相同的着色器和客体镜像对比 `ddf7092` 的两个图形库时，旧版在 `420v` 的 RGB 视图第一个像素就出现偏差。8 倍各向异性上限、4 × 1 梯度下，红色通道为 0.28991392，原生值为 0。修正后，Apple M4 Pro 原生 Metal 和 API 35 ARM64 Android 模拟器上的两次 TCG 客体自检均通过。每轮包含 73,728 个 sRGB 结果。第二次启动时，宿主从缓存读取 9 份着色器记录，无需重新翻译。验证范围限于计算着色器的直接纹理绑定，不含打包的 10 位格式、sRGB 渲染目标或实际含多个 mip 层级的纹理。

#### 双三次过滤

[双三次过滤补丁](../tools/reims/video-plane-cubic.patch)支持直接绑定的双平面视频纹理使用编译期 `filter::bicubic` 采样器。每个方向按 1/256 像素定位，先从亮度和色度平面还原 4 × 4 个像素，再对各自的 RGB、原始分量或线性 RGB 使用 Catmull-Rom 权重求和，结果限制在 0 到 1。任一方向小于 4 个像素时使用中间四点的双线性过滤。

- 4:2:0 和 4:2:2 在重复寻址时钳位到边缘，4:4:4 则回绕。零边界下原始分量仍取边缘，RGB 和 sRGB 越界取黑色。透明度保持 1。
- 对普通纹理的 mip 视图，重复寻址时是否忽略显式偏移还取决于父纹理大小。当视图该轴长为 2 或 4、父纹理该轴长不是 2 的幂时，运行时在 `BicubicTexels` 的高两位按轴标记。着色器只在重复寻址时使用标记，计算过滤结果前会移除它们。
- 自检在每个像素测试边缘钳位，以及横向重复、纵向零边界配合 (1, −1) 偏移。CPU 逐点计算参考值，每个通道允许的绝对误差为 1/2048。双三次结果使用浮点加权，可能与 Apple GPU 内部的量化有微小差异。

同一份测试着色器和客体镜像在 Android 15 ARM64 模拟器上只替换两个图形库进行对照。旧库在创建 `hakios_video` 管线时报告 `IdentityDomains / TextureState`。更新后，M4 Pro 原生 Metal 和模拟器的两次 TCG 自检均通过，每轮包含 36,864 个双三次采样结果。第二次启动复用了 9 份着色器记录。普通纹理另用转换器的解释器测试 4 × 4 视图，父纹理宽高分别取 16 或 17，四种组合均通过。

上述误差限用于这组测试坐标。另测横向重复、纵向零边界且不加偏移时，M4 Pro 对 `444f` 的一个绿色通道返回 0.77734375，浮点参考值为 0.77787310，差约 0.00053。尚未在 Android 真机上验证。

#### 四点读取

Metal 的 `texture2d.gather` 从相邻的 2 × 2 个像素提取同一个通道，按左下、右下、右上、左上的顺序返回四个值。[转换器](../tools/reims/video-plane-linear.patch)用与双线性采样相同的方式确定这四个像素的位置，分别还原各点的颜色，保留四个独立的通道值。

对每个轴，将归一化坐标乘以该轴的像素数得到 `x`。先取 `q = floor(256 × x + 0.5) − 128`，再取 `floor(q / 256)` 作为起点，最后加上着色器给定的整数偏移。所以在像素中心前 1/512 像素就会切换到下一组四点。直接对 `x − 0.5` 向下取整会在这个区间读到相邻的一行或一列。

[测试着色器](../tools/reims/video.metal)在两个轴上各取距像素中心 5/2048、4/2048、3/2048 和 2/2048 像素的位置。红色通道用边缘钳位，绿色和透明度通道使用运行时零边界采样器，蓝色通道横向重复、纵向零边界。后三种读取分别加上 (1, −1)、(−1, −1) 和 (−1, 1) 偏移。CPU 按输入位置独立确定四个像素，逐个检查结果。

在 Android 15 ARM64 模拟器中，使用相同的 iOS 镜像和着色器，仅换回 `091532e` 的两个图形库，`420v` 的 RGB 视图在 (1, 0) 得到的首个红色值为 0，原生 Metal 为 0.55517578。更新后，Apple M4 Pro 原生 Metal 和 Android 上两次 TCG 客体自检均通过，每轮包含 73,728 次四点读取。第二次启动从缓存加载 9 份记录。此项验证覆盖直接绑定的单层双平面视频纹理及计算着色器，尚未在 Android 真机上复测。

#### 参数缓冲区中的双三次采样

[参数缓冲区补丁](../tools/reims/argument-bicubic.patch)让二维浮点采样纹理通过 Metal 参数缓冲区使用编译期 `filter::bicubic` 采样器。直接绑定时，宿主按纹理槽提供格式信息。间接绑定时，转译器保留加载纹理时读到的资源 ID，用其中的像素格式选择过滤规则，用格式字低 12 位中的边界数据恢复缺失通道及通道重排后的边界值。双平面视频仍逐点解码后过滤。

[客体驱动](../tools/reims/ios-argument-texture.patch)原先只将资源索引写入纹理 ID。现在二维纹理的 ID 低 32 位仍是原索引，高 32 位存放[格式字](../tools/reims/argument_texture.h)。IOSurface 的矩阵与全范围标记取自创建纹理时发给宿主的同一份描述。该信息在后续读取 ID 时保持不变。对照固定版本的 `TextureWord::of`，191 种格式与每种格式的 1,296 种通道映射共 247,536 组格式字全部相符。

[自检](../tools/reims/video_color_test.h)通过 `MTLArgumentEncoder` 把 144 个视频视图和 8 张普通纹理写入同一缓冲区的不同位置。普通纹理包括 R8Unorm、RGBA8Unorm、RG8Snorm、R16Unorm 和下文的四张 sRGB 纹理。每张 16 × 8 纹理执行两组双三次采样，逐通道比较间接绑定和直接绑定的 38,912 个结果，绝对误差上限为 1/2048。视频的直接绑定结果另与 CPU 参考值比较。

输出缓冲区用 NaN 填充。即使同一张纹理在两条路径上都没执行，残留的初始值也会让比较失败。用 M4 Pro 故意跳过第 148 张纹理的两次派发，测试在该纹理的第一个像素报错。

Android 15 ARM64 模拟器中，同一客体镜像配合 `d15c254` 的图形库在创建 `hakios_indirect` 管线时报告 `SamplerBicubicFilter`。更新两个图形库后，M4 Pro 原生 Metal 和 Android 两次 TCG 启动都通过了对照。第二次启动从缓存读入 11 份记录，新转译数为零。

二维纹理可以按条件选择，也可沿分支和循环传递，具体限制见下文。尚未覆盖依赖父纹理尺寸的小 mip 视图或 Android 真机。

#### 参数缓冲区中的四点读取

[转译器补丁](../tools/reims/argument-bicubic.patch)允许参数缓冲区中的二维浮点纹理通过编译期 `filter::bicubic` 采样器执行 `gather`。Metal 的 `sample` 会加权求和，`gather` 则保留四个相邻像素的独立值。后者沿用已有的四点读取路径，包括双平面视频的逐点解码和普通纹理的通道顺序。双三次采样器的深度及整数纹理和 LOD 查询仍会被拒绝。

[测试着色器](../tools/reims/video.metal)通过参数缓冲区对每张纹理的 128 个位置分别读取红、绿、蓝和透明度。坐标、常量偏移及边界条件与[直接绑定的四点读取](#四点读取)一致。152 张纹理每轮共执行 77,824 次间接四点读取，比较 311,296 个通道值，绝对误差上限为 1/2048。144 个视频视图的直接读取结果另有 CPU 参考值。对其余 8 张普通纹理，[自检](../tools/reims/video_color_test.h)根据位置与边界模式从逐像素读取结果中独立选取四个值，核对顺序和缺失的透明度通道。

在 Apple M4 Pro 上，调换四个值的顺序、改动偏移、读错通道均能触发错误。给两条路径写入相同的错误值，也会在普通纹理的首个像素报错。在 Android 15 ARM64 模拟器上，用 `a85383c` 的图形库创建 `hakios_indirect` 管线时报告 `SamplerBicubicFilter`。换用新库后，相同的客体镜像连续两次通过 TCG + Vulkan 检查，第二次加载 11 份缓存记录。测试覆盖单层二维纹理和计算着色器，尚未在 Android 真机上复测。

#### 镜像重复寻址的四点读取

[转译补丁](../tools/reims/mirror-gather.patch)允许二维浮点纹理通过编译期双三次采样器在归一化坐标下使用 `mirrored_repeat` 进行 `gather`。四个点各自加上偏移，再按轴处理越界。普通纹理和 4:4:4 双平面视频每隔两倍尺寸重复一次，后半段反向取值。例如宽度为 4 时，横坐标 −2 到 5 依次读取第 1、0、0、1、2、3、3、2 列。4:2:0 和 4:2:2 双平面视频在这几种寻址组合下，两轴均钳位到边缘。双三次 `sample` 在镜像轴上使用非零偏移的限制保持不变。

[自检](../tools/reims/video_color_test.h)使用 144 个视频视图和 8 张普通纹理。每张纹理的 128 个坐标分别用直接绑定和参数缓冲区读取红、绿、蓝通道。红色两轴镜像，绿色横向镜像、纵向重复，蓝色横向钳位、纵向镜像。绿色和蓝色的偏移分别为 (1, −1) 和 (−1, 1)。CPU 按坐标独立计算各点的位置，取对应的逐像素读数核对 116,736 组结果，逐分量绝对误差上限为 1/2048。

直接和间接读取分别由 `hakios_mirror` 和 `hakios_mirror_indirect` 执行。最初把检查放入原有的 `hakios_indirect` 时，转译后的入口权重达到 46,548，超过运行时进程内编译上限 39,014，设备缺少对应的辅助编译缓存。拆分后沿用原有编译上限。

Apple M4 Pro 原生 Metal 通过上述检查。把镜像改为普通重复、反转偏移或把纵向镜像改成钳位，都能检出错误。

在 Android 15 ARM64 模拟器上保持客体镜像和四份着色器库一致，只替换 Vulkan 运行库与编译助手。来自 `291572e` 的旧库在创建 `hakios_mirror` 管线时报告 `SamplerBicubicFilter`。新版用 TCG 连续两次启动并通过像素回读，第二次加载 15 条缓存记录，新增转译和写入字节数均为 0。实测范围为 16 × 8 单层纹理的计算着色器，尚未在 Android 真机验证。

#### 按像素选择参数缓冲区纹理

[测试着色器](../tools/reims/video.metal)给每次派发绑定两张纹理，让相邻线程交替选择其中一张。Apple 的 iOS 16.5 目标编译器可将该选择编译为两份 64 位整数之间的 `select`，再将结果转回纹理指针。旧版转译器在 `hakios_indirect` 上报 `ArgumentBufferTextures / HandleDefinition`。

[转译器补丁](../tools/reims/texture-select.patch)先把这类选择恢复为纹理指针选择，再让 Vulkan 着色器用同一条件选择纹理索引和包含像素格式的资源 ID。这样普通纹理和视频纹理混合时，双三次采样仍使用所选纹理的通道、边界和舍入规则。整数形式只处理同一基本块中由普通加载或指针转换提供、每个整数中间值仅使用一次的选择树。若程序另行读取这些整数位，转译器会保留原有检查。测试还覆盖了直接选择指针和嵌套选择。

[客体自检](../tools/reims/video_color_test.h)把第 `i` 张纹理和第 `(i + 76) % 152` 张配对。在每张纹理的 128 个坐标各执行两次双三次采样和一次四点读取。CPU 用坐标的奇偶性选择对应的直接绑定结果，逐通道比较 58,368 组输出，绝对误差上限为 1/2048。M4 Pro 原生 Metal 上，反转选择条件、固定使用第一张图或更改四点读取的偏移都能触发错误。

在 Android 15 ARM64 模拟器上，使用相同客体镜像，仅更新两个 Vulkan 库及其构建记录，连续两次 TCG 启动都通过对照。第二次加载 11 份缓存记录，新增转译数为零。在单独的错误构建中，保留正确的纹理索引，只把两张纹理的格式信息对调，自检在纹理槽 69、像素 0 的通道 31 读到 1，预期为 0。此轮验证覆盖同一基本块内的选择。

#### 分支汇合后的纹理采样

Metal 着色器可以在不同分支里选择纹理，汇合后再用同一个采样器读取。iOS 16.5 目标编译器会把这种写法编译为 AIR 的 `phi` 指令，按实际执行的分支取得纹理。[转译补丁](../tools/reims/texture-merge.patch)沿着纹理指针的 `phi` 和 `select` 追溯参数缓冲区加载。对双三次采样依赖的纹理，Vulkan 程序把处理后的纹理索引和格式字一起传入后续基本块。遇到循环时，每个指令只需追溯一次。补丁也处理来自分支的 64 位普通加载转指针，限同一基本块内仅有一次用途的整数值。混合直接绑定纹理与参数缓冲区纹理的选择仍会被拒绝。

[着色器](../tools/reims/video.metal)在前述两张纹理之外绑定第 `(i + 37) % 152` 张纹理。每个像素根据坐标决定是否切换到第三张图。两个分支分别用不同的偏移和通道读取四点，汇合后再执行两次双三次采样和一次四点读取。[客体](../tools/reims/video_color_test.h)独立计算每个像素预期的纹理和通道，与直接绑定的结果对照。152 张纹理、每张 128 个坐标，共 77,824 组四通道结果，各通道绝对误差上限为 1/2048。

在 Apple M4 Pro 原生 Metal 上，反转分支、选错纹理或改变偏移都会被检出。转译器测试另用包含回边的循环和两路分支检查编译、链接及 SPIR-V 有效性。循环尚未做逐像素的设备验证。

在 Android 15 ARM64 模拟器上对照同一份客体启动镜像和四份着色器库，旧版在创建 `hakios_indirect` 管线时报告 `SamplerBicubicFilter`。新版连续两次用 TCG 启动并通过像素检查，第二次复用了 11 条缓存记录，无新增转译。单独的错误构建保留纹理索引，却把汇合处的格式字覆盖为索引值。自检在第 0 张纹理的第 0 个像素、第 45 个分量读到 −0.008082401，预期是 0。尚未验证 Android 真机。

在 macOS 上额外运行转译器的动态偏移回归测试时，SPIRV-Cross 1.4.363.0 需要附加 `--msl-device-argument-buffer 1 --msl-force-native-arrays` 才能将测试产生的 SPIR-V 转回 MSL 并通过 Apple 编译器。默认参数下新旧版本均在 `gather_dynamic_offset` 失败，该用例的两份 SPIR-V 逐字节相同。此选项仅用于本地反向转译测试，Android 运行时直接使用 Vulkan。

#### RGBA8 和 BGRA8 的 sRGB 双三次采样

[格式补丁](../tools/reims/srgb-bicubic.patch)允许直接绑定的 `RGBA8Unorm_sRGB` 和 `BGRA8Unorm_sRGB` 使用双三次采样。Vulkan 的 sRGB 视图在每次取样时把 RGB 代码值转换到线性空间，透明度保持线性。转译器对 4 × 4 个采样点加权求和，再把输出限制在 0 到 1。两种格式沿用归一化无符号纹理的范围和边界规则，求和时不使用普通 8 位 UNORM 纹理的定点舍入。其他 sRGB 格式的支持范围没有改变。

每种格式使用两张 16 × 8 纹理，各通道在两张图中遍历 0 到 255。测试采用边缘钳位，以及横向重复、纵向零边界并加上 (1, −1) 偏移这两种组合。直接绑定和参数缓冲区共返回 2,048 个四通道样本。[CPU 参考计算](../tools/reims/video_color_test.h)从输入字节独立解码，按 Catmull-Rom 权重计算每个通道。两条路径各自与参考值的绝对误差上限为 1/512，彼此的误差上限为 1/2048。

在 Apple M4 Pro 上，临时改用普通 UNORM 视图、交换红蓝通道或对透明度执行 sRGB 解码，三项对照实验都在首个像素触发错误。在 Android 15 ARM64 模拟器上，同一客体镜像使用 `8cd91cc` 的图形库时，直接绑定的 RGBA8 sRGB 纹理被拒绝，首个结果仍为 NaN。更新后原生 Metal 和两次 TCG + Vulkan 客体自检均通过。该测试覆盖单层二维纹理和计算着色器，未验证压缩纹理、跨 mip 采样或 Android 真机。

### AVC 解码与 Metal 回读

参考 [iDroid 的 AVC 实验](https://github.com/tiann/iDroid/tree/b0ccb2d2b7c7880657cec43f5c7a2874ae032ad5/spikes/avc)，HakiOS 在 Android 本机和 HVF 转发两条路径上通过 MediaCodec 解码 H.264。iOS 进程先创建设备以加载图形驱动，再用 `NSClassFromString(@"HKAVCDecoder")` 取得实现 [HKAVCDecoding](../tools/reims/avc_guest.h) 的类。XNU 每个进程只允许一个图形连接，[客体驱动](../tools/reims/avc_guest.mm)复用 Metal 设备的连接。每条连接最多同时打开两个 Android 解码器，H.264 和 [HEVC](#用-metal-读取-hevc-视频) 共用名额。实际数量还取决于设备可提供的 MediaCodec 实例和资源。

1. 用 `decoderWithWidth:height:` 指定实际画面尺寸。两边须为偶数，介于 16 和 1,920 之间，总像素数不超过 1,920 × 1,080。具体支持的分辨率取决于设备解码器。
2. 在同一串行队列上按解码顺序调用 `enqueueAnnexB:presentationTimeUs:`，每次提交一个完整的 Annex B 访问单元，首个关键帧包含 SPS 和 PPS。时间戳为非负微秒数。单个访问单元上限为 4 MiB，仍须能放入 MediaCodec 提供的输入缓冲区。
3. 交替调用 `receiveInto:presentationTimeUs:`，提供尺寸匹配的双平面 `420v` IOSurface。返回 `HkAvcOK` 时读取输出时间戳和图像。若输入端返回 `HkAvcAgain`，先尝试取出输出，再用原数据和时间戳重试。若输出端返回该状态，可继续送入数据或稍后重试。
4. 最后一帧入队后调用 `drain`，遇到 `HkAvcAgain` 继续收帧并重试。排空请求成功后继续接收，直到 `HkAvcEnd`，然后调用 `close`。收到 `HkAvcInvalid` 时检查参数和调用顺序，收到 `HkAvcFailed` 时关闭解码器。进程退出时 Android 一并释放该连接的解码器。

[传输协议](../tools/reims/avc_wire.h)复用图形提交消息，每段最多 16 KiB，按字节偏移拼接。[Android 解码器](../tools/reims/avc_host.hpp)从 AImageReader 读取 YUV 420 888 图像，按裁剪范围、行跨度和像素间距提取 Y、Cb、Cr，按 NV12 顺序送回。客体收齐一帧后才在写锁内逐行更新两个平面，保留行尾填充。这条路径有 CPU 复制，当前适用于显式调用该接口的开发程序。尚未验证 Safari 播放或音视频同步，也没有验证物理设备的硬件加速和持续吞吐量。

[自检](../tools/reims/avc_test.h)生成 176 × 96 的[测试码流](../tools/reims/avc_clip.h)，包含一个 IDR 帧和五个只更新一个宏块的 P 帧。每帧 25,344 字节，首帧时间戳为 1,234 微秒，之后每帧增加 40,000 微秒。自检检查全部 152,064 字节及行尾填充，复用同一张 IOSurface 和格式 500 的纹理，通过 Metal 读取 101,376 个像素，逐个对照 CPU 的色度插值和 BT.601 转换结果。

#### Core Media 样本

加载 Metal 设备后，可通过 `NSClassFromString(@"HKAVCSampleDecoder")` 取得实现 [HKAVCSampleDecoding](../tools/reims/avc_samples.h) 的类。它和上面的 Annex B 接口共用每条连接的两个解码器名额。应用可以直接使用此接口，也可以通过下文的 VideoToolbox 会话提交样本。

1. 调用 `decoderWithFormatDescription:`，传入含 SPS 和 PPS 的 H.264 格式描述，或含 VPS、SPS 和 PPS 的 HEVC 格式描述。当前支持固定尺寸、视频范围的 8 位 4:2:0 输入。格式变更时关闭并重建会话。
2. 按解码顺序调用 `enqueueSampleBuffer:`。每个就绪的 `CMSampleBuffer` 只含一个压缩样本，须带有效的显示时间戳。H.264 首帧须为 IDR，HEVC 首帧须为随机访问帧。[适配器](../tools/reims/avc_samples.mm)按格式描述读取 1、2 或 4 字节的大端 NAL 长度，在 H.264 IDR 或 HEVC 随机访问帧的切片前插入参数集。支持多个内存块组成的 `CMBlockBuffer`，不接受样本内更新参数集。转换前后均受 4 MiB 限制。
3. 用 `receiveSampleBuffer:` 取出解压的样本。成功时调用方持有一个引用，用完须 `CFRelease`。从 `CMSampleBufferGetImageBuffer` 获取 `420v` 像素缓冲区，再用 `CVPixelBufferGetIOSurface` 获取共享表面。GPU 使用期间保留样本，命令完成后再释放。持有的帧在解码器关闭后仍有效。
4. 会话最多跟踪 64 个尚未返回的时间戳，像素缓冲池最多分配 8 帧。输入返回 `HkAvcAgain` 时先接收输出，再用同一输入对象重试。输出遇到该状态时检查旧帧是否可以释放。结束时按上文顺序排空并关闭。

宿主收到的微秒字段在此接口中用作帧编号。客体按编号恢复原始显示时间戳和时长，保留时间基，允许负值和重复的显示时间戳。输出没有压缩帧的解码时间戳。格式描述中的颜色矩阵、原色和传递函数会随图像传递，Metal 通过 IOSurface 读取颜色矩阵。

[样本自检](../tools/reims/avc_samples_test.h)把每帧的两字节 NAL 长度拆到两个内存块中，先检查错误长度和非 IDR 起始帧被拒绝，再解码六帧。它逐帧核对时间、NV12 字节和 BT.709 采样结果，最后在关闭解码器后再次读取保留的首帧。

#### 进程内 VideoToolbox 会话

[客体驱动](../tools/reims/avc_vt.mm)在首次请求对应格式时向 VideoToolbox 注册 `org.hakios.mediacodec.avc1` 或 `org.hakios.mediacodec.hvc1`。注册项指定了解码器 ID，应用通过 [HKAVCVideoToolbox](../tools/reims/avc_vt.h) 显式选择。最小客体中直接调用 `VTDecompressionSessionCreate` 返回 `-12911`，因此创建接口使用 iOS 16.5 的私有进程内选项。这条路径供不启动 `mediaserverd` 的最小客体自检使用。完整 Metal 桌面支持下文的标准创建接口。

加载 Metal 设备后，应用可用下面的代码创建系统会话。`format` 是上文的 H.264 或 HEVC 格式描述，`callback` 指向 `VTDecompressionOutputCallbackRecord`。使用逐帧 block 时传 `NULL`。

```objc
Class<HKAVCVideoToolbox> decoder = NSClassFromString(@"HKAVCVideoDecoder");
VTDecompressionSessionRef session = NULL;
OSStatus result = decoder ? [decoder createSessionWithFormatDescription:format
                                                              callback:callback
                                                               session:&session] : kVTCouldNotFindVideoDecoderErr;
```

创建成功后，在同一串行队列上调用 `VTDecompressionSessionDecodeFrame` 或 `VTDecompressionSessionDecodeFrameWithOutputHandler`。帧编号与回调引用一一对应，重复的时间戳也能区分。设置 `kVTDecodeFrame_DoNotOutputFrame` 时仍向解码器提交样本，回调的图像为空。需要在回调返回后使用图像时，先调用 `CVPixelBufferRetain`，完成后调用 `CVPixelBufferRelease`。

流结束时调用 `VTDecompressionSessionFinishDelayedFrames` 和 `VTDecompressionSessionWaitForAsynchronousFrames`，最后调用 `VTDecompressionSessionInvalidate` 并 `CFRelease(session)`。允许延迟输出的码流应设置 `kVTDecodeFrame_EnableTemporalProcessing`，同步模式下长时间等不到当前帧会返回解码错误。如果排空时 Android 必须收到流结束信号才返回剩余帧，下次提交需要从 IDR 开始。像素缓冲池和输入格式限制与 Core Media 接口相同。

[会话自检](../tools/reims/avc_vt_test.h)检查六次回调的帧引用、原始显示时间和时长，再重新创建会话，检查两次同步 block 回调和禁止输出标志。两个会话都已销毁后，Metal 才读取第一组保留的六帧，并逐像素核对 BT.709 结果。

#### 通过系统媒体服务解码

使用新版 Metal 桌面启动镜像和 iOS 16.5 20F66 系统盘时，应用可直接创建 H.264 或 HEVC 会话。无需加载 Metal 设备或指定 HakiOS 解码器 ID。

```objc
VTDecompressionSessionRef session = NULL;
OSStatus result = VTDecompressionSessionCreate(NULL, format, NULL, NULL, callback, &session);
```

[启动镜像构建脚本](../userland/build-disk-boot.sh)为系统盘上的 `/usr/sbin/mediaserverd` 配置按需启动的解码、Core Media 管理和系统声音服务端口。[媒体注入库](../userland/src/inject_media.c)在服务进程加载图形驱动，分别为 H.264 和 HEVC 注册优先级为 100 的 MediaCodec 解码器。它不声明硬件加速，实际实现由 Android 选择。在没有相机设备且方法地址与 20F66 匹配时，跳过会因缺少相机着色器而中止服务的 `CVAVideoPipelineLibrary` 预热。

Android 端为同一连接上的两路视频分别创建 MediaCodec 和 AImageReader。每路单独保存输入分块、排空状态、输出像素、读出位置和时间戳。控制消息仍经过同一条连接，两个解码器可以交错收发。第三个请求或设备无法提供的实例会被拒绝，VideoToolbox 可以尝试其他解码器。此时已打开的会话仍可继续工作。

[客体](../tools/reims/avc_guest.mm)用 `HkAvcOpenSession` 或 `HkHevcOpenSession` 请求解码器，成功时从第二个返回值取得非零会话编号。后续请求的第四个输入值携带该编号。编号只在当前图形连接内有效，关闭后重新打开会分配新编号。解码失败只释放发生错误的实例。旧版客体使用 `HkAvcOpen` 时仍独占连接的解码通道，编号为零。请同时更新宿主控制程序和客体驱动。

将[桌面测试](#用-android-vulkan-绘制-springboard)命令里的 `--springboard` 换为 `--media`，也可以同时传入 `--widgets`。需要 iOS 16.5 SDK。探针只在临时启动镜像中加入[独立客户端](../tools/reims/media_test.m)和启动任务，保留 APK 里的驱动及服务配置。客户端只链接系统框架。测试要求客户端和媒体服务使用不同的 PID，在同一媒体服务内完成下列检查。

1. 通过标准接口创建两路解码会话，交错送入 H.264 样本。两路各自从编号 1 开始回读，逐帧检查 Android 返回的 25,344 字节帧长度。
2. 两路保持打开时再请求一次 `420v` 输出，验证回退解码得到的六帧 IOSurface。第二路完成并关闭后，第一路再提交并读回最后一帧。
3. 两路均关闭后再创建一个 MediaCodec 会话。三个 Android 会话都检查 BT.709 附件，全部四个会话共检查 24 帧的回调引用、时间戳、时长和会话销毁后的 NV12 像素。

此测试可能在 SpringBoard 分配第一张表面前就生成 24 张视频表面。仅 `--media` 测试把 HVF 启动参数设为 `surftrace=64`，并等待客户端完成和桌面连续显示。API 35 ARM64 模拟器上使用 `c2.goldfish.h264.decoder` 通过双路、回退和重开测试。尚未验证其他 iOS 版本、第三方播放器、音视频同步、真机硬件加速或双路实时吞吐量。

成功时输出以下结果。

```text
Verified two concurrent MediaCodec sessions, fallback and reopen across 24 VideoToolbox frames
```

#### 从 MP4 读取 Metal 纹理

在 iOS 16.5 的 Metal 桌面中，应用可以通过 `AVURLAsset` 和 `AVAssetReader` 读取本地 H.264 MP4。启动镜像在 `mediaserverd` 中增加 `com.apple.coremedia.asset.xpc`、`com.apple.coremedia.formatreader.xpc`、`com.apple.coremedia.remaker` 和 `com.apple.coremedia.sandboxserver.xpc` 四个端口。旧版镜像即使能创建 VideoToolbox 会话，也可能在加载视频轨道时返回 `-11838`。这种情况下要重新构建带 `--springboard-root` 的运行时并打包 APK。

[读取示例](../tools/reims/asset_test.m)在 `AVAssetReaderTrackOutput` 中请求兼容 Metal 的 `420v` 像素缓冲。每次取得图像后，使用 `CVMetalTextureCacheCreateTextureFromImage` 分别获取全尺寸的 `R8Unorm` 亮度纹理和宽高各减半的 `RG8Unorm` 色度纹理。保留两张 `CVMetalTexture` 及其样本，直到提交的命令完成。解码图像可能没有独立的时长字段，应用可以从压缩样本取得时长，并用显示时间定位图像。

将[桌面测试](#用-android-vulkan-绘制-springboard)中的 `--springboard` 换为 `--asset`，可以同时加 `--widgets`。与 `--media` 分开执行，每次使用新的输出目录。探针在 macOS 上使用 [AVAssetWriter](../tools/reims/avc_mp4.m) 将六帧测试码流封装为 MP4，并将文件和测试客户端加入临时启动镜像。无需下载视频或安装 FFmpeg。

1. 客体先读取压缩轨道，逐帧验证 H.264 格式、显示时间和 1001/30000 秒的时长，跳过不携带样本数据的边界标记。
2. 完整解码六帧并通过 Metal 回读。刷新纹理缓存，再将新读取器的 `timeRange` 设为从 2002/30000 秒开始、持续 3003/30000 秒。
3. 第二次读取时，Android 从首个关键帧开始解出五帧。应用只收到索引 2、3、4 的图像。两次读取共检查 18 个纹理平面和行尾填充。宿主日志还需确认两次 MediaCodec 会话和同一队列上的九次有序回读。

成功时输出以下结果。这项测试覆盖本地单视频轨道的读取和 GPU 回读。播放器的时钟和画面输出由下一项测试单独验证。

```text
Verified MP4, full and ranged AVAssetReader output and 18 Metal plane readbacks
```

#### 用 Metal 读取 HEVC 视频

重新构建包含 Metal 桌面的 APK 后，iOS 16.5 的 `AVAssetReader` 可通过系统媒体服务读取本地 `hvc1` MP4。[适配器](../tools/reims/avc_samples.mm)检查 `hvcC` 配置，接受单层 HEVC Main、8 位、视频范围、4:2:0。分辨率和分块上限与 AVC 相同。需要 Android 提供能向 AImageReader 输出可读 YUV 的 `video/hevc` 解码器。Main 10、HDR、全范围、样本内更新参数集及多层视频不在本次支持范围内。

传入样本时按解码顺序分配编号。Android 可能按另一顺序返回编号，客体按编号取回对应的时间戳、时长和回调引用。若直接调用底层 `HKAVCDecoder`，调用 `decoderWithWidth:height:hevc:` 并将最后一个参数设为 `YES`，首个 Annex B 访问单元须带 VPS、SPS 和 PPS。底层接口接收已封装的码流，格式描述检查在 Core Media 层执行。

按[桌面测试](#用-android-vulkan-绘制-springboard)准备环境，分别将 `--springboard` 换为 `--hevc` 和 `--hevc-b`，两次使用不同的输出目录。这两个测试额外需要带 libx265 的 FFmpeg，可用环境变量 `FFMPEG` 指定可执行文件路径。[测试片生成程序](../tools/reims/hevc_mp4.py)在 Mac 上无损编码六帧自制色块，并解码比对全部 152,064 个字节。FFmpeg 和影片均不随 APK 分发。

| 测试 | 全片返回的样本编号 | 指定区间返回的样本编号 |
| --- | --- | --- |
| `--hevc` | 1、2、3、4、5、6 | 1、2、3、4、5 |
| `--hevc-b` | 1、3、4、2、6、5 | 1、3、2、5、4 |

表中编号从每个解码会话收到的第一个样本开始计数。带 B 帧时，区间读取跳过了显示索引 1 的非参考帧，仍需解码区间后的参考帧。两种影片的应用端都只能在指定区间收到显示索引 2、3、4。[验证程序](../tools/reims/asset_test.m)核对压缩轨道的时间戳、解码后每一帧的显示时间和 Metal 回读的两个纹理平面。

在 Apple Silicon HVF 连接 API 35 ARM64 模拟器时，`c2.android.hevc.decoder` 通过上述两组检查，共回读 36 个纹理平面。结果不代表真机硬件解码能力、长片吞吐量或音视频同步。

#### 用 AVPlayer 播放本地 MP4

Metal 桌面镜像将 `com.apple.coremedia.player.xpc` 和 `com.apple.coremedia.visualcontext.xpc` 交给 iOS 16.5 的 `mediaserverd`。应用可以通过 `AVPlayerItem`、`AVPlayer` 和 `AVPlayerLayer` 播放本地 H.264 文件。应用需要逐帧处理时，还可以在播放条目上添加 `AVPlayerItemVideoOutput`，用播放时钟查询当前图像。

[测试客户端](../tools/reims/player_test.m)使用系统框架，未指定解码器。执行[桌面测试](#用-android-vulkan-绘制-springboard)时将 `--springboard` 换为 `--player`，可同时加 `--widgets`。探针需要 iOS 16.5 SDK。与 `--asset` 和 `--media` 分开运行，每次指定新的输出目录。测试客户端及影片只加入临时启动镜像。

- 影片是一秒钟的无声 MP4，含一个关键帧和五个预测帧。用每秒六帧的时间轴，给模拟环境留出逐帧比对的时间。
- 正常速率播放，收到第二帧后暂停。时钟稳定后再等待 200 毫秒，要求播放时间不变。恢复播放后，检查系统发出的片尾通知、播放时间和图层就绪状态。
- 精确跳到 2/6 秒，要求跳转完成时的时钟命中目标。再次播放到一秒钟，检查第二次片尾通知。两次播放分别核对六帧和四帧，逐帧验证显示时间及 IOSurface 上的 NV12 像素。
- 核对媒体服务与客户端属于不同进程，首次 MediaCodec 会话完成六帧。系统可以复用已解码的画面。若片尾后再次打开解码器，也检查服务进程、连续帧编号、每帧字节数及会话关闭。

成功时输出以下结果。

```text
Verified AVPlayer pause, exact seek, two end notifications and 10 NV12 frames
```

`--player` 在独立进程中验证图层就绪和视频输出，桌面截图用于检查 SpringBoard。要检查播放器在应用窗口里显示的画面，请运行下面的 Prism 测试。

如果旧镜像能读取轨道，但 `AVPlayerItemVideoOutput` 初始化返回空值，先检查 `visualcontext.xpc`。如果创建播放器后得到 `-11819`，检查日志中是否有 `player.xpc` 查找失败。重新构建带 `--springboard-root` 的运行时并打包 APK 可更新服务配置。

#### 验证前台应用中的 AVPlayerLayer

[Prism](../tools/android/fixtures/Prism.m) 是一个 UIKit 播放器。它将 `AVPlayerLayer` 嵌入应用窗口，自动播放三秒钟的本地无声 MP4。影片分辨率为 176 × 96，每秒两帧，相邻帧改变一个高对比度色块。可以用进度条定位，也可以暂停、逐帧前后跳转和重播。

按[桌面测试](#用-android-vulkan-绘制-springboard)准备环境及 iOS 16.5 SDK。以下命令需要 Apple Silicon 和 ARM64 Android Vulkan 宿主。请替换 APK 路径、系统盘和设备序列号。前台应用会遮住桌面，因此 `--prism` 不能和 `--widgets` 一起使用。其他媒体测试也需单独运行。

```sh
work=$(mktemp -d)
python3 -B tools/reims/probe.py --prism \
  --apk apk/com.hakios.vm/app/build/outputs/apk/debug/app-debug.apk \
  --ndk "$HOME/Library/Android/sdk/ndk/28.2.13676358" \
  --system-disk userland/system.apfs --android emulator-5574 \
  --out "$work/prism"
open "$work/prism/prism-3.ppm"
```

探针在本机生成 `Prism.ipa`，在临时启动镜像加入安装程序和测试包。安装程序复用[应用管理逻辑](../userland/src/apk_install.h)，通过 LaunchServices 安装、核对容器并启动应用。测试不写入 Android 上已保存的用户数据盘。可从输出目录取出这份 IPA，按[应用安装说明](android-install.md#验证传输和安装)手动体验。

自动测试检查应用进入前台、独立的 `mediaserverd` 进程调用 Android MediaCodec 解码六帧，以及应用在图层就绪时收到片尾通知。播放器保留最后一帧时可能仍持有解码会话。测试要求 Android 图形宿主正常退出。

探针从 iOS 最终显示缓冲中按顺序捕获六个不同的稳定画面，保存为 `prism-0.ppm` 至 `prism-5.ppm`。按 1125 × 2436 竖屏布局，每帧检查 66 个色块，每个色块取九个点，按 BT.709 视频范围换算后每个 RGB 通道最多允许相差 3。最后的 `springboard.ppm` 也必须显示第六帧。成功时输出以下结果。

```text
Verified foreground AVPlayerLayer across six displayed frames and 396 BT.709 blocks
```

这项测试覆盖自动播放和最终画面。它不模拟手势，也不衡量高帧率流畅度、网络播放、音视频同步或真机硬件解码性能。

#### Android 通道测试

可在 ARM64 Android 上独立运行[通道测试](../tools/reims/avc_channel_test.cpp)，检查越界、非连续偏移、分块读写、排空和重新打开。双路测试交错输入两个亮度图案不同的关键帧，时间戳分别为 123 和 987 微秒。第二路读取 79 字节后，先读完并关闭第一路，重开一个实例，确认旧编号已失效。然后继续读取第二路，逐字节检查两路共 50,688 字节的 NV12 数据。以下命令在 Apple Silicon 上从仓库根目录执行，`ANDROID_SERIAL` 指向测试设备。

```sh
work=$(mktemp -d)
ndk="$HOME/Library/Android/sdk/ndk/28.2.13676358"
"$ndk/toolchains/llvm/prebuilt/darwin-x86_64/bin/aarch64-linux-android31-clang++" \
  -std=c++17 -O2 -Wall -Wextra -Werror tools/reims/avc_channel_test.cpp \
  -static-libstdc++ -lmediandk -o "$work/channel-test"
remote=$(adb shell mktemp -d /data/local/tmp/hkavc.XXXXXXXX)
adb push "$work/channel-test" "$remote/channel-test"
adb shell "$remote/channel-test"
adb shell rm "$remote/channel-test"
adb shell rmdir "$remote"
```

如果设备也有 HEVC 解码器，可在上述 `adb shell rm` 前执行以下命令，将第一路改为 HEVC，第二路保留 H.264。关闭 HEVC 后在原槽位重开 H.264，另一条会话仍须读完余下像素。

```sh
export FFMPEG="${FFMPEG:-ffmpeg}"
PYTHONPATH=tools/reims python3 -B -c 'from hevc_mp4 import make_hevc; import os, sys; make_hevc(sys.argv[1], os.environ["FFMPEG"])' "$work/channel.mp4"
"$FFMPEG" -i "$work/channel.mp4" -frames:v 1 -c:v copy -bsf:v hevc_mp4toannexb -f hevc -n "$work/key.hevc"
adb push "$work/key.hevc" "$remote/key.hevc"
adb shell "$remote/channel-test $remote/key.hevc"
adb shell rm "$remote/key.hevc"
```

API 35 ARM64 模拟器上的混合通道测试在普通构建和 UBSan 下均通过。HEVC 头部检查单独通过 ASan 和 UBSan。完整通道的 ASan 构建在创建第一个解码器时收到 SIGILL。只创建 AImageReader 和调用 `AMediaCodec_createDecoderByType("video/avc")` 的独立程序也可复现，尚未完成完整通道的 ASan 检查。

## 双图层显示

探针通过 IOKit 打开 IOMobileFramebuffer，按[交换请求布局](../xnu/files/bsd/sys/hakios.panel.h)提交两帧。第一帧只显示第二个子进程写回的 RGBA8 底图，左绿右红。第二次只提交父进程的 BGRA8 图层，底图的标识符和更新位都置零。叠加层位于逻辑屏幕中心的 563 × 1218 区域。上、下两段不透明，左红右绿。第二段全透明。第三段为预乘蓝色，透明度通道值为 128，合成后的左右两侧 RGB 应分别为 (0, 127, 128) 和 (127, 0, 128)。

[显示驱动](../xnu/files/iokit/Kernel/MiniIOMobileFramebuffer.cpp)在写入面板时将 RGBA 转换成 BGRA。每次入队都在当前连接记录交换 ID 和排队顺序。传入单个交换 ID 的 `SwapWait` 等待对应提交完成，最多等待 5 秒。普通启动的其他等待参数沿用原行为。

HVF 联合测试关闭插值，分别把实际帧缓冲保存为输出目录下的 `panel-1.ppm` 和 `panel-2.ppm`。[验证脚本](../tools/reims/probe.py)逐行比对两帧全部 1125 × 2436 个像素，检查背景、覆盖范围和颜色通道。Android 本机自检会检查缩放后的最终画面。两条路径都用 Vulkan 绘制纹理，随后由 XNU 在 CPU 上缩放并混合。启用 hk_reims 时，显示驱动保留本次没有更新的图层，按图层顺序重新合成。上层透明像素保留下层颜色，半透明像素按预乘 Alpha 合成。这样，UIKit 窗口的透明区域就能显示下方的 Metal 画面。原有的 Android GLES 图层通道独立处理合成。

### 在前台应用中验证 CAMetalLayer

[Luma](../tools/android/fixtures/Luma.m) 在 UIKit 窗口下方放置一个 670 × 730 的 BGRA8 图层。它从应用包加载 [Metal 着色器](../tools/android/fixtures/Luma.metal)，通过 `nextDrawable` 取得纹理，绘制一次后调用 `presentDrawable:`。打开时显示日落，点击 Dawn 或 Night 可重新绘制。只提交一次也应出现完整画面，不依赖后续刷新。

按[桌面测试](#用-android-vulkan-绘制-springboard)准备 Apple Silicon、iOS 16.5 SDK 和 ARM64 Android Vulkan 宿主。请用当前 XNU 覆盖文件和配套的 reims 驱动重新构建 Metal APK，确保 Xcode 的 Metal 工具链可用。请替换下方的设备、系统盘和 APK 路径。

```sh
work=$(mktemp -d)
python3 -B tools/reims/probe.py --luma \
  --apk apk/com.hakios.vm/app/build/outputs/apk/debug/app-debug.apk \
  --ndk "$HOME/Library/Android/sdk/ndk/28.2.13676358" \
  --system-disk userland/system.apfs --android emulator-5574 \
  --out "$work/luma"
open "$work/luma/springboard.ppm"
```

探针把生成的 `Luma.ipa` 放入临时启动镜像，复用 Prism 的安装和启动流程。它核对前台进程创建的 IOSurface 是否出现在双图层交换的底层，再从最终帧缓冲读取边框、天空、太阳和山体等 16 处的 144 个像素。测试只检查初始日落画面，不能同时运行 `--widgets`。

Metal 命令提交后，驱动按队列和序号登记待写入的 IOSurface，写回完成后解除登记。队列销毁或客户端断开时也会释放引用。合成前各图层共用两秒的等待期限。超时会保留上一帧并记录 `Metal write timeout`，联合测试将其判为失败。

### 通过 NSXPC 共享前台应用的画面

在上面的命令中把 `--luma` 换成 `--luma-xpc`，另选一个空的输出目录。此模式只在临时启动镜像中加入 [渲染服务](../tools/reims/luma_service.m) 和着色器库。输出的 `Luma.ipa` 不含着色器，依赖该服务。单独安装时请使用普通版 `--luma`。

1. Luma 通过 NSXPC 连接 `com.hakios.luma-renderer`。launchd 按需启动服务。服务只发送一次私有纹理的 `MTLSharedTextureHandle` 和初始值为 0 的 `MTLSharedEventHandle`。两端在六帧中复用同一张纹理和同一个事件。
2. [应用](../tools/reims/luma_client.m)检查纹理标签、设备、格式和尺寸，打开句柄，创建使用指定串行队列的事件监听器。服务按黎明、夜晚、日落的顺序绘制两轮，每帧写完后由 GPU 依次发出 1、3、5、7、9、11。
3. 应用检查通知值和回调队列，在自己的命令缓冲中等待该值，向共享纹理写入星形标记，复制到 `CAMetalLayer` 的 drawable，再由 GPU 发出下一偶数。星形每次向左移动 40 个纹理像素。最后一帧还要等到服务断开，验证应用仍能修改和显示纹理。
4. 服务从第二帧起先等待上一帧的偶数值，再将上一帧标记所在的 24 × 24 区域复制到读回缓冲区，随后才覆盖纹理。每次提交前清空读回缓冲区，完成后检查星形的 320 个像素及周围 256 个像素。共检查五次反向传输。

探针核对调用者和服务进程号、两个 GPU 客户端及其队列、两种句柄的导入和释放，并确认最后一次应用提交在服务断开后完成。HVF 按星形位置从六次不同的显示刷新中保存 `luma-0.ppm` 至 `luma-5.ppm`。每帧检查 144 个场景和界面采样点、缩放后的 720 个星形像素，并检查移动路径上有没有旧标记。两轮相同场景中，除去星形的旧位置和新位置，其余 1,099,035 个画布像素必须完全一致。收到最后一帧完成通知后再检查 `springboard.ppm`，确保最后的画布保持不变。

此测试使用 HakiOS 客体中的命名 Mach 服务和 iOS 私有接口。上述命令使用 Apple Silicon HVF 客体和 ARM64 Android 模拟器的 Vulkan 宿主。也可以在 [Android 本机运行 QEMU 和 Vulkan 宿主](android-metal.md#在-android-本机验证跨进程-metal-显示)，用虚拟触屏逐帧切换场景。尚未覆盖持续高帧率、多客户端并发或 Android 真机上的跨进程 NSXPC。

## 双平面视频合成

在 Metal 帧缓冲合成路径中，[MiniIOSurface](../xnu/files/iokit/Kernel/MiniIOSurface.cpp)检查亮度和交错色度平面的尺寸、单元大小、行跨度、偏移和最后一行的可读范围。压缩、非线性或超出分配范围的平面会被跳过。iOS 16.5 客体调用 `IOSurfaceSetValue` 设置 `IOSurfaceYCbCrMatrix` 时，实际更新共享页批量附件的第 5 位字段，字节偏移为 `0x3a`。实测 BT.709 对应 1，BT.601 对应 6，BT.2020 对应 9。没有指定或无法识别时使用 BT.601。

[转换代码](../xnu/files/iokit/Kernel/MiniVideo.h)读取 8 位样本或 16 位字的高 10 位，支持 4:2:0、4:2:2 和 4:4:4 两种范围共 12 种布局。先按原图坐标重建居中的色度，再转换为不透明 BGRA8。颜色矩阵和量化范围沿用 Metal 采样规则，未做 HDR 色调映射。最近邻直接读取对应像素，双线性逐行转换可见区再复用原来的缩放逻辑。合成由 XNU 的 CPU 工作线程完成，输入仍来自同步写回的 IOSurface。

最近邻放大时，连续映射到同一个源像素的列只做一次色彩转换。相邻输出行映射到同一个源行时，只复制当前图层可见区的像素，保留两侧内容和行尾填充。各绘制线程独立计算自己负责的第一行，复用范围限定在本次图层绘制内。原尺寸和纯缩小保留逐像素读取路径。

合成多路视频时，显示驱动对每个视频层只检查其上方最近的一个有效视频层。双平面视频输出始终不透明，因此每个工作线程可以跳过两者在面板上的重叠部分。线程按上、左、右、下拆出至多四块可见区域，仍按原始目标矩形计算采样坐标。每块独立复用行数据，避免把被遮挡处的旧像素复制到可见区域。普通 BGRA 和 RGBA 图层仍按透明度合成，不用于裁剪下层。

[双视频画中画测试](android-metal.md#验证双视频画中画)检查遮挡、移出屏幕、底层更新和小窗关闭。[Android 四图层测试](android-metal.md#验证双平面视频图层)覆盖 NV12 和 P010 的最近邻、双线性和奇数裁切起点。[连续解码测试](android-metal.md#验证连续解码和透明图层)检查视频帧更新与独立移动、清除透明图层。[独立测试](../tools/reims/video_frame_test.cpp)覆盖全部 12 种布局、奇数宽高、带填充的行、过小的平面、越界偏移和反序绘制的分段行区间。可以从仓库根目录运行。

```sh
clang++ -std=c++17 -O2 -Wall -Wextra -Werror tools/reims/video_frame_test.cpp -o /tmp/hakios-video-frame-test
/tmp/hakios-video-frame-test
```

## 跨进程 Metal 共享事件

iOS 16.5 的 `MTLSharedEventListener` 通过 [MiniIOSurface](../xnu/files/iokit/Kernel/MiniIOSurface.cpp) 的方法 40 注册异步通知端口，通过方法 41 注销。内核按连接和 64 位回调上下文区分监听器，每个连接最多保留 1,024 个。注销或关闭连接时释放对应的 Mach 发送权。此处负责监听器的注册和回收，Metal 事件的值和通知仍由 reims 驱动传递，未实现通用 IOSurface 事件投递。

请同时重建 XNU 和 Metal APK。[客体自检](../tools/reims/probe.m)检查默认监听器能创建、指定队列能取回，并用队列标记确认事件值 19 的回调在指定队列上执行。[HVF 会话测试](../tools/reims/session_test.m)另用两个独立连接注册相同的上下文，检查参数不完整、重复注册和跨连接注销都会被拒绝，并通过接收端的 Mach 端口状态确认注销和关闭连接后发送权已释放。

iOS 16.5 的 XNU 将 IOKit 连接端口标记为不可转交。[客体适配](../tools/reims/event_port.hpp)通过每个进程自己的 RGFX 连接导出或导入事件。[内核](../xnu/files/iokit/Kernel/MiniReims.h)把事件包装成单独的 IOKit 对象，给调用者一个可传递的 Mach 发送权。导入时，内核从当前任务查找该发送权，检查对象类型、加速器、上下文和对象 ID。宿主检查监听队列归属。最后一个发送权消失后，内核经独立控制通道释放宿主上的事件名称，不占用已退出进程的会话。

| 进程 | 实测操作 |
| --- | --- |
| 第一个子进程 | 创建 `MTLSharedEvent` 和 `MTLSharedEventHandle`，用 Mach 消息把事件端口发送给父进程。GPU 在计算完成后将值推进到 7。子进程提交等待值 19 的填充命令，100 毫秒后检查命令仍在等待并退出 |
| 父进程 | 等创建者退出后接收消息，导入事件并检查初值为 7。注册 `MTLSharedEventListener`，把端口交给第二个子进程 |
| 第二个子进程 | 独立导入并检查初值为 7，在命令缓冲区编码等待和信号，完成计算后由 GPU 将值推进到 19 |
| 父进程 | 收到值为 19 的回调，验证事件值，再在原队列编码等待、计算和绘制。脚本核对同一事件名称的导出、两次导入和最终释放 |

自检使用驱动的 `newSharedEventWithMachPort:` 导入跨进程端口，另行检查同一进程的 `newSharedEventWithHandle:`。[Luma 跨进程测试](#通过-nsxpc-共享前台应用的画面)另行验证了应用通过 NSXPC 接收并打开事件句柄。HVF 路径在事件监听队列空闲等待时轮询宿主，先同步记录内容，再发布生产者位置。Android 本机通过共享内存和完成通知传递事件。

### 进程在等待共享事件时退出

第一个子进程关闭时，宿主已经收到其等待命令。若转发程序一直等待设备确认上下文关闭，就无法处理下一进程导入共享事件的请求。原测试在父进程读取第一帧后停住，HVF 启动器报 `reims control link: -1`。

[宿主补丁](../tools/reims/host-context-close.patch)在首次等待结束且设备仍未确认时关闭这条连接的写端，允许转发程序继续工作。原服务线程继续等待同一请求序号的回报。客户端已关闭，队列和内存块已从活动记录移出，GPU 地址范围和资源编号仍由原上下文占用。收到成功回报后，宿主释放编号、地址范围和内存块。若设备拒绝关闭，宿主保留这些资源至进程退出，并记录 `resources retained`。

[验证脚本](../tools/reims/probe.py)核对第二个子进程能复用 XNU 会话槽，并在第一个进程的 GPU 上下文回收前取得独立的地址范围。第二个子进程将同一事件推进到 19 后，宿主才完成旧上下文的回收。脚本分别检查等待命令、两个队列、保留的块数、回收顺序和后续绘制。临时故障注入构建把延迟回报改为拒绝后，后续绘制和会话测试仍完成，验收脚本报告缺少上下文回收。更新后需配套构建 Vulkan 宿主和客体自检镜像。

### 跨队列等待

[客体自检](../tools/reims/probe.m)在同一进程中创建一个初值为 0 的共享事件。主队列先提交等待值 31 的缓冲区拷贝，然后提交一次填充。经过 150 毫秒，两个命令都应尚未完成，事件值仍为 0。第二条队列将输入缓冲区填成 `0x68` 并发出值 31 的信号。主队列应先复制 4,096 字节，再将中间 2,048 字节改为 `0xb4`。检查全部字节可以区分过早读取、漏写和队列内顺序错误。不同队列的完成回调可以交错。

Android 的[长等待测试](android-metal.md#跨队列长等待)把信号延后 135 秒，覆盖空闲检查间隔调整、等待期间的数据完整性和信号发出后的回读。

原有 HVF 转发程序在第一条命令完成前无法转交信号，测试会报 `queue progress timeout`。现在 [转发程序](../tools/reims/relay_queue.hpp)按队列保留未完成的命令对象 ID 和序号。提交环已被取走且消费者进入休眠后，如果短暂等待仍无结果，程序便继续接收其他请求。[HVF 工作线程](../tools/hvf-boot/xnu_boot.c)只对仍有未完成命令的会话发起额外轮询。验证脚本要求在本次测试的首次完成前看到主队列的 `pending=2` 记录。

这项测试已在 HVF 连接 Android 模拟器及 Android 本机 QEMU TCG 两条路径通过。进程退出后由另一进程发信号的路径见上节。无人发信号且虚拟机已停止时，宿主会[释放遗留事件](android-metal.md#退出时清理遗留的共享事件)。尚未覆盖 KVM 真机和长时间挂起。运行中的虚拟机不会强制推进仍由其他进程持有的事件。

## 实验中的内存与同步

HakiOS 控制区协议版本为 4，需同时更新内核、客体驱动、启动器和宿主控制程序。上游 RGFX 协议仍为 3。每个虚拟机有 8 个 RGFX 会话槽位，每个进程最多占用一个。每个槽位有独立的消息、序列号和完成计数。内核在客户端关闭或进程退出时撤销映射，再请求宿主关闭连接。宿主确认后槽位才能复用。请求超时的槽位会停用到虚拟机重启。

HVF 联合测试还会运行[会话容量测试](../tools/reims/session_test.m)。它先检查无效事件端口和错误上下文会被拒绝，再让 8 个进程同时保留独立的上下文和内存页，确认第 9 次申请返回资源不足。随后逐层检查原有数据，显式关闭再打开客户端，检查新映射的整页都为零。这个测试使用 RGFX 接口，不测八条队列同时绘制的吞吐量。

[XNU 客户端](../xnu/files/iokit/Kernel/MiniReims.h)预留不可读写的虚拟地址窗口，收到授权后才把相应的 16 KiB 对齐页映射给打开客户端的任务。释放时恢复不可读写状态。每个会话最多同时映射 128 个块、合计 128 MiB，所有会话共用宿主分配的 GPU 区域。启动器为数据区预留单独的客体物理地址范围。只应由准备好控制区和数据区的启动器设置 `hk_reims=1`。

Android 转发程序为每个客户端维护独立的队列和镜像记录，通过宿主描述符映射对应区间。HVF 与 Android 位于不同系统，[同步代码](../tools/reims/mirror.h)在提交时传输变化的缓存行，最后发布队列写入位置。多个队列同时有回报时，先传输数据与事件记录，再按地址递增顺序发布各完成环已验证的写入位置。客体向宿主提交时仍只允许发布单个写入位置。请配套更新 HVF 启动器和 Android 转发程序。这条同步路径用于功能验证，无法代表 Android 本机共享内存的性能。

可以单独检查内存范围、跨页更新、重叠授权、截断消息和释放后重新授权时的清零。

```sh
work=$(mktemp -d)
clang -std=c11 -O1 -Wall -Wextra -Werror -fsanitize=undefined tools/reims/mirror_test.c -o "$work/mirror_test"
"$work/mirror_test"
```

## 单独验证驱动加载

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

## 未连接宿主时的结果

省略 `--android` 后，即使测试盘含有驱动，系统仍应返回空设备。探针检查两种客户端都被拒绝，之后才单独加载驱动以验证链接和类继承关系。实测日志如下。

```text
reims: begin
reims: plugin=absent IOGPU=0xe00002c7
reims: default=nil
reims: RGFX=0xe00002c7
reims: class=RgfxMetalDevice parent=IOGPUMetalDevice
reims: probe finished
```

| 验证项 | 结论 |
| --- | --- |
| 客体编译与链接 | 75 个 C++ 和 Objective-C++ 编译单元通过，用新 SDK 的头文件编译，按项目 16.5 SDK 严格链接 arm64。 |
| 客体加载 | 确认主类继承 `IOGPUMetalDevice` 和 `_MTLDevice`，并检查驱动及父类有 `initWithAcceleratorPort:` 方法。 |
| 服务与客户端 | `IOAcceleratorES` 的 `MetalPluginName` 缺失。对类型 1 和 `RGFX` 调用 `IOServiceOpen` 均返回 `kIOReturnUnsupported`。 |
| Android 宿主 | 此模式仅编译 API 33 的 AArch64 目标文件。[独立的 Android 宿主构建与测试](android-metal.md)已在 API 35 上验证计算与像素回读。 |

未连接宿主时，退出码 0 表示空设备和驱动加载检查均通过。

## 从自检到常规启动的限制

1. **系统版本与 CPU 架构。** [iDroid 的构建脚本](https://github.com/tiann/iDroid/blob/b0ccb2d2b7c7880657cec43f5c7a2874ae032ad5/scripts/build-gpu.sh#L58-L114) 默认使用 arm64e 和 iOS 27.0。实验改用 arm64 和 16.5，并调整插件的最低版本和平台。16.5 缺少 `MTLTensorDomain` 与 `MTLLogStateErrorDomain`。这两处只用于已明确拒绝的接口，[兼容头](../tools/reims/domains.h)为其提供本地错误域字符串。新 GPU 的特性声明仍需按 iPhone X 和实际后端逐项核对。
2. **内核接口。** [HakiOS 的显示驱动](../xnu/files/iokit/Kernel/MiniIOMobileFramebuffer.cpp) 默认发布名为 `sgx` 的空服务。[reims 的初始化路径](https://github.com/steelbrain/reims-vgpu/blob/abc5591f05303feed659d4236edfdef15c03aec7/guest/bundle/src/RgfxMetalDevice.mm) 先调用 IOGPU 父类，再打开 RGFX。两条测试路径已处理设备、上下文、资源与命令队列。只设置插件名会让系统尝试初始化一个尚不可用的设备。
3. **地址空间。** [iDroid 的协议](https://github.com/tiann/iDroid/blob/b0ccb2d2b7c7880657cec43f5c7a2874ae032ad5/kernel/gpu_link.h) 在 Android 进程之间传递 Unix 套接字消息和文件描述符。完整虚拟机中的 XNU 无法直接使用这些宿主描述符。需要在宿主侧持有它们，在客体侧只暴露已授权的共享页和偏移量。[HakiOS 的 GLES 环形队列](../xnuloader/bootstub/hkgpu.h) 有 6 个槽，共 960 KiB。[现有解码器](../apk/com.hakios.vm/app/src/main/cpp/guest_gpu.c) 不识别 RGFX 命令。iDroid 自带的 Adreno 840 记录中，协议版本为 3，共享区域为 1 GiB。这是样本的地址窗口，不能据此推定所有设备都要预分配 1 GiB 物理内存。
4. **显示和同步。** [iDroid 的宿主](https://github.com/tiann/iDroid/blob/b0ccb2d2b7c7880657cec43f5c7a2874ae032ad5/gpu/host/gpu-host.cpp) 还管理 IOSurface、共享事件和显示缓冲区。现有 GLES 自检无法验证 Vulkan 的扩展、特性、队列和内存要求。应以 [iDroid 锁定的源码和补丁](https://github.com/tiann/iDroid/blob/b0ccb2d2b7c7880657cec43f5c7a2874ae032ad5/gpu/sources.lock) 构建并实际创建设备，记录拒绝原因。未通过时保留现有 GLES 和软件渲染路径。

## 后续接入的验收顺序

1. 在支持 KVM 的设备上复测 Android 本机自检，验证多队列并发、虚拟机暂停和恢复。
2. 补齐跨进程资源共享相关的 [RGFX 客户端协议](https://github.com/steelbrain/reims-vgpu/blob/abc5591f05303feed659d4236edfdef15c03aec7/guest/kext/src/RgfxUserClientABI.hpp)。校验选择器版本、页对齐、偏移范围、对象归属。Android 已有[进程退出后的存档恢复测试](android-metal.md#metal-连接中断后重新启动)、[通信无响应测试](android-metal.md#检测进程存活但通信中断)、[写入存档时的中断恢复测试](android-metal.md#保存期间-metal-通信中断)和[宿主仍能应答时的 Vulkan 队列停顿测试](android-metal.md#检测-vulkan-队列停顿)，还需验证真机重启。
3. 测试 IOSurface 的多平面采样、色彩转换和着色器并发访问、真机长时间跨队列事件等待和 SpringBoard 的连续显示。覆盖后台恢复及宿主退出，最后按[现有基准](android-benchmarks.md)比较帧时间、内存和触摸延迟。

默认构建不向 APK 添加第三方驱动。集成时要分别核对 [HakiOS 的目录许可](../LICENSE)、[reims-vgpu 的许可](https://github.com/steelbrain/reims-vgpu/blob/abc5591f05303feed659d4236edfdef15c03aec7/LICENSE) 和 [iDroid 的 GPU 实现](https://github.com/tiann/iDroid/blob/b0ccb2d2b7c7880657cec43f5c7a2874ae032ad5/gpu/README.md)，保留组件边界和相应的源码及构建说明。
