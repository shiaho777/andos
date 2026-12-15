package com.hakios.vm

import java.io.File
import java.nio.file.Files

internal class MetalMemory private constructor(private val dataBytes: Long) {
    private val regions = mapOf("metal-control" to (CONTROL to CONTROL_BYTES),
        "metal-data" to (DATA + RESERVED to dataBytes))

    fun arguments() = buildList {
        for ((name, region) in regions) {
            val offset = if (name == "metal-data") RESERVED else 0L
            add("-object")
            add("memory-backend-file,id=$name-mem,mem-path=$name,share=on,offset=$offset,size=${region.second}")
            add("-device")
            add("nvdimm,memdev=$name-mem,id=$name,addr=${region.first}")
        }
        add("-fw_cfg")
        add("name=opt/hakios/reims,string=2")
    }

    fun checkFiles(directory: File) {
        check(directory.resolve("metal-control").length() == CONTROL_BYTES &&
            directory.resolve("metal-data").length() == dataBytes + RESERVED) { "Metal 共享文件大小不匹配。" }
    }

    fun verify(devices: Map<String, Pair<Long, Long>>) {
        check(regions.all { devices[it.key] == it.value }) { "QEMU 未正确映射 Metal 共享内存。" }
    }

    fun unlink(directory: File) {
        for (name in regions.keys) Files.delete(directory.resolve(name).toPath())
    }

    companion object {
        private const val CONTROL = 0x2f0000000L
        private const val CONTROL_BYTES = 2L shl 20
        private const val DATA = 0x300000000L
        private const val RESERVED = 4L shl 20

        fun parse(message: String): MetalMemory {
            val fields = message.removePrefix("reims vm ready ").split(" ").map { it.toLong() }
            require(fields.size == 5 && fields[0] == CONTROL && fields[1] == CONTROL_BYTES &&
                fields[2] == DATA + RESERVED && fields[4] == RESERVED && fields[3] in 1..(1L shl 32) - RESERVED)
            val bytes = fields[3] + RESERVED
            require(bytes and (bytes - 1) == 0L)
            return MetalMemory(fields[3])
        }

        fun verified(lines: List<String>) =
            lines.any { it.startsWith("cmdline: ") && "hk_reims=2" in it.split(' ') } &&
                lines.any { it.startsWith("reims: device=RgfxMetalDevice ") } &&
                listOf("default=RgfxMetalDevice registry verified", "queue created",
                    "blit verified", "1024 compute results verified",
                    "1024 pixels and 2048 guard words verified", "probe finished").all { "reims: $it" in lines }
    }
}
