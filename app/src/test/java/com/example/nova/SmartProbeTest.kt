package com.example.nova

import java.io.DataInputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLSocket
import kotlin.concurrent.thread
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.junit.Assert.*
import org.junit.Test

class SmartProbeTest {
    private fun reply(host: String, response: String, body: ByteArray, check: (SmartProbe) -> Unit) {
        val cert = HeldCertificate.Builder().addSubjectAlternativeName(host).build()
        val tls = HandshakeCertificates.Builder().heldCertificate(cert).build()
        val trust = HandshakeCertificates.Builder().addTrustedCertificate(cert.certificate).build()
        val client = TunnelHealthProber.client().newBuilder()
            .sslSocketFactory(trust.sslSocketFactory(),trust.trustManager).build()
        ServerSocket(0,2,InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 4000
            val task = FutureTask {
                server.accept().use { socket ->
                    socket.soTimeout = 4000
                    val input = DataInputStream(socket.getInputStream())
                    val output = socket.getOutputStream()
                    assertEquals(0x501,input.readUnsignedShort())
                    assertEquals(0,input.readUnsignedByte())
                    output.write(byteArrayOf(5,0))
                    assertEquals(0x501,input.readUnsignedShort())
                    assertEquals(0,input.readUnsignedByte())
                    assertEquals(host,SmartDial.Target.read(input).host())
                    output.write(byteArrayOf(5,0,0,1,0,0,0,0,0,0))
                    (tls.sslSocketFactory().createSocket(socket,host,443,true) as SSLSocket).use { ssl ->
                        ssl.useClientMode = false
                        val reader = ssl.inputStream.bufferedReader()
                        while (!reader.readLine().isNullOrEmpty()) Unit
                        ssl.outputStream.write(("HTTP/1.1 $response\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n").toByteArray())
                        ssl.outputStream.write(body)
                        ssl.outputStream.flush()
                    }
                }
            }
            thread { task.run() }
            SmartProbe(SmartDial(server.localPort),client).use(check)
            task.get(5,TimeUnit.SECONDS)
        }
    }
    @Test fun feedInsideVpn() = reply("feed.example.org","200 OK","socks5://8.8.8.8:1080".toByteArray()) {
        assertEquals(1,it.feed("https://feed.example.org/list").size)
    }
    @Test fun rejectRedirect() = reply("feed.example.org","302 Found\r\nLocation: https://other.example.org",byteArrayOf()) {
        assertTrue(runCatching { it.feed("https://feed.example.org/") }.isFailure)
    }
    @Test fun validVideo() {
        val bytes = ByteArray(36864)
        "ftyp".toByteArray().copyInto(bytes,4)
        reply("media.w3.org","206 Partial Content\r\nContent-Type: video/mp4\r\nContent-Range: bytes 0-36863/100000",bytes) {
            assertNotNull(it.measure(null,true))
        }
    }
    @Test fun rejectHtml() = reply("media.w3.org","200 OK","<html/>".toByteArray()) {
        assertNull(it.measure(null,true))
    }
}
