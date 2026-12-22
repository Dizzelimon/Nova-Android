package com.example.nova

import org.junit.Assert.*
import org.junit.Test

class SmartRoutesTest {
    private val a = SmartHop("socks5", "8.8.8.8", 1080)
    private val b = SmartHop("http", "1.1.1.1", 3128)
    @Test fun strictImport() {
        assertEquals(listOf(a,b), SmartRoutes.parse("# sample\n${a.uri()}\r\n${b.uri()}\n${a.uri()}"))
        assertFalse(a.toString().contains(a.host))
        for (invalid in listOf("socks5://127.0.0.1:20","http://169.254.169.254:80","http://10.1.2.3:90",
            "http://192.168.1.2:90","http://100.64.0.1:90","http://1.2.3.4:0","http://1.2.3.4:65536",
            "http://user:pass@1.2.3.4:80","http://[::1]:80","http://1.2.3.4:80/path","http://0177.0.0.1:80",
            "http://2130706433:80","socks4://1.2.3.4:10","#".repeat(16385),
            (1..7).joinToString("\n") { "http://8.8.8.8:$it" })) {
            assertTrue(runCatching { SmartRoutes.parse(invalid) }.isFailure)
        }
    }
    @Test fun rejectUntrustedUrlForms() {
        SmartRoutes.httpsUrl("https://example.org/list?key=abc")
        for (url in listOf("https://localhost/a", "http://example.org", "https://127.0.0.1",
            "https://a@b.org", "https://example.org:9000", "https://example.org/#abc")) {
            assertTrue(runCatching { SmartRoutes.httpsUrl(url) }.isFailure)
        }
    }
    @Test fun onlySwitchForRealImprovement() {
        assertEquals(emptyList<SmartHop>(), SmartRoutes.rank(100, mapOf(a to 86L, b to 120L)))
        assertEquals(listOf(b,a), SmartRoutes.rank(100, mapOf(a to 85L, b to 60L)))
        assertEquals(listOf(a), SmartRoutes.rank(null, mapOf(a to 500L, b to 0L)))
    }
    @Test fun dropStaleResultsAndFallBackInOrder() {
        val routes = SmartSelection()
        val past = routes.reset()
        val now = routes.reset()
        assertFalse(routes.publish(past, listOf(b)))
        assertTrue(routes.publish(now, listOf(a,b)))
        val (epoch,_) = routes.snapshot()
        routes.reject(past,a)
        assertEquals(listOf(a,b), routes.snapshot().second)
        routes.reject(epoch,a)
        assertEquals(listOf(b), routes.snapshot().second)
        routes.reject(epoch,b)
        assertTrue(routes.snapshot().second.isEmpty())
    }
}
