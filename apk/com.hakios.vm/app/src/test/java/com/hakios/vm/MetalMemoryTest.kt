package com.hakios.vm

import org.junit.Assert.*
import org.junit.Test

class MetalMemoryTest {
    private val release = "gpu-host: device released"
    private val clean = "gpu-host: quiesced (clean)"

    @Test fun shaderCacheSeparatesFreshTranslationsFromReuse() {
        val stats = MetalCacheStats()
        val prefix = "reims-vgpu: degradation counts: "
        stats.observe(prefix + "rt-translations 3, rt-cache-bytes-written 4294967296, rt-translations-loaded 4")
        stats.observe(prefix + "rt-render-records-read 2, rt-translations-loaded 5, rt-render-records-stale 8")
        stats.observe("guest: " + prefix + "rt-translations-loaded 999")
        stats.observe(prefix + "rt-translations -1, rt-cache-bytes-written ?, rt-translations-loaded 3a")
        assertEquals(3L, stats.translated)
        assertEquals(9L, stats.loaded)
        assertEquals(2L, stats.records)
        assertEquals(4294967296L, stats.written)
    }

    @Test fun shutdownReleasesPendingEventsBeforeTheDevice() {
        val clients = setOf("8", "9")
        fun pending(context: Int, client: Int) =
            "gpu-host: context $context: deferring close client=$client queues=1 blocks=3"
        fun completed(context: Int, client: Int) =
            "gpu-host: context $context: deferred close completed client=$client"
        val ports = "gpu-host: shutdown: releasing 2 shared event ports"
        val lines = listOf(pending(4, 8), pending(5, 9), ports, completed(5, 9), completed(4, 8), release, clean)
        checkAbandonedEvents(lines, clients)
        val invalid = listOf(lines + ports, lines + completed(4, 8), lines - completed(5, 9) + completed(5, 9),
            lines - ports + ports, lines - pending(4, 8) + pending(4, 8),
            lines.map { it.replace("context 5", "context 4") }, lines.map { it.replace("client=8", "client=7") },
            lines.map { it.replace("2 shared", "1 shared") })
        for (trace in invalid + lines.dropLast(1).map { lines - it }) {
            assertThrows(IllegalStateException::class.java) { checkAbandonedEvents(trace, clients) }
        }
    }

    @Test fun hostReleasesTheDeviceBeforeQuiescing() {
        val lines = List(80) { "trace $it" } + listOf(release, "reims-vgpu: build", clean)
        checkMetalShutdown(0, lines.asSequence())
        for (status in listOf(null, 1, 137)) {
            assertThrows(IllegalStateException::class.java) { checkMetalShutdown(status, lines.asSequence()) }
        }
    }

    @Test fun rejectsMissingOrInconsistentShutdownRecordsEvenOnExitZero() {
        for (lines in listOf(emptyList(), listOf(clean), listOf(release), listOf(clean, release),
            listOf(release, "gpu-host: quiesced (not clean)"), listOf(release, clean, clean))) {
            assertThrows(IllegalStateException::class.java) { checkMetalShutdown(0, lines.asSequence()) }
        }
    }

    private val ready = "reims vm ready 12616466432 2097152 12889096192 1069547520 4194304"

    @Test fun bridgeFailuresAfterStartupKeepTheirCause() {
        val trace = List(80) { "reims vm wake=$it client=2" }
        val causes = mapOf(
            "send_timeout" to "发送请求超时", "reply_timeout" to "回复超时",
            "closed" to "关闭了通信连接", "truncated" to "回复不完整", "length" to "长度错误",
            "send" to "收发数据失败", "receive" to "收发数据失败"
        )
        for ((reason, message) in causes) {
            val failure = "reims rpc failure=$reason client=2 op=4 selector=0x103 elapsed_ms=25100 bytes=-1 errno=11"
            assertTrue(metalBridgeError((trace + failure).asSequence()).contains(message))
        }
        assertEquals("Metal 通信进程提前退出。", metalBridgeError(trace.asSequence()))
        assertEquals("Metal 通信进程提前退出。", metalBridgeError(sequenceOf("reims rpc failure=unknown")))
    }

    @Test fun mappedAddressesAndReservedPrefix() {
        val memory = MetalMemory.parse(ready)
        val regions = mapOf("metal-control" to (0x2f0000000L to 2097152L),
            "metal-data" to (0x300400000L to 1069547520L))
        memory.verify(regions)
        assertTrue(memory.arguments().any { "offset=4194304,size=1069547520" in it })
        assertThrows(IllegalStateException::class.java) { memory.verify(regions - "metal-control") }
        assertThrows(IllegalStateException::class.java) {
            memory.verify(regions + ("metal-data" to (0x300000000L to 1073741824L)))
        }
        for (invalid in listOf(ready.dropLast(1), ready.replace("1069547520", "100"),
            ready.replace("12889096192", "0"), ready.replace("2097152", "0"))) {
            assertThrows(IllegalArgumentException::class.java) { MetalMemory.parse(invalid) }
        }
    }

    @Test fun nativeSessionPathsAndFlags() {
        val directory = java.io.File("/data/private/metal-100")
        val args = MetalMemory.parse(ready).arguments(directory)
        for (region in listOf("metal-control", "metal-data")) {
            assertTrue(args.any { "mem-path=$directory/$region,share=on" in it })
        }
        assertEquals(1, args.count { it == "name=opt/hakios/reims,string=2" })
    }

    @Test fun normalClockTcgDesktopUsesFourCpusWhenAvailable() {
        for (processors in listOf(1, 2, 3, 4, 8)) for (cap in listOf(2, 3, 4, 8)) {
            val test = MetalBoardTest(false, null, processors = processors, cap = cap)
            assertEquals(if (processors >= 4 && cap >= 4) 4 else 2, test.tcgMetalCpus)
            assertTrue(test.cpu.clockArguments.isEmpty())
        }
        assertNull(MetalBoardTest(true, null, processors = 8, cap = 8).tcgMetalCpus)
    }

    @Test fun tcgBootConfirmsRunningCoresAndCountsLaunchdEvents() {
        val test = MetalBoardTest(false, null, processors = 4, cap = 4)
        val boot = "GenericARMPE: 4 of 4 processors are running"
        val registered = "com.apple.xpc.launchd|time (pid/26/calendar [42]) <Notice>: extension checked in as alive"
        val expired = "com.apple.xpc.launchd|time (pid/26/news [43]) <Notice>: killing extension hanging on launch"
        val lines = sequenceOf("other message$boot", registered, expired, "com.apple.xpc.launchd|time (pid/26/other output",
            "calendar [45]) <Notice>: extension checked in as alive", "killing extension hanging on launch")
        assertEquals("TCG desktop cpus=4 extensionCheckIns=2 extensionTimeouts=1", test.verifyTcgBoot(lines))
        for (line in listOf("", boot.replace("4 of 4", "3 of 4"), boot.replace("4 of 4", "2 of 2"))) {
            assertThrows(IllegalStateException::class.java) { test.verifyTcgBoot(sequenceOf(line)) }
        }
    }

    @Test fun tcgWidgetAndLumaTestsRequestASlowerClock() {
        val boot = "cmdline: rd=md0 apk_boot=1 hk_reims=2\r\n"
        val clock = "TCG widget clock: timebase 625000000 Hz\r\n"
        for (kvm in listOf(true, false)) {
            for ((widgets, luma) in listOf(true to null, false to null, false to java.io.File("luma.bin"))) {
                val test = MetalBoardTest(kvm, if (widgets) GuestCpu.TCG_SLOW else null, luma, processors = 8, cap = 8)
                val scaled = (widgets || luma != null) && !kvm
                if (scaled) assertEquals(2, test.tcgMetalCpus)
                val flags = listOf("-fw_cfg", "name=opt/hakios/tcg-widget-clock,string=1")
                assertEquals(if (scaled) flags else emptyList(), test.cpu.clockArguments)
                val startup = MetalStartup(test.cpu)
                if (scaled) assertNull(startup.inspect(clock))
                assertNull(startup.inspect(boot))
                assertNull(startup.inspect("hakios: the server has an accelerated renderer"))
                assertTrue(startup.ready)
                assertNotNull(MetalStartup(test.cpu).inspect(if (scaled) boot else clock + boot))
            }
        }
        assertNotNull(MetalStartup().inspect(clock + boot))
    }

    @Test fun springBoardRequiresNativeAndAcceleratedBoot() {
        val startup = MetalStartup()
        val cmdline = "cmdline: rd=md0 apk_boot=1 hk_reims=2"
        assertNull(startup.inspect(cmdline))
        assertNull(startup.inspect("hakios: the server has an accelerated renderer (0x12)"))
        assertFalse(startup.ready)
        assertNull(startup.inspect("$cmdline\r\n"))
        assertTrue(startup.ready)
        for (error in listOf("cmdline: rd=md0\n", "$cmdline gl=1\n", "hakios: no accelerated renderer",
                "disk-stage0: missing or invalid MPSImage default.metallib",
                "disk-stage0: missing or invalid RenderBox default.metallib", "Metal failed to build render pipeline",
                "userabort: SpringBoard[8]", "userabort: backboardd[10]")) {
            assertNotNull(MetalStartup().inspect(error))
        }
    }

    @Test fun boardChecksPipelineRefusalsBeyondTheLogcatPreview() {
        val log = listOf("gpu-host: listening on /tmp/gpu.sock") + List(40) { "precision note" }
        verifyBoardPipelines(log.asSequence())
        assertThrows(IllegalStateException::class.java) { verifyBoardPipelines(emptySequence()) }
        for (name in listOf("(unnamed)", "SiriSphereMask")) {
            val failure = "gpu-host: pipeline refused: client 12, render pipeline $name: status 1"
            val error = assertThrows(IllegalStateException::class.java) {
                verifyBoardPipelines((log + failure).asSequence())
            }
            assertTrue(error.message.orEmpty().contains(name))
        }
    }

    @Test fun boardRejectsUnboundDrawsEvenWhenCommandBuffersComplete() {
        val log = listOf("gpu-host: listening on /tmp/gpu.sock", "reims host completed id=3 seq=4 status=0 error=0")
        for (line in listOf("drawIndexedPrimitives: a draw with no pipeline state set",
                "reims-vgpu: rt-diag gaps: Draw-AttachmentFormats 1",
                "refused (rt-refused-translation), the first of its kind",
                "refused (rt-refused-gap), the first of its kind",
                "degradation counts: " + " ".repeat(600) + "rt-refused-metal 18")) {
            val failure = assertThrows(IllegalStateException::class.java) {
                verifyBoardPipelines((log + line).asSequence())
            }
            assertTrue(failure.message.orEmpty().contains(line.takeLast(24)))
        }
    }

    @Test fun boardRejectsFailedCommandsEvenWhenNextDrawRecovers() {
        val start = "gpu-host: listening on /tmp/gpu.sock"
        val success = "reims host completed id=10 seq=4 status=0 error=0 queue=99"
        verifyBoardPipelines(sequenceOf(start, "reims-vgpu: rt-imports-refused 74", success))
        for (result in listOf("status=3 error=1", "status=0 error=1", "status=3 error=0", "status=0")) {
            assertThrows(IllegalStateException::class.java) {
                verifyBoardPipelines(sequenceOf(start, "reims host completed id=9 seq=3 $result queue=99", success))
            }
        }
    }

    @Test fun boardRejectsFailedFramebufferFetchAfterPipelineCreation() {
        val start = "gpu-host: listening on /tmp/gpu.sock"
        verifyBoardPipelines(sequenceOf(start, "reims-vgpu: rt-attachment-in-place-reads 2"))
        for (line in listOf("rt-diag gaps: Draw-FetchedAttachment 1", "a draw with FetchedAttachment is not built")) {
            val failure = assertThrows(IllegalStateException::class.java) {
                verifyBoardPipelines(sequenceOf(start, "reims host completed id=10 seq=4 status=0 error=0", line))
            }
            assertTrue(failure.message.orEmpty().contains("颜色附件"))
        }
    }

    @Test fun requiresNativeBootAndAllGuestResults() {
        fun frame(index: Int) = "reims: IOSurface GPU frame $index verified"
        fun startClient(index: Int) = listOf("reims: device=RgfxMetalDevice name=GPU", "reims: private texture 64x16 RGBA8",
            "reims: default=RgfxMetalDevice registry verified", "reims: queue created",
            frame(index), "reims: blit verified")
        val computed = "reims: 1024 compute results verified"
        val rendered = "reims: 1024 pixels and 2048 guard words verified"
        val waiting = "reims: two commands waiting before cross-queue signal"
        val locked = "reims: IOSurface CPU lock verified 1024 BGRA pixels before completion wait"
        val peer = "reims: child patch exited"
        val video = "reims: IOSurface NV12 and P010 luma, chroma and peer data verified across 8 planes"
        val avc = "reims: IOSurface AVC verified 6 timestamps, 152064 NV12 bytes and 101376 Metal pixels"
        val samples = "reims: IOSurface Core Media verified 6 AVCC samples, exact PTS, retained pixels and BT.709"
        val vt = "reims: IOSurface VideoToolbox verified 6 retained frames, 2 synchronous handlers and suppressed output"
        val srgb = "reims: 2048 RGBA8 and BGRA8 sRGB bicubic samples verified against linear-light reference"
        val indirect = "reims: 38912 argument buffer bicubic samples matched 152 direct textures"
        val gathers = "reims: 77824 argument buffer bicubic gathers matched 152 direct textures"
        val selections = "reims: 58368 argument buffer bicubic selections matched 152 direct textures"
        val branches = "reims: 77824 argument buffer texture branch results matched 152 direct textures"
        val mirrors = "reims: 116736 mirrored bicubic gathers verified across 152 direct and indirect textures"
        val color = "reims: IOSurface 144 YCbCr, code and sRGB textures verified across 18432 reads, 18432 nearest, 36864 linear, 73728 mixed, 73728 anisotropic, 36864 bicubic samples and 73728 gathers"
        val full = "reims: child video-full exited"
        val patched = "reims: IOSurface partial blits, peer pixels and padding verified"
        val resumed = "reims: cross-queue wait at 31 and ordered blits verified across 4096 bytes"
        val records = listOf("cmdline: rd=md0 hk_reims=2") + startClient(0) +
            startClient(0) + "reims: private texture label snapshots and NSXPC handle verified" +
            "reims: event port sent" + computed + "reims: private texture render verified 1024 pixels" + rendered +
            "reims: exporter exiting while waiting for 19 at 7" + "reims: child abrupt exited" +
            "reims: IOSurface CPU frame 1 and padding verified" +
            "reims: private texture opened after exporter exit and event port rejected" +
            "reims: event survived exporter exit at 7" + startClient(1) +
            "reims: peer imported event at 7" + computed + "reims: private texture peer read verified 1024 pixels" +
            rendered + "reims: child normal exited" +
            "reims: IOSurface CPU frame 2 and padding verified" + "reims: cross-process GPU event notification at 19 verified" +
            "reims: parent buffer preserved" + computed + locked + frame(2) +
            "reims: panel swap 1 layers=1 display=1125x2436 completed" +
            "reims: panel swap 2 layers=2 display=1125x2436 completed" +
            "reims: private texture peer update verified 1024 pixels" + rendered + waiting +
            peer + "reims: IOSurface CPU frame 0 and padding verified" +
            "reims: child video exited" + full + resumed + patched + video + srgb + indirect + gathers + selections + branches + mirrors + color + avc + samples + vt +
            "reims: probe finished"
        assertTrue(MetalMemory.verified(records))
        for (entry in records.filter { it.startsWith("reims: private texture ") }) {
            assertFalse(MetalMemory.verified(records - entry))
            assertFalse(MetalMemory.verified(records + entry))
        }
        assertFalse(MetalMemory.verified(records + locked))
        assertFalse(MetalMemory.verified(records - locked + locked))
        assertFalse(MetalMemory.verified(records - full + full))
        assertFalse(MetalMemory.verified(records + video))
        assertFalse(MetalMemory.verified(records - vt))
        assertFalse(MetalMemory.verified(records + vt))
        assertFalse(MetalMemory.verified(records - samples + samples))
        assertFalse(MetalMemory.verified(records - samples))
        assertFalse(MetalMemory.verified(records + samples))
        assertFalse(MetalMemory.verified(records - avc + avc))
        assertFalse(MetalMemory.verified(records - avc))
        assertFalse(MetalMemory.verified(records + avc))
        assertFalse(MetalMemory.verified(records - srgb))
        assertFalse(MetalMemory.verified(records + srgb))
        assertFalse(MetalMemory.verified(records.map { it.replace("2048 RGBA8", "1024 RGBA8") }))
        assertFalse(MetalMemory.verified(records - indirect))
        assertFalse(MetalMemory.verified(records + indirect))
        assertFalse(MetalMemory.verified(records.map { it.replace("38912 argument", "37888 argument") }))
        assertFalse(MetalMemory.verified(records - gathers))
        assertFalse(MetalMemory.verified(records + gathers))
        assertFalse(MetalMemory.verified(records.map { it.replace("77824 argument buffer bicubic", "73728 argument buffer bicubic") }))
        assertFalse(MetalMemory.verified(records - selections))
        assertFalse(MetalMemory.verified(records + selections))
        assertFalse(MetalMemory.verified(records.map { it.replace("58368 argument", "38912 argument") }))
        assertFalse(MetalMemory.verified(records - branches))
        assertFalse(MetalMemory.verified(records + branches))
        assertFalse(MetalMemory.verified(records.map { it.replace("77824 argument buffer texture", "58368 argument buffer texture") }))
        assertFalse(MetalMemory.verified(records - mirrors))
        assertFalse(MetalMemory.verified(records + mirrors))
        assertFalse(MetalMemory.verified(records.map { it.replace("116736 mirrored", "58368 mirrored") }))
        assertFalse(MetalMemory.verified(records - color))
        assertFalse(MetalMemory.verified(records + color))
        assertFalse(MetalMemory.verified(records.map { it.replace("73728 mixed", "36864 mixed") }))
        assertFalse(MetalMemory.verified(records.map { it.replace("73728 anisotropic", "36864 anisotropic") }))
        assertFalse(MetalMemory.verified(records.map { it.replace("36864 bicubic", "18432 bicubic") }))
        assertFalse(MetalMemory.verified(records.map { it.replace("73728 gathers", "55296 gathers") }))
        assertFalse(MetalMemory.verified(records.map { it.replace("36864 linear", "24576 linear") }))
        assertFalse(MetalMemory.verified(records.map { if (it == color) video else if (it == video) color else it }))
        assertFalse(MetalMemory.verified(records + patched))
        assertFalse(MetalMemory.verified(records - peer + peer))
        assertFalse(MetalMemory.verified(records + resumed))
        assertFalse(MetalMemory.verified(records - waiting + waiting))
        for (record in records) assertFalse(MetalMemory.verified(records - record))
        assertFalse(MetalMemory.verified(records.drop(1) + "cmdline: hk_reims=1"))
        assertFalse(MetalMemory.verified(records.filterNot { "default=" in it } + "reims: default=nil"))
        assertFalse(MetalMemory.verified(records + frame(2)))
        assertFalse(MetalMemory.verified(records - frame(1) + frame(1)))
        assertFalse(MetalMemory.verified(records.map { if (it == frame(2)) frame(0) else it }))
    }

    @Test fun panelChecksLayerBoundsAndColorOrder() {
        val red = 0xffff0000.toInt()
        val green = 0xff00ff00.toInt()
        val base = IntArray(563) { if (it < 282) green else red }
        val composed = base.copyOf().apply {
            fill(red, 140, 281)
            fill(green, 281, 422)
        }
        val blended = base.copyOf().apply {
            fill(0xff007f80.toInt(), 140, 282)
            fill(0xff7f0080.toInt(), 282, 422)
        }
        for (y in listOf(0, 303, 457, 608, 913, 1217)) MetalPanel.verifyRow(y, base)
        for (y in listOf(304, 456, 761, 912)) MetalPanel.verifyRow(y, composed)
        for (y in listOf(609, 760)) MetalPanel.verifyRow(y, blended)
        assertThrows(IllegalStateException::class.java) { MetalPanel.verifyRow(457, composed) }
        assertThrows(IllegalStateException::class.java) { MetalPanel.verifyRow(609, base) }
        assertThrows(IllegalStateException::class.java) { MetalPanel.verifyRow(760, composed) }
        assertThrows(IllegalStateException::class.java) { MetalPanel.verifyRow(304, base) }
        assertThrows(IllegalStateException::class.java) { MetalPanel.verifyRow(913, composed) }
        for (x in listOf(0, 139, 140, 280, 281, 421, 422, 562)) {
            val corrupted = blended.copyOf().apply { this[x] = 0xff0000ff.toInt() }
            assertThrows(IllegalStateException::class.java) { MetalPanel.verifyRow(609, corrupted) }
        }
    }

    @Test fun requiresSeparateSessionsAcrossSlotReuse() {
        fun opened(slot: Int, client: Int) = listOf("reims vm opened slot=$slot client=$client",
            "reims vm method=0x103 result=0 client=$client", "reims vm wake=1 client=$client")
        val close = "reims vm closed slot=1 client=3"
        val parent = opened(0, 2)
        fun decoder(tags: List<Int>) = listOf("reims AVC decoder=c2.test.decoder size=176x96") +
            tags.map { "reims AVC frame pts=$it bytes=25344" } + "reims AVC closed"
        val release = "reims event released name=7"
        val records = parent + opened(1, 3) + "reims event export name=7 client=3 value=0" + close +
            "reims event import name=7 client=2 value=7" + opened(1, 4) +
            "reims event import name=7 client=4 value=7" + "reims vm closed slot=1 client=4" +
            release + decoder(List(6) { 1234 + it * 40000 }) + decoder((1..6).toList()) +
            decoder((1..6).toList()) + decoder(listOf(1, 2)) + "reims vm closed slot=0 client=2"
        val host = listOf("gpu-host: shared texture export name=6 client=3 status=0",
            "gpu-host: context 2: deferring close client=3 queues=2 blocks=6",
            "gpu-host: shared texture import name=6 client=2 status=0",
            "gpu-host: shared texture import name=6 client=4 status=0",
            "gpu-host: context 2: deferred close completed client=3", "gpu-host: shared texture release name=6")
        for (entry in host) assertFalse(MetalMemory.verifiedSessions(records, host - entry))
        assertFalse(MetalMemory.verifiedSessions(records, host.map { it.replace("release name=6", "release name=7") }))
        assertFalse(MetalMemory.verifiedSessions(records, host.map { it.replace("status=0", "status=1") }))
        fun verified(trace: List<String>) = MetalMemory.verifiedSessions(trace, host)
        assertTrue(verified(records))
        val base = decoder(List(6) { 10000 + it * 40000 })
        val peer = decoder(listOf(20000, 70000, 120000)).map { it.replace("AVC ", "AVC peer ") }
        val dual = records.dropLast(1) + listOf(base[0], peer[0], base[1], peer[1], peer[2], base[2],
            base[3], peer[3], base[4], peer[4]) + base.drop(5) + records.last()
        fun dualVerified(trace: List<String>) = MetalMemory.verifiedSessions(trace, host, dualPlayback = true)
        assertTrue(dualVerified(dual))
        assertFalse(verified(dual))
        assertFalse(dualVerified(records))
        for (entry in peer) assertFalse(dualVerified(dual - entry))
        assertFalse(dualVerified(dual.map { it.replace("peer frame", "frame") }))
        assertFalse(dualVerified(dual.map { it.replace("170000", "130000") }))
        assertFalse(dualVerified(dual - peer.last() + peer.last()))
        for (record in records) assertFalse(verified(records - record))
        assertFalse(verified(records - close + close))
        assertFalse(verified(records + release))
        assertFalse(verified(records.map { it.replace("pts=41234", "pts=1234") }))
        assertFalse(verified(records.map { it.replace("25344", "25343") }))
        assertFalse(verified(records.map { it.replace("pts=5 ", "pts=6 ") }))
        assertFalse(verified(records.dropLast(5) + records.last()))
        assertFalse(verified(records.dropLast(5) + decoder(listOf(2, 1)) + records.last()))
        assertFalse(verified(records.dropLast(13) + decoder(listOf(1, 2)) + records.last()))
        assertFalse(verified(records.dropLast(2) + records.last() + "reims AVC closed"))
        assertFalse(verified(records + "reims AVC closed"))
        assertFalse(verified(records.map { it.replace("name=7 client=4", "name=8 client=4") }))
        assertFalse(verified(records.map { it.replace("value=7", "value=6") }))
        assertFalse(verified(records.map { it.replace("name=7", "name=0") }))
        assertFalse(verified(records.map { it.replace("client=4", "client=3") }))
        assertFalse(verified(records.map { it.replace("slot=1", "slot=0") }))
    }

    @Test fun requiresDeviceConfirmationForTheExitingExporter() {
        val start = "gpu-host: context 2: deferring close client=3 queues=2 blocks=6"
        val end = "gpu-host: context 2: deferred close completed client=3"
        fun verified(vararg host: String) = MetalMemory.verifiedDeferredClose(host.toList(), "3")
        assertTrue(verified(start, end))
        assertFalse(verified(start))
        assertFalse(verified(end))
        assertFalse(verified(end, start))
        assertFalse(verified(start, end, end))
        assertFalse(verified(start, end.replace("context 2", "context 3")))
        assertFalse(verified(start, end.replace("client=3", "client=4")))
        assertFalse(verified(start.replace("blocks=6", "blocks=0"), end))
        assertFalse(verified(start, end, "gpu-host: context 2: its close was answered 1"))
    }
}
