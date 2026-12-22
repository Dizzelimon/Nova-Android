package com.example.nova

import java.nio.ByteBuffer
import org.junit.Assert.*
import org.junit.Test

class SmartPacketsTest {
    private fun packet(out: Boolean, port: Int, flags: Int = 2): ByteArray =
        ByteBuffer.allocate(40).apply {
            put(0,0x45); putShort(2,40); put(9,6)
            putInt(12,if (out) 1 else 2); putInt(16,if (out) 2 else 1)
            putShort(20,(if (out) 50000 else port).toShort())
            putShort(22,(if (out) port else 50000).toShort())
            put(32,0x50); put(33,flags.toByte())
            putShort(36,checksum(array()).toShort())
        }.array()

    private fun checksum(p: ByteArray): Int {
        var sum = 6 + 20
        for (i in 12..38 step 2) sum += ByteBuffer.wrap(p).getShort(i).toInt() and 65535
        while (sum > 65535) sum = (sum and 65535) + (sum ushr 16)
        return sum xor 65535
    }
    @Test fun restoreBothDirectionsWithValidChecksum() {
        var calls = 0
        val packets = SmartPackets { _,port -> calls++; port == 50000 }
        val syn = packet(true,443)
        assertTrue(packets.forward(syn,40,true,1))
        assertArrayEquals(packet(true,SmartPackets.MARK),syn)
        val ack = packet(true,443,16)
        assertTrue(packets.forward(ack,40,true,2))
        assertEquals(0,checksum(ack))
        assertEquals(1,calls)
        val reply = packet(false,SmartPackets.MARK,18)
        assertTrue(packets.forward(reply,40,false,3))
        assertArrayEquals(packet(false,443,18),reply)
        assertEquals(0,checksum(reply))
    }
    @Test fun unknownOwnerAndUdpStayOnBase() {
        val packets = SmartPackets { _,_ -> false }
        val syn = packet(true,443)
        assertTrue(packets.forward(syn,40,true,0))
        assertArrayEquals(packet(true,443),syn)
        assertFalse(packets.forward(packet(true,SmartPackets.MARK),40,true,0))
        val udp = packet(true,443).also { it[9]=17 }
        val copy = udp.clone()
        assertTrue(packets.forward(udp,40,true,0))
        assertArrayEquals(copy,udp)
    }
}
