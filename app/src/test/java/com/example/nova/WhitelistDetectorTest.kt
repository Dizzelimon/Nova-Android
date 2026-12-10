package com.example.nova

import com.example.nova.WhitelistDetector.Mode
import com.example.nova.WhitelistDetector.Outcome
import org.junit.Assert.assertEquals
import org.junit.Test

class WhitelistDetectorTest {
    private fun mode(domestic: List<Outcome>, external: List<Outcome>): Mode {
        val groups = listOf(true to domestic, false to external)
        return WhitelistDetector.classify(groups.flatMap { (ru, values) ->
            values.mapIndexed { i, value -> WhitelistDetector.Reading(WhitelistDetector.Target("host$i", ru), value) }
        }).mode
    }

    @Test fun workingRuAndExternalDrops() {
        assertEquals(Mode.WHITELIST, mode(List(2) { Outcome.TLS_OK }, listOf(Outcome.DROPPED, Outcome.TIMEOUT)))
    }
    @Test fun twoDropsStillDetectWhitelistWhenThirdHostFailsDns() {
        val domestic = List(3) { Outcome.TLS_OK }
        assertEquals(Mode.WHITELIST, mode(domestic, listOf(Outcome.DROPPED, Outcome.TIMEOUT, Outcome.DNS_ERROR)))
        assertEquals(Mode.INCONCLUSIVE, mode(domestic, listOf(Outcome.DROPPED, Outcome.TIMEOUT, Outcome.TLS_OK)))
    }
    @Test fun dnsCertificateAndOfflineAreInconclusive() {
        for (error in listOf(Outcome.DNS_ERROR, Outcome.TLS_ERROR, Outcome.REFUSED, Outcome.UNAVAILABLE)) {
            assertEquals(Mode.INCONCLUSIVE, mode(List(3) { Outcome.TLS_OK }, listOf(Outcome.TIMEOUT, error)))
        }
        assertEquals(Mode.INCONCLUSIVE, mode(List(3) { Outcome.TIMEOUT }, List(3) { Outcome.TIMEOUT }))
        assertEquals(Mode.INCONCLUSIVE, mode(List(3) { Outcome.TLS_OK }, listOf(Outcome.TIMEOUT)))
    }
    @Test fun externalQuorumRestoresNormalService() {
        assertEquals(Mode.NORMAL, mode(listOf(Outcome.TIMEOUT), listOf(Outcome.TLS_OK, Outcome.TIMEOUT, Outcome.TLS_OK)))
    }
}
