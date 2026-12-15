package com.hakios.vm

import android.net.DnsResolver
import android.net.Network
import android.os.CancellationSignal
import android.util.Log
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

internal class HostDns(private val network: () -> Network?) : AutoCloseable {
    private val loopback = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
    private val udp = DatagramSocket(InetSocketAddress(loopback, 0))
    val port = udp.localPort
    private val tcp = try {
        ServerSocket(port, 8, loopback)
    } catch (error: IOException) {
        udp.close()
        throw error
    }
    private val queries = Semaphore(32)
    private val connections = Semaphore(4)
    private val deadlines = ScheduledThreadPoolExecutor(1) { task ->
        Thread(task, "HakiOS-DNS-timeout").apply { isDaemon = true }
    }.apply { removeOnCancelPolicy = true }
    private val callbacks = Executor { task ->
        try {
            deadlines.execute(task)
        } catch (_: RejectedExecutionException) {
            task.run()
        }
    }
    private val workers = Executors.newFixedThreadPool(4) { task ->
        Thread(task, "HakiOS-DNS-TCP").apply { isDaemon = true }
    }

    init {
        Thread(::receiveDatagrams, "HakiOS-DNS-UDP").apply { isDaemon = true; start() }
        Thread(::acceptConnections, "HakiOS-DNS-accept").apply { isDaemon = true; start() }
    }

    private fun receiveDatagrams() {
        val packet = DatagramPacket(ByteArray(4096), 4096)
        while (!udp.isClosed) {
            try {
                packet.length = packet.data.size
                udp.receive(packet)
                val peer = packet.socketAddress
                resolve(packet.data.copyOf(packet.length)) { answer ->
                    try {
                        if (!udp.isClosed) udp.send(DatagramPacket(answer, answer.size, peer))
                    } catch (error: IOException) {
                        if (!udp.isClosed) Log.d("HakiOS", "Cannot reply to guest DNS datagram", error)
                    }
                }
            } catch (_: IOException) {
                break
            }
        }
    }

    private fun acceptConnections() {
        while (!tcp.isClosed) {
            val socket = try { tcp.accept() } catch (_: IOException) { break }
            if (!connections.tryAcquire()) {
                socket.close()
                continue
            }
            try {
                workers.execute {
                    try { socket.use(::receiveStream) } catch (_: IOException) {
                    } finally { connections.release() }
                }
            } catch (_: RejectedExecutionException) {
                socket.close()
                connections.release()
            }
        }
    }

    private fun receiveStream(socket: Socket) {
        socket.soTimeout = 8_000
        val input = DataInputStream(socket.getInputStream())
        val output = DataOutputStream(socket.getOutputStream())
        while (!tcp.isClosed) {
            val length = input.readUnsignedShort()
            if (length !in 12..4096) return
            val query = ByteArray(length).also(input::readFully)
            val pending = CompletableFuture<ByteArray>()
            resolve(query) { pending.complete(it) }
            val answer = try {
                pending.get(8, TimeUnit.SECONDS)
            } catch (_: java.util.concurrent.TimeoutException) {
                failure(query)
            } catch (_: InterruptedException) {
                return
            }
            output.writeShort(answer.size)
            output.write(answer)
            output.flush()
        }
    }

    private fun resolve(query: ByteArray, reply: (ByteArray) -> Unit) {
        if (query.size < 12) return
        if (query[2].toInt() and 0x80 != 0 || udp.isClosed) {
            reply(failure(query))
            return
        }
        if (!queries.tryAcquire()) {
            reply(failure(query))
            return
        }
        val completed = AtomicBoolean()
        val cancel = CancellationSignal()
        val deadline = try {
            deadlines.schedule({
                if (completed.compareAndSet(false, true)) {
                    queries.release()
                    cancel.cancel()
                    reply(failure(query))
                }
            }, 7, TimeUnit.SECONDS)
        } catch (_: RejectedExecutionException) {
            queries.release()
            reply(failure(query))
            return
        }
        fun complete(answer: ByteArray) {
            if (!completed.compareAndSet(false, true)) return
            deadline.cancel(false)
            queries.release()
            reply(answer)
        }
        try {
            DnsResolver.getInstance().rawQuery(network(), query, DnsResolver.FLAG_EMPTY, callbacks, cancel,
                object : DnsResolver.Callback<ByteArray> {
                    override fun onAnswer(answer: ByteArray, rcode: Int) {
                        if (answer.size in 12..65535) {
                            answer[0] = query[0]
                            answer[1] = query[1]
                            complete(answer)
                        } else {
                            complete(failure(query))
                        }
                    }

                    override fun onError(error: DnsResolver.DnsException) {
                        complete(failure(query))
                    }
                })
        } catch (_: RuntimeException) {
            complete(failure(query))
        }
    }

    private fun failure(query: ByteArray) = ByteArray(12).apply {
        this[0] = query[0]
        this[1] = query[1]
        this[2] = (0x80 or (query[2].toInt() and 0x79)).toByte()
        this[3] = 0x82.toByte()
    }

    override fun close() {
        udp.close()
        tcp.close()
        workers.shutdownNow()
        deadlines.shutdown()
    }
}
