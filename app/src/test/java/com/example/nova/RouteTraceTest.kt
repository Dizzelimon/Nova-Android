package com.example.nova

import com.example.nova.RouteTrace.Code
import com.example.nova.RouteTrace.Link
import com.example.nova.RouteTrace.Stage
import com.example.nova.WhitelistDetector.Mode
import com.example.nova.WhitelistDetector.Outcome
import com.example.nova.WhitelistDetector.Reading
import com.example.nova.WhitelistDetector.Survey
import com.example.nova.WhitelistDetector.Target
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class RouteTraceTest {
    private val now = 1_798_000_000_000L
    private val ru = listOf("gosuslugi.ru", "ya.ru", "vk.com").map { Reading(Target(it,true), Outcome.TLS_OK) }
    private val abroad = listOf("www.cloudflare.com", "api2.sec-tunnel.com", "www.gstatic.com")
        .map { Reading(Target(it,false), Outcome.REFUSED) }
    private fun classify(rows: List<Reading>) = WhitelistDetector.classify(rows).mode

    @Test fun beelineThreeRefusalsWithDomesticQuorum() {
        assertEquals(Mode.WHITELIST, classify(ru + abroad))
        assertEquals(Mode.WHITELIST, classify(ru.take(2) + abroad))
        assertEquals(Mode.INCONCLUSIVE, classify(ru.take(1) + abroad))
        assertEquals(Mode.INCONCLUSIVE, classify(ru + abroad.take(2)))
        assertEquals(Mode.INCONCLUSIVE, classify(ru + List(3) { abroad.first() }))
        assertEquals(Mode.INCONCLUSIVE, classify(List(3) { ru.first() } + abroad))
    }

    @Test fun noFalsePositiveFromCertificatesDnsOrSuccessfulForeignTls() {
        for (error in listOf(Outcome.DNS_ERROR, Outcome.TLS_ERROR, Outcome.TLS_OK, Outcome.UNAVAILABLE)) {
            assertEquals(Mode.INCONCLUSIVE, classify(ru + abroad.take(2) + abroad.last().copy(outcome = error)))
        }
    }

    @Test fun retryOnceWithoutPoolingEvidence() {
        var calls = 0
        var retries = 0
        val second = Survey(Mode.NORMAL)
        val result = confirmSurvey({ if (++calls == 1) Survey(Mode.INCONCLUSIVE, ru) else second }, { retries++ })
        assertSame(second, result)
        assertEquals(1, retries)
        assertEquals(2, calls)
        calls = 0
        confirmSurvey({ calls++; Survey(Mode.INCONCLUSIVE) }, {})
        assertEquals(2, calls)
        confirmSurvey({ Survey(Mode.WHITELIST) }, { fail() })
    }

    @Test fun journalDoesNotPersistRawNamesOrExportUnexpectedFields() {
        val privateValue = "https://example.invalid/secret?token=123"
        val item = RouteTrace.row(now, Stage.SURVEY, Code.WHITELIST, privateValue, Link.CELL, readings = ru + abroad)
        assertFalse(item.toString().contains(privateValue))
        assertFalse(item.toString().contains("vk.com"))
        item.put("chip", privateValue).put("detail", privateValue)
        item.getJSONArray("ru").put(0,privateValue)
        val text = RouteTrace.render(JSONArray().put(item))
        assertFalse(text.contains(privateValue))
        assertTrue(text.contains("REFUSED/REFUSED/REFUSED"))
    }

    @Test fun sevenDayLimitAndBoundedNumberOfEntries() {
        val old = JSONArray().put(JSONObject().put("at", now - RouteTrace.MAX_AGE - 1))
            .put(JSONObject().put("at", now + 1_000_000))
        assertEquals(0, RouteTrace.bounded(old, now).length())
        val rows = JSONArray()
        repeat(210) { rows.put(JSONObject().put("at", now - it)) }
        val bounded = RouteTrace.bounded(rows, now, JSONObject().put("at", now))
        assertEquals(160, bounded.length())
        assertEquals(now, bounded.getJSONObject(159).getLong("at"))
    }

    @Test fun networkStatsExcludeCancelledChecksAndMissingFirstByte() {
        val rows = JSONArray()
        fun add(code: Code, link: Link, delay: Long = -1) {
            rows.put(RouteTrace.row(now, Stage.PROBE, code, "dns", link, first = delay))
        }
        add(Code.HEALTHY, Link.CELL, 123)
        add(Code.CANCELLED, Link.CELL)
        add(Code.TIMEOUT, Link.CELL)
        add(Code.HEALTHY, Link.WIFI, 5)
        val report = RouteTrace.render(rows)
        assertTrue(report.contains("Мобильная сеть · проверок успешно 1/2 · первый байт в среднем 123 мс"))
        assertTrue(report.contains("Wi-Fi · проверок успешно 1/1 · первый байт в среднем 5 мс"))
    }

    @Test fun uncleanExitVisibleButNoInventedCrashReason() {
        fun events(vararg stages: Stage) = RouteTrace.render(JSONArray().also { rows ->
            for (stage in stages) rows.put(RouteTrace.row(now, stage, Code.NONE, "", Link.NONE))
        })
        assertTrue(events(Stage.START, Stage.STEP, Stage.RESTART).contains(Stage.INTERRUPTED.label))
        assertFalse(events(Stage.START, Stage.STOP, Stage.RESTART).contains(Stage.INTERRUPTED.label))
    }

    @Test fun trafficIgnoresDisconnectedSamplesAndHandlesProcessCounterReset() {
        val stats = TunnelTraffic()
        assertNull(stats.sample(400, 900, false))
        stats.begin()
        val first = stats.sample(405, 907, true)!!
        assertEquals(5L, first.tx)
        assertEquals(7L, first.rx)
        assertTrue(first.firstInbound)
        assertFalse(stats.sample(405, 908, true)!!.firstInbound)
        stats.begin()
        assertFalse(stats.current(first))
        assertEquals(1L, stats.sample(406, 910, true)!!.tx)
        assertEquals(13L, stats.sample(4, 11, true)!!.rx)
        assertNull(stats.sample(-1, -1, true))
    }
}
