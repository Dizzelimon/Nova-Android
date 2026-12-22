package com.example.nova

import java.io.DataInputStream
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import org.junit.Assert.*
import org.junit.Test

class SmartRelayTest {
    private val host = "video.example.org"
    private val target = SmartDial.Target.domain(host,443)
    private fun Socket.socks(): SmartDial.Target {
        val input = DataInputStream(getInputStream())
        val out = getOutputStream()
        assertEquals(0x0501,input.readUnsignedShort())
        assertEquals(0,input.readUnsignedByte())
        out.write(byteArrayOf(5,0))
        assertEquals(0x0501,input.readUnsignedShort())
        assertEquals(0,input.readUnsignedByte())
        val request = SmartDial.Target.read(input)
        out.write(byteArrayOf(5,0,0,1,0,0,0,0,0,0))
        return request
    }
    private fun Socket.auth(uri: URI, port: Int) {
        val output = getOutputStream()
        val input = DataInputStream(getInputStream())
        output.write(byteArrayOf(5,1,2))
        assertEquals(0x0502,input.readUnsignedShort())
        output.write(1)
        for (part in uri.userInfo.split(':')) { output.write(part.length); output.write(part.toByteArray()) }
        assertEquals(0x100,input.readUnsignedShort())
        output.write(SmartDial.Target.domain(host,port).packet())
        assertEquals(0x500,input.readUnsignedShort())
        assertEquals(0,input.readUnsignedByte())
        SmartDial.Target.read(input)
    }
    private fun exercise(scheme: String, reject: Boolean = false, tagged: Boolean = true) {
        ServerSocket(0,4,java.net.InetAddress.getByName("127.0.0.1")).use { vpn ->
            vpn.soTimeout = 4000
            val hop = SmartHop(scheme,"8.8.8.8",3128)
            val state = SmartSelection()
            state.publish(state.reset(),listOf(hop))
            val task = FutureTask {
                if (reject) vpn.accept().use { s ->
                    s.soTimeout = 3000
                    assertEquals(hop.host,s.socks().host())
                    // Disconnect before second handshake.
                }
                vpn.accept().use { s ->
                    s.soTimeout = 3000
                    val first = s.socks()
                    if (!tagged || reject) {
                        assertEquals(host,first.host())
                        assertEquals(443,first.port)
                    } else {
                        assertEquals(hop.host,first.host())
                        assertEquals(hop.port,first.port)
                        if (scheme == "http") {
                            val text = s.getInputStream().bufferedReader()
                            assertEquals("CONNECT $host:443 HTTP/1.1",text.readLine())
                            assertEquals("Host: $host:443",text.readLine())
                            assertEquals("",text.readLine())
                            s.getOutputStream().write("HTTP/1.1 200 OK\r\n\r\n".toByteArray())
                        } else {
                            val second = s.socks()
                            assertEquals(host,second.host())
                            assertEquals(443,second.port)
                        }
                    }
                    assertEquals(42,s.getInputStream().read())
                    s.getOutputStream().write(73)
                }
            }
            thread { task.run() }
            SmartRelay(SmartDial(vpn.localPort),state) {}.use { relay ->
                relay.start()
                val uri = URI(relay.url)
                Socket(uri.host,uri.port).use { client ->
                    client.soTimeout = 4500
                    client.auth(uri,if (tagged) SmartPackets.MARK else 443)
                    client.getOutputStream().write(42)
                    assertEquals(73,client.getInputStream().read())
                }
                task.get(5,TimeUnit.SECONDS)
                assertEquals(reject,state.snapshot().second.isEmpty())
            }
        }
    }
    @Test fun nestedSocks() = exercise("socks5")
    @Test fun nestedConnect() = exercise("http")
    @Test fun fallbackStillUsesVpn() = exercise("socks5",reject=true)
    @Test fun unselectedSkipsProxy() = exercise("socks5",tagged=false)
    @Test fun noAnonymousClients() {
        SmartRelay(SmartDial(1),SmartSelection()) {}.use { relay ->
            relay.start()
            Socket("127.0.0.1",URI(relay.url).port).use {
                it.soTimeout = 1000
                it.getOutputStream().write(byteArrayOf(5,1,0))
                assertEquals(0x05ff,DataInputStream(it.getInputStream()).readUnsignedShort())
            }
        }
    }
}
