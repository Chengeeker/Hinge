package com.hinge.office

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock
import org.robolectric.util.ReflectionHelpers
import java.io.File
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class ReverseConnectionTest {
    private lateinit var broker: HingeNativeConnectionBroker
    private lateinit var trust: File
    private val address = "192.0.2.10"
    private lateinit var scheduler: ScheduledThreadPoolExecutor
    private val gate = CountDownLatch(1)
    private val pending: MutableMap<String, ScheduledFuture<*>>
        get() = ReflectionHelpers.getField(broker, "reconnectFutures")

    @Before fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        broker = HingeNativeConnectionBroker(context) { fail("A hint cannot activate a session") }
        // Hold all scheduled tasks. The test never opens a network connection.
        scheduler = ReflectionHelpers.getField(broker, "scheduler")
        repeat(scheduler.corePoolSize) {
            scheduler.execute { try { gate.await() } catch (_: InterruptedException) {} }
        }
        ReflectionHelpers.getField<AtomicBoolean>(broker, "started").set(true)
        fun construct(type: String, vararg args: Any): Any =
            Class.forName("com.hinge.office.$type").declaredConstructors.single { it.parameterCount == args.size }
                .apply { isAccessible = true }.newInstance(*args)
        ReflectionHelpers.setField(broker, "identity", construct("NativeIdentity", "phone", "Phone", "", ""))
        val peers = ReflectionHelpers.getField<MutableMap<String, Any>>(broker, "peerConfigs")
        peers["desktop"] = construct("NativePeerConfig", "desktop", address, 52831, "")
        trust = File(context.filesDir, "trust_store.json")
        trust.writeText("""[{"deviceId":"desktop","trustState":"trusted"}]""")
    }

    @After fun tearDown() {
        try { broker.stop() } finally {
            scheduler.shutdownNow()
            gate.countDown()
        }
    }

    @Test fun advancesOnlyTheKnownTargetAndDeduplicatesBursts() {
        val retry = scheduler.schedule(Runnable {}, 120, TimeUnit.SECONDS)
        pending["desktop"] = retry
        broker.requestReverseConnection("other", "desktop", address)
        broker.requestReverseConnection("phone", "unknown", address)
        broker.requestReverseConnection("phone", "desktop", "192.0.2.11")
        assertSame(retry, pending["desktop"])
        broker.requestReverseConnection("phone", "desktop", address)
        assertTrue(retry.isCancelled)
        val now = checkNotNull(pending["desktop"])
        assertTrue(now.getDelay(TimeUnit.MILLISECONDS) <= 0)
        broker.requestReverseConnection("phone", "desktop", address)
        assertSame(now, pending["desktop"])
        ShadowSystemClock.advanceBy(Duration.ofSeconds(9))
        broker.requestReverseConnection("phone", "desktop", address)
        assertNotSame(now, pending["desktop"])
    }

    @Test fun knownAddressWithoutCommittedTrustOrAfterManualDisconnectIsIgnored() {
        trust.writeText("""[{"deviceId":"desktop","trustState":"pending"}]""")
        broker.requestReverseConnection("phone", "desktop", address)
        assertTrue(pending.isEmpty())
        ShadowSystemClock.advanceBy(Duration.ofSeconds(9))
        trust.writeText("""[{"deviceId":"desktop","trustState":"trusted"}]""")
        broker.disconnectDevice("desktop")
        broker.requestReverseConnection("phone", "desktop", address)
        assertTrue(pending.isEmpty())
        assertTrue(broker.isManuallyDisconnected("desktop"))
    }

    @Test fun healthySessionIsNeitherProbedNorReplaced() {
        val type = Class.forName("com.hinge.office.HingeNativeConnectionBroker\$NativeConnection")
        val connection = type.declaredConstructors.single { it.parameterCount == 9 }
            .apply { isAccessible = true }
            .newInstance(broker, "session", null, address, 52831, false, "", false, "")
        ReflectionHelpers.setField(connection, "state", "connected")
        ReflectionHelpers.setField(connection, "isReady", true)
        val live = ReflectionHelpers.getField<MutableMap<String, Any>>(broker, "connections")
        live["session"] = connection
        broker.requestReverseConnection("phone", "desktop", address)
        assertTrue(pending.isEmpty())
        assertEquals("connected", broker.connectionState("session"))
        assertSame(connection, live["session"])
    }
}
