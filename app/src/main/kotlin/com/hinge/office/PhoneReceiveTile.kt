package com.hinge.office

import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.service.quicksettings.TileService
import java.util.UUID

class PhoneReceiveTile : TileService() {
    @Suppress("DEPRECATION")
    override fun onClick() {
        super.onClick()
        if (isLocked) unlockAndRun { openReceiver() } else openReceiver()
    }

    private fun openReceiver() {
        val launch = Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            .setAction(ACTION).putExtra("ticket", UUID.randomUUID().toString().also { ticket = it })
        if (Build.VERSION.SDK_INT >= 34) {
            startActivityAndCollapse(PendingIntent.getActivity(this, 39, launch,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE))
        } else startActivityAndCollapse(launch)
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
