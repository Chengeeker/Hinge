package com.hinge.office

import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

class PhoneDirectReleaseTest {
    private val group = DirectGroup("DIRECT-93-release", "only for tests")
    private val owner = DirectIdentity(group.name, true, "p2p-wlan0-2")
    private fun host() = DirectAttempt(group, true).apply { accepted = true; established = owner }

    @Test(timeout = 5_000) fun lateHostCreationAndRemovalBothNeedLiveGroupChecks() = runBlocking<Unit> {
        val attempt = DirectAttempt(group, true)
        val reply = attempt.track { }
        var reads = 0
        var removals = 0
        val result = async(start = CoroutineStart.UNDISPATCHED) {
            attempt.release(
                current = { when (++reads) {
                    1 -> null // accepted before group formation
                    2, 3 -> owner // still present even after removal was acknowledged
                    else -> null
                } },
                remove = { removals++ },
                cancel = { error("cannot cancel a host") },
            )
        }
        assertEquals(0, reads)
        reply(null)
        assertTrue(result.await())
        assertEquals(4, reads)
        assertEquals(1, removals)
    }

    @Test fun obsoleteCallbacksCannotAuthorizeRemovalAfterRejectedRetry() = runBlocking<Unit> {
        val attempt = DirectAttempt(group, true)
        val first = attempt.track { }
        first(1)
        val next = attempt.track { }
        first(null)
        next(2)
        next(null)
        assertTrue(attempt.release({ error("rejected") }, { error("remove") }, { error("cancel") }))
        assertFalse(attempt.accepted)
    }

    @Test fun rotatedGroupsAndRedactedIdentitiesDoNotAuthorizeRemoval() = runBlocking<Unit> {
        for (replacement in listOf(owner.copy(name = "DIRECT-20-new"), owner.copy(hosting = false),
            owner.copy(iface = "p2p-wlan0-3"))) {
            assertTrue(host().release({ replacement }, { error("remove") }, { error("cancel") }))
        }
        for (partial in listOf(owner.copy(name = null), owner.copy(iface = null))) {
            assertFalse(host().release({ partial }, { error("remove") }, { error("cancel") }))
            val forming = DirectAttempt(group, true).apply { accepted = true }
            assertFalse(forming.release({ partial }, { error("remove") }, { error("cancel") }))
        }
    }

    @Test fun timeoutDoesNotRepeatRemovalAndLaterChecksAreReadOnly() = runBlocking<Unit> {
        val attempt = host()
        var removes = 0
        assertNull(withTimeoutOrNull(150) {
            attempt.release({ owner }, { removes++ }, { error("cancel") })
        })
        assertEquals(1, removes)
        assertFalse(attempt.expected.gone(owner))
        assertTrue(attempt.expected.gone(null))
        assertTrue(attempt.expected.gone(owner.copy(name = "DIRECT-12-system")))
    }

    @Test fun clientCancellationRechecksGroupBeforeAnyRemoval() = runBlocking<Unit> {
        val attempt = DirectAttempt(group, false).apply { accepted = true }
        var active: DirectIdentity? = null
        assertTrue(attempt.release({ active }, { error("cannot remove replacement") }) {
            active = owner.copy(name = "DIRECT-12-other", hosting = false)
            false
        })
        assertNotNull(active)
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class PhoneDirectReleaseLifecycleTest {
    @Test fun cancelledHandoffWaiterCannotCancelCleanupOrLaterWaiters() = runBlocking<Unit> {
        val link = PhoneDirect(ApplicationProvider.getApplicationContext())
        val waiter = async(start = CoroutineStart.UNDISPATCHED) { link.awaitRelease() }
        assertFalse(waiter.isCompleted)
        waiter.cancelAndJoin()
        val next = async(start = CoroutineStart.UNDISPATCHED) { link.awaitRelease() }
        link.close()
        link.close()
        assertTrue(next.await())
        assertTrue(link.awaitRelease())
    }
}
