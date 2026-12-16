package com.hakios.vm

import android.graphics.Bitmap

internal object MetalPanel {
    private const val WIDTH = 563
    private const val HEIGHT = 1218
    private const val LEFT = (1125 / 4) * WIDTH / 1125
    private const val RIGHT = (1125 - 1125 / 4) * WIDTH / 1125
    private const val TOP = (2436 / 4) * HEIGHT / 2436
    private const val BOTTOM = (2436 - 2436 / 4) * HEIGHT / 2436
    private val red = 0xffff0000.toInt()
    private val green = 0xff00ff00.toInt()

    fun capture(frame: SharedScanout): Bitmap {
        check(frame.width == WIDTH && frame.height == HEIGHT) { "Metal 自检屏幕尺寸不正确。" }
        val bitmap = Bitmap.createBitmap(WIDTH, HEIGHT, Bitmap.Config.ARGB_8888)
        check(frame.copyPanel(bitmap, 4)) { "未收到两次完整的屏幕更新，当前序号为 ${frame.sequence()}。" }
        val row = IntArray(WIDTH)
        for (y in 0 until HEIGHT) {
            bitmap.getPixels(row, 0, WIDTH, 0, y, WIDTH, 1)
            verifyRow(y, row)
        }
        return bitmap
    }

    fun verifyRow(y: Int, row: IntArray) {
        require(y in 0 until HEIGHT && row.size == WIDTH)
        val band = if (y in TOP until BOTTOM) 4 * (y - TOP) / (BOTTOM - TOP) else -1
        for (x in row.indices) {
            val base = if (2 * x < WIDTH) green else red
            val expected = when {
                x !in LEFT until RIGHT || band == -1 || band == 1 -> base
                band == 2 -> if (base == green) 0xff007f80.toInt() else 0xff7f0080.toInt()
                2 * (x - LEFT) >= RIGHT - LEFT -> green
                else -> red
            }
            check(row[x] == expected) {
                "Metal 合成像素 ($x, $y) 应为 ${expected.toUInt().toString(16)}，实际为 ${row[x].toUInt().toString(16)}。"
            }
        }
    }
}
