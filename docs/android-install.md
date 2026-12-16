# 在 Android 上安装 HakiOS 系统镜像

## 准备文件

APK 不含 iOS 系统镜像。请使用你有权使用的镜像。按 [QEMU 快速开始](../README.zh.md#qemu-快速开始)准备构建环境，在项目根目录运行以下命令。

```sh
make fetch
make images
sha256sum userland/system.apfs
```

将 `userland/system.apfs` 传到手机。也可以用以下任一命令打包，只传生成的压缩包。

```sh
gzip -c userland/system.apfs > system.apfs.gz
zip -j system.zip userland/system.apfs
```

ZIP 根目录只能有一个文件，文件名为 `system.apfs`。GZIP 解压后应直接得到镜像。请勿选择 `root.apfs`、原始 IPSW、DMG 或 IPA。向导不会在手机上将苹果固件转换为 HakiOS 镜像。

## 安装和启动

1. 打开 HakiOS，查看设备检查结果。安装镜像不需要 KVM。启动 iOS 时优先使用 KVM，也可以在没有 KVM 的设备上使用下文的 TCG 模拟启动。可在「高级选项」中运行「兼容性自检」。
2. 点「选择镜像文件」，在 Android 文件选择器里找到传入的文件。向导会读取 APFS 容器头，检查校验和并计算解压后的大小。
3. 确认文件和可用空间，点「开始安装」。手机需要额外容纳一份完整的解压后镜像。源文件仍会保留，替换期间旧镜像也会保留。请另留空间供后续用户数据增长。
4. 保持应用运行。进度条的前半段是写入，后半段是读回校验。完成后可长按复制 SHA-256，与电脑上未压缩的 `system.apfs` 摘要比对。两者一致且设备检查通过后，点「启动 iOS」或「模拟启动 iOS · TCG」。

写入校验会比较输入数据和写入后读回的数据。APFS 文件头和长度检查无法验证系统来源、版本或可启动性。

## 无 KVM 时模拟启动 iOS

1. 安装镜像后查看「设备检查」。如果硬件虚拟化显示「无 KVM · 可用 TCG」，点「模拟启动 iOS · TCG」。也可先在「管理 IPA 应用包」安排安装、更新、打开或卸载。取消启动选择会保留当前待办操作。
2. 选择「软件启动」，由 CPU 绘制桌面。带有 [Metal 桌面镜像](android-metal.md#用-metal-启动-ios)的 APK 还提供「Metal 启动」，由 Android 的 Vulkan 宿主处理 Metal 命令。首次使用 Metal 建议先在「高级选项」运行宿主和客体自检。如果设备或镜像不支持 Metal，返回主页重新选择软件启动。
3. 启动可能需要数分钟。请保持应用在前台。启动面板显示已等待的时间，可点「取消启动」。虚拟机默认等待桌面启动最多 12 分钟。若桌面启动时仍在安装或更新 IPA，TCG 模式会从此时起再留出 12 分钟等待安装结果。
4. 进入桌面后，按 Android 返回键可在会话面板中确认启动方式和图形模式。使用「保存并退出」后，下次启动会读回同一系统镜像的 iOS 数据盘。切换 CPU 或图形模式不会创建另一份存档。

**天气和日历一直空白时**，保存并退出，重新点「模拟启动 iOS · TCG」，勾选「仅本次 Metal 启动使用慢速时钟」，再点「Metal 启动」。会话面板应显示「TCG（1/3 时钟）」。进入桌面后还需等待小组件更新。天气显示「No weather data」表示卡片已绘制，尚无预报数据。

两张卡片都有内容后，建议点「保存并退出」，再从主页点「模拟启动 iOS · TCG」，保持慢速时钟未勾选，点「Metal 启动」。Android 15 模拟器实测，恢复常速后仍能看到两张卡片。此结果未验证后续内容更新。

慢速时钟会让 iOS 内部计时和动画降到约三分之一速，系统时间会逐渐落后。需要准确计时的应用建议使用常速。Android 的等待计时和保存超时保持原速。连接中断后点「重试 Metal」会保留选择，切到软件渲染或从主页重新启动会恢复默认时钟。详见[小组件验证](android-metal.md#无-kvm-时的桌面测试时钟)。

[启动器](../apk/com.hakios.vm/app/src/main/java/com/hakios/vm/QemuLauncher.kt)仅在 KVM 检测失败时查询随包 QEMU 的 `-accel help`，只有命令成功且明确列出 `tcg` 才显示模拟入口。若没有可执行的 ARM64 运行时或两种加速器均不可用，仍无法启动完整 iOS。XNU 单独自检仍要求 KVM。启动前台应用时，常速 TCG 在桌面启动信号后至少等待 5 秒，1/3 时钟至少等待 15 秒，并要求已有显示输出。

TCG 模拟 Cortex-A76，在虚拟机中运行 XNU 和 iOS 服务。软件启动使用 2 个虚拟 CPU。Metal 在 Android 可用处理器数和构建上限均至少为 4 时使用 4 个，否则使用 2 个。两者默认都按正常时钟运行。模拟执行耗电较高，可能发热、卡顿或遇到系统扩展启动超时。若只需要运行已登记的 UIKit 应用，也可使用单独的[用户空间兼容层](android-userspace.md)，该模式不启动 XNU，数据与虚拟机分开。

在 Android 15 ARM64 模拟器上，用同一份 iOS 16.5 镜像和数据盘测试时，首次 Metal 启动约 5 分 11 秒进入桌面，约 11 分 18 秒完成 Orbit 的安装并打开。保存后，软件启动约 58 秒进入桌面并随后自动打开 Orbit。再次保存并切回 Metal，约 90 秒进入桌面，能从第二屏打开 Orbit 并操作。这次常速启动时，首屏的天气和日历小组件仍显示白块。三次启动的存档、缓存和待办操作不同，这些时间仅供参考。

## 取消、重试和替换

安装过程中点「取消安装」或按 Android 返回键。应用会在当前读写操作结束后清理临时文件。如果进程意外退出，下次打开应用时会清理未完成的写入。重新选择文件后从头安装。

已安装时可点「更换镜像」。确认替换后，应用会先写入临时文件，校验成功后再原子替换应用内的系统镜像。取消、空间不足或校验失败时，原镜像保持不变。

用户数据盘按完整镜像的 SHA-256 区分。更换镜像会保留原数据盘，重新安装字节完全相同的镜像即可继续使用。请保留电脑上的原始镜像。清除应用数据或卸载应用会删除应用私有存储中的镜像和数据盘。

## 管理 IPA 应用包

打开 HakiOS 主页的「管理 IPA 应用包」，点「选择 IPA 文件」。也可以在 Android 文件管理器中选中一个 IPA，点「分享」，选择 HakiOS，再点「检查文件」。若文件管理器没有提供 HakiOS 选项或未授权读取，请改用应用内的文件选择器。导入应用包不需要系统镜像或 KVM。

核对应用名、标识符、版本、最低系统版本和 SHA-256 后点「导入」。同一标识符只保留一份应用包，忽略大小写。替换时先保留旧文件，确认后再原子替换。取消或校验失败会清理临时副本。程序意外退出后，下次打开应用包页面会清理未完成的导入。

导入的 IPA 保存在 HakiOS 私有目录中，更换系统镜像后仍会保留。「删除」只移除该副本。清除 HakiOS 数据或卸载 HakiOS 也会移除这些副本。

### 检查 IPA 的目标平台和系统版本

ARM64 模拟器程序也能打包成 IPA。导入时，HakiOS 会[读取主程序的 Mach-O 加载命令](../apk/com.hakios.vm/app/src/main/java/com/hakios/vm/IpaExecutable.kt)。已有应用包在重新打开列表时也会检查，无需再次导入。

- 若主程序的所有 ARM64 切片都明确面向 iOS 模拟器、macOS、Mac Catalyst 等其他平台，页面会标明平台。仍可保存本地副本和「仅传入临时目录」，不提供安装、更新或无 KVM 启动。替换同标识的本地副本不会改动 iOS 中已安装的应用。
- 对 iOS 真机构建，列表取主程序部署目标、所需内嵌库部署目标和 `Info.plist` 中 `MinimumOSVersion` 的最大有效值。超过本项目使用的 iOS 16.5 时，导入预览、应用列表和安装确认都会提醒，仍可继续安装。构建使用的 SDK 版本不参与比较。
- 检查覆盖单架构 Mach-O 和 FAT、FAT64 通用二进制，按文件偏移读取 ARM64 切片中的 `LC_BUILD_VERSION` 或旧版 `LC_VERSION_MIN_*`。多个 iOS 切片取其中最低部署目标。旧程序缺少目标平台记录时沿用清单信息。主程序的加载命令越界、长度不一致或 ARM64 切片重叠时会拒绝导入。

在 Android 15 ARM64 模拟器上，覆盖安装新版后，旧版导入的模拟器包已隐藏安装入口。用 Xcode 编译的测试包在清单中填写 iOS 15.0，主程序要求 17.2.1，三个页面均提示 17.2.1。包含 x86_64 和 ARM64 的 FAT、FAT64 测试包也按 ARM64 的目标平台显示。

在同一模拟器上用 TCG 和 Metal 启动，iOS 成功安装并自动打开 Luma 2.1，三个场景各通过 108 个像素采样点检查。保存退出后，用同标识的 2.2 模拟器包替换 Android 本地副本，已安装列表仍可安排打开 2.1，没有提供更新，存档的代数、长度和 CRC 均保持不变。

#### 检查内嵌框架和动态库

如果主程序依赖某个框架，而这个框架又依赖另一个动态库，HakiOS 会[沿依赖关系检查到下一层](../apk/com.hakios.vm/app/src/main/java/com/hakios/vm/IpaDependencies.kt)。列表中的「已检查」只统计在包内找到、能读取且未发现平台冲突的库。重复引用同一个文件只计一次。

依赖库缺失、无法读取 ARM64 动态库或目标平台不匹配时，页面会提示首个问题和库名。如果某个库把最低系统版本提高到 iOS 16.5 以上，提示还会指出对应的库和版本。运行时也可能从系统中找到依赖，因此看到这些提醒后仍可继续安装。

检查从主程序开始，按 `@executable_path`、`@loader_path` 和 `@rpath` 在主应用目录内查找必需的库。先查当前加载者的搜索路径，再查上层继承的路径。不扫描未引用的文件、扩展自己的依赖、弱链接、绝对路径或通过 `dlopen` 动态加载的库。包内缺少 `@rpath/libswift*.dylib` 时不提示缺库。检查最多读取 512 个库，遇到数量或路径解析上限时会提示检查不完整。

用 Xcode 构建四个 Luma 测试包后，在 Android 15 ARM64 模拟器上逐个导入。主程序要求 iOS 16.0，通过 `Palette.framework` 调用 `libLight.dylib`。只改动第二层依赖，就能分别验证缺库、误用模拟器库和要求 iOS 17.2.1 的提醒。完整包显示「已检查 2 个依赖库」和「iOS 16.5+」。

用 TCG 和 Metal 启动 iOS 后，完整包安装并自动打开，三个场景共通过 324 个像素采样点检查。保存退出后，存档中的两个库均与 IPA 中的文件逐字节一致。用同版本、要求 iOS 17.2.1 的包替换本地副本，已安装列表和重新安装确认框均显示库名和版本。取消重新安装后，存档代数、长度与 CRC 保持不变。

### 打开需要 Metal 的应用

导入预览、本地应用包和已安装应用列表会标出「需要 Metal」。HakiOS 读取主应用 `Info.plist` 中的 [UIRequiredDeviceCapabilities](https://developer.apple.com/documentation/bundleresources/information-property-list/uirequireddevicecapabilities)。XML 和二进制 plist 均支持。数组中有 `metal` 或字典中 `metal` 为布尔真值时会显示提示。扩展的声明不会影响主应用。没有标记的应用也可能调用 Metal。

1. 勾选「安装成功后自动打开」，或在已安装应用中点「下次启动时打开」。前者使用新包的声明，后者使用存档内的声明，删除本地 IPA 后仍可识别。
2. 回主页点启动按钮。带 Metal 桌面镜像的构建会优先提供「Metal 启动」，由你确认。普通 GPU 和软件渲染无法为应用提供同样的 Metal 功能。标准版会提示缺少 Metal 启动镜像，仍可选择继续。取消启动选择会保留待办操作。
3. 单独安装、传入临时目录或卸载应用不触发 Metal 推荐。若只想安装，取消原来的「待安装并打开」操作，再次安排安装时不要勾选自动打开。

该标记只说明应用声明的要求，无法确认所需 GPU 特性是否全部可用。首次启动前可先运行[Metal 自检](android-metal.md#用-metal-启动-ios)。

### 安装到 iOS

1. 在 HakiOS 主页安装系统镜像，打开「管理 IPA 应用包」。若刚从文件管理器分享了文件，请先回到主页。
2. 选择可信应用包下的「下次启动时安装」。核对名称、标识符、版本和构建号。如果希望在同一次启动中运行应用，勾选「安装成功后自动打开」，默认只安装。首次安装点「安排安装」。如果已经安装，先[核对新旧版本](#更新已安装应用)。系统应用不支持覆盖。
3. 回到主页，检查「待安装」或「待安装并打开」处的标识符，点「启动 iOS」。也可使用高级选项中的 Metal 启动。没有 KVM 时，使用[模拟启动](#无-kvm-时模拟启动-ios)并选择图形模式。启动前点待安装项会取消整项操作。每次只安排一个应用，更换镜像、结束启动或关闭页面后需要重新选择。
4. 等待 iOS 安装和注册。勾选了自动打开时，桌面就绪后系统会尝试打开刚安装的应用。按 Android 返回键可以在会话面板查看结果。如果显示「未确认自动打开」，仍可从 iOS 桌面手动打开。用「保存并退出」保留应用和数据。强制结束进程可能丢失本次安装。

Android 上的 IPA 和 iOS 里的应用分别保存。应用和数据跟随当前系统镜像对应的用户数据盘。删除 Android 本地副本不会卸载应用。安装成功只表示 iOS 已注册该应用，应用运行还可能依赖系统版本、硬件或网络服务。

请只使用有权使用的可信应用。HakiOS 使用自编译 XNU，不能依赖它提供真机的代码签名和数据保护。若系统拒绝签名，请检查整个 `.app` 包的签名和资源完整性。HakiOS 不会修改应用签名。若内存盘空间不足，请换用较小的应用包。收到压缩包后还需留出一份压缩包、展开内容和至少 64 MiB 的系统空间。

### 导出应用文档

1. 在 iOS 中保存应用里的文档，然后用「保存并退出」结束会话。Android 端只读取当前系统镜像最后一次校验通过的存档。
2. 打开「管理 IPA 应用包」→「查看 iOS 已安装应用」，在目标应用下点「导出文档」。不需要 KVM，也不需要保留原 IPA。
3. 核对应用标识符、版本、存档代数、文件数量和压缩前大小，点「选择保存位置」。在系统文件选择器中保存 ZIP。更新或卸载前请先打开 ZIP 检查需要的文件。

ZIP 未加密。请选择可信的位置，留出生成临时 ZIP 和保存副本所需的空间。取消选择不会修改存档。写入期间取消或存储空间不足时，目标位置可能留下不完整的 ZIP。

导出范围限于应用数据容器 `Documents/` 下的普通文件，保留相对路径，包括空文件。空目录、符号链接、硬链接记录、`Library/`、共享容器和钥匙串均不导出。应用如果把内容放在其他目录，仍需在应用内备份。ZIP 可以[导回应用的 Documents 目录](#导入应用文档)，不能恢复完整应用。

[存档读取程序](../apk/com.hakios.vm/app/src/main/java/com/hakios/vm/SavedApps.kt)核对镜像摘要、应用标识符、存档代数与应用包目录，按数据容器根目录元数据中的 `MCMMetadataIdentifier` 匹配唯一的数据目录。安装目录和数据目录的 UUID 可以不同。随后再次校验同一份存档并流式压缩文档。路径不安全、重复、文件数超过 65,534 或路径总长度超过 8 MiB 时停止导出。

### 导入应用文档

1. 先安装目标应用，在 iOS 里「保存并退出」。若要恢复已卸载应用的文档，请先重装并保存。导入时不需要 KVM 或原始 IPA。
2. 从「管理 IPA 应用包」进入「查看 iOS 已安装应用」，找到目标应用。建议先「导出文档」备份现有内容。
3. 点「导入文档」，选择此前导出的 ZIP。核对应用名、标识符、文件总大小和新增、覆盖数量。ZIP 没有应用身份信息，务必确认目标应用。
4. 点「确认导入」或「覆盖并导入」。同路径的普通文件将被替换，其他文件保留。导入期间可以取消。成功后下次启动 iOS 即可读取文档。存档代数已改变，之前安排的打开、更新或卸载操作需要重新选择。

只接受以 `Documents/` 为根的 ZIP，至少包含一个普通文件。允许子目录、中文文件名和空文件。导入不会根据 ZIP 元数据创建链接或授予可执行权限。路径重复、文件和目录冲突、名称只在大小写或 Unicode 规范化方式上有区别，或者目标路径经过链接时会拒绝导入。ZIP 上限为 2 GiB，中央目录上限为 16 MiB，最多 65,534 个 ZIP 条目。导入后的整份 iOS 存档必须能放进 2 GiB 的槽位。仅选择来源可信且目标应用能处理的文档。

[导入程序](../apk/com.hakios.vm/app/src/main/java/com/hakios/vm/DocumentImport.kt)先缓存 ZIP，检查文件长度和 CRC。确认后重新核对系统镜像、应用版本、安装目录、数据容器和原存档。它在临时数据盘上保留当前有效存档，在另一槽写入合并后的新一代，写盘并校验后才原子替换原盘。期间需有空间容纳 ZIP、当前有效存档和新存档。取消或写入失败时原盘保持不变。应用设置、钥匙串和共享容器不在导入范围内。

#### 验证导入后重启

使用配套调试 APK 和测试 APK，在当前镜像中安装 Orbit 并保存退出。运行以下命令。测试只把当前有效存档复制到独立的临时数据盘，原盘保持不变。

```sh
adb shell am instrument -w -r -e metal documents com.hakios.vm.test/com.hakios.vm.LayerReplayTest
```

测试连续导入两次 ZIP，检查覆盖后的 `Documents/Orbit.txt` 和 `Documents/归档/空文件`。随后用 Metal 启动 iOS，确认应用仍已注册，保存退出，再从新一代存档导出并逐字节核对两个文件。

在 ARM64 Android 15 模拟器上，用 Orbit 2.0 的第 1 代存档副本通过系统文件选择器导入 49 字节、共 3 个文件的 ZIP。取消后原存档未变，确认后第 2 代保留了被覆盖文件的权限和扩展属性，新增中文路径下的笔记和空文件。其余 11,697 条原记录逐字节一致。上述重启测试使用第 2 代副本，连续导入产生第 3、4 代。4 核 TCG 和 Metal → Vulkan 从第 4 代启动 iOS，确认 Orbit 注册，保存后第 5 代的两个测试文件内容均与预期一致。此次未在 Android 真机或第三方应用上验证。

### 更新已安装应用

1. 在 Android 端导入新版 IPA，确认替换本地副本。此时 iOS 存档中的应用尚未变更。
2. 从主页进入「管理 IPA 应用包」→「查看 iOS 已安装应用」。如果本地有标识符完全相同的较新 IPA，卡片会同时显示已装版本和可更新版本。点「下次启动时更新」。也可以从本地 IPA 列表点「下次启动时安装」，两处都会核对版本。
3. 对照版本和构建号，点「安排更新」。如果勾选「安装成功后自动打开」，主页会显示「待更新并打开」。点待办项可取消。启动 iOS 后由安装服务处理更新，完成后选择「保存并退出」。回到已安装列表核对版本。

| 本地 IPA 与存档的比较结果 | 可安排的操作 |
| --- | --- |
| 版本较新，或相同版本的构建号较大 | 更新 |
| 版本和构建号相同 | 重新安装 |
| 版本较旧，或相同版本的构建号较小 | 安装旧版 |
| 版本不完整、含非数字后缀或无法比较 | 替换 |

比较时按点分隔的十进制数字逐段判断，末尾缺少的段视为零。例如 2.10 高于 2.9，2.1 和 2.1.0 相等。两边都没有发布版本时只比较构建号。版本相同不代表 IPA 内容相同。安装旧版可能导致数据不兼容，请先[导出文档](#导出应用文档)并在应用内备份其他重要数据。更新无需先卸载，能否安装和沿用应用数据取决于 iOS 和应用本身。

启动前会重新检查 IPA 摘要、系统镜像身份和目标应用。已装应用的存档代数、安装目录、版本或构建号变化时，需重新选择。确认首次安装后如果同标识符的应用已出现，也会停止该次操作。只查看列表与核对待更新项不需要 KVM。

### 打开已安装应用

1. 安装后先「保存并退出」。从 HakiOS 主页进入「管理 IPA 应用包」→「查看 iOS 已安装应用」，找到应用并点「下次启动时打开」。
2. 回到主页，核对「待打开」中的标识符，点「启动 iOS」。启动前可以点待打开项取消。也可以直接进入 iOS，从桌面点应用图标。
3. HakiOS 会核对镜像、存档代数和安装目录，等 iOS 桌面就绪并收到显示帧后再请求打开应用。为避开桌面启动动画，KVM 启动时至少等待 1 秒，常速 TCG 至少等待 5 秒，慢速 Metal 至少等待 15 秒。请求只用于这一次启动，无需再次传入 IPA。若应用或存档发生变化，请回到列表重新选择。

「iOS 已接受打开请求」表示系统已受理。应用仍可能在加载时退出或无法绘制。若请求失败，可以正常启动 iOS 后点桌面图标。自行构建旧版 APK 的用户需要同时更新普通和 Metal 启动镜像。

### 查看存档容量和应用占用

在「管理 IPA 应用包」中点「查看 iOS 已安装应用」。保存过数据后，列表顶部显示本次读取的存档代数、已用和剩余空间。容量按单代存档的可用字节计算，已用空间包括系统数据、应用、文件属性和记录开销。上一代备份、Android 设备剩余空间及 iOS 运行时的内存盘空间各自独立。

点应用卡片上的「查看明细」，可分别查看以下内容。

| 类别 | 统计范围 |
|---|---|
| 应用包 | iOS 安装目录里的应用、资源和内嵌扩展 |
| 文档 | 应用私有数据目录中的 `Documents/` |
| 缓存 | 同一目录中的 `Library/Caches/` |
| 其他数据 | 同一目录中其余文件，包括设置和容器元数据 |

[统计程序](../apk/com.hakios.vm/app/src/main/java/com/hakios/vm/AppStorage.kt)只累加当前有效存档里的普通文件内容，不跟随符号链接，不重复计算硬链接。共享容器未分摊到各个应用。本地 IPA 的压缩包大小单独显示。应用占用合计与卸载后能释放的空间可能有差异。

安装多个应用时可点「按占用从大到小排序」，再点「按名称排序」恢复。无法唯一确认应用标识、安装目录或数据容器时，明细只显示能核实的部分，按大小排序时这类应用排在末尾。排序只使用本次读取的结果。导入文档后列表会重新读取新存档。

### 清理单个应用的缓存

1. 在 iOS 里「保存并退出」，从 Android 的「管理 IPA 应用包」进入「查看 iOS 已安装应用」。
2. 点目标应用的「查看明细」。能确认数据容器且缓存大于零时，点「清理缓存」。核对应用标识、存档代数和大小，再点「确认清理」。部分离线内容可能需要重新下载。
3. 清理成功后列表会显示删除的文件数和大小。重新查看明细可以核对结果。新存档会替代原来的当前代，之前安排的应用操作需要重新选择。应用再次启动后可能重新生成缓存。

[清理程序](../apk/com.hakios.vm/app/src/main/java/com/hakios/vm/AppCache.kt)只移除所选私有数据容器中 `Library/Caches/` 下的普通文件。目录、链接、文档、偏好设置、应用包和其他应用的文件保持原样。遇到指向缓存文件的硬链接、受保护的路径、目录归属冲突或存档变化时，操作会中止。它与文档导入共用[存档写入程序](../apk/com.hakios.vm/app/src/main/java/com/hakios/vm/SaveEditor.kt)，先在临时盘保留上一代并校验新一代，再原子替换。提交前取消或写入失败会保留原盘。

界面显示的清理量按文件内容计算。新存档还会减少相应的记录开销。上一代仍保留在另一槽中，Android 设备可用空间不一定立即增加。

在 API 35 的 ARM64 模拟器上，使用四核 TCG 和 Metal 启动 [Luma](android-metal.md#从-ipa-列表启动独立-metal-应用)，再保存退出并导入 1,000,000 字节的测试文档。清理后，缓存从 5,384 字节变为零，其余 11,538 条存档记录逐字节不变。重新启动时 iOS 读取了新存档。打开 Luma、验证三个场景并保存后，测试文档的 SHA-256 仍与原文件一致，应用已重新生成缓存。

### 重置单个应用的私有数据

如果只想腾出空间并保留文档和设置，请使用[清理缓存](#清理单个应用的缓存)。重置会删除该应用私有数据容器内的文档、偏好设置、缓存和其他自建内容，保留已安装的应用和 Android 本地 IPA。

1. 在 iOS 里「保存并退出」。进入「管理 IPA 应用包」→「查看 iOS 已安装应用」。先[导出重要文档](#导出应用文档)，文档 ZIP 只包含 Documents 下的普通文件。
2. 点应用的「查看明细」→「重置数据」。只有能唯一确认私有数据容器的应用才有此入口。核对应用标识、存档代数、文件大小和各类条目数。点「取消」可放弃操作。
3. 点「确认重置」。完成后重新选择「下次启动时打开」即可，无需重新安装。新存档会让之前安排的应用操作失效。

[重置程序](../apk/com.hakios.vm/app/src/main/java/com/hakios/vm/AppDataReset.kt)保留容器标识文件和已有的 `Documents`、`Library`、`Library/Preferences`、`Library/Caches`、`SystemData`、`tmp` 基础目录。其余子目录和文件一并移除，链接只删除本身。共享容器、钥匙串和其他应用的数据保持原样，部分登录状态可能仍然有效。明细中的「其他数据」仍会计入容器标识文件。

确认前和写入时都会[检查目录树](../apk/com.hakios.vm/app/src/main/java/com/hakios/vm/SavedTree.kt)。目录不完整、路径冲突、写入保护、硬链接指向容器内部或存档变化都会中止操作。新一代通过校验后才会原子替换数据盘。提交前可取消。上一代仍可能含有原文件，重置不提供安全擦除。如果误重置，请在下次保存之前[从上一代存档恢复](#从上一代存档恢复单个应用的数据)。

在 API 35 ARM64 模拟器上，四核 TCG 和 Metal 启动 Luma 后保存，导入 1,000,000 字节的测试文档。首次取消重置后，第 2 代存档的记录校验值保持不变。再次确认后，第 3 代移除了 3 个文件、7 个文件夹及对应的 6 条目录时间记录，其他 11,572 条记录逐字节不变。文档和缓存均为零，容器标识文件占 470 字节。重新启动后，Luma 无需重新安装就能打开，三个场景共 324 个像素通过检查。第 4 代存档中，容器标识未变，测试文档仍未出现，应用已重建 5,384 字节缓存。

### 从上一代存档恢复单个应用的数据

误重置、清理缓存或导入文档覆盖了原文件时，请在**下次保存或修改存档之前**尝试恢复。无需启动 iOS 或重新安装 IPA。恢复会替换该应用的全部私有数据，包括文档、设置、缓存和临时文件。当前存档中独有的文件不会合并到恢复结果里。

1. 在「管理 IPA 应用包」→「查看 iOS 已安装应用」中，找到目标应用。需要保留当前文档时，先[导出文档](#导出应用文档)。
2. 点「从上一代恢复数据」。第 1 代存档或无法确认数据目录时不显示入口。核对应用标识、版本、两代存档的文件大小和条目数。若两代私有数据完全相同，无需生成新存档。
3. 点「确认恢复」。完成后重新安排「下次启动时打开」。应用程序、本地 IPA、容器标识、共享目录、钥匙串及其他应用均保留当前状态。

**每个系统镜像只保留两代存档。** 例如，从第 2 代恢复一个应用到第 3 代的系统时，HakiOS 会生成第 4 代，保留第 3 代并覆盖整个第 2 代。其他应用随后也无法再从第 2 代恢复。若还没有再次保存，可以从第 3 代恢复以撤销这次操作。

[恢复程序](../apk/com.hakios.vm/app/src/main/java/com/hakios/vm/AppDataRestore.kt)校验相邻两代的存档头和数据 CRC，要求应用标识、版本、安装目录及私有数据目录一致。卸载、重新安装或更新后可能无法恢复。遇到不安全路径、受保护的目录或文件、涉及目标数据的硬链接或存档容量不足时停止操作。符号链接保留原记录，不跟随链接读取目标。

[写入过程](../apk/com.hakios.vm/app/src/main/java/com/hakios/vm/SaveEditor.kt)使用临时数据盘，保留文件属性和目录时间记录。提交前可以取消。程序重新读取新存档，按记录计算应用私有数据的 SHA-256，与预览时的来源比对，并检查系统镜像与原数据盘是否发生变化。检查通过后才会原子替换原数据盘。

在 Android 15 ARM64 模拟器上用 TCG 和 Metal 启动 Luma 后，向第 2 代存档导入了 1,000,000 字节的文档，随后重置应用得到第 3 代。取消恢复后，两代记录的校验值不变。确认恢复后，第 4 代中该应用的 28 条私有数据记录与第 2 代逐条一致，剩余 11,589 条记录与第 3 代逐条一致。重新启动 iOS 后，Luma 直接打开，三个场景共 324 个像素采样点通过检查。保存退出生成第 5 代，文档与导入文件逐字节一致。

### 查看和卸载应用

1. 从主页打开「管理 IPA 应用包」，点「查看 iOS 已安装应用」。列表显示当前镜像最后一次成功保存的用户应用名称、版本和标识符。读取存档不需要启动虚拟机。首次使用旧版数据盘时，请先启动 iOS 并完成数据盘选择。
2. 找到目标应用，点「卸载」，核对标识符后点「安排卸载」。**卸载会删除 iOS 中的应用和应用数据。** Android 端导入的 IPA 会保留，重新安装不会自动恢复应用数据。
3. 主页会显示「待卸载」。启动前可以点该项取消。每次启动只能安排一项操作，后选的操作会替换之前的选择。
4. 启动 iOS，等待系统确认卸载。用「保存并退出」保留更改，再次打开已安装列表检查结果。若镜像、存档或安装目录已变化，请回到列表重新选择。

[列表读取程序](../apk/com.hakios.vm/app/src/main/java/com/hakios/vm/SavedApps.kt)按系统镜像 SHA-256 找到用户数据盘，只读检查两份存档的头部和选中存档的内容校验码。最新存档损坏时尝试前一份。列表读取用户应用主目录的 `Info.plist`，跳过系统应用、嵌套扩展和无法解析的条目。卸载前先复核存档代数和应用目录 UUID，再由 iOS 查询 LaunchServices 并执行卸载。系统注销应用且原目录消失后才会提示成功。

### 启动时传入 IPA

1. 安装系统镜像后，从 HakiOS 主页打开「管理 IPA 应用包」。如果刚从文件管理器分享了文件，请先回到主页。
2. 在要传入的应用包下点「仅传入临时目录」。主页会显示待传入的应用标识符。一次只传一个包，点待传入的标识符可以取消。
3. 选择「启动 iOS」，也可从高级选项选择实验性的 Metal 启动。启动前会重新核对文件摘要。文件已变化时请重新选择。选择只保留在当前页面会话中，更换系统镜像、完成一次启动或关闭页面后需要重新选择。
4. 收到校验应答后，启动界面会提示「iOS 已接收并校验 IPA」。文件位于客体的 `/private/var/tmp/hakios-ipa/package.ipa`，只在本次运行期间保留。此步骤不会在桌面安装应用或创建图标。

客体临时目录在内存盘上，容量小于 Android 端的导入上限。接收前会检查可用空间，并为系统启动预留 64 MiB。空间不足或校验失败时，可以取消传入后重新启动。旧版 Metal 启动镜像没有接收程序，需要重建包含 `springboard.bin` 的 Metal 运行时和 APK，原有系统盘可继续使用。

### 验证传输和安装

在 macOS 上，可以用项目的 iOS 16.5 SDK 从[示例源码](../tools/android/fixtures/Orbit.m)构建本地测试包。脚本会为整个应用做临时签名并校验，输出路径需尚未存在。该包用于 HakiOS 虚拟机测试。

```sh
python3 tools/android/fixtures/build_orbit.py out/Orbit.ipa
```

要在 Metal 桌面查看本地视频，可用同一脚本构建 [Prism 播放器](../tools/android/fixtures/Prism.m)。在「管理 IPA 应用包」中导入、安装并打开 `org.hakios.prism`。它会自动播放三秒钟的无声色块短片。应用采用临时签名，供 HakiOS 测试使用。[前台播放测试](reims-vgpu.md#验证前台应用中的-avplayerlayer)可以自动核对六帧画面。

```sh
python3 tools/android/fixtures/build_orbit.py --app Prism out/Prism.ipa
```

要检查 UIKit 窗口里的 Metal 绘制，可在装有 Xcode Metal 工具链的 Mac 上生成 [Luma](../tools/android/fixtures/Luma.m)。在 Metal 桌面安装并打开 `org.hakios.luma`，点击 Dawn、Sunset 和 Night，观察山水画面的颜色和光源位置是否变化。也可以运行[前台图层测试](reims-vgpu.md#在前台应用中验证-cametallayer)核对初始画面。

```sh
python3 tools/android/fixtures/build_orbit.py --app Luma out/Luma.ipa
```

安装配套的调试 APK 和测试 APK，导入系统镜像及 IPA 后，用应用包的实际标识符替换示例中的 `org.hakios.orbit`。以下命令使用临时用户数据盘，检查客体回读的 SHA-256、桌面首帧和保存应答。将 `springboard` 改成 `widgets` 可一并检查小组件。

```sh
adb shell am instrument -w -r -e metal springboard -e ipa org.hakios.orbit com.hakios.vm.test/com.hakios.vm.LayerReplayTest
adb exec-out run-as com.hakios.vm cat cache/qemu/guest.log | grep -a 'apk-ipa:'
```

加上 `-e installIpa true` 会在同一块临时用户数据盘上连续启动两次。首次核验传输、安装注册和保存，第二次不传包，向 LaunchServices 查询原应用并确认容器中的 `Info.plist` 仍然存在。测试结束后会删除临时数据盘，保留两次启动日志和截图。

```sh
adb shell am instrument -w -r -e metal springboard -e ipa org.hakios.orbit -e installIpa true com.hakios.vm.test/com.hakios.vm.LayerReplayTest
adb exec-out run-as com.hakios.vm cat cache/installed.log | grep -a 'apk-install:'
adb exec-out run-as com.hakios.vm cat cache/qemu/guest.log | grep -a 'apk-install:'
```

使用上面构建的 Orbit 2.1 时，加入 `-e openAfterInstall true` 可验证安装后立即打开。首次启动检查传输摘要、安装和打开的联合回执、Orbit 进程、应用首屏与触控变色，再保存退出。第二次启动只检查注册和桌面，不再发送安装或打开请求。

```sh
adb shell am instrument -w -r -e metal springboard -e ipa org.hakios.orbit -e installIpa true -e openAfterInstall true com.hakios.vm.test/com.hakios.vm.LayerReplayTest
adb exec-out run-as com.hakios.vm cat cache/scheduled-open.png > first-open.png
adb exec-out run-as com.hakios.vm cat cache/scheduled-touch.png > first-touch.png
```

在 API 35 ARM64 模拟器上，两次启动均使用常速 TCG。旧系统盘缺少[两份 VectorKit 着色器库](reims-vgpu.md#vectorkit-地图快照着色器)。安装期间，MapKit 快照服务通过 VectorKit 四次向 `newLibraryWithData:error:` 传入空数据，导致严格管线检查失败。遇到同类错误时，可用 `adb exec-out run-as com.hakios.vm cat cache/qemu/failed-pipelines.log` 读取最近一次失败的宿主日志。

补齐这两份库后，地图快照服务创建了四张图像表面，宿主未再报告空输入。首次启动收到 `registered-open-requested org.hakios.orbit result=11`，应用进入前台并响应触控。重启后收到 `restored org.hakios.orbit`，未再次传包或启动 Orbit。两次均通过保存和管线检查。这次双核测试分别记录了 12 次和 5 次扩展启动超时。可对照[常速 TCG 下的扩展启动](android-metal.md#常速-tcg-下的扩展启动)查看四核测试及复测方法。

验证覆盖更新时，保留已导入的 Orbit 2.1（构建 3），另建 Orbit 2.0（构建 2）作为起始版本。请用下面的命令重新生成 2.0。这个测试版本会在点按时写入一份文档，普通 2.1 不会生成该文档。先安装配套调试 APK 和测试 APK，再执行以下命令。

```sh
python3 tools/android/fixtures/build_orbit.py --previous-orbit out/Orbit-2.0.ipa
adb shell run-as com.hakios.vm mkdir -p cache
adb shell -T 'run-as com.hakios.vm tee cache/orbit-2.0.ipa >/dev/null' < out/Orbit-2.0.ipa
adb shell am instrument -w -r -e metal springboard -e ipa org.hakios.orbit -e installIpa true -e openAfterInstall true -e updateOrbit true com.hakios.vm.test/com.hakios.vm.LayerReplayTest
```

测试在临时应用包目录读取 2.0，不改动本地 IPA 列表。第一次启动安装并打开 2.0，点按时写入 `Documents/Orbit.txt` 并触发变色。第二次核对更新目标，安装 2.1 并自动打开，检查触控变色和保存后的版本、构建号。第三次不传包，检查注册记录和更新后的应用目录是否保留。每次保存后都用正式导出逻辑生成 ZIP，检查其中只有 `Documents/Orbit.txt`，内容为 `Orbit 2.0` 加一个换行符。三次串口日志分别位于 `cache/before-update.log`、`cache/installed.log`、`cache/qemu/guest.log`。该测试未覆盖第三方应用的数据迁移。

初次验证覆盖更新时，Android API 35 模拟器使用四核 TCG 和 Metal 渲染，三次存档代数依次为 1、2、3。第二次确认 Orbit 自动打开并响应点按。第三次恢复了 2.1（构建 3），没有重新传包或自动打开。三次 GPU 宿主均正常退出，系统扩展启动超时次数依次为 2、38、0。该结果仅验证了示例应用的更新流程，未验证真机 KVM 性能。

加入文档检查后，在同一模拟器配置上复测。第 1、2、3 代存档分别通过 2.0、2.1、2.1 的导出检查，三次 GPU 宿主正常退出，系统扩展启动超时次数依次为 2、4、0。另一次测试中，更新后应用包和数据目录的 UUID 都改变了。通过 Android 文件选择器从第 2 代存档副本导出的 ZIP 仅含 10 字节的 `Documents/Orbit.txt`，内容与第 1 代完全相同。导出前后存档内容未变。

也可以改用 `-e launchOrbit true`。测试会在第二次启动后滑到桌面第二页，点 Orbit 图标，再点「Tap to launch」。第三次启动时，由 Android 从已保存的应用列表选择 Orbit 并请求打开，再次验证触控。测试检查 iOS 进程启动记录、应用标题和按钮所在区域，以及点按后从靛蓝变成青绿色的背景。桌面布局和颜色检查针对 iOS 16.5 默认布局及此示例应用。

```sh
adb shell am instrument -w -r -e metal springboard -e ipa org.hakios.orbit -e installIpa true -e launchOrbit true com.hakios.vm.test/com.hakios.vm.LayerReplayTest
adb exec-out run-as com.hakios.vm cat cache/orbit-open.png > orbit-open.png
adb exec-out run-as com.hakios.vm cat cache/orbit-touch.png > orbit-touch.png
adb exec-out run-as com.hakios.vm cat cache/scheduled-open.png > scheduled-open.png
adb exec-out run-as com.hakios.vm cat cache/scheduled-touch.png > scheduled-touch.png
```

测试中的「打开」要求 LaunchServices 接受请求，日志中存在 Orbit 的启动记录，并且应用画面和触控检查全部通过。TCG 模拟执行期间，桌面与小组件同时启动可能导致 Metal 通信超时或渲染管线创建失败。遇到这类错误时先保留 `cache/qemu/guest.log` 和 Android 的 `HakiOSMetal` 日志，再用普通启动手动检查同一个应用。TCG 耗时不能用来预测 KVM 真机性能。

在 API 35 ARM64 模拟器上用 TCG 和 Metal → Vulkan 测试 Orbit 2.1 时，从识别首屏到识别变色，桌面图标启动用时约 6 秒，下一次启动自动打开用时约 85 秒。两次都包含点按前的 1.5 秒等待。后一次宿主还记录了 `a draw with no pipeline state set`，卡顿原因待查。单独从安装存档复测自动打开曾用时约 2.5 秒，不能据此判断响应时间已稳定。此测试只覆盖示例应用的 UIKit 界面。

加入[宿主通信诊断](android-metal.md#排查宿主通信故障)后，使用同一安装存档单独复测自动打开，双核 TCG 从识别首屏到识别变色用时约 57 秒，随后保存成功。此次没有通信错误，图形后端仍报告缺少渲染管线和着色器库输入不完整。遇到长时间停顿时，请分别检查通信错误与渲染错误。

以下测试会在恢复后再启动一次，从保存的应用列表里选中刚安装的应用并请求卸载，验证 iOS 注销结果、保存后的列表和原 IPA 的摘要。整套测试仅操作独立的临时数据盘，保留 Android 上的原始应用包。

```sh
adb shell am instrument -w -r -e metal springboard -e ipa org.hakios.orbit -e installIpa true -e uninstallIpa true com.hakios.vm.test/com.hakios.vm.LayerReplayTest
adb exec-out run-as com.hakios.vm cat cache/restored.log | grep -a 'apk-install:'
adb exec-out run-as com.hakios.vm cat cache/qemu/guest.log | grep -a 'apk-install:'
```

[构建脚本](../userland/build-disk-boot.sh)在普通和 Metal 桌面启动镜像中加入系统安装服务配置，并用 macOS 的 `/usr/bin/codesign` 或 Linux 的 `ldid` 为[安装程序](../userland/src/apk_install.m)签名。更换旧版启动镜像时应一起重建 APK 和 Metal 的 `springboard.bin`。安装程序调用 iOS 16.5 的 LaunchServices 和 `installd`，在控制页偏移 2048 的扇区返回本次请求的结果。Android 只有在收到正确的传输摘要和本次安装的注册应答后才提示安装成功。

[Android 发送端](../apk/com.hakios.vm/app/src/main/java/com/hakios/vm/IpaTransfer.kt)只监听本机回环地址，使用随机端口和一次性凭据。连接参数写在用户数据盘起始控制页内偏移 1536 的扇区，与保存请求和应答分开。没有选包时不启动监听。[iOS 接收端](../userland/src/apk_ipa.c)通过 QEMU 的宿主地址 `10.0.2.2` 取回文件，核对长度与 SHA-256 后重命名并向 Android 返回摘要。不需要连接外网。

「安装成功后自动打开」在安装请求的 `INST` 后追加 `OPEN`。Android 收到传输应答并确认桌面输出后，核对完整请求，再将请求扇区内偏移 360 的字节置为 1。安装程序记下注册时的应用目录 UUID，在收到就绪信号后复核标识符和目录，再向 LaunchServices 请求打开。结果 11 表示安装完成且打开请求被受理，结果 1 仅确认安装。旧版安装程序忽略追加字段，仍可按普通安装保存。

### 文件检查范围

应用包应有一个 `Payload/名称.app` 主目录、XML 或二进制格式的 `Info.plist`，以及包含 ARM64 架构的 Mach-O 主程序。包内可包含扩展。导入时读取 ZIP 条目并核对长度与 CRC，检查重复路径和越界路径，不将应用内容展开到 Android 文件系统。

当前导入上限为压缩包和展开内容各 2 GiB、50,000 个 ZIP 条目、16 MiB 的 ZIP 中央目录和 1 MiB 的 `Info.plist`。导入过程需要额外容纳一份原始压缩包。请仅选择有权使用且来源可信的 IPA。上述检查不验证签名、授权或 iOS 运行兼容性。
