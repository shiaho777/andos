package com.hakios.vm

internal class AppLaunch(private val id: String, private val metal: Boolean) {
    private val service = "UIKitApplication:$id["
    private val scene = "<sceneID:$id-"
    private var pending = ""
    private var pid: String? = null
    private var foreground = false
    private var failed = false
    private var background = false
    private var failure: String? = null
    private var reported: String? = null

    fun append(chunk: String) {
        if (failed || background) return
        val input = pending + chunk
        var start = 0
        while (start < input.length) {
            val end = input.indexOf('\n', start)
            if (end == -1) break
            observe(input.substring(start, end))
            if (failed || background) break
            start = end + 1
        }
        pending = input.substring(start).takeLast(2048)
    }

    private fun observe(line: String) {
        if (service in line && "launchd" in line) {
            if ("service spawned with pid " in line) {
                pid = line.substringAfter("service spawned with pid ").takeWhile { it in '0'..'9' }.ifEmpty { null }
            }
            if ("exited due to" in line || "exited with non-zero" in line || "spawn failed" in line) {
                fail("应用进程在启动时退出")
            }
        }
        if (scene in line && "backboardd[" in line) {
            if ("-> foreground" in line) foreground = true
            if (foreground && "-> background" in line) background = true
        }
        val process = pid ?: return
        if ("[$process:" !in line && "[$process]" !in line) return
        when {
            "Library not loaded:" in line -> fail("找不到应用依赖的动态库")
            "Symbol not found:" in line -> fail("应用依赖的系统接口不可用")
            "userabort:" in line -> fail("应用进程异常退出")
            "Metal failed to build render pipeline" in line || "metallib not found:" in line ->
                failure = "应用未能加载 Metal 着色器或创建渲染管线"
        }
    }

    private fun fail(reason: String) {
        failed = true
        if (failure == null) failure = reason
    }

    fun takeNotice(): String? {
        val problem = failure
        val text = when {
            problem != null -> {
                val hint = when {
                    "Metal" in problem && !metal -> "可尝试使用 Metal 启动。"
                    "Metal" in problem -> "请检查应用内的着色器和系统盘版本。"
                    else -> "请检查应用及其依赖与 iOS 16.5 的兼容性。"
                }
                "$id · $problem。$hint"
            }
            foreground -> "$id 已进入前台。"
            else -> return null
        }
        if (reported == text) return null
        reported = text
        return text
    }
}
