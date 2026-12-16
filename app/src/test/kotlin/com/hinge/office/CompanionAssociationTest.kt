package com.hinge.office

import android.app.Application
import android.companion.CompanionDeviceManager
import android.content.Context
import android.content.pm.PackageManager
import androidx.test.core.app.ApplicationProvider
import java.lang.reflect.Modifier
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28, 35], application = android.app.Application::class)
class CompanionAssociationTest {
    private lateinit var context: Context
    private lateinit var manager: CompanionDeviceManager
    private val address = "12:34:56:78:9A:BC"

    @Before fun setUp() {
        // Robolectric can reuse the Kotlin singleton even when it replaces the application.
        HingeCompanionManager.resetWakeHistory()
        HingeForegroundService.current = null
        context = ApplicationProvider.getApplicationContext()
        shadowOf(context.packageManager).setSystemFeature(PackageManager.FEATURE_COMPANION_DEVICE_SETUP, true)
        manager = context.getSystemService(CompanionDeviceManager::class.java)
        context.getSharedPreferences("hinge_companion", Context.MODE_PRIVATE).edit().clear().commit()
    }

    @Test @Config(sdk = [35])
    fun declaredStandbyApiMatchesTheHelperEntryPointsAndRequiresConsent() {
        val flags = PackageManager.GET_META_DATA or PackageManager.GET_RECEIVERS or
            PackageManager.GET_SERVICES or PackageManager.MATCH_DISABLED_COMPONENTS
        val host = context.packageManager.getPackageInfo(
            "com.hinge.office", PackageManager.PackageInfoFlags.of(flags.toLong())
        )
        val metadata = checkNotNull(host.applicationInfo?.metaData)
        assertEquals(1, metadata.getInt("com.hinge.office.STANDBY_API"))

        // Use the exact class and method names resolved by the independently shipped helper.
        val create = Class.forName("com.hinge.office.HingeApplication").getDeclaredMethod("onCreate")
        val activate = Class.forName("com.hinge.office.HingeStandby")
            .getDeclaredMethod("activate", Application::class.java)
        assertEquals(Void.TYPE, create.returnType)
        assertEquals(Void.TYPE, activate.returnType)
        assertTrue(Modifier.isPublic(activate.modifiers) && Modifier.isStatic(activate.modifiers))

        val receiver = host.receivers.orEmpty().single { it.name == "com.hinge.office.HingeSystemWakeReceiver" }
        assertFalse(receiver.exported)
        assertFalse(receiver.enabled)
        val service = host.services.orEmpty().single { it.name == "com.hinge.office.HingeCompanionDeviceService" }
        assertEquals("android.permission.BIND_COMPANION_DEVICE_SERVICE", service.permission)
    }

    @Test fun systemWakeRejectsRevokedMismatchedAndExpiredAssociations() {
        assertTrue(HingeSystemWakeReceiver.accepts(7, 7, 1, 20_000))
        assertFalse(HingeSystemWakeReceiver.accepts(7, 7, 1, 20_001))
        assertFalse(HingeSystemWakeReceiver.accepts(7, 7, 2, 1))
        assertFalse(HingeSystemWakeReceiver.accepts(7, null, 1, 1))
        assertFalse(HingeSystemWakeReceiver.accepts(7, 8, 1, 1))
        assertFalse(HingeSystemWakeReceiver.accepts(-1, -1, 1, 1))
        assertFalse(HingeSystemWakeReceiver.accepts(7, 7, -1, 1))
    }

    @Test fun fileHintImmediatelyAfterPresenceGetsOneIndependentWakeWithoutModule() {
        assertFalse(HingeStandby.loaded)
        val app = shadowOf(context as android.app.Application)
        HingeCompanionManager.requestBleWake(context)
        assertEquals(HingeForegroundService.ACTION_WAKE, app.nextStartedService?.action)
        HingeCompanionManager.requestBleWake(context, file = true)
        assertEquals(HingeForegroundService.ACTION_WAKE, app.nextStartedService?.action)
        HingeCompanionManager.requestBleWake(context, file = true)
        HingeCompanionManager.requestBleWake(context)
        assertNull(app.nextStartedService)
        org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofSeconds(8))
        HingeCompanionManager.requestBleWake(context, file = true)
        assertEquals(HingeForegroundService.ACTION_WAKE, app.nextStartedService?.action)
    }

    @Test fun restoredAddressDoesNotClaimSystemAssociation() {
        context.getSharedPreferences("hinge_companion", Context.MODE_PRIVATE).edit()
            .putString("windows_ble_address", address).commit()
        assertEquals(false, HingeCompanionManager.status(context)["associated"])
        assertFalse(HingeCompanionManager.startObserving(context, address))
        assertFalse(HingeCompanionManager.saveAssociation(context, address))
    }

    @Test fun realAssociationSurvivesMissingLocalPreferences() {
        shadowOf(manager).addAssociation(address)
        assertTrue(address.equals(HingeCompanionManager.associationAddress(context), ignoreCase = true))
        assertTrue(HingeCompanionManager.saveAssociation(context, address.lowercase()))
        assertEquals(true, HingeCompanionManager.status(context)["associated"])
    }

    @Test fun systemRevocationIsVisibleImmediately() {
        shadowOf(manager).addAssociation(address)
        assertTrue(HingeCompanionManager.saveAssociation(context, address))
        @Suppress("DEPRECATION")
        manager.disassociate(address)
        assertEquals(false, HingeCompanionManager.status(context)["associated"])
        assertTrue(HingeCompanionManager.removeAssociation(context))
        assertNull(context.getSharedPreferences("hinge_companion", Context.MODE_PRIVATE)
            .getString("windows_ble_address", null))
    }

    @Test fun multipleSystemAssociationsRequireExplicitSelection() {
        shadowOf(manager).addAssociation(address)
        shadowOf(manager).addAssociation("12:34:56:78:9A:BD")
        assertNull(HingeCompanionManager.associationAddress(context))
        assertFalse(HingeCompanionManager.removeAssociation(context))
        assertTrue(HingeCompanionManager.saveAssociation(context, address))
        assertTrue(address.equals(HingeCompanionManager.associationAddress(context), ignoreCase = true))
    }

    @Test fun onlySelectedCompanionCanStartTheWakeService() {
        val other = "12:34:56:78:9A:BD"
        shadowOf(manager).addAssociation(address)
        shadowOf(manager).addAssociation(other)
        assertTrue(HingeCompanionManager.saveAssociation(context, address))
        val app = shadowOf(context as android.app.Application)

        HingeCompanionManager.requestBleWakeForAddress(context, other)
        assertNull(app.nextStartedService)
        HingeCompanionManager.requestBleWakeForAddress(context, address.lowercase())
        val started = app.nextStartedService
        assertEquals(HingeForegroundService.ACTION_WAKE, started?.action)
        assertEquals(HingeCompanionManager.BLE_WAKE_REASON,
            started?.getStringExtra(HingeForegroundService.EXTRA_WAKE_REASON))
    }

    @Test fun addressIndependentWakeMatchesOnlyTheBoundHostAndKnownKinds() {
        val binding = HingeWakeProtocol.FILTER_DATA + byteArrayOf(1, 10, 20, 30, 40, 50, 60, 70, 80)
        val reconnect = binding.clone().apply { this[4] = 3 }
        assertTrue(HingeWakeProtocol.matchesHost(binding, reconnect))
        assertFalse(HingeWakeProtocol.matchesHost(binding, reconnect.clone().apply { this[12]++ }))
        assertFalse(HingeWakeProtocol.matchesHost(binding, reconnect.clone().apply { this[4] = 9 }))
        assertFalse(HingeWakeProtocol.matchesHost(binding, reconnect.copyOf(5)))
    }
}
