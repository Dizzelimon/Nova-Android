package com.example.nova

import android.net.Network
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

/** A network change invalidates the previous future before a new survey can publish. */
internal class NetworkSurveyMonitor(
    private val retrying: (WhitelistDetector.Survey) -> Unit = {},
    private val publish: (Network?, WhitelistDetector.Survey) -> Unit,
) {
    private val executor = Executors.newSingleThreadExecutor { Thread(it, "NovaNetworkSurvey").apply { isDaemon = true } }
    private val detector = WhitelistDetector()
    private var selected: Network? = null
    private var portal = false
    private var revision = 0L
    private var updated = 0L
    private var pending: Future<WhitelistDetector.Survey>? = null
    private var value: WhitelistDetector.Survey? = null

    @Synchronized fun current(network: Network?) = value.takeIf { network == selected }

    @Synchronized fun update(network: Network?, captive: Boolean): Future<WhitelistDetector.Survey>? {
        if (executor.isShutdown) return null
        val same = selected == network && portal == captive
        if (same && pending != null && (pending?.isDone == false ||
                System.nanoTime() - updated < TimeUnit.SECONDS.toNanos(60))) return pending
        if (!same) value = null
        selected = network
        portal = captive
        val token = ++revision
        pending?.cancel(true)
        return FutureTask(Callable {
            val result = when {
                network == null -> WhitelistDetector.Survey(WhitelistDetector.Mode.OFFLINE)
                captive -> WhitelistDetector.Survey(WhitelistDetector.Mode.CAPTIVE_PORTAL)
                else -> confirmSurvey(
                    measure = { detector.detect(network) },
                    beforeRetry = { first ->
                        synchronized(this) {
                            if (token != revision) throw InterruptedException()
                            retrying(first)
                        }
                        Thread.sleep(650)
                    }
                )
            }
            synchronized(this) {
                if (revision == token) {
                    value = result
                    updated = System.nanoTime()
                    publish(network, result)
                }
            }
            result
        }).also { pending = it; executor.execute(it) }
    }

    @Synchronized fun close() {
        ++revision
        pending?.cancel(true)
        executor.shutdownNow()
    }
}


/** One additional sample on ambiguous evidence. Never blend observations across networks. */
internal fun confirmSurvey(
    measure: () -> WhitelistDetector.Survey,
    beforeRetry: (WhitelistDetector.Survey) -> Unit,
): WhitelistDetector.Survey {
    val first = measure()
    if (first.mode != WhitelistDetector.Mode.INCONCLUSIVE) return first
    beforeRetry(first)
    return measure()
}
