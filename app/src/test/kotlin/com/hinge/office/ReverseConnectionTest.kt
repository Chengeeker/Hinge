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
        peers["desktop"] = construct("NativePeerConfig", "desktop", address, 52831, false)
        trust = File(context.filesDir, "trust_store.json")
        trust.writeText("""[{"deviceId":"desktop","trustState":"trusted"}]""")
    }

    @After fun tearDown() {
        try { broker.stop() } finally {
            scheduler.shutdownNow()
            gate.countDown()
        }
    }

    @Test fun fileWakeAfterLongIdleReplacesBackoffWithoutAnExistingSocketOrModule() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        assertFalse(HingeStandby.loaded)
        assertFalse(HingeStandby.persistentNotificationEnabled(context))
        assertFalse(HingeStandby.overlayKeepAliveEnabled(context))
        // An unbound listener sentinel keeps requestWake from opening a real port.
        ReflectionHelpers.setField(broker, "listener", java.net.ServerSocket())
        broker.enterLowPowerStandby()
        ShadowSystemClock.advanceBy(Duration.ofHours(8))
        val retry = scheduler.schedule(Runnable {}, 120, TimeUnit.SECONDS)
        pending["desktop"] = retry
        broker.requestWake(HingeCompanionManager.BLE_WAKE_REASON)
        assertTrue(retry.isCancelled)
        assertTrue(pending.getValue("desktop").getDelay(TimeUnit.MILLISECONDS) <= 0)
        broker.disconnectDevice("desktop")
        broker.requestWake(HingeCompanionManager.BT_WAKE_REASON)
        assertFalse(pending.containsKey("desktop"))
        assertTrue(broker.isManuallyDisconnected("desktop"))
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

    @Test fun reopeningTheActivityDoesNotUndoAManualDisconnect() {
        // Supply an unbound socket so configure does not bind a real port.
        java.net.ServerSocket().use { listener ->
            ReflectionHelpers.setField(broker, "listener", listener)
            broker.disconnectDevice("DESKTOP")
            assertTrue(broker.configure(mapOf("deviceId" to "phone", "name" to "Phone")))
            broker.requestReverseConnection("phone", "desktop", address)
            assertTrue(broker.isManuallyDisconnected("desktop"))
            assertTrue(pending.isEmpty())
        }
    }

    @Test fun theNetworkNeverRequestsInputOrResumesASuppressedAutomaticSession() {
        assertTrue(canReplyToReverseRequest(false, false, false, false, true))
        assertTrue(canReplyToReverseRequest(true, true, false, false, false))
        assertFalse(canReplyToReverseRequest(true, true, false, false, true))
        assertFalse(canReplyToReverseRequest(true, false, false, false, false))
        for (automatic in listOf(true, false)) {
            assertFalse(canReplyToReverseRequest(automatic, true, true, false, false))
            assertFalse(canReplyToReverseRequest(automatic, true, false, true, false))
        }
        broker.disconnectDevice("DESKTOP")
        assertTrue(broker.isManuallyDisconnected("desktop"))
    }

    @Test fun anUpgradeKeepsEndpointsButDropsLegacyRemoteCodesAndUnverifiedReconnects() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val prefs = context.getSharedPreferences("native_connection_service", Context.MODE_PRIVATE)
        prefs.edit().putString("local_pairing_code", "654321").putString("peer_configs", """
            [{"deviceId":"desktop","address":"$address","port":52831,"remotePairingCode":"123456"},
             {"deviceId":"other","address":"192.0.2.11","port":52839,"remotePairingCode":""}]
        """.trimIndent()).commit()
        ReflectionHelpers.getField<MutableMap<String, Any>>(broker, "peerConfigs").clear()
        ReflectionHelpers.callInstanceMethod<Unit>(broker, "loadPeerConfigs")
        val stored = prefs.getString("peer_configs", "")!!
        assertFalse(stored.contains("remotePairingCode"))
        assertFalse(stored.contains("123456"))
        assertEquals("654321", prefs.getString("local_pairing_code", ""))
        val rows = org.json.JSONArray(stored)
        val routes = (0 until rows.length()).map { rows.getJSONObject(it) }.associateBy { it.getString("deviceId") }
        assertEquals(52839, routes.getValue("other").getInt("port"))
        assertEquals(address, routes.getValue("desktop").getString("address"))
        assertTrue(routes.getValue("desktop").getBoolean("pairingRequired"))
        broker.requestReverseConnection("phone", "desktop", address)
        assertTrue(pending.isEmpty())
        assertFalse(broker.canAutoConnect("desktop", true))
        assertTrue(broker.canAutoConnect("other", false))
        val codes = ReflectionHelpers.getField<MutableMap<String, String>>(broker, "confirmedCodes")
        codes["desktop"] = "123456"
        assertTrue(broker.canAutoConnect("DESKTOP", true))
        assertFalse(broker.canAutoConnect("other", true))
        broker.updateLocalPairingCode("654321")
        assertFalse(broker.canAutoConnect("other", false))
        assertTrue(codes.isEmpty())
    }

    @Test fun healthySessionIsNeitherProbedNorReplaced() {
        val type = Class.forName("com.hinge.office.HingeNativeConnectionBroker\$NativeConnection")
        val connection = type.declaredConstructors.single { it.parameterCount == 10 }
            .apply { isAccessible = true }
            .newInstance(broker, "session", null, address, 52831, false, "", false, false, "")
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
