package com.example.nova

import org.junit.Assert.assertEquals
import org.junit.Test

class CascadePolicyTest {
    @Test fun confirmedWhitelistTriesCdnBeforeDns() {
        assertEquals(listOf("ru-cdn", "turn", "dns"), CascadePolicy.transports(WhitelistDetector.Mode.WHITELIST, emptyList()))
    }

    @Test fun confirmedNormalUsesRequestedFreeOrder() {
        assertEquals(listOf("ru", "masque", "opera", "tor"),
            CascadePolicy.transports(WhitelistDetector.Mode.NORMAL, emptyList()))
    }

    @Test fun waitForUsableNetworkInsteadOfCyclingThroughTransports() {
        for (mode in listOf(WhitelistDetector.Mode.OFFLINE, WhitelistDetector.Mode.CAPTIVE_PORTAL)) {
            assertEquals(emptyList<String>(), CascadePolicy.transports(mode, listOf("ru")))
        }
    }

    @Test fun mixedSampleCannotReplaceConfirmedRoute() {
        assertEquals(WhitelistDetector.Mode.WHITELIST, CascadePolicy.effective(
            WhitelistDetector.Mode.WHITELIST, WhitelistDetector.Mode.INCONCLUSIVE))
        assertEquals(WhitelistDetector.Mode.NORMAL, CascadePolicy.effective(
            WhitelistDetector.Mode.WHITELIST, WhitelistDetector.Mode.NORMAL))
    }

    @Test fun mixedEvidenceKeepsOriginalSelectionAtStartup() {
        val legacy = listOf("nova", "ru", "proton")
        assertEquals(legacy, CascadePolicy.transports(WhitelistDetector.Mode.INCONCLUSIVE, legacy))
    }
}
