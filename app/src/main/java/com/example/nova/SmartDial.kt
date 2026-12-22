package com.example.nova

import java.io.DataInputStream
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.net.SocketAddress
import javax.net.SocketFactory

/** Nested CONNECTs. The only physical connect here is to Nova on loopback. */
internal class SmartDial(private val vpnPort: Int) {
    private val vpn = InetSocketAddress("127.0.0.1", vpnPort)

    internal class Target(val address: ByteArray, val port: Int) {
        fun packet(command: Int = 1) = byteArrayOf(5,command.toByte(),0) + address +
            byteArrayOf((port ushr 8).toByte(), port.toByte())

        fun host(): String = when (address.first().toInt()) {
            1 -> InetAddress.getByAddress(address.copyOfRange(1,5)).hostAddress!!
            4 -> "[" + InetAddress.getByAddress(address.copyOfRange(1,17)).hostAddress + "]"
            else -> String(address,2,address.size-2,Charsets.US_ASCII).also {
                if (!it.matches(Regex("[a-zA-Z0-9._-]{1,253}"))) throw IOException("Invalid host")
            }
        }

        companion object {
            fun domain(name: String, port: Int): Target {
                val bytes = name.toByteArray(Charsets.US_ASCII)
                require(bytes.size in 1..255)
                return Target(byteArrayOf(3,bytes.size.toByte()) + bytes,port)
            }
            fun read(input: DataInputStream): Target {
                val type = input.readUnsignedByte()
                val size = when(type) {
                    1 -> 4
                    4 -> 16
                    3 -> input.readUnsignedByte()
                    else -> throw IOException("Invalid SOCKS address")
                }
                val header = if (type == 3) byteArrayOf(3,size.toByte()) else byteArrayOf(type.toByte())
                return Target(header + ByteArray(size).also { input.readFully(it) }, input.readUnsignedShort())
            }
        }
    }

    private fun socks(socket: Socket, target: Target, command: Int = 1): Target {
        val input = DataInputStream(socket.getInputStream())
        val output = socket.getOutputStream()
        output.write(byteArrayOf(5,1,0))
        if (input.readUnsignedShort() != 0x0500) throw IOException("SOCKS negotiation failed")
        output.write(target.packet(command))
        if (input.readUnsignedShort() != 0x0500 || input.readUnsignedByte() != 0)
            throw IOException("SOCKS request failed")
        return Target.read(input)
    }

    private fun http(socket: Socket, target: Target) {
        val authority = "${target.host()}:${target.port}"
        socket.getOutputStream().write(
            "CONNECT $authority HTTP/1.1\r\nHost: $authority\r\n\r\n".toByteArray(Charsets.US_ASCII))
        val input = DataInputStream(socket.getInputStream())
        val headers = StringBuilder()
        // Don't read ahead into application bytes.
        repeat(8192) {
            headers.append(input.readUnsignedByte().toChar())
            if (headers.endsWith("\r\n\r\n")) {
                val status = headers.toString().substringBefore("\r\n")
                if (!status.matches(Regex("HTTP/1[.][01] 200( .*|)"))) throw IOException("CONNECT refused")
                return
            }
        }
        throw IOException("Oversized CONNECT response")
    }

    private fun negotiate(socket: Socket, hop: SmartHop?, target: Target, command: Int): Target {
        if (hop == null) return socks(socket,target,command)
        require(command == 1 && target.port == 443)
        val ip = hop.host.split('.').map { it.toInt().toByte() }.toByteArray()
        socks(socket, Target(byteArrayOf(1) + ip,hop.port))
        when (hop.scheme) {
            "socks5" -> socks(socket,target)
            "http" -> http(socket,target)
            else -> throw IOException("Unknown proxy")
        }
        return Target(byteArrayOf(1,0,0,0,0),0)
    }

    fun open(socket: Socket, hop: SmartHop?, target: Target, command: Int): Target {
        socket.connect(vpn,2000)
        socket.soTimeout = if (hop == null) 22000 else 8000
        socket.tcpNoDelay = true
        return negotiate(socket,hop,target,command).also { socket.soTimeout = 0 }
    }

    // OkHttp still handles TLS, hostname verification, deadlines and cancellation.
    // The address fed to Socket.connect is a placeholder, never a resolved external IP.
    fun factory(host: String, hop: SmartHop?): SocketFactory = object : SocketFactory() {
        override fun createSocket(): Socket = object : Socket(Proxy.NO_PROXY) {
            override fun connect(endpoint: SocketAddress, timeout: Int) {
                if ((endpoint as? InetSocketAddress)?.port != 443) throw IOException("HTTPS only")
                super.connect(vpn,2000)
                soTimeout = 15000
                negotiate(this,hop,Target.domain(host,443),1)
            }
        }
        override fun createSocket(h: String, p: Int): Socket = throw IOException()
        override fun createSocket(h: String, p: Int, l: InetAddress, q: Int): Socket = throw IOException()
        override fun createSocket(h: InetAddress, p: Int): Socket = throw IOException()
        override fun createSocket(h: InetAddress, p: Int, l: InetAddress, q: Int): Socket = throw IOException()
    }
}
