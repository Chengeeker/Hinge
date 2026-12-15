package com.hinge.office

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.time.YearMonth
import org.junit.Assert.*
import org.junit.Test

class TunnelTrafficTest {
    @Test fun bothDirectionsAndPartialFramesAreCountedOnce() {
        val meter = DesktopByteCounter()
        val output = DataOutputStream(meter.output(ByteArrayOutputStream()))
        output.writeInt(12)
        output.write(ByteArray(12))
        output.flush()
        val input = DataInputStream(meter.input(ByteArrayInputStream(ByteArray(100))))
        input.read()
        input.readFully(ByteArray(80))
        assertEquals(97L, meter.drain())
        assertEquals(19, input.read(ByteArray(64)))
        assertEquals(-1, input.read())
        assertEquals(19L, meter.drain())
        assertEquals(0L, meter.drain())
    }

    @Test fun onlyPersonalBudgetsHaveARemainingBalanceAndRollover() {
        val dec = YearMonth.of(2026, 12)
        val noLimit = TunnelUsage(dec, 2 * GB, 0)
        assertFalse(noLimit.overBudget)
        assertEquals(0f, noLimit.fraction, 0f)
        val start = noLimit.copy(budget = 4 * GB)
        assertEquals(0.5f, start.fraction, 0f)
        val full = start.add(2 * GB, dec)
        assertTrue(full.overBudget)
        assertEquals(0L, full.add(1, dec).remaining)
        assertEquals(1f, full.add(GB, dec).fraction, 0f)
        assertEquals(TunnelUsage(dec.plusMonths(1), 1200, 4 * GB), full.add(1200, dec.plusMonths(1)))
        assertEquals("2.00 GB", trafficSize(2 * GB))
        assertEquals("900.0 MB", trafficSize(2_000_000L * 3600 / 8))
    }
}
