package com.hakios.vm

import org.junit.Assert.*
import org.junit.Test

class GpuProbeTest {
    @Test fun missingComponentsAndOldGlesHaveDistinctReasons() {
        assertTrue(GpuProbe.checkDevice(0x30000, false).issue!!.contains("组件"))
        assertTrue(GpuProbe.checkDevice(0x20000, true).issue!!.contains("3.0"))
    }

    @Test fun successfulSoftwareDrawingDoesNotImplyHardwareSupport() {
        for (name in listOf("ANGLE (SwiftShader Device)", "LLVMPIPE", "softpipe", "Software Rasterizer")) {
            val result = GpuReport(name, "OpenGL ES 3.1")
            assertNull(result.failure)
            assertTrue(result.issue!!.contains("软件渲染"))
            assertTrue(result.description().contains(name))
        }
    }

    @Test fun optionalFeaturesDoNotBlockEgl() {
        val result = GpuReport("Adreno 740", "OpenGL ES 3.2")
        assertNull(result.issue)
        assertTrue(result.description().contains("EGL"))
        val enhanced = result.copy(framebufferFetch = true, bufferImport = true)
        assertNull(enhanced.issue)
        assertTrue(enhanced.description().contains("硬件缓冲导入通过"))
    }

    @Test fun failurePreservesStageAndDriverWithoutClaimingSuccess() {
        val result = GpuReport("Mali", "OpenGL ES 3.1", "创建上下文失败 EGL 0x3009")
        assertEquals(result.failure, result.issue)
        assertTrue(result.description().contains("Mali"))
        assertTrue(result.description().contains("0x3009"))
        assertFalse(result.description().contains("回读通过"))
        assertNotNull(GpuReport("", "").issue)
    }
}
