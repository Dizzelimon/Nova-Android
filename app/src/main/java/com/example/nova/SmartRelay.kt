package com.example.nova

import java.io.Closeable
import java.io.DataInputStream
import java.io.IOException
import java.net.InetAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.Socket
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** One authenticated local SOCKS listener per TUN, never exported via Nova sharing. */
internal class SmartRelay(
    private val dial: SmartDial,
    private val routes: SmartSelection,
    private val onFallback: () -> Unit,
) : Closeable {
    private val token = UUID.randomUUID().toString()
    private val sockets = ConcurrentHashMap.newKeySet<Socket>()
    private val limit = Semaphore(96)
    private val timers = ScheduledThreadPoolExecutor(1) { r ->
        Thread(r,"NovaSmartDeadline").apply { isDaemon = true }
    }.apply { removeOnCancelPolicy = true }
    private val server = ServerSocket(0,32,InetAddress.getByName("127.0.0.1"))
    val url get() = "socks5://nova:$token@127.0.0.1:${server.localPort}"

    fun start() = thread(name = "NovaSmartAccept", isDaemon = true) {
        while (!server.isClosed) {
            val client = try { server.accept() } catch (_: IOException) { break }
            if (!limit.tryAcquire()) { client.close(); continue }
            sockets.add(client)
            thread(name = "NovaSmartConnect", isDaemon = true) {
                try {
                    if (!server.isClosed) serve(client)
                } catch (_: Exception) {
                    // No destination, credentials or application bytes in the journal.
                } finally {
                    drop(client)
                    limit.release()
                }
            }
        }
    }

    private fun drop(socket: Socket) {
        sockets.remove(socket)
        runCatching { socket.close() }
    }

    private fun serve(client: Socket) {
        client.soTimeout = 4000
        client.tcpNoDelay = true
        val input = DataInputStream(client.getInputStream())
        val output = client.getOutputStream()
        fun field() = ByteArray(input.readUnsignedByte()).also { input.readFully(it) }
        if (input.readUnsignedByte() != 5 || 2.toByte() !in field()) {
            output.write(byteArrayOf(5,-1))
            return
        }
        output.write(byteArrayOf(5,2))
        if (input.readUnsignedByte() != 1 || !field().contentEquals("nova".toByteArray()) ||
            !field().contentEquals(token.toByteArray())) {
            output.write(byteArrayOf(1,1))
            return
        }
        output.write(byteArrayOf(1,0))
        if (input.readUnsignedByte() != 5) return
        val command = input.readUnsignedByte()
        if (command !in listOf(1,3) || input.readUnsignedByte() != 0) return
        val requested = SmartDial.Target.read(input)
        val selected = command == 1 && requested.port == SmartPackets.MARK
        val target = if (selected) SmartDial.Target(requested.address,443) else requested
        val (epoch, choices) = routes.snapshot()
        val attempts = if (selected) choices.take(2) else emptyList()
        for (hop in attempts + listOf(null)) {
            if (server.isClosed || routes.snapshot().first != epoch && hop != null) {
                if (server.isClosed) return
                continue
            }
            val remote = Socket(Proxy.NO_PROXY)
            sockets.add(remote)
            try {
                if (server.isClosed) return
                val timeout = timers.schedule({ drop(remote) }, if (hop == null) 23L else 9L,TimeUnit.SECONDS)
                val bound = try { dial.open(remote,hop,target,command) } catch (_: IOException) {
                    if (hop != null && !server.isClosed) {
                        routes.reject(epoch,hop)
                        onFallback()
                    }
                    continue
                } finally { timeout.cancel(false) }
                if (remote.isClosed) continue
                // After success no request body may ever be replayed via another route.
                output.write(bound.packet(0))
                client.soTimeout = 0
                val upload = thread(name = "NovaSmartUpload", isDaemon = true) {
                    try {
                        input.copyTo(remote.getOutputStream(),16384)
                        remote.shutdownOutput()
                    } catch (_: IOException) { drop(remote) }
                }
                try {
                    remote.getInputStream().copyTo(output,16384)
                    client.shutdownOutput()
                    upload.join(1000)
                } finally { drop(client) }
                return
            } finally { drop(remote) }
        }
        output.write(byteArrayOf(5,1,0,1,0,0,0,0,0,0))
    }

    override fun close() {
        runCatching { server.close() }
        timers.shutdownNow()
        for (socket in sockets) drop(socket)
    }
}
