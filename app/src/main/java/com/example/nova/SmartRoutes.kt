package com.example.nova

import java.net.URI
import java.util.Locale

/** Optional extra hop. Only the VPN's local SOCKS endpoint may open it. */
internal data class SmartHop(val scheme: String, val host: String, val port: Int) {
    override fun toString() = scheme // never include addresses in diagnostic output
    fun uri() = "$scheme://$host:$port"
}

internal object SmartRoutes {
    const val MAX_BYTES = 16 * 1024
    const val MAX_HOPS = 6
    const val MAX_APPS = 12

    // No implicit DNS lookup. Feed entries must name public, canonical IPv4 addresses.
    private fun publicIp(host: String): Boolean {
        val parts = host.split('.')
        if (parts.size != 4) return false
        val octets = parts.map {
            val value = it.toIntOrNull() ?: return false
            if (value !in 0..255 || it != value.toString()) return false
            value
        }
        val (a,b,c) = octets
        return a in 1..223 && a !in setOf(10,127) &&
            !(a == 100 && b in 64..127) && !(a == 169 && b == 254) &&
            !(a == 172 && b in 16..31) && !(a == 192 && (b in setOf(0,168) || b == 88 && c == 99)) &&
            !(a == 198 && (b in 18..19 || b == 51 && c == 100)) &&
            !(a == 203 && b == 0 && c == 113)
    }

    fun parse(text: String): List<SmartHop> {
        require(text.toByteArray().size <= MAX_BYTES)
        val hops = linkedSetOf<SmartHop>()
        text.lineSequence().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith('#') }.forEach {
            val uri = URI(it)
            val host = requireNotNull(uri.host)
            require(publicIp(host) && uri.port in 1..65535)
            require(uri.scheme in listOf("socks5", "http"))
            val hop = SmartHop(uri.scheme, host, uri.port)
            require(hop.uri() == it)
            hops += hop
            require(hops.size <= MAX_HOPS)
        }
        return hops.toList()
    }

    fun httpsUrl(value: String): String {
        val uri = URI(value)
        require(value.length in 1..2048 && uri.scheme == "https" && uri.port in listOf(-1,443))
        require(uri.rawUserInfo == null && uri.rawFragment == null && value.all { it.code in 33..126 })
        val host = requireNotNull(uri.host).lowercase(Locale.ROOT)
        require(host.matches(Regex("[a-z0-9.-]+[.][a-z]{2,63}")) &&
            !host.endsWith(".local") && !host.endsWith(".localhost") && !host.endsWith(".internal"))
        return value
    }

    /** null is the original VPN. Don't churn healthy connections for small differences. */
    fun rank(baseMs: Long?, samples: Map<SmartHop, Long>, previous: SmartHop? = null): List<SmartHop> =
        samples.filterValues { it > 0 && (baseMs == null || it <= baseMs * 0.85) }
            .entries.sortedBy { if (it.key == previous) it.value * 0.95 else it.value.toDouble() }
            .map { it.key }
}

/** Scores are local to one underlying network. Existing streams never migrate. */
internal class SmartSelection {
    private var generation = 0L
    private var order = emptyList<SmartHop>()
    private val failed = mutableSetOf<SmartHop>()
    @Synchronized fun reset(): Long {
        order = emptyList()
        failed.clear()
        return ++generation
    }
    @Synchronized fun snapshot() = generation to order.filterNot { it in failed }
    @Synchronized fun publish(epoch: Long, routes: List<SmartHop>): Boolean {
        if (epoch != generation) return false
        order = routes.toList()
        failed.clear()
        generation++
        return true
    }
    @Synchronized fun reject(epoch: Long, hop: SmartHop) {
        if (epoch == generation) failed.add(hop)
    }
}
