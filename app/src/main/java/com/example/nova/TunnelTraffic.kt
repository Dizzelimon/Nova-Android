package com.example.nova

/** tun2proxy emits process-wide counters. Control downloads use the local proxy directly. */
internal class TunnelTraffic {
    data class Sample(val tx: Long, val rx: Long, val firstInbound: Boolean, val epoch: Long)
    private var prevTx = 0L
    private var prevRx = 0L
    private var tx = 0L
    private var rx = 0L
    private var epoch = 0L

    @Synchronized fun begin() {
        tx = 0
        rx = 0
        epoch++
    }

    @Synchronized fun current(sample: Sample) = epoch == sample.epoch

    @Synchronized fun sample(sent: Long, received: Long, connected: Boolean): Sample? {
        if (sent < 0 || received < 0) return null
        val up = if (sent >= prevTx) sent - prevTx else sent
        val down = if (received >= prevRx) received - prevRx else received
        prevTx = sent
        prevRx = received
        if (!connected) return null
        val first = rx == 0L && down > 0
        tx += up
        rx += down
        return Sample(tx, rx, first, epoch)
    }
}
