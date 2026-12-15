package com.hakios.vm

import java.io.DataInputStream
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.SecureRandom
import kotlin.concurrent.thread

internal data class IpaSelection(val id: String, val sha256: String)

internal class IpaTransfer private constructor(private val disk: File, private val input: FileInputStream,
                                              private val digest: ByteArray) : AutoCloseable {
    private val secret = ByteArray(32).also { SecureRandom().nextBytes(it) }
    private val server = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
    @Volatile private var peer: Socket? = null
    enum class Status { PENDING, RECEIVED, FAILED }
    @Volatile var status = Status.PENDING
        private set
    private var worker: Thread? = null

    private fun writeHeader(data: ByteArray) {
        RandomAccessFile(disk, "rw").use {
            it.seek(1536)
            it.write(data)
        }
    }

    private fun start() {
        val header = ByteBuffer.allocate(512)
            .put("HKIPA001".toByteArray()).putShort(server.localPort.toShort())
        header.position(16)
        header.putLong(input.channel.size()).put(secret).put(digest)
        writeHeader(header.array())
        worker = thread(name = "HakiOS-IPA", isDaemon = true) {
            try {
                while (!server.isClosed) {
                    server.accept().use { socket ->
                        peer = socket
                        if (server.isClosed) return@thread
                        socket.soTimeout = 2000
                        val reader = DataInputStream(socket.getInputStream())
                        val token = ByteArray(secret.size)
                        try {
                            reader.readFully(token)
                        } catch (_: IOException) {
                            return@use
                        }
                        if (!MessageDigest.isEqual(secret, token)) return@use
                        server.close()
                        socket.soTimeout = 300_000
                        input.copyTo(socket.getOutputStream(), 128 * 1024)
                        val reply = ByteArray(digest.size)
                        reader.readFully(reply)
                        status = if (MessageDigest.isEqual(digest, reply)) Status.RECEIVED else Status.FAILED
                    }
                    peer = null
                }
            } catch (_: IOException) {
                if (status == Status.PENDING) status = Status.FAILED
            } finally {
                server.close()
                input.close()
            }
        }
    }

    override fun close() {
        server.close()
        peer?.close()
        input.close()
        writeHeader(ByteArray(512))
        worker?.join(2000)
    }

    companion object {
        fun open(disk: File, source: File, expected: String, cancelled: () -> Boolean): IpaTransfer {
            val input = source.inputStream()
            try {
                val digest = hash(input, cancelled)
                check(digest.hex() == expected) { "所选 IPA 已变更，请重新选择。" }
                input.channel.position(0)
                val transfer = IpaTransfer(disk, input, digest)
                try {
                    transfer.start()
                    return transfer
                } catch (error: Throwable) {
                    transfer.close()
                    throw error
                }
            } catch (error: Throwable) {
                input.close()
                throw error
            }
        }

        fun hash(input: FileInputStream, cancelled: () -> Boolean): ByteArray {
            val digest = MessageDigest.getInstance("SHA-256")
            val buffer = ByteArray(256 * 1024)
            while (true) {
                if (cancelled() || Thread.currentThread().isInterrupted) throw java.io.InterruptedIOException()
                val length = input.read(buffer)
                if (length < 0) return digest.digest()
                digest.update(buffer, 0, length)
            }
        }
    }
}
