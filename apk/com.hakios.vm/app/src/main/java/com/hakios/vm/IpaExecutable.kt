package com.hakios.vm

import java.io.DataInputStream
import java.io.InputStream

internal class IpaExecutable(source: InputStream, private val length: Long, private val checkActive: () -> Unit) {
    private val input = DataInputStream(source)
    private var position = 0L
    private data class Slice(val offset: Long, val size: Long, val subtype: Int?)
    private data class Target(val platform: Int, val minimum: Long)

    fun inspect(info: IpaInfo): IpaInfo {
        checkActive()
        require(length >= 32) { ARCH_ERROR }
        val magic = input.readInt()
        position = 4
        val slices = when (magic) {
            FAT, FAT64 -> architectures(magic == FAT64)
            else -> listOf(Slice(0, length, null))
        }
        val targets = slices.map { slice ->
            require(slice.size >= 32) { ARCH_ERROR }
            if (slice.subtype != null) {
                advance(slice.offset)
                require(input.readInt() == MACH64) { ARCH_ERROR }
                position += 4
            } else require(magic == MACH64) { ARCH_ERROR }
            target(slice)
        }
        val ios = targets.filter { it.platform == IOS }
        if (ios.isEmpty()) {
            if (targets.any { it.platform == 0 }) return info
            return info.copy(unsupportedPlatform = targets.map { platformName(it.platform) }.distinct().joinToString("、"))
        }
        val version = ios.minOf { it.minimum }
        if (version == 0L) return info
        val patch = version and 255
        val minimum = "${version shr 16}.${(version shr 8) and 255}" + if (patch == 0L) "" else ".$patch"
        return if ((compareVersions(info.minimumOS, minimum) ?: -1) < 0) info.copy(minimumOS = minimum) else info
    }

    private fun architectures(wide: Boolean): List<Slice> {
        val count = input.readInt()
        require(count in 1..64) { ARCH_ERROR }
        position = 8L + count * (if (wide) 32 else 20)
        require(position <= length) { ARCH_ERROR }
        val slices = mutableListOf<Slice>()
        repeat(count) {
            val cpu = input.readInt()
            val subtype = input.readInt()
            val offset = if (wide) input.readLong() else input.readInt().toLong()
            val size = if (wide) input.readLong() else input.readInt().toLong()
            input.readInt()
            if (wide) input.readInt()
            require(offset in position..length && size in 1..length - offset) { ARCH_ERROR }
            if (cpu == ARM64) slices.add(Slice(offset, size, subtype))
        }
        require(slices.isNotEmpty()) { ARCH_ERROR }
        val sorted = slices.sortedBy { it.offset }
        require(sorted.zipWithNext().all { (a, b) -> a.offset + a.size <= b.offset }) { ARCH_ERROR }
        return sorted
    }

    private fun advance(end: Long) {
        require(end >= position) { COMMAND_ERROR }
        while (position < end) {
            checkActive()
            val n = input.skip(minOf(end - position, 65536L))
            require(n > 0) { COMMAND_ERROR }
            position += n
        }
    }

    private fun word(): Int {
        position += 4
        return Integer.reverseBytes(input.readInt())
    }

    private fun target(slice: Slice): Target {
        require(word() == ARM64) { ARCH_ERROR }
        val subtype = word()
        require(slice.subtype == null || slice.subtype == subtype) { ARCH_ERROR }
        require(word() == MH_EXECUTE) { ARCH_ERROR }
        val count = word()
        val size = word()
        word()
        word()
        require(size in 0..slice.size - 32 && count in 0..size / 8) { COMMAND_ERROR }
        val end = position + size
        var result = Target(0, 0)
        repeat(count) {
            checkActive()
            val start = position
            require(end - start >= 8) { COMMAND_ERROR }
            val cmd = word()
            val span = word()
            require(span >= 8 && span % 8 == 0 && span <= end - start) { COMMAND_ERROR }
            val next = when (cmd) {
                LC_BUILD_VERSION -> {
                    require(span >= 24) { COMMAND_ERROR }
                    val platform = word()
                    val minimum = word().toLong() and 0xffffffffL
                    word()
                    require(word() == (span - 24) / 8) { COMMAND_ERROR }
                    Target(platform, minimum)
                }
                LC_VERSION_MIN_MACOSX, LC_VERSION_MIN_IPHONEOS, LC_VERSION_MIN_TVOS, LC_VERSION_MIN_WATCHOS -> {
                    require(span == 16) { COMMAND_ERROR }
                    val platform = when (cmd) {
                        LC_VERSION_MIN_MACOSX -> 1
                        LC_VERSION_MIN_IPHONEOS -> IOS
                        LC_VERSION_MIN_TVOS -> 3
                        else -> 4
                    }
                    Target(platform, word().toLong() and 0xffffffffL)
                }
                else -> null
            }
            if (next != null && (result.platform == 0 ||
                    next.platform == IOS && (result.platform != IOS || next.minimum > result.minimum))) {
                result = next
            }
            advance(start + span)
        }
        require(position == end) { COMMAND_ERROR }
        return result
    }

    private fun platformName(platform: Int) = when (platform) {
        1 -> "macOS"
        3 -> "tvOS"
        4 -> "watchOS"
        5 -> "bridgeOS"
        6 -> "Mac Catalyst"
        7 -> "iOS 模拟器"
        8 -> "tvOS 模拟器"
        9 -> "watchOS 模拟器"
        10 -> "DriverKit"
        11 -> "visionOS"
        12 -> "visionOS 模拟器"
        else -> "平台编号 $platform"
    }

    private companion object {
        const val FAT = 0xcafebabe.toInt()
        const val FAT64 = 0xcafebabf.toInt()
        const val MACH64 = 0xcffaedfe.toInt()
        const val ARM64 = 0x0100000c
        const val MH_EXECUTE = 2
        const val LC_BUILD_VERSION = 0x32
        const val LC_VERSION_MIN_MACOSX = 0x24
        const val LC_VERSION_MIN_IPHONEOS = 0x25
        const val LC_VERSION_MIN_TVOS = 0x2f
        const val LC_VERSION_MIN_WATCHOS = 0x30
        const val IOS = 2
        const val ARCH_ERROR = "应用需要包含 ARM64 版 Mach-O 主程序。"
        const val COMMAND_ERROR = "应用主程序的 Mach-O 加载命令无效。"
    }
}
