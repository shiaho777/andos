package com.hakios.vm

internal data class WindowTap(val x: Int, val y: Int)

internal enum class WindowApp(val title: String, val label: String, val width: Int, val height: Int, val button: WindowTap) {
    ATLAS("Atlas", "中文徒步路线", 672, 784, WindowTap(336, 694)),
    ORBIT("Orbit", "轨道切换", 750, 1624, WindowTap(375, 884));

    val key = title.lowercase()
    val bundle = "org.hakios.$key"
    val viewport = "${width / 2}x${height / 2}"

    fun mapTap(panelWidth: Int, panelHeight: Int, x: Float, y: Float): WindowTap? {
        if (panelWidth <= 0 || panelHeight <= 0) return null
        val scale = minOf(panelWidth.toFloat() / width, panelHeight.toFloat() / height)
        val u = (x - (panelWidth - width * scale) / 2) / scale
        val v = (y - (panelHeight - height * scale) / 2) / scale
        return if (u >= 0 && u < width && v >= 0 && v < height) WindowTap(u.toInt(), v.toInt()) else null
    }
}
