package com.example.nova

/** Single packet pump owns this table. Only tag selected IPv4 TCP/443 flows.
 * The tag is consumed locally by SmartRelay before any outbound CONNECT. */
internal class SmartPackets(private val selected: (ByteArray,Int) -> Boolean) {
    companion object { const val MARK = 65534 }
    private data class Flow(val local: Int, val peer: Int, val port: Int)
    private val tagged = LinkedHashMap<Flow, Long>(128,0.75f,true)
    private var sweep = 0L

    private fun word(p: ByteArray, i: Int) = ((p[i].toInt() and 255) shl 8) or (p[i+1].toInt() and 255)
    private fun ip(p: ByteArray, i: Int) = (word(p,i) shl 16) or word(p,i+2)
    private fun write(p: ByteArray, i: Int, v: Int) {
        p[i] = (v ushr 8).toByte()
        p[i+1] = v.toByte()
    }

    /** false drops an attempt to forge the locally reserved TCP port. */
    fun forward(p: ByteArray, size: Int, outbound: Boolean, now: Long): Boolean {
        if (size < 40 || size > p.size || p[0].toInt() ushr 4 != 4 || p[9].toInt() != 6) return true
        val h = (p[0].toInt() and 15) * 4
        if (h < 20 || h+20 > size || word(p,2) != size || word(p,6) and 0x3fff != 0) return false
        val offset = if (outbound) h+2 else h
        val old = word(p,offset)
        if (outbound && old == MARK) return false
        if (old != (if (outbound) 443 else MARK)) return true
        val key = if (outbound) Flow(ip(p,12),ip(p,16),word(p,h)) else Flow(ip(p,16),ip(p,12),word(p,h+2))
        if (now >= sweep) {
            sweep = now + 60_000
            val it = tagged.entries.iterator()
            while (it.hasNext()) if (now - it.next().value > 30 * 60_000) it.remove()
        }
        val flags = p[h+13].toInt()
        if (outbound && flags and 0x12 == 2) {
            if (!selected(p,key.port) || key !in tagged && tagged.size >= 4096) {
                tagged.remove(key)
                return true
            }
            tagged[key] = now
        }
        if (key !in tagged) return outbound
        if (flags and 4 != 0) tagged.remove(key) else tagged[key] = now
        val new = if (outbound) MARK else 443
        // RFC 1624 incremental TCP checksum update. The IP header is unchanged.
        var sum = (word(p,h+16) xor 65535) + (old xor 65535) + new
        while (sum > 65535) sum = (sum and 65535) + (sum ushr 16)
        write(p,h+16,sum xor 65535)
        write(p,offset,new)
        return true
    }
}
