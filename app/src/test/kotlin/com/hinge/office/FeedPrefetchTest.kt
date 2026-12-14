package com.hinge.office

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FeedPrefetchTest {
    @Test fun bothDirectionsRetainFastAndNearEdgeWork() {
        for (sign in listOf(-1f, 1f)) {
            assertTrue(deferFeedPrefetch(sign * 0.6f, 200))
            assertTrue(deferFeedPrefetch(sign * 2f, 33))
            assertFalse(deferFeedPrefetch(sign * 2f, 32))
            assertFalse(deferFeedPrefetch(sign * 3f, 300))
            assertFalse(deferFeedPrefetch(sign, -1))
        }
    }
}
