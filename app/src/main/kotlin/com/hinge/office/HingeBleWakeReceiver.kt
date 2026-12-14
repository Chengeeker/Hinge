package com.hinge.office

import android.Manifest
import android.app.PendingIntent
import android.bluetooth.BluetoothManager
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build

/** Android Companion presence matches an address. This scan matches the paired host's beacon. */
class HingeBleWakeReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (Build.VERSION.SDK_INT < 34 || intent.action != ACTION_SCAN) return
        val error = intent.getIntExtra(BluetoothLeScanner.EXTRA_ERROR_CODE, 0)
        if (error != 0) {
            HingeStandby.registered(null)
            HingeDiagnostics.from(context).log("companion_scan_failed", mapOf("code" to error))
            return
        }
        val results = intent.getParcelableArrayListExtra(
            BluetoothLeScanner.EXTRA_LIST_SCAN_RESULT, ScanResult::class.java,
        )
        val bound = HingeCompanionManager.boundPayload(context)
        if (bound == null) {
            HingeStandby.registered(null)
            HingeDiagnostics.from(context).log("ble_wake_scan_without_binding")
            return
        }
        val payload = results.orEmpty().mapNotNull { result ->
            result.scanRecord?.getManufacturerSpecificData(HingeWakeProtocol.COMPANY_ID)
        }.filter { received ->
            HingeWakeProtocol.isActionableWakePayload(received) &&
                HingeWakeProtocol.matchesHost(bound, received)
        }.minByOrNull { it[4].toInt() }
        val matched = payload != null

        HingeDiagnostics.from(context).log(
            "ble_wake_scan_callback",
            mapOf("resultCount" to results.orEmpty().size, "matched" to matched),
        )
        if (payload != null) {
            HingeStandby.registered(bound)
            val file = payload[4].toInt() == HingeWakeProtocol.KIND_FILE_TRANSFER
            if (file) HingeStandby.fileHint(payload)
            HingeCompanionManager.requestBleWake(context, file = file)
        }
    }

    companion object {
        private const val ACTION_SCAN = "com.hinge.office.BLE_WAKE_SCAN"

        fun hasScanPermission(context: Context): Boolean =
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                context.checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED

        fun start(context: Context) {
            if (Build.VERSION.SDK_INT < 34) return
            try {
                val bound = HingeCompanionManager.boundPayload(context)
                val scanner = if (hasScanPermission(context)) scanner(context) else null
                if (bound == null || scanner == null) {
                    HingeStandby.registered(null)
                    return
                }
                val filters = listOf(HingeWakeProtocol.KIND_FILE_TRANSFER, HingeWakeProtocol.KIND_RECONNECT)
                    .mapNotNull { kind ->
                        HingeWakeProtocol.kindFilterData(bound, kind)?.let { payload ->
                            ScanFilter.Builder()
                                .setManufacturerData(
                                    HingeWakeProtocol.COMPANY_ID,
                                    payload,
                                    HingeWakeProtocol.RECONNECT_FILTER_MASK,
                                )
                                .build()
                        }
                    }
                if (filters.isEmpty()) return
                val settings = ScanSettings.Builder()
                    .setScanMode(ScanSettings.SCAN_MODE_LOW_POWER)
                    .setCallbackType(ScanSettings.CALLBACK_TYPE_FIRST_MATCH)
                    .build()
                val callback = callback(context, PendingIntent.FLAG_UPDATE_CURRENT) ?: return
                val code = scanner.startScan(filters, settings, callback)
                HingeStandby.registered(
                    if (code == 0 || code == ScanCallback.SCAN_FAILED_ALREADY_STARTED) bound else null,
                )
                if (code != ScanCallback.SCAN_FAILED_ALREADY_STARTED) {
                    HingeDiagnostics.from(context).log(
                        if (code == 0) "companion_scan_registered" else "companion_scan_failed",
                        mapOf("code" to code),
                    )
                }
            } catch (error: Exception) {
                HingeStandby.registered(null)
                HingeDiagnostics.from(context).log("companion_scan_failed",
                    mapOf("reason" to error.javaClass.simpleName))
            }
        }

        @androidx.annotation.RequiresApi(34)
        fun stop(context: Context) {
            HingeStandby.registered(null)
            val callback = callback(context, PendingIntent.FLAG_NO_CREATE) ?: return
            try {
                if (hasScanPermission(context)) scanner(context)?.stopScan(callback)
            } catch (_: SecurityException) {
                // Permission may have been revoked since registration.
            } finally {
                callback.cancel()
            }
        }

        private fun scanner(context: Context): BluetoothLeScanner? =
            context.getSystemService(BluetoothManager::class.java)?.adapter?.bluetoothLeScanner

        @androidx.annotation.RequiresApi(34)
        private fun callback(context: Context, flags: Int): PendingIntent? =
            PendingIntent.getBroadcast(context, 0,
                Intent(context, HingeBleWakeReceiver::class.java).setAction(ACTION_SCAN),
                flags or PendingIntent.FLAG_MUTABLE)
    }
}
