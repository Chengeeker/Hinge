package com.hinge.office

import android.Manifest
import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.StatusBarManager
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PhoneTileSettingsTest {
    @Test fun tileReportsTheActualWindowAndDoesNotMislabelAnOutboundTransfer() {
        assertFalse(phoneTileStatus(null, 0, 0, false).on)
        assertEquals("可见 10 分钟", phoneTileStatus(PhoneStage.Visible, PHONE_VISIBLE_MS, 0, true).detail)
        assertEquals("附近 2 台", phoneTileStatus(PhoneStage.Visible, 1L, 2, true).detail)
        assertEquals("同网 2 分钟", phoneTileStatus(PhoneStage.Visible, 60_001L, 0, false).detail)
        assertEquals("待确认直连", phoneTileStatus(PhoneStage.ConfirmLink, 0, 0, false).detail)
        assertTrue(phoneTileStatus(PhoneStage.ConfirmLink, 0, 0, false).on)
        assertTrue(phoneTileStatus(PhoneStage.Confirm, 0, 0, false).on)
        assertTrue(phoneTileStatus(PhoneStage.Receiving, 0, 0, false).on)
        for (stage in listOf(PhoneStage.Sending, PhoneStage.Done, PhoneStage.Failed, PhoneStage.Idle))
            assertFalse(phoneTileStatus(stage, 0, 1, true).on)
    }

    @Test fun exportedActivityCannotEnableDiscoveryWithForgedIntents() {
        for (action in listOf(NEARBY_SETTINGS, NEARBY_VIEW, "com.hinge.office.NEARBY_RECEIVE"))
            assertFalse(PhoneReceiveTile.consume(android.content.Intent(action).putExtra("ticket", "fake")))
    }

    @Test fun bothBluetoothRolesUseOnePermissionRequestWithoutExtraLocationOnModernPhones() {
        for (api in 24..37) {
            val permissions = tileRadioPermissions(api)
            assertEquals(permissions.size, permissions.toSet().size)
            assertEquals((radioPermissions(api, true) + radioPermissions(api, false)).toSet(), permissions.toSet())
            assertEquals(api in 29..32, Manifest.permission.ACCESS_FINE_LOCATION in permissions)
        }
        assertTrue(Manifest.permission.BLUETOOTH_ADVERTISE in tileRadioPermissions(35))
        assertTrue(Manifest.permission.BLUETOOTH_SCAN in tileRadioPermissions(35))
    }

    @Test fun blockedReceiveChannelPreventsSilentDiscoverability() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val manager = checkNotNull(app.getSystemService(NotificationManager::class.java))
        assertTrue(app.tileNotificationsEnabled())
        manager.createNotificationChannel(NotificationChannel(PHONE_TILE_CHANNEL, "手机互传", NotificationManager.IMPORTANCE_NONE))
        assertFalse(app.tileNotificationsEnabled())
    }

    @Test fun alreadyAddedAndDeclinedAreDistinctFromUnsupportedSystems() {
        assertEquals(TileAddition.Added, tileAdditionResult(StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ADDED))
        assertEquals(TileAddition.Exists, tileAdditionResult(StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED))
        assertEquals(TileAddition.Declined, tileAdditionResult(StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_NOT_ADDED))
        assertEquals(TileAddition.Manual, tileAdditionResult(StatusBarManager.TILE_ADD_REQUEST_ERROR_NO_STATUS_BAR_SERVICE))
    }
}
