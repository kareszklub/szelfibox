package com.example.szelfiboxapp

import android.util.Log
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.thread

/**
 * Loopback-only TCP server (reached from the host through `adb forward`).
 * One client at a time; a newer connection replaces an older one.
 */
class CameraServer(
    private val port: Int,
    private val helloJson: () -> String,
    private val onTakePhoto: (requestId: Int) -> Unit,
    private val onClientChanged: (connected: Boolean) -> Unit,
) {
    @Volatile private var running = false
    @Volatile private var current: Session? = null
    private var serverSocket: ServerSocket? = null

    val hasClient: Boolean get() = current != null

    fun start() {
        if (running) return
        running = true
        thread(name = "cam-accept", isDaemon = true) { acceptLoop() }
    }

    fun stop() {
        running = false
        runCatching { serverSocket?.close() }
        current?.close()
    }

    fun sendPreview(jpeg: ByteArray, seq: Int) {
        current?.outbox?.putPreview(Proto.frame(Proto.PREVIEW, Proto.u32(seq), jpeg))
    }

    fun sendPhoto(requestId: Int, width: Int, height: Int, jpeg: ByteArray) {
        current?.outbox?.putControl(
            Proto.frame(Proto.PHOTO, Proto.u32(requestId), Proto.u32(width), Proto.u32(height), jpeg)
        )
    }

    fun sendError(requestId: Int, message: String) {
        current?.outbox?.putControl(
            Proto.frame(Proto.ERROR, Proto.u32(requestId), message.toByteArray(Charsets.UTF_8))
        )
    }

    private fun acceptLoop() {
        val ss = try {
            ServerSocket().apply {
                reuseAddress = true
                bind(InetSocketAddress(InetAddress.getLoopbackAddress(), port))
            }
        } catch (e: IOException) {
            Log.e(TAG, "cannot bind port $port", e)
            running = false
            return
        }
        serverSocket = ss
        try {
            while (running) {
                val socket = ss.accept()
                socket.tcpNoDelay = true
                val session = Session(socket)
                val old = current
                current = session
                old?.close()
                onClientChanged(true)
                thread(name = "cam-session", isDaemon = true) { session.run() }
            }
        } catch (e: IOException) {
            if (running) Log.e(TAG, "accept failed", e)
        } finally {
            runCatching { ss.close() }
        }
    }

    private inner class Session(private val socket: Socket) {
        val outbox = Outbox()
        private val closed = AtomicBoolean(false)

        fun close() {
            if (!closed.compareAndSet(false, true)) return
            runCatching { socket.close() }
            outbox.close()
            if (current === this) {
                current = null
                onClientChanged(false)
            }
        }

        fun run() {
            val input = DataInputStream(BufferedInputStream(socket.getInputStream(), 8192))
            val output = BufferedOutputStream(socket.getOutputStream(), 64 * 1024)

            thread(name = "cam-writer", isDaemon = true) {
                try {
                    while (true) {
                        val f = outbox.take() ?: break
                        output.write(f)
                        output.flush()
                    }
                } catch (_: IOException) {
                } finally {
                    close()
                }
            }

            outbox.putControl(Proto.frame(Proto.HELLO, helloJson().toByteArray(Charsets.UTF_8)))

            try {
                while (true) {
                    val len = input.readInt()
                    if (len < 1 || len > Proto.MAX_INBOUND) break // protocol violation
                    val body = ByteArray(len)
                    input.readFully(body)
                    if (body[0] == Proto.TAKE_PHOTO && len >= 5) {
                        onTakePhoto(ByteBuffer.wrap(body, 1, 4).int)
                    }
                }
            } catch (_: IOException) {
            } finally {
                close()
            }
        }
    }

    /** Control messages (photos, errors) are always sent first; only the newest preview frame is kept. */
    private class Outbox {
        private val lock = ReentrantLock()
        private val cond = lock.newCondition()
        private val control = ArrayDeque<ByteArray>()
        private var preview: ByteArray? = null
        private var closed = false

        fun putControl(f: ByteArray) {
            lock.lock()
            try { control.addLast(f); cond.signalAll() } finally { lock.unlock() }
        }

        fun putPreview(f: ByteArray) {
            lock.lock()
            try { preview = f; cond.signalAll() } finally { lock.unlock() }
        }

        fun close() {
            lock.lock()
            try { closed = true; cond.signalAll() } finally { lock.unlock() }
        }

        fun take(): ByteArray? {
            lock.lock()
            try {
                while (true) {
                    if (closed) return null
                    control.removeFirstOrNull()?.let { return it }
                    val p = preview
                    if (p != null) { preview = null; return p }
                    cond.await()
                }
            } finally {
                lock.unlock()
            }
        }
    }

    private companion object { const val TAG = "CameraServer" }
}