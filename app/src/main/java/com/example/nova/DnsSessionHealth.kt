package com.example.nova

/** One instance per verified DNS tunnel. All times are elapsedRealtime milliseconds. */
internal class DnsSessionHealth(val generation: Int, started: Long) {
    enum class Decision { PASS, IGNORE, KEEP_TRAFFIC, RETRY, REPAIR, FROZEN }
    private var lastCheck = started
    private var due = started + QUIET_INTERVAL
    private var previousRx = 0L
    private var rxMark = 0L
    private var rxSince = started
    private var proofAt = -1L
    private var lastSample: TunnelHealthProber.Result? = null
    private var failures = 0
    private var lastHint = -1L

    companion object {
        const val QUIET_INTERVAL = 45_000L
        const val BUSY_INTERVAL = 150_000L
        const val FOLLOW_UP = 4_000L
        private const val TRAFFIC_WINDOW = 15_000L
        private const val RX_THRESHOLD = 4096L

        fun startupFailure(cancelled: Boolean, reason: String, alive: Boolean, expired: Boolean): RouteTrace.Code =
            when {
                cancelled -> RouteTrace.Code.CANCELLED
                reason == "ни одна несущая не дошла до точки выхода" -> RouteTrace.Code.DNS_MTU
                reason == "список несущих пуст" -> RouteTrace.Code.NO_RESOLVERS
                reason.isNotEmpty() -> RouteTrace.Code.ENGINE_FAILED
                !alive -> RouteTrace.Code.DNS_EXIT
                expired -> RouteTrace.Code.DNS_READY_TIMEOUT
                else -> RouteTrace.Code.ENGINE_FAILED
            }
    }

    /** The caller supplies only inbound TUN bytes, never control or UID counters. */
    @Synchronized fun inbound(total: Long, now: Long) {
        if (total < 0) return
        if (total < previousRx || now - rxSince > TRAFFIC_WINDOW) {
            rxMark = if (total < previousRx) total else previousRx
            rxSince = now
        }
        previousRx = total
        if (total - rxMark >= RX_THRESHOLD) {
            proofAt = now
            rxMark = total
            rxSince = now
        }
    }

    private fun flowing(now: Long) = proofAt >= 0 && now - proofAt in 0..TRAFFIC_WINDOW

    @Synchronized fun hint(now: Long) {
        if (failures != 0 || lastHint >= 0 && now - lastHint < 20_000L) return
        lastHint = now
        due = minOf(due, maxOf(now, lastCheck + 30_000L))
    }

    @Synchronized fun networkChanged(now: Long, total: Long) {
        failures = 0
        proofAt = -1
        previousRx = total
        rxMark = total
        rxSince = now
        lastSample = null
        lastHint = -1
        due = now
    }

    @Synchronized fun checkDue(now: Long): Boolean =
        now >= due && (failures > 0 || !flowing(now) || now - lastCheck >= BUSY_INTERVAL)

    /** Two distinct failed downloads, on different mirrors, are required before repair. */
    @Synchronized fun observe(sample: TunnelHealthProber.Result, now: Long): Decision {
        if (sample === lastSample || sample.status == TunnelHealthProber.Status.CANCELLED) {
            due = now + FOLLOW_UP
            return Decision.IGNORE
        }
        lastSample = sample
        lastCheck = now
        due = now + QUIET_INTERVAL
        return when {
            sample.status == TunnelHealthProber.Status.TSPU_FREEZE_DETECTED -> Decision.FROZEN
            sample.status == TunnelHealthProber.Status.HEALTHY -> {
                failures = 0
                Decision.PASS
            }
            flowing(now) -> {
                failures = 0
                Decision.KEEP_TRAFFIC
            }
            ++failures < 2 -> {
                due = now + FOLLOW_UP
                Decision.RETRY
            }
            else -> Decision.REPAIR
        }
    }

    @Synchronized fun restored(now: Long, total: Long) {
        networkChanged(now, total)
        lastCheck = now
        due = now + QUIET_INTERVAL
    }
}
