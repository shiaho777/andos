package com.hakios.vm

internal data class WindowApp private constructor(
    val bundle: String, val title: String, val label: String, val width: Int, val height: Int,
    val button: WindowTap?, val digest: String?
) {
    val viewport = "${width / 2}x${height / 2}"
    val sample get() = digest == null
    val trustMessage get() = "$title\n$bundle\n\n此应用与 HakiOS 共享 Android 权限，可以访问应用内数据。请仅运行自己构建并信任的版本。应用文件按包标识保留，可在应用包列表底部清除。"

    fun verifyDeveloper(selected: IpaSelection): String {
        val pin = requireNotNull(digest)
        require(!selected.install && selected.id == bundle && selected.sha256 == pin) {
            "应用包与登记的开发版本不同，请核对 SHA-256。"
        }
        return pin
    }

    companion object {
        val ATLAS = WindowApp("org.hakios.atlas", "Atlas", "中文徒步路线", 672, 784, WindowTap(336, 694), null)
        val ORBIT = WindowApp("org.hakios.orbit", "Orbit", "轨道切换", 750, 1624, WindowTap(375, 884), null)
        val samples = listOf(ATLAS, ORBIT)

        fun validBundle(bundle: String) = bundle.length <= 200 &&
            bundle.split('.').all { it.matches(Regex("[A-Za-z0-9-]+")) }

        fun developer(bundle: String, title: String, width: Int, height: Int, digest: String): WindowApp {
            require(validBundle(bundle))
            require(!bundle.startsWith("com.apple.", true) && samples.none { it.bundle.equals(bundle, true) })
            require(title.isNotBlank() && title.length <= 200 && title.none { it.isISOControl() })
            require(width in 1..1024 && height in 1..1024 && digest.matches(Regex("[a-f0-9]{64}")))
            return WindowApp(bundle, title, "开发应用", width * 2, height * 2, null, digest)
        }
    }

    private fun scale(panelWidth: Int, panelHeight: Int) =
        minOf(panelWidth.toFloat() / width, panelHeight.toFloat() / height)

    fun mapVelocity(panelWidth: Int, panelHeight: Int, vx: Float, vy: Float, minimum: Int): WindowVelocity {
        val scale = scale(panelWidth, panelHeight)
        fun component(value: Float) = if (scale <= 0 || !value.isFinite() || kotlin.math.abs(value) < minimum) 0
            else (value / scale).toInt().coerceIn(-12000, 12000)
        return WindowVelocity(component(vx), component(vy))
    }

    fun mapTap(panelWidth: Int, panelHeight: Int, x: Float, y: Float, clamp: Boolean = false): WindowTap? {
        if (panelWidth <= 0 || panelHeight <= 0) return null
        val scale = scale(panelWidth, panelHeight)
        val u = (x - (panelWidth - width * scale) / 2) / scale
        val v = (y - (panelHeight - height * scale) / 2) / scale
        if (!u.isFinite() || !v.isFinite()) return null
        if (clamp) return WindowTap(u.toInt().coerceIn(0, width - 1), v.toInt().coerceIn(0, height - 1))
        return if (u >= 0 && u < width && v >= 0 && v < height) WindowTap(u.toInt(), v.toInt()) else null
    }
}
