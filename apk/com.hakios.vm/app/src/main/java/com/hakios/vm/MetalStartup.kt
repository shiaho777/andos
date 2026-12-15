package com.hakios.vm

internal class MetalStartup {
    private var native = false
    private var accelerated = false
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
            val args = command.find(console)?.groupValues?.get(1)?.split(' ')
            if (args != null) {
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
