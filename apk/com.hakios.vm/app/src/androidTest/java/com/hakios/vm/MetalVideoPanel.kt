package com.hakios.vm

import android.app.Instrumentation
import android.graphics.Bitmap
import android.util.Log
import kotlin.math.abs
import kotlin.math.roundToInt

private class VideoQuadrant(val index: Int, val linear: Boolean) {
    private val wide = index % 2 == 1
    private val full = index >= 2
    private val scale = if (wide) 4 else 1
    private val inset = if (wide) 1 else 0
    private val width = 54 - 2 * inset
    private val height = 18 - 2 * inset
    private val kr = doubleArrayOf(0.299, 0.2126, 0.2627, 0.299)[index]
    private val kb = doubleArrayOf(0.114, 0.0722, 0.0593, 0.114)[index]
    private val pixels = Array(height) { y -> IntArray(width) { x -> rgb(x + inset, y + inset) } }

    private fun chroma(x: Int, y: Int, component: Int): Int {
        if (index == 0) return if (component == 0) 85 else 170
        if (index == 3) return if (component == 0) 256 else 768
        fun code(u: Int, v: Int) = (16 + (u * 2 + component + v * 7 + 37) % 200) * scale
        val u = x / 2
        val v = y / 2
        val s = (u + (x % 2) * 2 - 1).coerceIn(0, 26)
        val t = (v + (y % 2) * 2 - 1).coerceIn(0, 8)
        return (9 * code(u, v) + 3 * code(u, t) + 3 * code(s, v) + code(s, t) + 8) / 16
    }

    private fun rgb(x: Int, y: Int): Int {
        val code = when (index) {
            1 -> 640
            2 -> 96
            else -> (16 + (x + y * 7) % 200) * scale
        }
        val luma = if (full) code / (256.0 * scale - 1) else (code / scale.toDouble() - 16) / 219
        val range = (if (full) 256.0 else 224.0) * scale
        val cb = (chroma(x, y, 0) - 128 * scale) / range
        val cr = (chroma(x, y, 1) - 128 * scale) / range
        return videoRgb(luma, cb, cr, kr, kb)
    }

    val image = VideoImage(pixels, if (wide) 282 else 281, 609, linear)
}

internal class VideoImage(private val pixels: Array<IntArray>, private val w: Int, private val h: Int,
                          private val linear: Boolean) {
    private val width = pixels.first().size
    private val height = pixels.size

    private fun mix(a: Int, b: Int, weight: Int): Int {
        fun channel(shift: Int) = (((a shr shift and 255) * (256 - weight) +
            (b shr shift and 255) * weight) shr 8) shl shift
        return channel(0) or channel(8) or channel(16)
    }

    fun expected(x: Int, y: Int): Int {
        if (!linear) return pixels[y * height / h][x * width / w]
        fun position(i: Int, input: Int, output: Int) =
            (((2 * i + 1) * input - output) * 128 / output).coerceIn(0, (input - 1) * 256)
        val px = position(x, width, w)
        val py = position(y, height, h)
        val u = px / 256
        val v = py / 256
        fun vertical(i: Int) = mix(pixels[v][i], pixels[minOf(v + 1, height - 1)][i], py % 256)
        return mix(vertical(u), vertical(minOf(u + 1, width - 1)), px % 256)
    }
}

private fun captureVideo(frame: SharedScanout, linear: Boolean): Bitmap {
    check(frame.width == 563 && frame.height == 1218)
    val bitmap = Bitmap.createBitmap(frame.width, frame.height, Bitmap.Config.ARGB_8888)
    check(frame.copyPanel(bitmap, 6)) { "视频图层提交序号异常，实际为 ${frame.sequence()}。" }
    val images = Array(4) { VideoQuadrant(it, linear).image }
    val row = IntArray(frame.width)
    var peak = 0
    for (y in 0 until frame.height) {
        bitmap.getPixels(row, 0, row.size, 0, y, row.size, 1)
        for (x in row.indices) {
            val layer = y / 609 * 2 + if (x < 281) 0 else 1
            val expected = images[layer].expected(if (x < 281) x else x - 281, y % 609)
            val actual = row[x]
            for (shift in 0..16 step 8) {
                peak = maxOf(peak, abs((expected shr shift and 255) - (actual shr shift and 255)))
            }
            check(peak <= 2 && actual ushr 24 == 255) {
                "视频层 $layer ($x,$y) 预期 ${expected.toString(16)}，实际 ${actual.toUInt().toString(16)}。"
            }
        }
    }
    Log.i("HakiOSMetal", "Verified four video layers linear=$linear pixels=${frame.width * frame.height} maxError=$peak")
    return bitmap
}

internal fun Instrumentation.verifyVideoAssets() {
    val manifest = targetContext.assets.open("reims/build.json").bufferedReader().use { it.readText() }
    val digest = org.json.JSONObject(manifest).getJSONObject("sha256").getString("guest.bin")
    check(context.assets.open("video-panel-source.sha256").bufferedReader().use { it.readText() } == digest) {
        "视频图层测试镜像与主 APK 版本不一致。"
    }
}

internal fun Instrumentation.verifyMetalVideoPanel() {
    verifyVideoAssets()
    for (filter in 0..1) {
        context.assets.open("video-panel-$filter.bin").use { image ->
            val test = QemuLauncher.MetalGuestTest(image, capture = { frame -> captureVideo(frame, filter == 1) })
            QemuLauncher(targetContext).verifyMetalGuest(test) { bitmap ->
                targetContext.cacheDir.resolve("video-panel-$filter.png").outputStream().use {
                    check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
                }
            }
        }
    }
}

internal fun videoRgb(luma: Double, cb: Double, cr: Double, kr: Double, kb: Double): Int {
    val red = luma + 2 * (1 - kr) * cr
    val blue = luma + 2 * (1 - kb) * cb
    val green = (luma - kr * red - kb * blue) / (1 - kr - kb)
    fun channel(value: Double) = (255 * value).roundToInt().coerceIn(0, 255)
    return (channel(red) shl 16) or (channel(green) shl 8) or channel(blue)
}
