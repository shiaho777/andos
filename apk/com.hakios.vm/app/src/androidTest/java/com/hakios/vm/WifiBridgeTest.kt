package com.hakios.vm

import android.app.Instrumentation
import android.content.Intent
import android.os.SystemClock
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel

internal fun Instrumentation.verifyAndroidWifiBridge(relay: Boolean) {
    val ctx = targetContext
    val directory = File(ctx.cacheDir, "wifi-bridge-test").apply { mkdirs() }
    val done = File(directory, "done")
    val path = File(directory, "channel")
    done.delete()
    val activity = startActivitySync(Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    try {
        RandomAccessFile(path, "rw").use { file ->
            file.setLength(0)
            file.setLength(4096)
            val ring = file.channel.map(FileChannel.MapMode.READ_WRITE, 0, 4096).order(ByteOrder.nativeOrder())
            val frame = SharedScanout(ByteBuffer.allocateDirect(16), 1, 1, 12, ring, File(directory, "unused"))
            WifiRoute(ctx, directory).use { route ->
                route.attach(frame)
                check(ring.getInt(0xf00) ushr 8 == 0x484b57)
                ring.putInt(0xf04, 2)
                check(!frame.takeWifiRequest() && ring.getInt(0xf04) == 0)
                if (!relay) ring.putInt(0xf04, 1)
                var handled = 0
                val until = SystemClock.elapsedRealtime() + 180_000
                while (!done.exists() && SystemClock.elapsedRealtime() < until) {
                    if (frame.takeWifiRequest()) {
                        check(!frame.takeWifiRequest())
                        runOnMainSync { check(openAndroidWifiSettings(activity)) }
                        handled++
                        if (!relay) break
                    }
                    SystemClock.sleep(50)
                }
                check((!relay || done.exists()) && handled == 1) { "Expected one Wi-Fi panel request, received $handled" }
            }
        }
    } finally {
        runOnMainSync { activity.finish() }
        directory.deleteRecursively()
    }
}
