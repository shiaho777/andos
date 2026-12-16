package com.hakios.vm

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.TimeUnit

internal class MetalBridgeControl(
    private val input: InputStream,
    private val output: OutputStream,
    private val failure: () -> String?
) {
    private enum class State { STARTING, LEGACY, RUNNING, PAUSED }
    private var state = State.STARTING
    private var pending = false
    private var due = 0L
    private var stalledSince: Long? = null
    private var lastReply = 0L
    var hostPid: Int? = null
        private set
    var bridgePid: Int? = null
        private set

    private fun receive(deadline: Long): Char {
        while (input.available() == 0) {
            failure()?.let { throw MetalDisconnected(it) }
            if (System.nanoTime() - deadline >= 0) throw MetalDisconnected("等待 Metal 通信进程确认超时。")
            Thread.sleep(5)
        }
        val value = input.read()
        if (value < 0) throw MetalDisconnected("Metal 控制通道已关闭。")
        return value.toChar()
    }

    fun connect(): MetalMemory {
        check(state == State.STARTING)
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        val message = buildString {
            while (true) {
                val byte = receive(deadline)
                if (byte == '\n') break
                check(length < 192 && byte in ' '..'~') { "Metal 启动消息无效。" }
                append(byte)
            }
        }
        check(message.startsWith("reims vm ready ")) { "Metal 通信进程未就绪。" }
        val base = message.substringBefore(" watch=")
        val memory = MetalMemory.parse(base.removeSuffix(" pause=1"))
        val pause = base.endsWith(" pause=1")
        if (base != message) {
            val pids = message.substringAfter(" watch=").split(',').map { it.toInt() }
            require(pause && pids.size == 2 && pids.all { it > 1 } && pids[0] != pids[1])
            hostPid = pids[0]
            bridgePid = pids[1]
        }
        state = if (pause) State.RUNNING else State.LEGACY
        due = System.nanoTime()
        return memory
    }

    private fun send(command: Char) {
        output.write(command.code)
        output.flush()
    }

    private inline fun exchange(action: () -> Unit) {
        try {
            action()
        } catch (error: IOException) {
            throw MetalDisconnected(failure() ?: "Metal 控制通道读写失败。").apply { initCause(error) }
        }
    }

    private fun confirmProbe(reply: Char, now: Long) {
        when (reply) {
            'H' -> stalledSince = null
            'B' -> {
                val start = stalledSince
                if (start == null || now - lastReply > TimeUnit.SECONDS.toNanos(10)) {
                    stalledSince = now
                } else if (now - start >= TimeUnit.MINUTES.toNanos(2)) {
                    throw MetalDisconnected("Vulkan 队列至少 120 秒未完成下一批已提交的任务。")
                }
            }
            else -> throw MetalDisconnected("Metal 通信进程的健康检查应答无效。")
        }
        lastReply = now
        pending = false
        due = now + TimeUnit.SECONDS.toNanos(5)
    }

    fun poll(now: Long = System.nanoTime()) {
        if (bridgePid == null || state != State.RUNNING) return
        exchange {
            if (pending) {
                if (input.available() > 0) confirmProbe(input.read().toChar(), now)
                else if (now - due >= 0) throw MetalDisconnected(failure() ?: "Metal 通信进程或 Vulkan 宿主长时间无响应。")
            } else if (now - due >= 0) {
                send('H')
                pending = true
                due = now + TimeUnit.SECONDS.toNanos(35)
            }
        }
    }

    fun setPaused(paused: Boolean) {
        check(state != State.STARTING)
        if (state == State.LEGACY) return
        val target = if (paused) State.PAUSED else State.RUNNING
        if (state == target) return
        val command = if (paused) 'P' else 'R'
        exchange {
            send(command)
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(if (paused) 30 else 5)
            if (pending) confirmProbe(receive(deadline), System.nanoTime())
            if (receive(deadline) != command) throw MetalDisconnected("Metal 通信进程的暂停状态不匹配。")
            stalledSince = null
            state = target
            due = System.nanoTime()
        }
    }
}
