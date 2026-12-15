# 原生级 APK：KVM 上的 XNU 与宿主 Vulkan

这是设计，不是已实现的功能。日期 2026-10-28。它描述怎样在安卓仍在运行的前提下，把本仓库的 XNU 与 iOS 16.5 用户空间放进一台虚拟机，并由这台手机的 Vulkan 驱动把像素送到屏幕上。

现有的两条运行路径保持不动：

- 真机：`fastboot boot`，`xnuloader/`，`gpu=1` 时由 `hakios.adreno.c` 的 `hakios_gpu_submit()` 写 Adreno 环。
- QEMU：`qemu/run.sh` 的 `-accel tcg` 与 ramfb，只做没有手机时的调试。

本文的路径不使用这两条的显示和 CPU 执行方式。

## 验收契约

下面四条同时成立，才叫原生级。少一条就还是模拟器。

1. 客户机指令在手机的 ARM 核心上经 KVM 直接执行。没有 TCG，没有按条翻译。
2. 屏幕上每个像素由这台手机的 Vulkan 驱动写入 `AHardwareBuffer`，再由 SurfaceFlinger 扫描输出。客户机 CPU 不读回这张扫描表面。
3. 稳定运行后，一帧只有一次门铃式虚拟机退出。退出发生在帧结束，不发生在每一次绘制。
4. 着色器编译只发生在第一次见到该管线时。稳定帧不再调用编译器。GPU 画过的 `IOSurface` 不再拷进引导帧缓冲。

60 Hz 时一帧的预算是 16.6 ms，120 Hz 时是 8.3 ms。宿主把环录成命令缓冲的时间，在管线缓存命中时要落在 2 ms 以内。

## 交付物

普通安装、只链接官方 Microdroid 接口的 APK 做不到上面的契约。官方应用虚拟机接口启动的是 Microdroid 和里面的一个 `.so`（`assets/vm_config.json` 里 `os.name = microdroid`），没有 GPU，也不能换成 XNU。

达成契约的东西是三块，一起交付：

| 块 | 是什么 |
|---|---|
| 平台 crosvm | 在 AOSP 的 crosvm 上增加一个 virtio 设备 `virtio-hakios`。VirtualizationService 允许本包走「自定义内核 + 磁盘」那条路径，并把应用的 `ANativeWindow` 交进这个设备 |
| 特权应用 | 持有 Surface、Choreographer、触摸、AAudio、VpnService，并作为 `virtio-hakios` 的宿主端运行 Vulkan |
| 客户机 | 本仓库的 XNU、新的 `hakios-bootstub`、`libhakios.vulkan`。系统镜像仍由使用者从自己的 IPSW 生成，不打进应用 |

应用的权限模型与 `com.android.virtualization.terminal` 相同：包名在 VirtualizationService 的允许列表里，能传入原始内核文件描述符、磁盘文件描述符和 `ANativeWindow`。它是平台特权应用，随 AOSP 镜像或 priv-app 安装。往未改过的零售系统上侧载一个普通 APK，不在本设计里。

虚拟机是非保护的，crosvm 不加 `--protected-vm`。保护虚拟机会把客户机内存从宿主地址空间摘掉，而宿主的 Vulkan 驱动必须导入扫描表面。隔离靠这个应用自己的进程边界。

## 为什么切在这里

iOS 16.5 的窗口服务器有 Metal 设备就走 Metal，否则走 OpenGL ES，再否则走自己的软件光栅。本仓库里真正在画界面的是 OpenGL ES：`userland/src/eagl.c` 替换 `EAGLContext`，经 `userland/src/hakios.gl.h` 进入驱动。`hakios_gl_surface_texture()` 约定纹理与 `IOSurface` 共用同一块内存，不拷贝。Metal 的 `_MTLDevice` / `IOGPUMetalDevice` 对象图和向内核提交的 ABI 还没写；AIR 到位码的编译已经在 `tools/mesa/air/` 和 `docs/air.md`。

`VkCommandBuffer` 是驱动私有对象。客户机里录好的命令缓冲不能在宿主的 Adreno 驱动上提交。宿主必须自己录制、自己 `vkQueueSubmit`。

Adreno 同时只能有一个主人。把 GPU 寄存器直通给客户机之后，宿主没有设备可以合成这个应用的窗口，安卓界面和本应用不能同时在屏上。直通留在现有的 `fastboot boot` 会话里，那次会话本来就不需要安卓同时画界面。

窗口服务器不提交 Direct3D，也不提交 Vulkan。DXVK、Zink、Venus 叠在 `eagl.c` 外面都会让每一条绘制变成一次虚拟机退出。本设计只留一道接缝，切在已经存在的 `hakios.gl.h`：`eagl.c` 继续不知道背后是哪块 GPU。

## 运行时

```
安卓
  特权应用 com.hakios.vm
    Surface / Choreographer / MotionEvent / AAudio / VpnService
    Vulkan 设备（这台手机的 Adreno 驱动）
    管线缓存（应用存储里的文件）
         ▲
         │  稳定帧：共享环里一整帧绘制，一次门铃
         │  AHardwareBuffer：GPU 扫描表面，或可被 CPU 映射的线性表面
  平台 crosvm（非保护虚拟机，KVM）
    GICv3、PSCI、ARM 通用定时器
    virtio-blk ×2、virtio-net、virtio-input、virtio-sound、vsock
    virtio-hakios：共享内存区 + eventfd + ANativeWindow
         ▲
客户机 EL1   XNU（本仓库的内核）
  hakios-bootstub          代替 UEFI 的 xnuloader
  backboardd
    eagl.c                 现有文件，继续做 CoreAnimation 的修正
    libhakios.vulkan       新的 hakios.gl.h 后端，代替 freedreno
  hakios.vkbridge          新的内核设备：映射共享区、门铃、垂直同步
```

crosvm 仍由 VirtualizationService 拉起。Vulkan 不链进 crosvm 进程；应用进程是 virtio-hakios 的 vhost-user 后端，crosvm 只转发队列和共享内存。这样平台 VMM 的改动限于一个设备，着色器缓存和 Surface 生命周期留在应用里。

## 启动

### crosvm 交给 stub 的约定

crosvm 按 Linux 的方式装入内核：镜像在客户机物理地址 `0x80080000`，入口时 `x0` 指向 FDT。AOSP 里这块内存的布局是：物理内存基址 `0x80000000`，内核 `0x80080000`，普通模式下 FDT 在物理内存末尾减 `0x200000`。

XNU 不吃这套约定。`xnuloader/loader.c` 今天的契约是：

| 符号 | 值 | 含义 |
|---|---|---|
| `PAYLOAD_BASE` | `0xF0000000` | 手机和 QEMU 上 `XNUP` 载荷的位置。stub 路径不使用这个地址 |
| `PAYLOAD_MAGIC` | `0x50554E58`（`XNUP`） | 载荷魔数 |
| `KERNEL_VIRT_BASE` | `0xFFFFFFF004000000` | `boot_args.virtBase` |
| `KERNEL_LINK_OFFSET` | `0x03000000` | 内核文本在基址之上 48 MB |
| `BASE_ALIGN` | `0x02000000` | 物理基址按 32 MB 对齐，对应 16 KB 页的 L2 块 |
| `MAX_MEM_SIZE` | `0x180000000` | 6 GB。引导页表覆盖 8 GB |
| `PAGE_SIZE_MAX` | `0x4000` | 16 KB 页 |

crosvm 装入的那个镜像是新的 `hakios-bootstub`，带 Linux ARM64 Image 头（偏移 `0x38` 处为 `ARM\x64`），这样 VirtualizationService 的「内核 + 磁盘」路径能加载它。stub 不依赖 UEFI，也不依赖 EDK2。

stub 做四件事：

1. 读 FDT，得到内存大小和各个 virtio-mmio 节点（基地址、中断、设备 id）。
2. 在 FDT 给出的 RAM 里选一块按 `BASE_ALIGN` 对齐的物理窗口，大小不超过 `MAX_MEM_SIZE`，把 XNU 的 Mach-O 段拷进去。系统卷不放进这块 RAM。
3. 造 Apple 设备树和 `boot_args`，字段与 `loader.c` 里的 `struct boot_args` 一致：`virtBase`、`physBase`、`memSize`、`deviceTreeP`、`commandLine`、显示参数。身份描述用 `xnuloader/mkidentity.sh` 从使用者自己的 IPSW 生成的同一份数据，编进 stub 或放在 initrd 的一个固定段里。设备树里的 virtio 基地址来自 FDT。
4. 关掉 MMU，跳进 XNU 入口。入口状态与 `loader.c` 今天跳转时相同。

启动参数至少包括：`cpus=N`、`virtio_input=1`、`virtio_net=1`、`virtio_blk=1`、`virtio_sound=1`、`virtio_hakios=1`、`root_blk=1`。`root_blk=1` 表示根是 virtio 块设备上的只读 APFS，不是现在的 `/dev/md0` 驻留内存盘。

### 现有 virtio 驱动要改的一点

`hakios.virtio_blk.c`、`hakios.virtio_input.c`、`hakios.virtio_net.c`、`hakios.virtio_sound.c` 的设备逻辑继续用。它们今天只在对应的 `virtio_*=1` 启动参数下初始化，并且 MMIO 地址是 QEMU `virt` 机型的常量，文件头写明这个地址在手机上没有意义。

stub 路径上，基地址和中断从 Apple 设备树读取，设备树的数字来自 crosvm 的 FDT。QEMU 常量留作该参数缺省时的回退，这样 `qemu/run-ios.sh` 不用改。

## 内存和磁盘

现有 QEMU 会话把 `system.apfs` 放进客户机 RAM（`qemu/run-ios.sh` 里 `RD_ADDR=0xFC000000`，`RESIDENT_RD_OFFSET = 0x08000000`）。那份镜像因此同时占用客户机内存和宿主内存。本路径改为两块 virtio-blk，系统镜像留在宿主文件里。

| 盘 | 宿主文件 | 客户机 | 读写 |
|---|---|---|---|
| 系统卷 | 使用者用 `userland/build.sh` 从自己的 IPSW 生成的 `system.apfs` | 只读 APFS，作为根 | 只读 |
| 数据卷 | 应用私有目录里的 `var.img` | `/private/var`，跨启动保留 | 可写 |

`hakios.virtio_blk.c` 今天拒绝写请求，注释写明整个移植没有理由去写那份镜像，设备节点是 `/dev/rvblk0`，同时只允许一个请求在飞，不等中断，靠观察 used ring。这个行为对系统卷继续有效：系统盘就是 `/dev/rvblk0`，只读。

数据卷是第二台设备 `/dev/rvblk1`，由同一个驱动以 `virtio_blk_rw=1` 打开写。写只接受发往这台设备的请求。系统盘上的写仍然拒绝。请求完成继续可以轮询；数据卷不在显示路径上，一块请求在飞对 `/private/var` 足够。根文件系统的块缓存未命中仍由宿主页缓存满足，与该文件现有注释一致。

只读 APFS（`xnu/files/bsd/miscfs/apfs/`）的块后端从驻留内存盘改到 `/dev/rvblk0`。`root_blk` 缺省时保持今天的内存盘行为，真机和 QEMU 不受影响。

客户机 RAM 只留给内核、进程、页缓存和必须映射进来的 CPU 表面。基准配置是宿主物理内存 12 GB、客户机 6 GB（与 `MAX_MEM_SIZE` 一致）。8 GB 内存的手机不在基准里。

应用不内嵌 iOS。系统镜像放在外部存储，由使用者提供，和现在 `sysimage/fetch.sh` 的边界相同。

## GPU

### 表面由谁分配

两类缓冲都由宿主的 Gralloc 分配。客户机不能分配一块普通客户机页再指望它被 Adreno 零拷贝扫描，因为扫描和 GPU 渲染要求的是驱动认可的 `AHardwareBuffer`。

| 类 | `AHardwareBuffer` 用法 | 谁写像素 | 客户机可见性 |
|---|---|---|---|
| GPU 扫描表面 | `GPU_COLOR_OUTPUT`、`GPU_SAMPLED_IMAGE`、`COMPOSER_OVERLAY` | 只有宿主 Vulkan 队列 | 客户机只持有编号，CPU 不映射 |
| CPU 表面 | 加上 `CPU_READ_OFTEN`、`CPU_WRITE_OFTEN`，线性 | 客户机 CPU，按今天的 `IOSurface` 方式写 | 整块映射进客户机物理地址 |

格式固定为 `VK_FORMAT_B8G8R8A8_UNORM`。`eagl.c` 已经把蓝先像素送进名为 `GL_RGBA` 的纹理；格式在这一处定死，避免为了换通道再拷一帧。

CPU 表面若被驱动改成贴图布局，代价与普通安卓应用更新一张 CPU 纹理相同。GPU 扫描表面不允许这条路径。

### 客户机库

新库 `libhakios.vulkan` 实现 `hakios.gl.h` 里现有的入口：

- `hakios_gl_create`、`hakios_gl_make_current`、`hakios_gl_destroy`、`hakios_gl_library`
- `hakios_gl_surface_texture`：对 GPU 扫描表面返回成功且不拷贝；对映射不了的表面返回 0，`eagl.c` 因而走它今天已经有的「填纹理、帧末读回」路径

`eagl.c` 对 CoreAnimation 的修正留在原处，不搬进新库：像素坐标、通道顺序、无程序绘制、`EXT_shader_framebuffer_fetch`、可变半径模糊的处理。CoreAnimation 的九十个「函数」名仍由 `HAKIOS_CA_FUNCTIONS` 描述。

从 `hakios.gl.h` 往下，这条路径不进入 Mesa，也不调用 `hakios_gpu_submit()`。freedreno 仍是 `gpu=1` 真机后端。构建镜像时用后端选择把 `libhakios.vulkan` 放进窗口服务器，而不是把两套同时装进同一次 `GL=1` 真机会话。

着色器文本经过 `eagl.c` 的现有改写之后，在客户机里用 glslang 编成 SPIR-V。SPIR-V 是过界的格式。`VkCommandBuffer` 不过界。

### 共享区

`virtio-hakios` 向客户机提供一块共享内存，由宿主分配并映射进客户机。布局：

| 区域 | 大小 | 内容 |
|---|---|---|
| 控制页 | 4 KB | 下面的 `hkgpu_ctrl` |
| 环 | 1 MB | 变长记录，客户机写，宿主读 |
| 着色器 blob | 16 MB | SPIR-V，按偏移引用，不随帧复制 |
| 顶点与均匀数据 | 4 MB | 绘制引用的小块数据 |
| 结果槽 | 4 KB | 创建类请求的完成状态。绘制不写这里 |

控制页：

```c
struct hkgpu_ctrl {
    uint32_t version;          /* 1 */
    uint32_t features;         /* bit0: raster-order attachment 可用 */
    uint32_t prod;             /* 客户机：下一条记录的字节偏移 */
    uint32_t cons;             /* 宿主：已消费的字节偏移 */
    uint32_t completed_frame;  /* 宿主 GPU 已完成的帧号 */
    uint32_t front_surface;    /* 当前扫描表面的客户机编号 */
    uint32_t create_seq;       /* 客户机填写，宿主完成后回写 */
    uint32_t create_status;    /* 0 成功，非 0 为 errno 风格的拒绝原因 */
    uint64_t create_ipa;       /* CPU 表面映射进客户机后的物理地址；GPU 表面为 0 */
    uint64_t vsync_cntvct;     /* 宿主写下一次呈现的客户机虚拟计数器值 */
    uint64_t epoch_host_ns;    /* 建立纪元时的宿主 CLOCK_MONOTONIC 纳秒 */
    uint64_t epoch_cntvct;     /* 同一瞬间的客户机 CNTVCT */
    uint64_t doorbell;         /* 客户机递增；宿主的 eventfd 与此配对 */
};
```

`prod`、`cons`、`completed_frame`、`doorbell` 都是释放/获取语义。环绕回时双方以字节偏移模环长计算，记录不跨过环尾：放不下就先填一条空记录把尾部垫满。

记录头：

```c
struct hkgpu_rec {
    uint32_t op;
    uint32_t bytes;    /* 载荷长度，8 的倍数，不含这个头 */
    uint64_t seq;
};
```

操作码：

| op | 值 | 何时可以敲门铃 | 载荷 |
|---|---|---|---|
| `CREATE_IMAGE` | 1 | 可以。创建不在稳定帧里 | `surface_id`、`width`、`height`、`format`、`usage`（0 GPU 扫描，1 CPU 线性） |
| `DESTROY_IMAGE` | 2 | 可以 | `surface_id` |
| `SHADER` | 3 | 可以 | `shader_id`、`stage`（1 顶点，2 片元）、`spirv_bytes`、`spirv_off`（blob 内偏移） |
| `PIPELINE` | 4 | 可以 | `pipeline_id`、顶点与片元着色器 id、混合、是否 framebuffer fetch、视口宽高 |
| `DRAW` | 5 | 不可以 | `pipeline_id`、顶点偏移与长度、均匀数据偏移与长度、最多 8 张纹理、裁剪矩形 |
| `BARRIER` | 6 | 不可以 | 资源 id 与状态。用于同一张表面先写后采样，包括模糊那类自依赖 |
| `FRAME_END` | 7 | 必须，且是这一帧唯一的一次 | `frame_id`、扫描表面 id |
| `DESTROY_SHADER` | 8 | 可以 | `shader_id` |
| `DESTROY_PIPELINE` | 9 | 可以 | `pipeline_id` |

稳定帧里只允许出现 `DRAW`、`BARRIER` 和结尾的一条 `FRAME_END`。`CREATE_*`、`SHADER`、`PIPELINE` 在第一次使用时发生，宿主可以为此额外响一次门铃；它们的结果写在结果槽，客户机等 `create_seq` 匹配后再继续。这些请求不得出现在已经开始、尚未 `FRAME_END` 的帧里。

`EXT_shader_framebuffer_fetch` 做成 Vulkan 的 input attachment。控制页 `features` 的 bit0 表示宿主驱动提供 `VK_ARM_rasterization_order_attachment_access`（或等价的 `VK_EXT_rasterization_order_attachment_access`）。bit0 为 1 时，活力色和模糊走子通道，不读回像素。bit0 为 0 时，宿主对这一张附件做一次额外拷贝再采样，并在日志里留下一次说明。基准机型应使 bit0 为 1。Adreno 上这个扩展是预期路径。

### 宿主怎样消费

应用里一个线程堵在 virtio-hakios 的 eventfd 上。醒来后它把 `cons` 追到 `prod`：

- 创建类记录：分配 `AHardwareBuffer`，用 `VK_ANDROID_external_memory_android_hardware_buffer` 导入为 `VkImage`，需要 CPU 映射时把 dma-buf 经 crosvm 映到 `create_ipa`，然后写结果槽。
- `SHADER` / `PIPELINE`：以 SPIR-V 字节和管线状态的哈希为键查找应用存储里的缓存。未命中才编译，并把结果写入缓存。
- `DRAW` 与 `BARRIER`：追加进这一帧的 `VkCommandBuffer`。此时不提交。
- `FRAME_END`：`vkQueueSubmit` 到这台手机的 Vulkan 队列，目标是该帧声明的扫描表面。提交使用时间线信号量，值为 `frame_id`。GPU 完成后把 `completed_frame` 写成这个帧号，再 `vkQueuePresentKHR` 到应用的 `Surface`。呈现用的就是同一块 `AHardwareBuffer`。

客户机在复用一张 GPU 扫描表面之前等待 `completed_frame` 不小于占用它的那一帧。这一等待对应 `eagl.c` 里帧末等 GPU 的现有行为。没有它，零拷贝会在下一帧写坏上一帧。

### 内核桥

新设备 `xnu/files/bsd/dev/hakios.vkbridge.c`，仅当 `virtio_hakios=1`。它做三件事：

1. 把控制页、环、blob 和顶点区映射给窗口服务器。`libhakios.vulkan` 通过这个映射写环，不通过每次绘制的系统调用。
2. 把客户机对 `doorbell` 的写入变成 virtio 通知。
3. 把宿主的垂直同步事件转给帧缓冲驱动。

`MiniIOMobileFramebuffer.cpp` 今天的交换把各层表面拷进引导程序留下的帧缓冲，垂直同步是定时器。`virtio_hakios=1` 时，交换只把前台那张 `IOSurface` 的编号写进 `front_surface`，不做像素拷贝。窗口服务器起来之前，文字控制台仍走原来的拷贝。

`kFBMethodSwapBegin`、`kFBMethodSwapEnd`、`kFBMethodSwapWait` 的选择子（4、5、6）和 0x46c 字节的交换请求布局不变。变的是 `SwapEnd` 在这条路径上的动作。

### Metal 以后走同一条环

Metal 不另做一块 GPU，也不另做一套传输。AIR 到位码的编译继续用 `tools/mesa/air/`；位码之后从 NIR 到 SPIR-V，再以 `SHADER` 和 `PIPELINE` 进入同一个环。`_MTLDevice` 那棵对象图仍然要按 `docs/air.md` 开头的范围另写。在它完成之前，窗口服务器继续走 OpenGL ES 渲染器。真机上今天的界面就是这套渲染器画的，所以界面的验收不依赖 Metal 运行时先完成。

自绘 Metal 的应用（网页里的 WebGL、相机取景、部分动画）在对象图和提交 ABI 完成之前不会上这块 GPU。这和本仓库今天在真机上的界限相同。

## 垂直同步、输入、声音、网络

垂直同步的主人是宿主的 Choreographer。宿主把下一次呈现的时间写成 `vsync_cntvct`。`MiniIOMobileFramebuffer` 在 `virtio_hakios=1` 时等这个值，不再用自己的 60 Hz 定时器。`fb_hz` 只在该参数缺省时有效。呈现和安卓面板的扫描是同一次垂直同步。

触摸走现有的 virtio-input。应用把 `MotionEvent` 写进去，时间戳从宿主的 `CLOCK_MONOTONIC` 经 `epoch_host_ns` 与 `epoch_cntvct` 换到客户机的 `mach_absolute_time`。现有的 `tl:` 延迟测量因此仍然可比。电源键和音量键是应用处于前台时截下的 `KeyEvent`，映射到 QEMU 路径已经使用的那些输入事件。

声音走现有的 virtio-sound。宿主用 AAudio 独占模式，周期与客户机一致，128 或 256 帧。这是安卓音频 HAL 的低延迟路径。Hexagon 音频 DSP 不进这台虚拟机。

网络走现有的 virtio-net。应用内一个 `VpnService` 把客户机的包送到手机的网络，不需要 root。这不是蜂窝，也不是 `hakios.wifi.c` 那块 WCN6750。

## 一帧

60 Hz 时顺序固定：

1. 客户机在真核上把这一帧的 `DRAW` 和 `BARRIER` 写进环。
2. `FRAME_END` 一次门铃，一次虚拟机退出。
3. 宿主把环录成 `VkCommandBuffer`。缓存命中时不调用着色器编译器。这一步落在 2 ms 以内。
4. `vkQueueSubmit` 到 Adreno，写入该帧的 GPU 扫描表面。
5. 同一块 `AHardwareBuffer` 在这次垂直同步呈现到 `Surface`。

守住的不变量：

- 稳定帧只有一次虚拟机退出。
- 稳定帧不调用着色器编译器。
- 扫描表面没有 CPU 读回。
- GPU 表面不拷进引导帧缓冲。
- 创建、着色器和管线不出现在已经开始的帧的中间。

## 应用与平台

### 平台

AOSP 改动限于虚拟化相关的包：

- crosvm 增加 virtio-hakios 的前端，共享内存用 virtio 的共享内存区，通知用 eventfd。后端是 vhost-user，套接字交给应用。
- VirtualizationService 接受本包的自定义内核文件描述符、两块磁盘的文件描述符，以及 `ANativeWindow`。窗口的传递方式与车载 virtio-gpu 把显示交进客户机同类，协议换成上面的绘制流，不使用 gfxstream。
- 允许列表加入 `com.hakios.vm`。不使用 Microdroid 的 `vm_config.json`。

### 应用

`com.hakios.vm` 是 priv-app。进程内的组成：

| 部分 | 职责 |
|---|---|
| `vm` | 向 VirtualizationService 提交内核、`system.apfs`、`var.img`，管理客户机生命周期 |
| `vk` | Vulkan 设备、管线缓存、环的消费者、`AHardwareBuffer` 导入 |
| `ui` | 全屏 `SurfaceView`、Choreographer、触摸与按键、保持前台 |
| `audio` | AAudio 独占流 |
| `net` | VpnService |

应用保持前台服务，避免 Surface 被系统销毁。VirtualizationService 的现有规则是：启动虚拟机的客户端进程被杀掉时，虚拟机一起结束。低内存杀手仍然可以杀掉这个进程。`var.img` 在进程死掉之后还在，下次启动接着用。

宿主 GPU 上下文丢失时，应用丢弃当次的 `VkPipeline` 对象，保留磁盘上的管线缓存，并让客户机把仍然存活的 `SHADER` 与 `PIPELINE` 再送一次。客户机侧的绘制流格式不变。

### 安装形态

随修改过的 AOSP 镜像安装，或作为该镜像里的 priv-app。使用者另外放入自己的 `system.apfs`。内核与 bootstub 可以跟镜像走，因为它们是本仓库编出来的，不含 iOS。

基准机型：有 KVM、能跑非保护虚拟机、物理内存不少于 12 GB、Vulkan 驱动能导入 `AHardwareBuffer`，并且报告光栅序附件扩展。第一台用来对照的真机仍然是 POCO X5 Pro（`redwood`，Adreno 642L）；应用跑在宿主安卓上，不依赖把这台机器的 KGSL 节点交进客户机。

## 要改和要加的文件

已有文件，只在新启动参数下改变行为：

| 文件 | 改动 |
|---|---|
| `xnuloader/loader.c` | 造 `boot_args` 和 Apple 设备树的逻辑抽成能被 stub 和 UEFI 应用共用的部分。UEFI 入口保持原样 |
| `xnu/files/bsd/dev/hakios.virtio_blk.c` | 地址来自设备树；`/dev/rvblk1` 在 `virtio_blk_rw=1` 时接受写；`/dev/rvblk0` 继续拒绝写 |
| `xnu/files/bsd/dev/hakios.virtio_input.c` | 地址来自设备树 |
| `xnu/files/bsd/dev/hakios.virtio_net.c` | 地址来自设备树 |
| `xnu/files/bsd/dev/hakios.virtio_sound.c` | 地址来自设备树 |
| `xnu/files/iokit/Kernel/MiniIOMobileFramebuffer.cpp` | `virtio_hakios=1` 时 `SwapEnd` 只发布 `front_surface`，垂直同步等 `vsync_cntvct` |
| `userland/src/eagl.c` | 不改绘制修正。选择新库作为 `hakios.gl.h` 的后端 |
| `userland/build.sh` | 新的镜像开关，把 `libhakios.vulkan` 放进窗口服务器。`GL=1` 的真机镜像继续是 Mesa |

新文件：

| 文件 | 职责 |
|---|---|
| `hakios-bootstub/`（或 `xnuloader/bootstub/`） | Linux Image 头、解析 FDT、放置 XNU、跳进内核 |
| `xnu/files/bsd/dev/hakios.vkbridge.c` | 共享区映射、门铃、垂直同步 |
| `userland/src/vulkan_gl.c` | `hakios.gl.h` 的 Vulkan 绘制流后端 |
| 平台树里的 crosvm 设备 | virtio-hakios 前端与 vhost-user |
| `com.hakios.vm` | 宿主应用 |

不改 `hakios.adreno.c` 的提交路径。`hakios_gpu_submit()` 仍是真机 `gpu=1` 的入口。

## 实现顺序

每一步都可以在上一步已经成立的情况下单独验证。顺序本身不是另一套架构。

1. bootstub 在 crosvm 里把现有的 `userland/src/hello.c` 跑起来。客户机 `cpus=1`，控制台经 virtio 串口回到 logcat。此时还没有 Surface。
2. virtio 地址改由 FDT 提供。`/dev/rvblk0` 上的只读 APFS 作为根，启动到 launchd。数据卷先不写。
3. 接上 virtio-hakios。客户机只发送 `CREATE_IMAGE` 和 `FRAME_END`，宿主把扫描表面清成客户机指定的颜色并呈现。用来证明零拷贝和一次门铃，不涉及 CoreAnimation。
4. `libhakios.vulkan` 实现到 `eagl.c` 能把 SpringBoard 的 OpenGL ES 绘制送进环。管线缓存开启。用现有的帧时间日志核对 2 ms 录制预算和一次退出。
5. 垂直同步锁定、触摸时间戳、AAudio、VpnService、`/dev/rvblk1` 的可写数据卷。
6. Metal 运行时作为同一条环的第二个客户，按 `docs/air.md` 的范围另做。界面验收不阻塞在这一步上。

## 不在这台虚拟机里的硬件

蜂窝（`hakios.mpss.c`、`hakios.ipa.c`）、Wi-Fi 芯片（`hakios.wifi.c`）、摄像头、Hexagon 音频 DSP、振动、真实 UFS 和 Secure Enclave 留在真机启动路径。本设计的原生级指 CPU 执行和屏幕合成，不包括这些外设。

Apple 账户登录不在范围内，与 `LEGAL.md` 一致。

## 失败时的行为

| 情况 | 行为 |
|---|---|
| 环在一帧中途放不下 | 客户机停止追加绘制，发出带错误标记的 `FRAME_END`，宿主丢弃该帧命令缓冲并仍把 `completed_frame` 向前拨，避免客户机死等。日志记一次。这是预算失败，不是正常帧 |
| 结果槽在创建完成前被下一次创建覆盖 | 客户机一次只允许一个未完成的创建。违反时宿主写 `create_status` 为忙，客户机重试 |
| Surface 被系统销毁 | 前台服务用来降低发生率。真的销毁时，应用重建 `VkSurfaceKHR`，扫描表面按 `CREATE_IMAGE` 重新分配，客户机从下一帧继续 |
| 进程被低内存杀手杀掉 | 虚拟机按 AVF 的规则一起结束。`var.img` 保留 |
| 宿主没有光栅序附件扩展 | bit0 为 0，该附件多一次拷贝，日志说明一次。不把这条拷贝算进验收通过的机型 |
| 客户机等待 `completed_frame` 超时 | 帧缓冲驱动丢掉这一次交换并继续等下一次垂直同步，不在客户机里读回像素来「补救」 |
