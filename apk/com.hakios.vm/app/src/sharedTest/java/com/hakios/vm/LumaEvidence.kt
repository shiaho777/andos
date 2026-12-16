package com.hakios.vm

import kotlin.math.abs

internal object LumaEvidence {
    const val width = 563
    const val height = 1218
    const val frames = 6
    private val scenes = listOf(0, 2, 1, 0, 2, 1)
    private val sky = listOf(0x559dc7, 0x0e143c, 0x513c94)
    private val light = listOf(0xffe4aa, 0x6797c0, 0xff9b73)
    private val shade = listOf(0x144054, 0x080f28, 0x251f4f)
    private val sun = listOf(0xfffee0, 0xd5f2f7, 0xffefaf)
    private val centers = listOf(186 to 510, 281 to 439, 356 to 499)
    private const val star = 0xffefaf

    fun center(frame: Int) = 222 - frame * 30

    fun button(frame: Int) = listOf(110, 281, 453)[scenes[frame]]

    private fun near(pixel: Int, expected: Int): Boolean {
        for (shift in 0..16 step 8) {
            if (abs((pixel shr shift and 255) - (expected shr shift and 255)) > 3) return false
        }
        return true
    }

    fun visible(frame: Int, pixel: (Int, Int) -> Int): Boolean {
        val x = center(frame)
        fun match(dx: Int) = pixel(x + dx, 376) and 0xffffff == star
        return match(0) && match(-9) && match(8) && !match(-10) && !match(9) &&
            pixel(22, 425) and 0xffffff == 0x141321 && near(pixel(45, 332), sky[frame % 3])
    }

    private fun marked(frame: Int, x: Int, y: Int): Boolean {
        val dx = (x - 30) * 670 / 502 - (256 - 40 * frame)
        val dy = (y - 324) * 730 / 547 - 70
        return (dx in -12..11 && dy in -4..3) || (dy in -12..11 && dx in -4..3)
    }

    fun verifyFrame(index: Int, pixels: IntArray, previous: IntArray?) {
        require(index in 0 until frames && pixels.size == width * height)
        require(if (index < 3) previous == null else previous?.size == pixels.size)
        val scene = index % 3
        fun sample(x: Int, y: Int, rgb: Int) {
            for (dy in -1..1) for (dx in -1..1) {
                val pixel = pixels[(y + dy) * width + x + dx]
                check(near(pixel, rgb)) { "Luma frame $index at (${x + dx}, ${y + dy}) expected ${rgb.toString(16)}, got ${pixel.toUInt().toString(16)}" }
            }
        }
        for (x in listOf(22, 540)) sample(x, 425, 0x141321)
        for (x in listOf(45, 90, 517)) sample(x, 332, sky[scene])
        val (cx, cy) = centers[scene]
        for (dx in listOf(-12, 0, 12)) sample(cx + dx, cy, sun[scene])
        sample(256, 664, shade[scene])
        for ((x, y, tint) in listOf(Triple(150, 576, 28), Triple(110, 625, 54), Triple(206, 630, 78))) {
            var rgb = 0
            for (shift in 0..16 step 8) {
                val a = light[scene] shr shift and 255
                val b = shade[scene] shr shift and 255
                rgb = rgb or (((a * (100 - tint) + b * tint + 50) / 100) shl shift)
            }
            sample(x, y, rgb)
        }
        for (y in 324 until 871) for (x in 30 until 532) {
            val offset = y * width + x
            val current = y in 365..388 && marked(index, x, y)
            if (x in 60..234 && y in 365..388) {
                check((pixels[offset] and 0xffffff == star) == current) { "Luma frame $index invalid star at ($x, $y)" }
            }
            if (previous != null && !current && !(y in 365..388 && marked(index - 3, x, y))) {
                check(previous[offset] == pixels[offset]) { "Luma frame $index unexpected scene change at ($x, $y)" }
            }
        }
    }

    fun verifyPauses(guest: String, bridge: List<String>) {
        val pauses = bridge.filter { it.startsWith("reims vm paused") || it.startsWith("reims vm resumed") }
        check(pauses.size == 4) { "缺少 Metal 暂停应答，请更新通信进程。" }
        val scans = Regex("""reims vm paused scans=([1-9]\d*)""")
        var last = 0L
        for ((stop, start) in pauses.chunked(2)) {
            val count = checkNotNull(scans.matchEntire(stop)).groupValues[1].toLong()
            check(count > last && start == "reims vm resumed scans=$count")
            last = count
        }
        check(bridge.indexOfFirst { it.startsWith("reims event import ") } in 0 until bridge.indexOf(pauses.first()))
        check(bridge.indexOf(pauses.last()) < bridge.indexOfFirst { it.startsWith("reims event released ") })
        val saves = Regex("""(?m)^apk-state: saved$""").findAll(guest).map { it.range.first }.toList()
        check(saves.size == 2 && saves[0] in guest.indexOf("signal=5 readback=") until guest.indexOf("signal=9 readback=") &&
            saves[1] > guest.indexOf("reims: luma rendered")) { "未确认后台和退出时的两次 iOS 保存。" }
    }

    fun verifySharing(bridge: List<String>, host: List<String>) {
        val events = bridge.filter { it.startsWith("reims event ") }
        check(events.size == 3) { "Luma 共享事件记录不完整 $events" }
        val export = Regex("""reims event export name=([1-9]\d*) client=([1-9]\d*) value=0""")
            .matchEntire(events[0]) ?: error(events[0])
        val (name, producer) = export.destructured
        val consumer = Regex("""reims event import name=$name client=([1-9]\d*) value=0""")
            .matchEntire(events[1])?.groupValues?.get(1) ?: error(events[1])
        check(producer != consumer && events[2] == "reims event released name=$name")
        val textures = host.filter { it.startsWith("gpu-host: shared texture ") }
        val texture = Regex("""gpu-host: shared texture export name=([1-9]\d*) client=$producer status=0""")
            .matchEntire(textures.firstOrNull().orEmpty())?.groupValues?.get(1)
        check(texture != null && textures.drop(1) == listOf(
            "gpu-host: shared texture import name=$texture client=$consumer status=0",
            "gpu-host: shared texture release name=$texture")) { "Luma 共享纹理记录错误 $textures" }
        val close = Regex("""reims vm closed slot=\d+ client=$producer""")
        val split = bridge.indexOfFirst { close.matches(it) }
        check(split > bridge.indexOf(events[1]) && split < bridge.indexOf(events[2]))
        for (client in listOf(producer, consumer)) {
            val opened = Regex("""reims vm opened slot=\d+ client=$client""")
            check(bridge.count { opened.matches(it) } == 1 && bridge.indexOfFirst { opened.matches(it) } < split)
            val wakes = Regex("""reims vm wake=[1-9]\d* client=$client""")
            check(bridge.take(split).any { wakes.matches(it) })
        }
    }

    fun verifyGuest(guest: String) {
        val app = Regex("""UIKitApplication:org\.hakios\.luma\[.*?Successfully spawned Luma\[(\d+)]""")
            .findAll(guest).single().groupValues[1]
        val pid = Regex("""reims: renderer pid=(\d+) client=$app\b""").findAll(guest).single().groupValues[1]
        check(pid != app && "userabort: Luma[" !in guest && "userabort: luma-service[" !in guest)
        val records = guest.lineSequence().filter { it.startsWith("reims: luma ") || it.startsWith("reims: renderer ") }
        val expected = listOf("reims: luma installed org.hakios.luma", "reims: luma open requested",
            "reims: renderer pid=$pid client=$app") + scenes.mapIndexed { index, scene ->
            "reims: renderer completed pid=$pid scene=$scene signal=${index * 2 + 1} readback=${if (index == 0) 0 else 576}"
        } + "reims: luma rendered"
        check(records.toList() == expected) { "Luma 服务交接顺序错误 ${records.toList()}" }
        val exit = Regex("""com\.hakios\.luma-renderer \[$pid].*?exited due to exit\(0\)""").findAll(guest).single()
        check(exit.range.first in guest.indexOf(expected[8]) until guest.indexOf(expected.last()))
        check(Regex("""<sceneID:org\.hakios\.luma-default> .* -> (\w+)""").findAll(guest).last().groupValues[1] == "foreground")
    }
}
