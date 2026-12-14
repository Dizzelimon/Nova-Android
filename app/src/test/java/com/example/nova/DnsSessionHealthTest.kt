package com.example.nova

import com.example.nova.DnsSessionHealth.Decision
import com.example.nova.RouteTrace.Code
import com.example.nova.TunnelHealthProber.Result
import com.example.nova.TunnelHealthProber.Status
import org.junit.Assert.*
import org.junit.Test

class DnsSessionHealthTest {
    private val session = DnsSessionHealth(7, 0)
    private fun timeout() = Result(Status.TIMEOUT, 0, null, 10_008)
    private fun good() = Result(Status.HEALTHY, 36_864, 5_588, 7_592)

    @Test fun beelineTraceChecksSecondMirrorInsteadOfCountingOneFailureTwice() {
        assertEquals(Decision.PASS, session.observe(good(), 57_000))
        assertFalse(session.checkDue(101_999))
        assertTrue(session.checkDue(102_000))
        val failed = timeout()
        assertEquals(Decision.RETRY, session.observe(failed, 112_008))
        session.hint(112_010)
        assertFalse(session.checkDue(116_007))
        assertTrue(session.checkDue(116_008))
        assertEquals(Decision.IGNORE, session.observe(failed, 116_008))
        assertEquals(Decision.REPAIR, session.observe(timeout(), 130_020))
        session.restored(160_000, 1_000)
        assertFalse(session.checkDue(160_001))
        assertEquals(Decision.RETRY, session.observe(timeout(), 220_000))
    }

    @Test fun workingSecondMirrorResetsFailureCount() {
        assertEquals(Decision.RETRY, session.observe(timeout(), 45_000))
        assertEquals(Decision.PASS, session.observe(good(), 57_000))
        assertEquals(Decision.RETRY, session.observe(timeout(), 108_000))
    }

    @Test fun appTrafficDefersButDoesNotDisableVerification() {
        session.inbound(8_472, 44_999)
        assertFalse(session.checkDue(45_000))
        session.inbound(16_384, 149_999)
        assertTrue(session.checkDue(150_000))
        session.inbound(20_480, 159_000)
        assertEquals(Decision.KEEP_TRAFFIC, session.observe(timeout(), 160_000))
        assertFalse(session.checkDue(164_000))
        assertTrue(session.checkDue(205_000))
        assertEquals(Decision.RETRY, session.observe(timeout(), 215_000))
    }

    @Test fun scatteredSmallPacketsDoNotMaskLossOrReuseOldTotals() {
        session.inbound(3_900, 2_000)
        session.inbound(4_000, 43_000)
        assertTrue(session.checkDue(45_000))
        session.inbound(8_000, 45_002)
        assertFalse(session.checkDue(45_003))
        session.networkChanged(45_004, 8_000)
        session.inbound(8_001,45_005)
        assertTrue(session.checkDue(45_006))
        assertEquals(Decision.RETRY, session.observe(timeout(), 46_000))
    }

    @Test fun cancellationAndNetworkChangeDoNotCauseARepair() {
        assertEquals(Decision.RETRY, session.observe(timeout(), 50_000))
        session.networkChanged(52_000, 0)
        assertEquals(Decision.IGNORE, session.observe(Result(Status.CANCELLED,0,null,0), 52_010))
        assertEquals(Decision.RETRY, session.observe(timeout(), 80_000))
    }

    @Test fun stalledPayloadIsNeverRetriedByTheDnsMonitor() {
        session.inbound(16_384, 45_000)
        val stalled = Result(Status.TSPU_FREEZE_DETECTED,16_384,6_723,22_000)
        assertEquals(Decision.FROZEN, session.observe(stalled, 45_500))
    }

    @Test fun stopAfterNineSecondsIsNotNinetySecondTimeout() {
        assertEquals(Code.CANCELLED, DnsSessionHealth.startupFailure(true,"",true,false))
        assertEquals(Code.CANCELLED, DnsSessionHealth.startupFailure(true,"",false,true))
        assertEquals(Code.DNS_EXIT, DnsSessionHealth.startupFailure(false,"",false,false))
        assertEquals(Code.ENGINE_FAILED, DnsSessionHealth.startupFailure(false,"",true,false))
        assertEquals(Code.DNS_READY_TIMEOUT, DnsSessionHealth.startupFailure(false,"",true,true))
    }
}
