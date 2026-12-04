package com.hinge.office

import java.io.ByteArrayInputStream
import java.io.IOException
import java.nio.ByteBuffer
import org.junit.Assert.*
import org.junit.Test

class DesktopStreamTest {
    @Test fun countersResetBySessionAndRejectRollbacks() {
        fun sample(session: Long, time: Long, count: Long, bytes: Long, decodeNs: Long) = DesktopStreamSample(
            mapOf("sessionId" to session, "timeMs" to time, "received" to count, "videoBytes" to bytes,
                "decodeSamples" to count, "decodeTimeNs" to decodeNs),
        )
        val start = sample(1, 1000, 20, 0, 0)
        val end = sample(1, 2000, 80, 1_000_000, 240_000_000)
        assertEquals(60.0, end.rateSince(start, "received")!!, 0.001)
        assertEquals(8.0, end.rateSince(start, "videoBytes", .008)!!, 0.001)
        assertEquals(4.0, end.decodeMsSince(start)!!, 0.001)
        assertNull(sample(2, 2000, 80, 0, 0).rateSince(start, "received"))
        assertNull(sample(1, 1500, 3, 0, 0).rateSince(start, "received"))
        assertNull(end.rateSince(start, "absent"))
    }

    @Test fun audioProbeAndCodecConfigurationAreNotVideoFrames() {
        fun packet(codec: Int, flags: Int, size: Int, width: Int = 2): DesktopVideoPacket {
            val bytes = ByteBuffer.allocate(32 + size).putInt(0x48445631).put(codec.toByte())
                .put(flags.toByte()).putShort(0).putInt(1).putLong(100).putInt(width).putInt(2).putInt(size).array()
            return DesktopVideoProtocol.read(ByteArrayInputStream(bytes))!!
        }
        assertFalse(packet(3, 0, 3840).isVideoFrame)
        assertFalse(packet(3, 1, 1).isVideoFrame)
        assertFalse(packet(1, 8, 1).isVideoFrame)
        assertFalse(packet(1, 4, 1).isVideoFrame)
        assertFalse(packet(1, 1, 16).isVideoFrame)
        assertTrue(packet(1, 3, 16).isVideoFrame)
        assertThrows(IOException::class.java) { packet(3, 0, 3844) }
        assertThrows(IOException::class.java) { packet(3, 2, 4) }
        assertThrows(IOException::class.java) { packet(3, 0, 4, width = 4) }
        assertThrows(IOException::class.java) { packet(1, 12, 1) }
    }
}
