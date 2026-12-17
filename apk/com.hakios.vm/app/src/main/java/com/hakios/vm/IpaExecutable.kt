package com.hakios.vm

import java.io.DataInputStream
import java.io.InputStream

internal class IpaExecutable(source: InputStream, private val length: Long, private val checkActive: () -> Unit) {
    private val input = DataInputStream(source)
    private var position = 0L
    private data class Slice(val offset: Long, val size: Long, val subtype: Int?)
    private data class Target(val platform: Int, val minimum: Long)
    data class Image(val minimum: String?, val unsupportedPlatform: String?,
                     val libraries: List<String>, val runPaths: List<String>, val truncated: Boolean = false,
                     val metalLinked: Boolean = false, val encrypted: Boolean = false)
    private var pathBytes = 0
    private var references = 0
    private var metalLinked = false
    private var encrypted = false

    fun inspect(library: Boolean = false): Image {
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
            val libraries = mutableListOf<String>()
            val paths = mutableListOf<String>()
            metalLinked = false
            encrypted = false
            val target = target(slice, if (library) MH_DYLIB else MH_EXECUTE, libraries, paths)
            target to Image(version(target.minimum), null, libraries, paths, truncated(), metalLinked, encrypted)
        }
        val selected = targets.filter { it.first.platform == IOS }.minByOrNull { it.first.minimum }
            ?: targets.firstOrNull { it.first.platform == 0 }
        if (selected != null) return selected.second
        val platforms = targets.map { platformName(it.first.platform) }.distinct().joinToString("、")
        return Image(null, platforms, emptyList(), emptyList())
    }

    private fun version(value: Long): String? {
        if (value == 0L) return null
        val patch = value and 255
        return "${value shr 16}.${(value shr 8) and 255}" + if (patch == 0L) "" else ".$patch"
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

    private fun truncated() = references > 4096 || pathBytes > 1024 * 1024

    private fun path(start: Long, span: Int, runPath: Boolean): String? {
        val header = if (runPath) 12 else 24
        require(span > header) { COMMAND_ERROR }
        val offset = word()
        require(offset in header until span) { COMMAND_ERROR }
        if (!runPath && offset == 28 && word() == DYLIB_USE_MARKER) {
            advance(start + 24)
            if (word() and DYLIB_USE_WEAK_LINK != 0) return null
        }
        references++
        if (truncated()) return null
        advance(start + offset)
        val bytes = ByteArray(minOf(span - offset, 4096))
        for (i in bytes.indices) {
            val byte = input.readByte()
            position++
            if (byte.toInt() == 0) {
                require(i > 0) { COMMAND_ERROR }
                pathBytes += i
                return bytes.decodeToString(0, i)
            }
            bytes[i] = byte
        }
        throw IllegalArgumentException(COMMAND_ERROR)
    }

    private fun target(slice: Slice, type: Int, libraries: MutableList<String>, paths: MutableList<String>): Target {
        require(word() == ARM64) { ARCH_ERROR }
        val subtype = word()
        require(slice.subtype == null || slice.subtype == subtype) { ARCH_ERROR }
        require(word() == type) { ARCH_ERROR }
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
                LC_LOAD_DYLIB, LC_REEXPORT_DYLIB, LC_LOAD_UPWARD_DYLIB -> {
                    val name = path(start, span, false)
                    if (name != null && name.startsWith('@')) libraries.add(name)
                    if (name != null && name in metalLibraries) metalLinked = true
                    null
                }
                LC_ENCRYPTION_INFO_64, LC_ENCRYPTION_INFO -> {
                    require(span >= if (cmd == LC_ENCRYPTION_INFO_64) 24 else 20) { COMMAND_ERROR }
                    val offset = word().toLong() and 0xffffffffL
                    val bytes = word().toLong() and 0xffffffffL
                    if (word() != 0) {
                        require(offset <= slice.size && bytes in 1..slice.size - offset) { COMMAND_ERROR }
                        encrypted = true
                    }
                    null
                }
                LC_RPATH -> {
                    path(start, span, true)?.let(paths::add)
                    null
                }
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
        const val MH_DYLIB = 6
        const val DYLIB_USE_MARKER = 0x1a741800
        const val DYLIB_USE_WEAK_LINK = 1
        private val metalLibraries = setOf("Metal", "MetalKit", "MetalPerformanceShaders", "MetalFX",
            "MetalPerformanceShadersGraph").map { "/System/Library/Frameworks/$it.framework/$it" }.toSet()
        const val LC_ENCRYPTION_INFO = 0x21
        const val LC_ENCRYPTION_INFO_64 = 0x2c
        const val LC_LOAD_DYLIB = 0xc
        const val LC_RPATH = 0x8000001c.toInt()
        const val LC_REEXPORT_DYLIB = 0x8000001f.toInt()
        const val LC_LOAD_UPWARD_DYLIB = 0x80000023.toInt()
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
