package com.hakios.vm

import org.junit.Assert.*
import org.junit.Test

class MetalMemoryTest {
    private val ready = "reims vm ready 12616466432 2097152 12889096192 1069547520 4194304"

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

    @Test fun requiresNativeBootAndAllGuestResults() {
        val readback = listOf("reims: device=RgfxMetalDevice name=GPU",
            "reims: default=RgfxMetalDevice registry verified", "reims: queue created",
            "reims: blit verified", "reims: 1024 compute results verified",
            "reims: 1024 pixels and 2048 guard words verified")
        val records = listOf("cmdline: rd=md0 hk_reims=2") + readback.take(4) +
            readback + "reims: event port sent" + "reims: child abrupt exited" +
            "reims: event survived exporter exit at 7" + readback + "reims: peer imported event at 7" +
            "reims: child normal exited" + "reims: cross-process GPU event notification at 19 verified" +
            "reims: parent buffer preserved" + readback.drop(4) + "reims: probe finished"
        assertTrue(MetalMemory.verified(records))
        for (record in records) assertFalse(MetalMemory.verified(records - record))
        assertFalse(MetalMemory.verified(records.drop(1) + "cmdline: hk_reims=1"))
        assertFalse(MetalMemory.verified(records.filterNot { "default=" in it } + "reims: default=nil"))
    }

    @Test fun requiresSeparateSessionsAndReclamationBeforeSlotReuse() {
        fun opened(slot: Int, client: Int) = listOf("reims vm opened slot=$slot client=$client",
            "reims vm method=0x103 result=0 client=$client", "reims vm wake=1 client=$client")
        val close = "reims vm closed slot=1 client=3"
        val parent = opened(0, 2)
        val release = "reims event released name=7"
        val records = parent + opened(1, 3) + "reims event export name=7 client=3 value=0" + close +
            "reims event import name=7 client=2 value=7" + opened(1, 4) +
            "reims event import name=7 client=4 value=7" + "reims vm closed slot=1 client=4" +
            release + "reims vm closed slot=0 client=2"
        assertTrue(MetalMemory.verifiedSessions(records))
        for (record in records) assertFalse(MetalMemory.verifiedSessions(records - record))
        assertFalse(MetalMemory.verifiedSessions(records - close + close))
        assertFalse(MetalMemory.verifiedSessions(records + release))
        assertFalse(MetalMemory.verifiedSessions(records.map { it.replace("name=7 client=4", "name=8 client=4") }))
        assertFalse(MetalMemory.verifiedSessions(records.map { it.replace("value=7", "value=6") }))
        assertFalse(MetalMemory.verifiedSessions(records.map { it.replace("name=7", "name=0") }))
        assertFalse(MetalMemory.verifiedSessions(records.map { it.replace("client=4", "client=3") }))
        assertFalse(MetalMemory.verifiedSessions(records.map { it.replace("slot=1", "slot=0") }))
    }
}
