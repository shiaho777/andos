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
        val records = listOf("cmdline: rd=md0 hk_reims=2", "reims: device=RgfxMetalDevice name=GPU",
            "reims: default=RgfxMetalDevice registry verified", "reims: queue created",
            "reims: blit verified", "reims: 1024 compute results verified",
            "reims: 1024 pixels and 2048 guard words verified", "reims: probe finished")
        assertTrue(MetalMemory.verified(records))
        for (record in records) assertFalse(MetalMemory.verified(records - record))
        assertFalse(MetalMemory.verified(records.drop(1) + "cmdline: hk_reims=1"))
        assertFalse(MetalMemory.verified(records.filterNot { "default=" in it } + "reims: default=nil"))
    }
}
