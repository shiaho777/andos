package com.hakios.vm

import java.io.File
import java.nio.file.Files

internal class MetalMemory private constructor(private val dataBytes: Long) {
    private val regions = mapOf("metal-control" to (CONTROL to CONTROL_BYTES),
        "metal-data" to (DATA + RESERVED to dataBytes))

    fun arguments(directory: File? = null) = buildList {
        for ((name, region) in regions) {
            val offset = if (name == "metal-data") RESERVED else 0L
            val path = directory?.resolve(name)?.absolutePath ?: name
            add("-object")
            add("memory-backend-file,id=$name-mem,mem-path=$path,share=on,offset=$offset,size=${region.second}")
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
                lines.count { it.startsWith("reims: device=RgfxMetalDevice ") } == 3 &&
                listOf("default=RgfxMetalDevice registry verified", "queue created",
                    "blit verified", "1024 compute results verified",
                    "1024 pixels and 2048 guard words verified").all { expected ->
                    lines.count { it == "reims: $expected" } == 3
                } && listOf("event port sent", "event survived exporter exit at 7", "peer imported event at 7",
                    "cross-process GPU event notification at 19 verified", "parent buffer preserved",
                    "probe finished").all { "reims: $it" in lines } && verifiedFrames(lines) && verifiedTextures(lines)

        private fun verifiedTextures(lines: List<String>) =
            lines.filter { it.startsWith("reims: private texture ") || it == "reims: child abrupt exited" ||
                it == "reims: child normal exited" } == listOf(
                "reims: private texture 64x16 RGBA8", "reims: private texture 64x16 RGBA8",
                "reims: private texture label snapshots and NSXPC handle verified",
                "reims: private texture render verified 1024 pixels", "reims: child abrupt exited",
                "reims: private texture opened after exporter exit and event port rejected",
                "reims: private texture 64x16 RGBA8", "reims: private texture peer read verified 1024 pixels",
                "reims: child normal exited", "reims: private texture peer update verified 1024 pixels")

        private fun verifiedFrames(lines: List<String>) =
            lines.filter { it.startsWith("reims: IOSurface ") || it.startsWith("reims: child ") ||
                it.startsWith("reims: exporter exiting ") || (it.startsWith("reims: ") && "cross-queue" in it) ||
                it.startsWith("reims: panel ") || "argument buffer bicubic" in it ||
                "argument buffer texture branch" in it || "mirrored bicubic gathers" in it || "sRGB bicubic samples" in it } == listOf(
                "reims: IOSurface GPU frame 0 verified", "reims: IOSurface GPU frame 0 verified",
                "reims: exporter exiting while waiting for 19 at 7",
                "reims: child abrupt exited", "reims: IOSurface CPU frame 1 and padding verified",
                "reims: IOSurface GPU frame 1 verified", "reims: child normal exited",
                "reims: IOSurface CPU frame 2 and padding verified",
                "reims: IOSurface CPU lock verified 1024 BGRA pixels before completion wait",
                "reims: IOSurface GPU frame 2 verified",
                "reims: panel swap 1 layers=1 display=1125x2436 completed",
                "reims: panel swap 2 layers=2 display=1125x2436 completed",
                "reims: two commands waiting before cross-queue signal",
                "reims: child patch exited", "reims: IOSurface CPU frame 0 and padding verified",
                "reims: child video exited", "reims: child video-full exited",
                "reims: cross-queue wait at 31 and ordered blits verified across 4096 bytes",
                "reims: IOSurface partial blits, peer pixels and padding verified",
                "reims: IOSurface NV12 and P010 luma, chroma and peer data verified across 8 planes",
                "reims: 2048 RGBA8 and BGRA8 sRGB bicubic samples verified against linear-light reference",
                "reims: 38912 argument buffer bicubic samples matched 152 direct textures",
                "reims: 77824 argument buffer bicubic gathers matched 152 direct textures",
                "reims: 58368 argument buffer bicubic selections matched 152 direct textures",
                "reims: 77824 argument buffer texture branch results matched 152 direct textures",
                "reims: 116736 mirrored bicubic gathers verified across 152 direct and indirect textures",
                "reims: IOSurface 144 YCbCr, code and sRGB textures verified across 18432 reads, 18432 nearest, 36864 linear, 73728 mixed, 73728 anisotropic, 36864 bicubic samples and 73728 gathers",
                "reims: IOSurface AVC verified 6 timestamps, 152064 NV12 bytes and 101376 Metal pixels",
                "reims: IOSurface Core Media verified 6 AVCC samples, exact PTS, retained pixels and BT.709",
                "reims: IOSurface VideoToolbox verified 6 retained frames, 2 synchronous handlers and suppressed output")

        fun verifiedDeferredClose(host: List<String>, abrupt: String): Boolean {
            if (host.any { "its close was answered" in it || "close notification failed" in it }) return false
            val deferred = Regex("""gpu-host: context ([1-9]\d*): deferring close client=$abrupt queues=2 blocks=[1-9]\d*""")
            val context = host.mapNotNull { deferred.matchEntire(it)?.groupValues?.get(1) }.singleOrNull() ?: return false
            val completed = "gpu-host: context $context: deferred close completed client=$abrupt"
            return host.count { it == completed } == 1 && host.indexOf(completed) > host.indexOfFirst(deferred::matches)
        }

        fun verifiedSessions(lines: List<String>, host: List<String>, dualPlayback: Boolean = false): Boolean {
            val event = Regex("""reims vm (opened|closed) slot=(\d+) client=(\d+)""")
            val sessions = lines.mapNotNull { event.matchEntire(it)?.groupValues }
            val clients = sessions.filter { it[1] == "opened" }.map { it[3] }
            if (clients.size != 3 || clients.distinct().size != 3) return false
            val (parent, abrupt, normal) = clients
            if (!verifiedDeferredClose(host, abrupt)) return false
            val textures = host.filter { it.startsWith("gpu-host: shared texture ") }
            val texture = textures.firstOrNull()?.let {
                Regex("""gpu-host: shared texture export name=([1-9]\d*) client=$abrupt status=0""")
                    .matchEntire(it)?.groupValues?.get(1)
            } ?: return false
            if (textures != listOf("gpu-host: shared texture export name=$texture client=$abrupt status=0",
                    "gpu-host: shared texture import name=$texture client=$parent status=0",
                    "gpu-host: shared texture import name=$texture client=$normal status=0",
                    "gpu-host: shared texture release name=$texture")) return false
            val events = lines.filter { it.startsWith("reims event ") }
            val name = events.firstOrNull()?.let {
                Regex("""reims event export name=([1-9]\d*) client=$abrupt value=0""").matchEntire(it)
            }?.groupValues?.get(1) ?: return false
            val decoder = Regex("""reims AVC decoder=\S+ size=176x96""")
            val avc = lines.filter { it.startsWith("reims AVC ") }
            val samples = (1..6).toList()
            val timestamps = listOf(List(6) { 1234 + it * 40000 }, samples, samples, listOf(1, 2))
            val records = avc.iterator()
            for (tags in timestamps) {
                if (!records.hasNext() || !decoder.matches(records.next())) return false
                for (tag in tags) {
                    if (!records.hasNext() || records.next() != "reims AVC frame pts=$tag bytes=25344") return false
                }
                if (!records.hasNext() || records.next() != "reims AVC closed") return false
            }
            if (dualPlayback) {
                val peer = Regex("""reims AVC peer decoder=\S+ size=176x96""")
                if (!records.hasNext() || !decoder.matches(records.next()) ||
                    !records.hasNext() || !peer.matches(records.next())) return false
                fun frame(pts: Int, lane: String = "") = "reims AVC ${lane}frame pts=$pts bytes=25344"
                val interleaved = listOf(frame(10000), frame(20000, "peer "), frame(70000, "peer "),
                    frame(50000), frame(90000), frame(120000, "peer "), frame(130000),
                    "reims AVC peer closed", frame(170000), frame(210000), "reims AVC closed")
                for (entry in interleaved) if (!records.hasNext() || records.next() != entry) return false
            }
            if (records.hasNext()) return false
            val expected = listOf("reims vm opened slot=0 client=$parent", "reims vm opened slot=1 client=$abrupt",
                "reims event export name=$name client=$abrupt value=0", "reims vm closed slot=1 client=$abrupt",
                "reims event import name=$name client=$parent value=7", "reims vm opened slot=1 client=$normal",
                "reims event import name=$name client=$normal value=7", "reims vm closed slot=1 client=$normal",
                "reims event released name=$name", "reims vm closed slot=0 client=$parent")
            if (lines.indexOf(avc.first()) < lines.indexOf("reims vm closed slot=1 client=$normal") ||
                lines.lastIndexOf(avc.last()) > lines.indexOf(expected.last())) return false
            return lines.filter { it.startsWith("reims event ") || event.matches(it) } == expected && clients.all { client ->
                "reims vm method=0x103 result=0 client=$client" in lines &&
                    lines.any { it.startsWith("reims vm wake=") && it.endsWith(" client=$client") }
            }
        }
    }
}
