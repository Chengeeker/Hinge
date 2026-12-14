package com.hinge.office

import android.app.PendingIntent
import android.content.Intent
import android.service.quicksettings.TileService
import androidx.core.service.quicksettings.PendingIntentActivityWrapper
import androidx.core.service.quicksettings.TileServiceCompat
import java.util.UUID

class PhoneReceiveTile : TileService() {
    override fun onClick() {
        super.onClick()
        if (isLocked) unlockAndRun { openReceiver() } else openReceiver()
    }

    private fun openReceiver() {
        val launch = Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            .setAction(ACTION).putExtra("ticket", UUID.randomUUID().toString().also { ticket = it })
        TileServiceCompat.startActivityAndCollapse(this,
            PendingIntentActivityWrapper(this, 39, launch, PendingIntent.FLAG_UPDATE_CURRENT, false))
    }

    companion object {
        private const val ACTION = "com.hinge.office.NEARBY_RECEIVE"
        private var ticket: String? = null

        // MainActivity is exported. An arbitrary external Intent must not enable visibility.
        internal fun consume(intent: Intent): Boolean {
            if (intent.action != ACTION || ticket == null || intent.getStringExtra("ticket") != ticket) return false
            ticket = null
            return true
        }
    }
}
