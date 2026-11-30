package com.example.nova

import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import java.io.DataInputStream
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class ReaderHttpTest {
    private val server = MockWebServer()
    private val cert = HeldCertificate.Builder().addSubjectAlternativeName("localhost")
        .addSubjectAlternativeName("article.invalid").build()
    private val trust = HandshakeCertificates.Builder().addTrustedCertificate(cert.certificate).build()
    private fun client(port: Int?) = ReaderHttp.client(port).newBuilder()
        .sslSocketFactory(trust.sslSocketFactory(), trust.trustManager).callTimeout(5, TimeUnit.SECONDS).build()
    @Before fun start() {
        server.useHttps(HandshakeCertificates.Builder().heldCertificate(cert).build().sslSocketFactory(), false)
        server.start()
    }
    @After fun close() = server.shutdown()
    @Test fun feedProvidesPublishedCopyWithoutFetchingOriginal() {
        server.enqueue(MockResponse().setHeader("Content-Type", "application/rss+xml").setBody(
            """<rss><channel><title>Mirror</title><item><title>One</title><link>https://unreachable.invalid/</link>
            <description>Short</description><content:encoded><![CDATA[<p>Full report</p>]]></content:encoded></item>
            <item><description>Snippet</description></item></channel></rss>"""))
        val page = ReaderHttp.fetch(client(null), server.url("/")) {}
        assertEquals("Full report", page.links.first().copy)
        assertFalse(page.links.first().summary)
        assertEquals("Snippet", page.links.last().copy)
        assertTrue(page.links.last().summary)
        assertEquals(1, server.requestCount)
    }
    @Test fun doesNotLoadScriptsImagesOrDiscoveredFeeds() {
        server.enqueue(MockResponse().setBody("""<head><link rel="alternate" type="application/atom+xml" href="/feed"></head>
            <article><script>bad()</script><img src="/pixel"><p>Breaking</p></article>"""))
        val page = ReaderHttp.fetch(client(null), server.url("/")) {}
        assertEquals("Breaking", page.text)
        assertEquals(server.url("/feed"), page.links.single().url)
        assertEquals(1, server.requestCount)
    }
    @Test fun rejectsCredentialsAndCleartextRedirects() {
        assertNull(ReaderHttp.https("https://login:pw@site.example/"))
        server.enqueue(MockResponse().setResponseCode(302).setHeader("Location","http://localhost/start"))
        assertThrows(IOException::class.java) { ReaderHttp.fetch(client(null),server.url("/")) {} }
        assertEquals(1, server.requestCount)
    }
    @Test fun closedProxyNeverFallsBackToDirect() {
        server.enqueue(MockResponse().setBody("direct would work"))
        val port = ServerSocket(0,1,InetAddress.getByName("127.0.0.1")).use { it.localPort }
        assertThrows(IOException::class.java) { ReaderHttp.fetch(client(port),server.url("/")) {} }
        assertEquals(0, server.requestCount)
    }
    @Test fun atomWithRelativeOriginal() {
        val xml = """<feed><entry><title>News</title><link href="/post"/><summary>Local copy</summary></entry></feed>"""
        val page = ReaderHttp.parse("https://example.org/rss".toHttpUrl(),"application/atom+xml",null,xml.toByteArray())
        assertEquals("https://example.org/post",page.links.single().url.toString())
        assertEquals("Local copy",page.links.single().copy)
    }
    @Test fun sendsHostnameThroughSocksAndVerifiesTls() {
        server.enqueue(MockResponse().setHeader("Content-Type", "text/plain").setBody("via proxy"))
        val observed = CompletableFuture<String>()
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { listener ->
            listener.soTimeout = 5000
            thread(isDaemon = true) {
                try {
                    listener.accept().use { peer ->
                        peer.soTimeout = 5000
                        val input = DataInputStream(peer.getInputStream())
                        val output = peer.getOutputStream()
                        check(input.readUnsignedByte() == 5)
                        input.readFully(ByteArray(input.readUnsignedByte()))
                        output.write(byteArrayOf(5, 0))
                        check(ByteArray(4).also(input::readFully).contentEquals(byteArrayOf(5,1,0,3)))
                        val host = ByteArray(input.readUnsignedByte()).also(input::readFully).decodeToString()
                        check(input.readUnsignedShort() == server.port)
                        observed.complete(host)
                        Socket("127.0.0.1", server.port).use { upstream ->
                            upstream.soTimeout = 5000
                            output.write(byteArrayOf(5,0,0,1,127,0,0,1,0,0))
                            thread(isDaemon = true) {
                                runCatching { input.copyTo(upstream.getOutputStream()); upstream.shutdownOutput() }
                            }
                            upstream.getInputStream().copyTo(output)
                        }
                    }
                } catch (e: Exception) { observed.completeExceptionally(e) }
            }
            val http = client(listener.localPort)
            try {
                val url = server.url("/article").newBuilder().host("article.invalid").build()
                assertEquals("via proxy", ReaderHttp.fetch(http, url) {}.text)
                assertEquals("article.invalid", observed.get(5, TimeUnit.SECONDS))
            } finally { http.connectionPool.evictAll() }
        }
    }
}
