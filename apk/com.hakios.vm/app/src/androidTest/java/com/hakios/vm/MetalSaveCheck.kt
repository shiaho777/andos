package com.hakios.vm

import android.os.SystemClock
import android.util.Log
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.zip.CRC32

internal class MetalSaveCheck {
    private val first = 4096L
    private val second = first + (2L shl 30)
    private val marker = second + 4096 + (2L shl 20)
    private val tail = second + 4096 + (32L shl 20)
    private val sentinel = 0x7162534435261708L
    private lateinit var disk: File
    private lateinit var digest: ByteArray
    private lateinit var saved: SavedApp
    private lateinit var interrupt: FutureTask<Unit>

    private fun RandomAccessFile.longAt(offset: Long): Long {
        seek(offset)
        return java.lang.Long.reverseBytes(readLong())
    }

    private fun RandomAccessFile.archive(): ByteArray {
        val sha = MessageDigest.getInstance("SHA-256")
        val bytes = ByteArray(256 * 1024)
        var left = longAt(first + 24) + 4096
        check(left in (33L shl 20)..(2L shl 30))
        seek(first)
        while (left > 0) {
            val length = minOf(left, bytes.size.toLong()).toInt()
            readFully(bytes, 0, length)
            sha.update(bytes, 0, length)
            left -= length
        }
        return sha.digest()
    }

    fun prepare(scratch: File, app: SavedApp) {
        check(scratch.name.startsWith("test-board-") && app.generation == 1L)
        saved = app
        disk = QemuState.path(scratch, app.image)
        RandomAccessFile(disk, "rw").use {
            check(it.longAt(QemuState.REPLY_OFFSET) == 1L && it.readUnsignedByte() == QemuState.SAVED)
            check(it.longAt(second) == 0L)
            digest = it.archive()
            val entry = ByteBuffer.allocate(48).order(ByteOrder.LITTLE_ENDIAN).putInt(1).array()
            val wrong = CRC32().apply { update(entry) }.value.toInt() xor 1
            val head = ByteBuffer.allocate(56).order(ByteOrder.LITTLE_ENDIAN)
                .put("RDWVAR\u0000\u0000".toByteArray()).putInt(1).putInt(1).putLong(2)
                .putLong(48).putLong(1).putLong(0).putInt(wrong)
            head.putInt(CRC32().apply { update(head.array()) }.value.toInt())
            it.seek(second)
            it.write(head.array())
            it.seek(second + 4096)
            it.write(entry)
            for (offset in listOf(marker, tail)) {
                it.seek(offset)
                it.writeLong(java.lang.Long.reverseBytes(sentinel))
            }
            it.fd.sync()
        }
        Log.i("HakiOSMetal", "Generation 1 intact SHA-256=${digest.hex()}, injected generation 2 with invalid payload CRC")
    }

    fun interruptWrite(vm: Process, metal: MetalVm) {
        interrupt = FutureTask {
            RandomAccessFile(disk, "r").use {
                val deadline = SystemClock.elapsedRealtime() + 180_000
                while (it.longAt(marker) == sentinel) {
                    check(vm.isAlive && metal.bridge.isAlive && SystemClock.elapsedRealtime() < deadline)
                    Thread.sleep(10)
                }
                check(it.longAt(second) == 0L && it.longAt(tail) == sentinel)
                check(it.longAt(QemuState.REQUEST_OFFSET) == 2L && it.longAt(QemuState.REPLY_OFFSET) == 1L)
                check(vm.isAlive && metal.host.isAlive && metal.bridge.isAlive)
                metal.bridge.destroy()
                check(metal.bridge.waitFor(3, TimeUnit.SECONDS))
                Log.i("HakiOSMetal", "Interrupted bridge during request 2, slot 1 header cleared, 2 MiB marker overwritten, 32 MiB marker intact")
            }
            Unit
        }
        Thread(interrupt, "save-interruption").start()
    }

    fun verify(loss: MetalSessionLost) {
        interrupt.get(5, TimeUnit.SECONDS)
        check("未收到确认" in loss.message.orEmpty())
        RandomAccessFile(disk, "r").use {
            check(it.longAt(second) == 0L && it.longAt(marker) != sentinel && it.longAt(tail) == sentinel)
            check(it.longAt(QemuState.REQUEST_OFFSET) == 2L && it.longAt(QemuState.REPLY_OFFSET) == 1L)
            check(it.archive().contentEquals(digest))
        }
        check(SavedApps.read(disk, saved.image) { false }.single { it.info.id == saved.info.id } == saved)
        Log.i("HakiOSMetal", "After interrupted save generation 1 SHA-256=${digest.hex()}, unchanged Luma registration")
    }

    fun finish(restored: SavedApp) {
        check(restored.generation == 2L && restored.container == saved.container)
        RandomAccessFile(disk, "r").use {
            check(it.archive().contentEquals(digest))
            check(it.longAt(second + 16) == 2L && it.longAt(tail) != sentinel)
        }
        Log.i("HakiOSMetal", "Torn slot replaced by verified generation 2, original slot still intact")
    }
}
