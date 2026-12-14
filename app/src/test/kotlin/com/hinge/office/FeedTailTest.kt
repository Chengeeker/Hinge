package com.hinge.office

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FeedTailTest {
    @Test fun onlySharesAnActualPixelDuringSlowUninterruptedScrolling() {
        for (sign in listOf(-1, 1)) {
            assertEquals(-0.5f * sign, tailTranslation(sign, sign * 0.25f, 0f), 0f)
            assertEquals(-0.25f * sign, tailTranslation(sign, sign * 0.75f, 0f), 0f)
            assertEquals(0f, tailTranslation(sign, sign * 1f, 0f), 0f)
            assertEquals(0f, tailTranslation(sign, sign * 0.4f, 0.01f), 0f)
            assertEquals(0f, tailTranslation(sign, -sign * 0.4f, 0f), 0f)
            assertEquals(0f, tailTranslation(sign * 2, sign * 0.4f, 0f), 0f)
            assertEquals(0f, tailTranslation(0, sign * 0.4f, 0f), 0f)
        }
    }

    @Test fun finalPixelsNeverReverseOrChangeTheEndpoint() {
        for (sign in listOf(-1, 1)) {
            var actual = 0
            var displayed = 0f
            for ((step, delta) in listOf(2 to 1.8f, 1 to 0.9f, 1 to 0.7f, 0 to 0.53f,
                1 to 0.38f, 0 to 0.24f, 0 to 0.17f, 1 to 0.1f, 0 to 0f)) {
                actual += step * sign
                val next = actual + tailTranslation(step * sign, delta * sign, 0f)
                assertTrue((next - displayed) * sign >= 0f)
                assertTrue(kotlin.math.abs(next - actual) <= 0.5f)
                displayed = next
            }
            assertEquals(actual.toFloat(), displayed, 0f)
        }
    }
}
