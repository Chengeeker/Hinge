package com.hinge.standby;

import android.app.Service;
import android.bluetooth.BluetoothAdapter;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;

/** Only while the existing connection service is running. No alarms or service starts. */
final class BluetoothRecovery extends BroadcastReceiver {
    private final HostApi api;
    private Service owner;
    volatile int requests;

    BluetoothRecovery(HostApi api) {
        this.api = api;
    }

    boolean attached() {
        return owner != null;
    }

    void attach(Service service, boolean stickyRestart) throws ReflectiveOperationException {
        if (owner == service) return;
        if (owner != null) detach(owner);
        // Bluetooth uses a privileged UID distinct from the system UID. Listen only for this
        // protected action and verify the actual local adapter and binding again on receipt.
        service.registerReceiver(this, new IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED),
                Context.RECEIVER_EXPORTED);
        owner = service;
        // A null-intent restart has no Activity.onResume to reinstall the PendingIntent scan.
        if (stickyRestart && api.rearm(service.getApplicationContext())) requests++;
    }

    void detach(Service service) {
        if (owner != service) return;
        owner = null;
        service.unregisterReceiver(this);
    }

    @Override
    public void onReceive(Context context, Intent intent) {
        if (owner == null || !BluetoothAdapter.ACTION_STATE_CHANGED.equals(intent.getAction())) return;
        try {
            if (intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, -1) == BluetoothAdapter.STATE_ON
                    && api.rearm(owner.getApplicationContext())) requests++;
        } catch (Exception | LinkageError ignored) {
            // No retries. The normal foreground registration remains available.
        }
    }
}
