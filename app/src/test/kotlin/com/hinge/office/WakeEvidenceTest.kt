package com.hinge.office

import org.junit.Assert.*
import org.junit.Test

class WakeEvidenceTest {
    private val pc = "windows-test-device"
    private val binding = "48475701012ea629948413f852".chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    private val file = binding.clone().apply { this[4] = 2 }
    private val other = file.clone().apply { this[12]++ }

    @Test fun onlyTheRegisteredComputerWithAnActualSaveQualifies() {
        val policy = WakeEvidence()
        policy.registered(binding)
        policy.fileHint(other, 100)
        policy.saved(pc, 200)
        assertFalse(policy.canEase(pc, 201))
        policy.fileHint(file, 500)
        assertFalse(policy.canEase(pc, 501))
        policy.saved("different", 502)
        assertFalse(policy.canEase(pc, 503))
        policy.saved(pc, 504)
        assertTrue(policy.canEase(pc, 505))
        assertFalse(policy.canEase("different", 505))
        assertFalse(policy.canEase(pc, 506 + 6 * 60 * 60_000L))
        policy.fileHint(file, 509)
        assertFalse(policy.canEase(pc, 510))
        policy.saved(pc, 120_510)
        assertFalse(policy.canEase(pc, 120_511))
    }

    @Test fun lossOfBluetoothOrRebindingClearsEvidence() {
        for (next in listOf(null, other, byteArrayOf())) {
            val state = WakeEvidence()
            state.registered(binding)
            state.fileHint(file, 100)
            state.saved(pc, 500)
            state.registered(binding)
            assertTrue(state.canEase(pc, 510))
            state.registered(next)
            state.registered(binding)
            assertFalse(state.canEase(pc, 520))
        }
    }

    @Test fun noFastRetryOrWorkCanBeDelayed() {
        for (bits in 0..15) for (attempt in 1..12) {
            val result = standbyDelay(60_000L, attempt, bits and 1 != 0, bits and 2 != 0,
                bits and 4 != 0, bits and 8 != 0)
            assertEquals(when {
                bits != 9 || attempt < 5 -> 60_000L
                attempt < 8 -> 90_000L
                else -> 120_000L
            }, result)
        }
    }

    @Test fun pairingPresenceAndMalformedPayloadsCannotTriggerFileWake() {
        for (kind in 0..255) {
            val payload = binding.clone().apply { this[4] = kind.toByte() }
            assertEquals(kind in 2..3, HingeWakeProtocol.isActionableWakePayload(payload))
        }
        assertFalse(HingeWakeProtocol.isActionableWakePayload(binding.copyOf(12)))
    }
}