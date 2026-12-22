package com.example.nova

import okhttp3.Protocol
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import okio.Buffer
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import java.net.Proxy
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

class TunnelHealthProberTest {
    private val server = MockWebServer()
    private val payload = ByteArray(36 * 1024) { (it % 251).toByte() }
    private val digest = MessageDigest.getInstance("SHA-256").digest(payload).joinToString("") { "%02x".format(it) }
    private val certificate = HeldCertificate.Builder().addSubjectAlternativeName("localhost").build()
    private val trust = HandshakeCertificates.Builder().addTrustedCertificate(certificate.certificate).build()
    // MockWebServer listens on one loopback address. Cancelling the LTE call
    // can make OkHttp prefer the other family for the next call to localhost.
    private val loopback = java.net.InetAddress.getByName("127.0.0.1")
    private val client = TunnelHealthProber.client().newBuilder().proxy(Proxy.NO_PROXY)
        .dns(object : okhttp3.Dns {
            override fun lookup(hostname: String) = listOf(loopback)
        })
        .sslSocketFactory(trust.sslSocketFactory(), trust.trustManager).build()

    @Before fun start() {
        val keys = HandshakeCertificates.Builder().heldCertificate(certificate).build()
        server.useHttps(keys.sslSocketFactory(), false)
        server.protocols = listOf(Protocol.HTTP_1_1)
        server.start(loopback, 0)
    }
    @After fun stop() = server.shutdown()

    private fun probe(timeout: Long = 5000) = TunnelHealthProber(listOf(server.url("/test").toString()), digest, timeout)
    private fun response() = MockResponse().setBody(Buffer().write(payload))

    @Test fun progressBelongsToCurrentFlightAndOnlyFinalDigestIsSuccess() {
        val counts = java.util.concurrent.CopyOnWriteArrayList<Int>()
        val probe = TunnelHealthProber(listOf(server.url("/progress").toString()),digest,5000) { counts.add(it) }
        server.enqueue(response().throttleBody(12288, 550, TimeUnit.MILLISECONDS))
        val flight = probe.request("route",client)
        assertSame(flight,probe.request("route",client))
        assertEquals(TunnelHealthProber.Status.HEALTHY, flight.await().status)
        assertEquals(0, counts.first())
        assertTrue(counts.size > 1)
        assertTrue(counts.zipWithNext().all { (a,b) -> b > a && b < payload.size })
        probe.invalidate()
        server.enqueue(response().setResponseCode(503))
        assertEquals(TunnelHealthProber.Status.BAD_RESPONSE,probe.request("next",client).await().status)
        assertEquals(0,counts.last())
    }

    @Test fun completeRangeAndSharedMeasurement() {
        server.enqueue(response().setResponseCode(206).setHeader("Content-Range", "bytes 0-36863/98304"))
        val probe = probe()
        val flight = probe.request("route", client)
        assertSame(flight, probe.request("route", client))
        val result = flight.await()
        assertEquals(TunnelHealthProber.Status.HEALTHY, result.status)
        assertEquals(36864, result.bytes)
        assertNotNull(result.firstByteMs)
        assertSame(flight, probe.request("route", client))
        val request = server.takeRequest()
        assertEquals("bytes=0-36863", request.getHeader("Range"))
        assertEquals("identity", request.getHeader("Accept-Encoding"))
    }

    @Test fun stopsAtSixteenKiBAfterTls() {
        server.enqueue(response().throttleBody(16384, 4, TimeUnit.SECONDS))
        val result = probe(1700).request("route", client).await()
        assertEquals(TunnelHealthProber.Status.TSPU_FREEZE_DETECTED, result.status)
        assertEquals(TunnelHealthProber.Phase.BODY, result.phase)
        assertEquals(200, result.responseCode)
        assertEquals(16384, result.bytes)
        assertTrue(result.durationMs < 2500)
    }

    @Test fun dnsAllowsVerifiedPayloadThatNeedsMoreThanFiveSeconds() {
        server.enqueue(response().throttleBody(8192, 1350, TimeUnit.MILLISECONDS))
        val result = probe().request("slow-dns", client, slowDns = true).await()
        assertEquals(TunnelHealthProber.Status.HEALTHY, result.status)
        assertEquals(TunnelHealthProber.SIZE, result.bytes)
        assertTrue(result.durationMs >= 5000)
    }

    @Test fun dnsAllowsSilenceLongerThanDefaultTenSecondSocketTimeout() {
        val configured = java.util.concurrent.atomic.AtomicReference<List<Int>>()
        val traced = client.newBuilder().addInterceptor { chain ->
            configured.set(listOf(chain.connectTimeoutMillis(), chain.readTimeoutMillis(), chain.writeTimeoutMillis()))
            chain.proceed(chain.request())
        }.build()
        server.enqueue(response().setHeadersDelay(10_600, TimeUnit.MILLISECONDS))
        val result = probe().request("delayed", traced, slowDns = true).await()
        assertEquals(List(3) { TunnelHealthProber.DNS_TIMEOUT_MS.toInt() }, configured.get())
        assertEquals(TunnelHealthProber.Status.HEALTHY, result.status)
        assertEquals(36_864, result.bytes)
        assertTrue(result.durationMs >= 10_000 && result.durationMs < TunnelHealthProber.DNS_TIMEOUT_MS)
    }

    @Test fun continuousSlowTransferIsReportedSeparately() {
        server.enqueue(response().throttleBody(2048, 180, TimeUnit.MILLISECONDS))
        val result = probe(1500).request("route", client).await()
        assertEquals(TunnelHealthProber.Status.SLOW, result.status)
        assertTrue(result.bytes in 1 until payload.size)
    }

    @Test fun stalledTlsIsNotADataFreeze() {
        // The TCP accept queue completes connect(), but no peer consumes the ClientHello.
        java.net.ServerSocket(0, 1, loopback).use { tcp ->
            val url = "https://localhost:${tcp.localPort}/"
            val flight = TunnelHealthProber(listOf(url), digest, 700).request("route", client)
            assertEquals(TunnelHealthProber.Status.TIMEOUT, flight.await().status)
        }
    }

    @Test fun handshakeWithoutHttpResponseIsMeasuredSeparatelyFromHandshakeTimeout() {
        server.enqueue(response().setHeadersDelay(3, TimeUnit.SECONDS))
        val result = probe(1400).request("route", client).await()
        assertEquals(TunnelHealthProber.Status.TSPU_FREEZE_DETECTED, result.status)
        assertEquals(0, result.bytes)
    }

    @Test fun deadlineRunsWithoutBlockingTheWatchdog() {
        java.net.ServerSocket(0, 1, loopback).use { tcp ->
            val url = "https://localhost:${tcp.localPort}/"
            val prober = TunnelHealthProber(listOf(url), digest, 300)
            val flight = prober.request("lte", client)
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            while (flight.result == null && System.nanoTime() < deadline) Thread.sleep(10)
            assertEquals(TunnelHealthProber.Status.TIMEOUT, flight.poll()?.status)
            assertTrue(flight.observed)
        }
    }

    @Test fun mirrorCanIgnoreRangeButCannotChangeTheVerifiedPrefix() {
        server.enqueue(MockResponse().setBody(Buffer().write(payload).writeUtf8("extra")))
        val result = probe().request("route", client).await()
        assertEquals(TunnelHealthProber.Status.HEALTHY, result.status)
        assertEquals(36864, result.bytes)
    }

    @Test fun failedControlHostChangesOnNextRoute() {
        val prober = TunnelHealthProber(listOf(server.url("/first").toString(), server.url("/second").toString()), digest)
        server.enqueue(MockResponse().setResponseCode(503))
        server.enqueue(response())
        assertEquals(TunnelHealthProber.Status.BAD_RESPONSE, prober.request("first", client).await().status)
        prober.invalidate()
        assertEquals(TunnelHealthProber.Status.HEALTHY, prober.request("second", client).await().status)
        assertEquals("/first", server.takeRequest().path)
        assertEquals("/second", server.takeRequest().path)
    }

    @Test fun rejectsRedirectShortBodyWrongRangeAndWrongHash() {
        val cases = listOf(
            MockResponse().setResponseCode(302).setHeader("Location", "/ok"),
            MockResponse().setResponseCode(503),
            MockResponse().setBody("short"),
            response().setResponseCode(206).setHeader("Content-Range", "bytes 1-36864/98304"),
            MockResponse().setBody(Buffer().write(ByteArray(payload.size))),
        )
        for (bad in cases) {
            server.enqueue(bad)
            assertEquals(TunnelHealthProber.Status.BAD_RESPONSE, probe().request("route", client).await().status)
        }
        assertEquals(cases.size, server.requestCount)
    }

    @Test fun oldRouteCannotReturnSuccessAfterInvalidation() {
        server.enqueue(response().setBodyDelay(1, TimeUnit.SECONDS))
        server.enqueue(response())
        val probe = probe()
        val old = probe.request("lte", client)
        assertNotNull(server.takeRequest(2, TimeUnit.SECONDS))
        probe.invalidate()
        assertEquals(TunnelHealthProber.Status.CANCELLED, old.await().status)
        assertEquals(TunnelHealthProber.Status.HEALTHY, probe.request("wifi", client.newBuilder().connectionPool(okhttp3.ConnectionPool(0, 1, TimeUnit.SECONDS)).build()).await().status)
    }
}
