package com.example.nova

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class CommunityDashboardTest {
    private val version = "1.35.2-community.4"
    private val digest = "abcdef12".repeat(8)
    private fun asset(suffix: String) = JSONObject().apply {
        val name = "Nova-Android-$version$suffix.apk"
        put("name", name)
        put("state", "uploaded")
        put("digest", "sha256:$digest")
        put("browser_download_url", "https://github.com/Dizzelimon/Nova-Android/releases/download/v$version/$name")
    }
    private fun release(vararg variants: JSONObject) = JSONObject()
        .put("tag_name", "v$version").put("assets", JSONArray(variants.toList()))
    private val arm64 = listOf("arm64-v8a", "armeabi-v7a")

    @Test fun arm64PreferredRegardlessOfOrder() {
        val result = CommunityReleases.select(release(asset(""), asset("-arm64")), arm64)!!
        assertTrue(result.url.endsWith("-arm64.apk"))
        assertEquals(digest, result.sha256)
        assertEquals(version, result.version)
    }

    @Test fun noArm64On32BitAndNoUnsupportedAbi() {
        val json = release(asset("-arm64"), asset(""))
        assertTrue(CommunityReleases.select(json, listOf("armeabi-v7a"))!!.url.endsWith("$version.apk"))
        assertNull(CommunityReleases.select(json, listOf("x86_64")))
        assertNull(CommunityReleases.select(release(asset("-arm64")), listOf("armeabi-v7a")))
        assertNotNull(CommunityReleases.select(release(asset("")), arm64))
    }

    @Test fun rejectsUnverifiedAssets() {
        for ((key,value) in listOf("digest" to "", "digest" to "sha256:xx", "digest" to "md5:$digest",
                "state" to "open", "browser_download_url" to "https://example.com/wrong.apk")) {
            assertNull(CommunityReleases.select(release(asset("").put(key, value)), arm64))
        }
    }

    @Test fun ignoresOtherChannelsAndUnpublishedReleases() {
        for (key in listOf("draft","prerelease")) {
            assertNull(CommunityReleases.select(release(asset("")).put(key,true), arm64))
        }
        assertNull(CommunityReleases.select(release(asset("")).put("tag_name","v1.35.3"),arm64))
        assertFalse(CommunityReleases.accepts(ApkUpdateMetadata(version,"https://example.org/app.apk",digest)))
    }

    @Test fun boundedJournalExcludesRawInputAndSkippedAttempts() {
        var history = JSONArray()
        repeat(20) { history = RouteJournal.append(history, "private.profile.invalid", RouteJournal.Event.SKIP, 0, 100L + it) }
        history = RouteJournal.append(history,"dns",RouteJournal.Event.UP,36864, 146L)
        history = RouteJournal.append(history,"turn",RouteJournal.Event.TIMEOUT,0, 147L)
        assertEquals(16, history.length())
        assertFalse(history.toString().contains("private"))
        val summary = RouteJournal.summary(history)
        assertTrue(summary.contains("Успешно 1   •   Сбои 1"))
        assertTrue(summary.indexOf("TURN") < summary.indexOf("DNS"))
    }

    @Test fun failureClassification() {
        assertEquals(RouteJournal.Event.STALLED,RouteJournal.outcome("TSPU_FREEZE_DETECTED",true,false))
        assertEquals(RouteJournal.Event.TIMEOUT,RouteJournal.outcome("",true,false))
        assertEquals(RouteJournal.Event.DROPPED,RouteJournal.outcome("HEALTHY",false,true))
        assertEquals(RouteJournal.Event.BAD,RouteJournal.outcome("BAD_RESPONSE",false,false))
    }

    @Test fun speedIgnoresResetsAndGaps() {
        assertEquals(400L, DashboardMetrics.rate(1000, 200, 2000))
        assertNull(DashboardMetrics.rate(10, -1, 550))
        assertNull(DashboardMetrics.rate(100, 110, 1000))
        assertNull(DashboardMetrics.rate(100, 10, 0))
        assertNull(DashboardMetrics.rate(100, 10, 28000))
        assertEquals("01:01:01", DashboardMetrics.clock(3661000))
        assertEquals("до 2 с", DashboardMetrics.remaining(2001,1000))
        assertEquals("", DashboardMetrics.remaining(2001,2001))
    }

    @Test fun onlyCompleteVerifiedDataShowsSuccess() {
        val live = JSONObject().put("probe","READING").put("bytes",18432).put("dnsProfile","example.org")
        assertEquals("Проверяем связь · 18 из 36 КБ", DashboardMetrics.probe(live))
        assertFalse(DashboardMetrics.probe(live.put("probe","BAD_RESPONSE").put("bytes",36864)).contains("Проверено"))
        assertTrue(DashboardMetrics.probe(live.put("probe","HEALTHY").put("first",420)).contains("420 мс"))
    }

    @Test fun settingsRoundTripStrictlyTypedAndExcludesArbitraryFields() {
        val defaults = HomeOptions(false,false,true,true,true,true,true,false,true)
        val incoming = defaults.json().put("token", "not-a-setting")
        val restored = HomeOptions.parse(incoming)
        assertEquals(defaults, restored)
        assertFalse(restored.json().has("token"))
        assertThrows(Exception::class.java) { HomeOptions.parse(incoming.put("format","nonsense")) }
        assertThrows(Exception::class.java) { HomeOptions.parse(defaults.json().put("sharing","true")) }
    }
}
