package com.hakios.vm

import java.io.File

internal fun verifyBoardPipelines(lines: Sequence<String>) {
    var started = false
    val completed = Regex("""reims host completed id=\d+ seq=\d+ status=0 error=0(?: queue=[1-9]\d*)?$""")
    for (line in lines) {
        if ("gpu-host: listening on " in line) started = true
        check("pipeline refused:" !in line) { "Metal 管线创建失败，请检查系统镜像和着色器。\n${line.take(512)}" }
        check("Draw-FetchedAttachment" !in line && "a draw with FetchedAttachment" !in line) {
            "Metal 无法读取当前颜色附件，请检查渲染管线和 Vulkan 支持。\n${line.take(512)}"
        }
        check("rt-refused-" !in line && "rt-diag gaps: Draw-" !in line && "a draw with no pipeline state set" !in line) {
            "Metal 运行时拒绝了绘制命令，请检查管线状态和系统镜像。\n${line.takeLast(512)}"
        }
        check("reims host completed " !in line || completed.containsMatchIn(line)) {
            "Metal 命令缓冲区执行失败，请检查 Vulkan 宿主日志。\n${line.takeLast(512)}"
        }
    }
    check(started) { "缺少 Vulkan 宿主启动记录。" }
}

internal class MetalBoardTest(val kvm: Boolean, widgets: Boolean, val luma: File? = null,
                              val onPauseChanged: ((Boolean, Process, MetalVm) -> Unit)? = null,
                              processors: Int = Runtime.getRuntime().availableProcessors(),
                              cap: Int = BuildConfig.GUEST_CPU_CAP) {
    val slowClock = (widgets || luma != null) && !kvm
    val cpu = if (kvm) GuestCpu.KVM else GuestCpu.TCG
    val tcgMetalCpus = if (kvm) null else cpu.cores(true, slowClock, processors, cap)
    val arguments = if (slowClock) listOf("-fw_cfg", "name=opt/hakios/tcg-widget-clock,string=1") else emptyList()

    fun verifyTcgBoot(lines: Sequence<String>): String {
        val cpus = checkNotNull(tcgMetalCpus)
        var running = false
        var registered = 0
        var timeouts = 0
        for (line in lines) {
            if ("GenericARMPE: $cpus of $cpus processors are running" in line) running = true
            if ("]) <Notice>: extension checked in as alive" in line) registered++
            if ("]) <Notice>: killing extension hanging on launch" in line) timeouts++
        }
        check(running) { "XNU 未确认启动全部 $cpus 个 TCG 虚拟 CPU，请检查 guest.log。" }
        return "TCG desktop cpus=$cpus extensionCheckIns=$registered extensionTimeouts=$timeouts"
    }
}

internal class MetalStartup(private val test: MetalBoardTest? = null) {
    private var native = false
    private var accelerated = false
    private var slowClock = false
    val ready get() = native && accelerated

    fun inspect(console: String): String? {
        if ("disk-stage0: missing or invalid" in console || "metallib not found:" in console)
            return "系统镜像缺少所需的 Metal 着色器，请更新 iOS 16.5 系统镜像或使用普通启动。"
        if ("disk-stage0: mounting Metal driver failed" in console)
            return "无法挂载 Metal 驱动，请使用普通启动。"
        if ("hakios: no accelerated renderer" in console || "Metal failed to build render pipeline" in console ||
            "OS_REASON_COREANIMATION" in console)
            return "Metal 渲染初始化失败，请使用普通启动。"
        if ("userabort: SpringBoard[" in console || "userabort: backboardd[" in console)
            return "iOS 桌面或显示服务异常退出，请使用普通启动。"
        if (!native) {
            if ("TCG widget clock: timebase 625000000 Hz" in console) slowClock = true
            val args = command.find(console)?.groupValues?.get(1)?.split(' ')
            if (args != null) {
                if (slowClock != (test?.slowClock == true))
                    return "桌面测试时钟与启动配置不符，请检查 QEMU 和 EFI 加载器。"
                if ("hk_reims=2" !in args || "gl=1" in args)
                    return "Metal 启动参数不匹配，请检查启动镜像和 EFI 加载器。"
                native = true
            }
        }
        if ("hakios: the server has an accelerated renderer" in console) accelerated = true
        return null
    }

    private companion object {
        val command = Regex("""cmdline: ([^\r\n]*)[\r\n]""")
    }
}
