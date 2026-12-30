package com.hinge.office

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkInfo
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import androidx.test.core.app.ApplicationProvider
import java.io.ByteArrayOutputStream
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketAddress
import java.nio.ByteBuffer
import java.time.Duration
import java.util.UUID
import java.util.concurrent.ExecutorService
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNetwork
import org.robolectric.shadows.ShadowNetworkCapabilities
import org.robolectric.shadows.ShadowNetworkInfo
import org.robolectric.shadows.ShadowSystemClock
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28, 35], application = android.app.Application::class)
class BackgroundConnectionTest {
    private lateinit var service: HingeForegroundService
    private lateinit var broker: HingeNativeConnectionBroker
    private lateinit var power: PowerManager
    private var activeNotifications = 0
    private val connections = mutableListOf<Any>()

    @Before fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        power = context.getSystemService(PowerManager::class.java)
        service = Robolectric.buildService(HingeForegroundService::class.java).get()
        broker = HingeNativeConnectionBroker(context) { activeNotifications++ }
        set(service, "nativeConnectionBroker", broker)
        ShadowSystemClock.advanceBy(Duration.ofSeconds(1))
    }

    @After fun tearDown() {
        connections.forEach { cancelHeartbeat(it) }
        service.onDestroy()
        listOf("executor", "bridgeWriteExecutor", "scheduler").forEach {
            get<ExecutorService>(broker, it).shutdownNow()
        }
    }

    @Test fun receiveCoreRecoversTemporaryPortConflictWithoutReopeningTheApp() {
        val port = ServerSocket(0).use { busy ->
            set(broker, "listenPort", busy.localPort)
            broker.start()
            assertEquals(false, broker.listenerStatus()["listening"])
            assertEquals(true, broker.listenerStatus()["retrying"])
            busy.localPort
        }
        awaitListener()
        Socket("127.0.0.1", port).use { client ->
            client.soTimeout = 3_000
            assertTrue("The recovered socket must accept a new session", client.getInputStream().read() >= 0)
        }
        assertNull(broker.listenerStatus()["error"])
        assertEquals(false, broker.listenerStatus()["retrying"])
    }

    @Test fun receiveCoreNetworkSwitchDiscardsAnOlderRetryAndKeepsTheNewListener() {
        val retry = ServerSocket(0).use { busy ->
            set(broker, "listenPort", busy.localPort)
            broker.start()
            get<ScheduledFuture<*>>(broker, "listenerRetry")
        }
        broker.onPhysicalNetworkAvailable(ShadowNetwork.newInstance(123))
        awaitListener()
        val current = get<ServerSocket>(broker, "listener")
        assertTrue(retry.isDone)
        broker.revalidateForegroundSessions()
        assertSame(current, get<ServerSocket>(broker, "listener"))
        assertFalse(current.isClosed)
        assertEquals(false, broker.listenerStatus()["retrying"])
    }

    @Test fun receiveCoreStoppingServiceCancelsScheduledBind() {
        ServerSocket(0).use { busy ->
            set(broker, "listenPort", busy.localPort)
            broker.start()
            val pending = get<ScheduledFuture<*>>(broker, "listenerRetry")
            broker.stop()
            assertTrue(pending.isDone)
        }
        assertEquals(false, broker.listenerStatus()["listening"])
        assertEquals(false, broker.listenerStatus()["retrying"])
        assertNull(broker.listenerStatus()["error"])
    }

    private fun awaitListener() {
        repeat(150) {
            if (broker.listenerStatus()["listening"] == true) return
            Thread.sleep(20)
        }
        fail("Listener did not recover: ${broker.listenerStatus()}")
    }

    @Test fun screenOffKeepsResponsiveSessionAndWakeLockBeyondIdleWindow() {
        shadowOf(power).setIsInteractive(false)
        val connection = connection()
        acquireCpuWakeLock(0L)
        ShadowSystemClock.advanceBy(Duration.ofMinutes(10))
        call(service, "evaluateLowPowerStandby")
        assertFalse(get<Boolean>(service, "lowPowerStandby"))
        assertTrue(get<PowerManager.WakeLock>(service, "cpuWakeLock").isHeld)
        assertTrue(broker.hasActiveWork())

        // A truly unresponsive peer must not pin a wake lock forever.
        set(connection, "state", "suspended")
        assertFalse(broker.hasActiveWork())
        ShadowSystemClock.advanceBy(Duration.ofSeconds(91))
        call(service, "evaluateLowPowerStandby")
        assertTrue(get<Boolean>(service, "lowPowerStandby"))
        assertNull(get<PowerManager.WakeLock?>(service, "cpuWakeLock"))
    }

    @Test @Config(sdk = [35])
    fun standbyUpgradeRetiresOnlyTheOverlayAndPreservesTheHelperContract() {
        val activity = Robolectric.buildActivity(MainActivity::class.java).get()
        val raw = service.getSharedPreferences("app_settings", Context.MODE_PRIVATE)
        for (oldValue in listOf(true, false)) {
            raw.edit().putBoolean("persistent_notification_enabled", true)
                .putBoolean("overlay_keep_alive_enabled", oldValue)
                .putBoolean("floating_capsule_navigation", true).commit()
            val expected = raw.all - "overlay_keep_alive_enabled"
            val snapshot = ReflectionHelpers.callInstanceMethod<android.os.Bundle>(HingeStandby, "snapshot",
                ReflectionHelpers.ClassParameter.from(Context::class.java, service))
            assertTrue(snapshot.getBoolean("persistent"))
            assertTrue(snapshot.containsKey("overlay"))
            assertFalse(snapshot.getBoolean("overlay", true))
            repeat(2) {
                val loaded = call(activity, "loadSettings") as Map<*, *>
                assertFalse(loaded.containsKey("overlayKeepAliveEnabled"))
                assertEquals(true, loaded["floatingCapsuleNavigation"])
                assertEquals(expected, raw.all)
            }
        }
    }

    @Test @Config(sdk = [35])
    fun standbyReleasesLocksAndResumesWithoutPersistentNotification() {
        val settings = service.getSharedPreferences("app_settings", Context.MODE_PRIVATE)
        settings.edit().putBoolean("persistent_notification_enabled", false).commit()
        val before = settings.all.toMap()
        assertFalse(HingeStandby.loaded)
        assertFalse(HingeStandby.active)
        try {
            HingeStandby.registered(HingeWakeProtocol.FILTER_DATA + byteArrayOf(1,1,2,3,4,5,6,7,8))
            assertEquals(30_000L, HingeStandby.windowMs)
            shadowOf(power).setIsInteractive(false)
            acquireCpuWakeLock(0L)
            service.setActivityForeground(false)
            ShadowSystemClock.advanceBy(Duration.ofSeconds(31))
            call(service, "evaluateLowPowerStandby")
            assertTrue(service.inStandby())
            assertNull(get<PowerManager.WakeLock?>(service, "cpuWakeLock"))
            assertEquals(false, call(service, "persistentNotificationEnabled"))
            HingeForegroundService.current = service
            assertFalse(service.receiveCompanionWake("untrusted"))
            assertTrue(service.inStandby())
            service.setActivityForeground(true)
            assertFalse(service.inStandby())
            assertEquals(before, settings.all)
        } finally {
            HingeStandby.registered(null)
        }
    }

    @Test @Config(sdk = [35])
    fun standbyRequiresLiveLoadAndRestoresNotificationPreference() {
        val raw = service.getSharedPreferences("app_settings", Context.MODE_PRIVATE)
        raw.edit().putBoolean("persistent_notification_enabled", true).commit()
        val before = raw.all.toMap()
        val policy = service.getSharedPreferences("standby_module", Context.MODE_PRIVATE)
        policy.edit().putBoolean("enabled", true).commit()
        assertFalse(HingeStandby.loaded)
        assertFalse(HingeStandby.setEnabled(service, true))
        assertFalse(HingeSystemWakeReceiver.hasConsent(service))
        assertFalse(HingeStandby.active)
        assertTrue(HingeStandby.persistentNotificationEnabled(service))

        ReflectionHelpers.setStaticField(HingeStandby::class.java, "loaded", true)
        HingeForegroundService.current = service
        set(service, "lowPowerStandby", true)
        broker.enterLowPowerStandby()
        try {
            assertTrue(HingeStandby.setEnabled(service, true))
            assertTrue(HingeStandby.active)
            assertTrue(HingeSystemWakeReceiver.hasConsent(service))
            assertFalse(HingeStandby.persistentNotificationEnabled(service))
            assertNull(get<Any?>(service, "standbyCheckRunnable"))
            assertEquals(before, raw.all)
            val payload = HingeWakeProtocol.FILTER_DATA + byteArrayOf(1,1,2,3,4,5,6,7,8)
            HingeStandby.registered(payload)
            assertTrue(HingeStandby.armed)
            assertTrue(HingeStandby.setEnabled(service, false))
            HingeStandby.registered(payload) // Late callback from the host's normal scan.
            assertTrue(HingeStandby.loaded)
            assertFalse(HingeStandby.active)
            assertFalse(HingeSystemWakeReceiver.hasConsent(service))
            assertTrue(HingeStandby.armed)
            assertEquals(30_000L, HingeStandby.windowMs)
            HingeStandby.registered(null)
            assertEquals(90_000L, HingeStandby.windowMs)
            assertTrue(HingeStandby.persistentNotificationEnabled(service))
            assertTrue(service.inStandby())
            assertNull(get<PowerManager.WakeLock?>(service, "cpuWakeLock"))
            assertNull(get<Any?>(service, "standbyCheckRunnable"))
            assertEquals(before, raw.all)
        } finally {
            HingeStandby.setEnabled(service, false)
            ReflectionHelpers.setStaticField(HingeStandby::class.java, "loaded", false)
        }
    }

    @Test @Config(sdk = [35])
    fun standbyScanLossRestoresOnlyExtendedRetries() {
        ReflectionHelpers.setStaticField(HingeStandby::class.java, "loaded", true)
        HingeForegroundService.current = service
        try {
            assertTrue(HingeStandby.setEnabled(service, true))
            HingeStandby.registered(HingeWakeProtocol.FILTER_DATA + byteArrayOf(1,1,2,3,4,5,6,7,8))
            val scheduler = get<ScheduledExecutorService>(broker, "scheduler")
            val timers = get<MutableMap<String, ScheduledFuture<*>>>(broker, "reconnectFutures")
            val peers = get<MutableMap<String, Any>>(broker, "peerConfigs")
            val constructor = Class.forName("com.hinge.office.NativePeerConfig")
                .declaredConstructors.single().apply { isAccessible = true }
            for (id in listOf("fast", "slow", "manual")) {
                peers[id] = constructor.newInstance(id, "127.0.0.1", 52831, false)
            }
            get<AtomicBoolean>(broker, "started").set(true)
            broker.disconnectDevice("manual")
            val fast = scheduler.schedule(Runnable {}, 30L, TimeUnit.SECONDS)
            val slow = scheduler.schedule(Runnable {}, 120L, TimeUnit.SECONDS)
            timers["fast"] = fast
            timers["slow"] = slow
            timers["manual"] = scheduler.schedule(Runnable {}, 120L, TimeUnit.SECONDS)
            assertTrue(HingeStandby.setEnabled(service, false))
            assertSame(slow, timers["slow"])
            assertFalse(slow.isCancelled)
            HingeStandby.registered(null)
            assertSame(fast, timers["fast"])
            assertTrue(slow.isCancelled)
            assertTrue(timers.getValue("slow").getDelay(TimeUnit.MILLISECONDS) in 1L..60_000L)
            assertTrue(broker.isManuallyDisconnected("manual"))
            assertFalse(timers.containsKey("manual"))
        } finally {
            HingeStandby.setEnabled(service, false)
            ReflectionHelpers.setStaticField(HingeStandby::class.java, "loaded", false)
        }
    }

    @Test fun receiveCoreProtectsOriginalAndReturnsOnlyThePublishedName() {
        val session = connection()
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val directory = File(ctx.filesDir, UUID.randomUUID().toString()).apply { mkdirs() }
        ctx.getSharedPreferences("app_settings", Context.MODE_PRIVATE).edit()
            .putString("image_storage_path", directory.absolutePath).commit()
        val original = File(directory, "same.jpg").apply { writeText("original") }
        val group = UUID.randomUUID().toString()
        fun invoke(method: String, data: ByteArray) = ReflectionHelpers.callInstanceMethod<Boolean>(
            broker, method, ReflectionHelpers.ClassParameter.from(session.javaClass, session),
            ReflectionHelpers.ClassParameter.from(ByteArray::class.java, data))
        val data = "received".toByteArray()
        for (valid in listOf(false, true)) {
            val id = UUID.randomUUID()
            val offer = JSONObject().put("transferId", id.toString()).put("fileName", "same.jpg")
                .put("batchId", group).put("fileSize", data.size).put("requireSaveResult", true)
            assertTrue(invoke("handleIncomingOffer", offer.toString().toByteArray()))
            val chunk = ByteBuffer.allocate(28 + data.size).putLong(id.mostSignificantBits).putLong(id.leastSignificantBits)
                .putInt(0).putLong(0).put(data).array()
            assertTrue(invoke("handleIncomingChunk", chunk))
            val digest = java.security.MessageDigest.getInstance("SHA-256").digest(data).joinToString("") { "%02x".format(it) }
            val completion = JSONObject().put("transferId", id.toString()).put("sha256", if (valid) digest else "bad")
            assertTrue(invoke("handleIncomingComplete", completion.toString().toByteArray()))
            assertEquals("original", original.readText())
            val receipt = broker.pendingTransferReceipts().last { it.text("transferId") == id.toString() }
            assertEquals(group, receipt.text("batchId"))
            assertEquals(if (valid) "file_received" else "file_transfer_failed", receipt.text("event"))
            if (valid) {
                assertEquals("same (1).jpg", receipt.text("name"))
                assertArrayEquals(data, File(receipt.text("path")).readBytes())
            } else assertEquals(1, directory.listFiles()!!.size)
            val frames = get<ByteArrayOutputStream>(session, "output").toString("UTF-8")
            assertTrue(frames.contains("\"success\":$valid"))
        }
    }

    @Test fun receiveCoreQueueCancellationAndRestartNeverReplayAnAmbiguousSend() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val pending = get<MutableMap<String, Any>>(broker, "queuedTasks")
        fun enqueue(source: File) = broker.enqueueFile(source.path, "photo.jpg", "image/jpeg", "pc", true, "书房电脑", "batch").text("taskId")
        val first = File.createTempFile("share-", ".jpg", ctx.cacheDir)
        val second = File.createTempFile("share-", ".jpg", ctx.cacheDir)
        val a = enqueue(first)
        val b = enqueue(second)
        assertEquals(setOf(a, b), broker.waitingTransferRows().map { it.text("taskId") }.toSet())
        assertTrue(broker.cancelQueuedTransfer(a))
        assertFalse(first.exists())
        assertFalse(broker.cancelQueuedTransfer(a))
        assertTrue(second.exists())
        val active = get<MutableSet<String>>(broker, "activeTasks")
        active.add(b)
        assertTrue(broker.waitingTransferRows().isEmpty())
        assertFalse(broker.cancelQueuedTransfer(b))
        val third = File.createTempFile("share-", ".jpg", ctx.cacheDir)
        val fourth = File.createTempFile("share-", ".jpg", ctx.cacheDir)
        val c = enqueue(third)
        val d = enqueue(fourth)
        assertEquals(2, broker.cancelQueuedTransfers(setOf(a, b, c, d)))
        assertTrue(second.exists())
        assertFalse(third.exists() || fourth.exists())
        assertEquals(setOf(b), pending.keys)
        active.remove(b)
        val file = get<File>(pending.getValue(b), "taskFile")
        assertTrue(file.renameTo(File(file.parentFile, "$b.confirming")))
        pending.clear()
        call(broker, "loadPendingTasks")
        assertTrue(pending.isEmpty())
        assertFalse(second.exists())
        val records = broker.pendingTransferReceipts()
        assertEquals("transfer_cancelled", records.last { it.text("taskId") == a }.text("event"))
        val result = records.last { it.text("taskId") == b }
        assertEquals("transfer_unconfirmed", result.text("event"))
        assertEquals("书房电脑", result.text("deviceName"))
        assertEquals("batch", result.text("batchId"))
        assertTrue(result.text("localFilePath").isEmpty())
    }

    @Test fun receiveCoreWaitsForTheRightSaveResultAndSupportsOlderComputers() {
        val session = connection()
        val other = connection()
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val protocol = Class.forName("com.hinge.office.NativeProtocolFrame").declaredConstructors.single()
            .apply { isAccessible = true }
        val peer = Class.forName("com.hinge.office.NativePeer").declaredConstructors.single().apply { isAccessible = true }
        fun reply(connection: Any, type: Int, body: JSONObject) {
            val frame = protocol.newInstance(1, type, ByteArray(16), 0L, ByteArray(16), body.toString().toByteArray())
            ReflectionHelpers.callInstanceMethod<Any?>(broker, "onFrame",
                ReflectionHelpers.ClassParameter.from(connection.javaClass, connection),
                ReflectionHelpers.ClassParameter.from(frame.javaClass, frame))
        }
        for (mode in listOf("completed", "sent", "rejected", "unconfirmed", "declined", "writeFailed")) {
            val capabilities = if (mode == "sent") emptyList() else listOf("file-save-result-v1")
            set(session, "peer", peer.newInstance("pc", "电脑", "", "", "windows", capabilities, false, 1024 * 1024))
            val source = File.createTempFile("share-", ".txt", ctx.cacheDir).apply { writeText("hello") }
            val id = broker.enqueueFile(source.path, "note.txt", "text/plain", "pc", true, "电脑").text("taskId")
            val task = get<MutableMap<String, Any>>(broker, "queuedTasks").getValue(id)
            val pending = get<MutableMap<String, java.util.concurrent.CompletableFuture<*>>>(broker, "transferWaiters")
            val output = object : ByteArrayOutputStream() {
                override fun write(data: ByteArray, offset: Int, length: Int) {
                    val type = ByteBuffer.wrap(data, offset + 6, 2).short.toInt()
                    if (type == 0x30) {
                        val request = JSONObject(String(data, offset + 52, length - 52))
                        assertEquals(mode != "sent", request.optBoolean("requireSaveResult"))
                        if (mode == "declined") {
                            reply(session, 0x31, JSONObject().put("transferId", id).put("accepted", false).put("reason", "空间不足"))
                        } else {
                            reply(session, 0x38, JSONObject().put("transferId", id).put("success", true))
                            reply(session, 0x31, JSONObject().put("transferId", id).put("accepted", true))
                        }
                    } else if (type == 0x33 && mode == "writeFailed") {
                        reply(session, 0x38, JSONObject().put("transferId", id).put("success", false).put("error", "写入失败"))
                    } else if (type == 0x34 && mode != "sent") {
                        val waiter = pending.getValue("test-0:save:$id")
                        val result = JSONObject().put("transferId", id).put("success", mode == "completed")
                        reply(other, 0x38, result)
                        reply(session, 0x38, JSONObject().put("transferId", "different").put("success", true))
                        assertFalse(waiter.isDone)
                        if (mode == "unconfirmed") waiter.completeExceptionally(java.io.IOException("lost"))
                        else reply(session, 0x38, result)
                    }
                }
            }
            set(session, "output", output)
            ReflectionHelpers.callInstanceMethod<Any?>(broker, "transferTask",
                ReflectionHelpers.ClassParameter.from(task.javaClass, task),
                ReflectionHelpers.ClassParameter.from(session.javaClass, session))
            val receipt = broker.pendingTransferReceipts().last { it.text("taskId") == id }
            if (mode in setOf("declined", "writeFailed")) {
                assertEquals("transfer_rejected", receipt.text("event"))
                assertEquals(if (mode == "declined") "空间不足" else "写入失败", receipt.text("error"))
                assertTrue(get<Map<String, Any>>(broker, "taskRetryFutures").isEmpty())
            } else assertEquals("transfer_$mode", receipt.text("event"))
            assertTrue(receipt.text("localFilePath").isEmpty())
            assertFalse(source.exists())
            assertTrue(pending.isEmpty())
        }
    }

    @Test fun receiveCoreGuardsCommitUntilReceiptIsRecorded() {
        val finishing = get<MutableSet<String>>(broker, "finalizingReceipts")
        finishing.add("commit")
        assertTrue(broker.hasActiveWork())
        assertTrue("lan-commit" in broker.activeTransferHistoryIds())
        call(service, "evaluateLowPowerStandby")
        assertFalse(service.inStandby())
        finishing.clear()
        assertFalse("lan-commit" in broker.activeTransferHistoryIds())
        ShadowSystemClock.advanceBy(Duration.ofSeconds(91))
        call(service, "evaluateLowPowerStandby")
        assertTrue(service.inStandby())
    }

    @Test fun receiveCoreSleepsWithoutPollingAndRestartsWhenUiReturns() {
        HingeForegroundService.current = service
        assertFalse(HingeStandby.active)
        call(service, "startStandbyMonitor")
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(16))
        assertTrue(service.inStandby())
        assertNull(get<Any?>(service, "standbyCheckRunnable"))
        service.setActivityForeground(true)
        assertFalse(service.inStandby())
        assertNotNull(get<Any?>(service, "standbyCheckRunnable"))
    }

    @Test fun idleWithoutSessionCanStillSleepButActiveSendCannot() {
        shadowOf(power).setIsInteractive(false)
        val tasks = get<MutableSet<String>>(broker, "activeTasks")
        tasks.add("sending")
        call(service, "evaluateLowPowerStandby")
        assertFalse(get<Boolean>(service, "lowPowerStandby"))
        tasks.clear()
        ShadowSystemClock.advanceBy(Duration.ofSeconds(91))
        call(service, "evaluateLowPowerStandby")
        assertTrue(get<Boolean>(service, "lowPowerStandby"))
    }

    @Test fun delayedFirstTickAfterSleepProbesBeforeDisconnecting() {
        val connection = connection()
        ShadowSystemClock.advanceBy(Duration.ofMinutes(10))
        tick(connection)
        assertFalse(get<Boolean>(connection, "closed"))
        assertEquals("suspended", get<String>(connection, "state"))
        assertTrue(get<ByteArrayOutputStream>(connection, "output").size() > 0)
        ShadowSystemClock.advanceBy(Duration.ofSeconds(16))
        tick(connection)
        assertTrue(get<Boolean>(connection, "closed"))
    }

    @Test fun screenOnAfterShortSleepAlsoGetsRecoveryProbe() {
        val connection = connection()
        shadowOf(power).setIsInteractive(false)
        ShadowSystemClock.advanceBy(Duration.ofSeconds(40))
        tick(connection)
        shadowOf(power).setIsInteractive(true)
        ShadowSystemClock.advanceBy(Duration.ofSeconds(20))
        tick(connection)
        assertFalse(get<Boolean>(connection, "closed"))
        assertEquals("suspended", get<String>(connection, "state"))
    }

    @Test fun continuouslyScheduledForegroundTimeoutIsNotHidden() {
        val connection = connection()
        repeat(10) {
            ShadowSystemClock.advanceBy(Duration.ofSeconds(5))
            tick(connection)
        }
        assertTrue(get<Boolean>(connection, "closed"))
    }

    @Test fun realInboundFrameCompletesRecoveryAndKeepsSessionUsable() {
        val connection = connection()
        ShadowSystemClock.advanceBy(Duration.ofMinutes(10))
        tick(connection)
        receivePong(connection)
        ShadowSystemClock.advanceBy(Duration.ofSeconds(16))
        tick(connection)
        assertEquals("connected", get<String>(connection, "state"))
        assertFalse(get<Boolean>(connection, "closed"))
    }

    @Test fun returningToForegroundHidesOldReadyStateUntilPeerResponds() {
        val connection = connection()
        assertEquals("connected", broker.connectionState("test-0"))
        service.setActivityForeground(true)
        assertEquals("suspended", broker.connectionState("test-0"))
        val probe = get<Any>(connection, "foregroundProbe")
        receivePong(connection)
        expireProbe(connection, probe)
        assertEquals("connected", broker.connectionState("test-0"))
    }

    @Test fun foregroundProbeExpiryRemovesUnresponsiveSession() {
        val connection = connection()
        broker.revalidateForegroundSessions()
        val firstProbe = get<Any>(connection, "foregroundProbe")
        broker.revalidateForegroundSessions()
        expireProbe(connection, firstProbe)
        assertEquals("suspended", broker.connectionState("test-0"))
        expireProbe(connection, get(connection, "foregroundProbe"))
        assertNull(broker.connectionState("test-0"))
    }

    @Test fun repeatedAdbWakeDoesNotPostponeProbeTimeout() {
        val connection = connection()
        broker.revalidateForegroundSessions()
        val probe = get<Any>(connection, "foregroundProbe")
        ReflectionHelpers.callInstanceMethod<Unit>(connection, "probeOnForeground",
            ReflectionHelpers.ClassParameter.from(Boolean::class.javaPrimitiveType!!, false))
        assertSame(probe, get<Any>(connection, "foregroundProbe"))
        expireProbe(connection, probe)
        assertNull(broker.connectionState("test-0"))
    }

    @Test fun networkLossDuringRouteSelectionClosesLateSocketWithoutConnecting() {
        val pending = connection()
        set(pending, "isReady", false)
        set(pending, "state", "connecting")
        broker.onPhysicalNetworkLost(null)
        assertTrue(get<Boolean>(pending, "closed"))

        // Deliver the newly created socket only after the network callback has won the race.
        val client = object : Socket() {
            override fun connect(endpoint: SocketAddress, timeout: Int) {
                fail("A cancelled session must not start a connection")
            }
        }
        ReflectionHelpers.callInstanceMethod<Any?>(pending, "connectAndRun",
            ReflectionHelpers.ClassParameter.from(Socket::class.java, client),
            ReflectionHelpers.ClassParameter.from(InetSocketAddress::class.java, InetSocketAddress("127.0.0.1", 52831)))
        assertTrue(client.isClosed)
        assertNull(get<Socket?>(pending, "socket"))
        assertEquals("disconnected", get<String>(pending, "state"))
    }

    @Test fun hotspotFallbackRequiresOneUnambiguousLocalSubnetWithoutANetwork() {
        fun ip(value: String) = InetAddress.getByName(value) as Inet4Address
        val hotspot = PhoneLink(ip("192.168.43.1"), 24)
        val peer = ip("192.168.43.9")
        assertSame(hotspot, listOf(hotspot).desktopTetherFor(peer))
        assertNull(listOf(hotspot).desktopTetherFor(hotspot.local))
        assertNull(listOf(hotspot).desktopTetherFor(ip("192.168.44.9")))
        assertNull(listOf(hotspot, PhoneLink(ip("192.168.43.2"), 24)).desktopTetherFor(peer))
        assertNull(listOf(PhoneLink(hotspot.local, 24, ShadowNetwork.newInstance(200))).desktopTetherFor(peer))
    }

    @Test fun vpnUsingWifiNeverBecomesADesktopRouteOrBindsTheProcess() {
        val manager = checkNotNull(service.getSystemService(ConnectivityManager::class.java))
        val connectivity = shadowOf(manager)
        connectivity.clearAllNetworks()
        val wifi = ShadowNetwork.newInstance(201)
        val vpn = ShadowNetwork.newInstance(202)
        val wifiCaps = ShadowNetworkCapabilities.newInstance()
        val vpnCaps = ShadowNetworkCapabilities.newInstance()
        shadowOf(wifiCaps).addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
        shadowOf(vpnCaps).addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
        shadowOf(vpnCaps).addTransportType(NetworkCapabilities.TRANSPORT_VPN)
        connectivity.addNetwork(vpn, ShadowNetworkInfo.newInstance(
            NetworkInfo.DetailedState.CONNECTED, ConnectivityManager.TYPE_VPN, 0, true, true))
        connectivity.setNetworkCapabilities(vpn, vpnCaps)
        assertTrue(manager.desktopNetworks().isEmpty())
        connectivity.addNetwork(wifi, ShadowNetworkInfo.newInstance(
            NetworkInfo.DetailedState.CONNECTED, ConnectivityManager.TYPE_WIFI, 0, true, true))
        connectivity.setNetworkCapabilities(wifi, wifiCaps)
        set(service, "lowPowerStandby", true)
        call(service, "registerPhysicalNetworkCallback")
        assertEquals(listOf(wifi), manager.desktopNetworks())
        assertEquals(wifi, get<Network>(service, "boundNetwork"))
        assertNull(manager.boundNetworkForProcess)
        val session = connection()
        val callback = get<ConnectivityManager.NetworkCallback>(service, "networkCallback")
        callback.onCapabilitiesChanged(vpn, vpnCaps)
        callback.onLost(vpn)
        callback.onCapabilitiesChanged(wifi, wifiCaps)
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(get<Boolean>(session, "closed"))
        assertNull(manager.boundNetworkForProcess)
    }

    @Test fun additionalPhysicalNetworkDoesNotDisconnectTheActiveLanSession() {
        val manager = service.getSystemService(ConnectivityManager::class.java)
        val connectivity = shadowOf(manager)
        connectivity.clearAllNetworks()
        val wifi = ShadowNetwork.newInstance(100)
        val ethernet = ShadowNetwork.newInstance(101)
        val wifiCaps = ShadowNetworkCapabilities.newInstance()
        val ethernetCaps = ShadowNetworkCapabilities.newInstance()
        shadowOf(wifiCaps).addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
        shadowOf(ethernetCaps).addTransportType(NetworkCapabilities.TRANSPORT_ETHERNET)
        connectivity.addNetwork(wifi, ShadowNetworkInfo.newInstance(
            NetworkInfo.DetailedState.CONNECTED, ConnectivityManager.TYPE_WIFI, 0, true, true))
        connectivity.setNetworkCapabilities(wifi, wifiCaps)
        set(service, "lowPowerStandby", true) // No real UDP discovery in this callback test.
        call(service, "registerPhysicalNetworkCallback")
        assertEquals(wifi, get<Network>(service, "boundNetwork"))
        val session = connection()

        connectivity.addNetwork(ethernet, ShadowNetworkInfo.newInstance(
            NetworkInfo.DetailedState.CONNECTED, ConnectivityManager.TYPE_ETHERNET, 0, true, true))
        connectivity.setNetworkCapabilities(ethernet, ethernetCaps)
        val callback = get<ConnectivityManager.NetworkCallback>(service, "networkCallback")
        callback.onAvailable(ethernet)
        callback.onCapabilitiesChanged(ethernet, ethernetCaps)
        callback.onCapabilitiesChanged(wifi, wifiCaps)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(wifi, get<Network>(service, "boundNetwork"))
        assertFalse(get<Boolean>(session, "closed"))
        assertEquals("connected", broker.connectionState("test-0"))

        // The system snapshot can still contain the network just reported lost.
        callback.onLost(wifi)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(ethernet, get<Network>(service, "boundNetwork"))
        assertTrue(get<Boolean>(session, "closed"))
    }

    @Test fun foregroundProbeWaitsForReceivingFileUntilProgressStalls() {
        val connection = connection()
        val id = UUID.randomUUID().toString()
        val offer = JSONObject().put("transferId", id).put("fileName", "$id.txt").put("fileSize", 16)
        assertTrue(ReflectionHelpers.callInstanceMethod<Boolean>(
            broker, "handleIncomingOffer",
            ReflectionHelpers.ClassParameter.from(connection.javaClass, connection),
            ReflectionHelpers.ClassParameter.from(ByteArray::class.java, offer.toString().toByteArray()),
        ))
        broker.revalidateForegroundSessions()
        val probe = get<Any>(connection, "foregroundProbe")
        ShadowSystemClock.advanceBy(Duration.ofSeconds(6))
        expireProbe(connection, probe)
        assertSame(probe, get<Any>(connection, "foregroundProbe"))

        call(connection, "noteIncomingTransferProgress")
        ShadowSystemClock.advanceBy(Duration.ofSeconds(25))
        expireProbe(connection, probe)
        assertFalse(get<Boolean>(connection, "closed"))

        ShadowSystemClock.advanceBy(Duration.ofSeconds(6))
        expireProbe(connection, probe)
        assertTrue(get<Boolean>(connection, "closed"))
        call(connection, "finishInterruptedIncomingTransfers")
    }

    @Test fun partialIncomingFrameReportsProgressWithoutAdvancingResumeOffset() {
        val session = connection()
        val id = UUID.randomUUID()
        val offer = JSONObject().put("transferId", id.toString()).put("fileName", "$id.bin").put("fileSize", 16)
        assertTrue(ReflectionHelpers.callInstanceMethod<Boolean>(broker, "handleIncomingOffer",
            ReflectionHelpers.ClassParameter.from(session.javaClass, session),
            ReflectionHelpers.ClassParameter.from(ByteArray::class.java, offer.toString().toByteArray())))
        val transfer = get<Map<String, Any>>(broker, "incomingTransfers").getValue(id.toString())
        val incomplete = ByteBuffer.allocate(36).putLong(id.mostSignificantBits).putLong(id.leastSignificantBits)
            .putInt(0).putLong(0).array()
        val read = ReflectionHelpers.callInstanceMethod<Boolean>(session, "readIncomingChunkPayload",
            ReflectionHelpers.ClassParameter.from(InputStream::class.java, ByteArrayInputStream(incomplete)),
            ReflectionHelpers.ClassParameter.from(ByteArray::class.java, ByteArray(44)))

        assertFalse(read)
        assertTrue(get<Long>(transfer, "lastProgressAtMs") > 0)
        assertEquals(0L, get<Long>(transfer, "bytesReceived"))
        call(session, "finishInterruptedIncomingTransfers")
    }

    @Test fun newConnectedSessionReplacesOldSuspendedDuplicate() {
        val old = connection()
        val fresh = connection()
        val type = Class.forName("com.hinge.office.NativePeer")
        val peer = type.declaredConstructors.single().apply { isAccessible = true }
            .newInstance("windows-peer", "Windows", "", "", "windows", emptyList<String>(), false, 16_777_216)
        set(old, "peer", peer)
        set(fresh, "peer", peer)
        set(old, "state", "suspended")
        broker.javaClass.getDeclaredMethod("removeDuplicateConnections", fresh.javaClass, String::class.java)
            .apply { isAccessible = true }.invoke(broker, fresh, "windows-peer")
        assertTrue(get<Boolean>(old, "closed"))
        assertFalse(get<Boolean>(fresh, "closed"))
        assertEquals("connected", broker.connectionState("test-1"))
    }

    @Test fun ordinaryAppCannotRequestShellWake() {
        val provider = Robolectric.buildContentProvider(HingeDiagnosticsProvider::class.java).create().get()
        assertThrows(SecurityException::class.java) { provider.call("adb_wake", "invalid", null) }
    }

    private fun receivePong(connection: Any) {
        val frameType = Class.forName("com.hinge.office.NativeProtocolFrame")
        val frame = frameType.declaredConstructors.single().apply { isAccessible = true }
            .newInstance(1, 0x0013, ByteArray(16), 0L, ByteArray(16), ByteArray(0))
        set(connection, "lastInboundAt", SystemClock.elapsedRealtime())
        connection.javaClass.getDeclaredMethod("handleFrame", frameType)
            .apply { isAccessible = true }.invoke(connection, frame)
    }

    private fun expireProbe(connection: Any, probe: Any) {
        ReflectionHelpers.callInstanceMethod<Unit>(connection, "expireForegroundProbe",
            ReflectionHelpers.ClassParameter.from(Any::class.java, probe))
    }

    @Test fun newlyAuthenticatedSessionRequestsServiceWakeAndRestartsMissingHeartbeat() {
        val connection = connection()
        broker.enterLowPowerStandby()
        broker.javaClass.getDeclaredMethod("onConnectionReady", connection.javaClass)
            .apply { isAccessible = true }.invoke(broker, connection)
        assertEquals(1, activeNotifications)
        assertNull(get<ScheduledFuture<*>?>(connection, "heartbeatFuture"))
        broker.exitLowPowerStandby()
        assertNotNull(get<ScheduledFuture<*>?>(connection, "heartbeatFuture"))
    }

    @Test fun serviceWakeRestoresLocksAndClearsBothStandbyStates() {
        set(service, "lowPowerStandby", true)
        broker.enterLowPowerStandby()
        ReflectionHelpers.callInstanceMethod<Any?>(service, "activateConnectionWindow",
            ReflectionHelpers.ClassParameter.from(String::class.java, "session_active"),
            ReflectionHelpers.ClassParameter.from(Long::class.javaPrimitiveType!!, 0L))
        assertFalse(get<Boolean>(service, "lowPowerStandby"))
        assertFalse(get<Boolean>(broker, "lowPowerStandby"))
        assertTrue(get<PowerManager.WakeLock>(service, "cpuWakeLock").isHeld)
        assertNotNull(get<Any?>(service, "discoveryBeaconRunnable"))
    }

    @Test fun repeatedBleWakeDoesNotExtendTheLockAndActiveWorkCanTakeOver() {
        acquireCpuWakeLock(30_000L)
        val timedLock = get<PowerManager.WakeLock>(service, "cpuWakeLock")
        assertTrue(timedLock.isHeld)
        assertTrue(get<Boolean>(service, "cpuWakeLockTimed"))
        acquireCpuWakeLock(30_000L)
        assertSame(timedLock, get<PowerManager.WakeLock>(service, "cpuWakeLock"))
        acquireCpuWakeLock(0L)
        assertFalse(timedLock.isHeld)
        assertTrue(get<PowerManager.WakeLock>(service, "cpuWakeLock").isHeld)
        assertFalse(get<Boolean>(service, "cpuWakeLockTimed"))
    }

    @Test fun authenticationIsProtectedButClosedSocketsAreNotActiveWork() {
        val connection = connection()
        set(connection, "isReady", false)
        set(connection, "state", "authenticating")
        assertTrue(broker.hasActiveWork())
        set(connection, "closed", true)
        assertFalse(broker.hasActiveWork())
    }

    @Test fun interruptedFileOfferClearsOnlyTheDisconnectedReceiversTransfer() {
        val disconnected = connection()
        val active = connection()
        val transfers = get<MutableMap<String, Any>>(broker, "incomingTransfers")
        val interruptedId = UUID.randomUUID().toString()
        val activeId = UUID.randomUUID().toString()
        for ((socket, id) in listOf(disconnected to interruptedId, active to activeId)) {
            val offer = JSONObject().put("transferId", id).put("fileName", "$id.txt").put("fileSize", 16)
            assertTrue(
                ReflectionHelpers.callInstanceMethod<Boolean>(
                    broker, "handleIncomingOffer",
                    ReflectionHelpers.ClassParameter.from(socket.javaClass, socket),
                    ReflectionHelpers.ClassParameter.from(ByteArray::class.java, offer.toString().toByteArray()),
                ),
            )
        }
        val incompleteFile = get<File>(transfers.getValue(interruptedId), "tempFile")
        assertTrue(incompleteFile.isFile)

        call(disconnected, "finishInterruptedIncomingTransfers")

        assertEquals(setOf(activeId), transfers.keys)
        assertFalse(incompleteFile.exists())
        assertTrue(broker.readDiagnostics().contains("task=$interruptedId"))
    }

    @Test fun receiveCoreWifiSwitchCancelsTransferRetryBackoffAndReplacesStaleSocket() {
        val oldConn = connection()
        val freshConn = connection()
        val peerClass = Class.forName("com.hinge.office.HingeNativeConnectionBroker\$NativePeer")
        val peer = peerClass.declaredConstructors.single { it.parameterCount == 8 }
            .apply { isAccessible = true }
            .newInstance("pc-wifi", "PC", "", "", "windows", emptyList<String>(), false, 4 * 1024 * 1024)
        set(oldConn, "peer", peer)
        set(freshConn, "peer", peer)
        // Simulate old 2.4G socket created 10 seconds earlier than the fresh 5G socket.
        val now = SystemClock.elapsedRealtimeNanos()
        set(oldConn, "createdAt", now - 10_000_000_000L)
        set(freshConn, "createdAt", now)
        ReflectionHelpers.callInstanceMethod<Unit>(
            broker, "removeDuplicateConnections",
            ReflectionHelpers.ClassParameter.from(freshConn.javaClass, freshConn),
            ReflectionHelpers.ClassParameter.from(String::class.java, "pc-wifi"),
        )
        assertTrue(get<Boolean>(oldConn, "closed"))
        assertFalse(get<Boolean>(freshConn, "closed"))

        // Verify onPhysicalNetworkAvailable(..., forceRebuild = true) clears pending taskRetryFutures.
        val retries = get<MutableMap<String, ScheduledFuture<*>>>(broker, "taskRetryFutures")
        val dummyScheduler = get<java.util.concurrent.ScheduledExecutorService>(broker, "scheduler")
        val pendingRetry = dummyScheduler.schedule({}, 60L, java.util.concurrent.TimeUnit.SECONDS)
        retries["retry-task-1"] = pendingRetry
        val wifi = ShadowNetwork.newInstance(200)
        broker.onPhysicalNetworkAvailable(wifi, forceRebuild = true)
        assertTrue(pendingRetry.isCancelled)
        assertTrue(retries.isEmpty())
    }

    private fun connection(): Any {
        val type = Class.forName("com.hinge.office.HingeNativeConnectionBroker\$NativeConnection")
        val connection = type.declaredConstructors.single { it.parameterCount == 10 }
            .apply { isAccessible = true }
            .newInstance(broker, "test-${connections.size}", null, "127.0.0.1", 52831, false, "", false, false, "")
        set(connection, "isReady", true)
        set(connection, "state", "connected")
        set(connection, "output", ByteArrayOutputStream())
        connections.add(connection)
        get<MutableMap<String, Any>>(broker, "connections")["test-${connections.size - 1}"] = connection
        return connection
    }

    private fun tick(connection: Any) {
        call(connection, "heartbeat")
        cancelHeartbeat(connection)
    }
    private fun cancelHeartbeat(connection: Any) {
        get<ScheduledFuture<*>?>(connection, "heartbeatFuture")?.cancel(false)
    }
    private fun call(target: Any, method: String) = ReflectionHelpers.callInstanceMethod<Any?>(target, method)
    private fun acquireCpuWakeLock(timeoutMs: Long) {
        ReflectionHelpers.callInstanceMethod<Unit>(service, "acquireCpuWakeLock",
            ReflectionHelpers.ClassParameter.from(Long::class.javaPrimitiveType!!, timeoutMs))
    }
    private fun set(target: Any, name: String, value: Any) = ReflectionHelpers.setField(target, name, value)
    private fun <T> get(target: Any, name: String): T = ReflectionHelpers.getField(target, name)
}
