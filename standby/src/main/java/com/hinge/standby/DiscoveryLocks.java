package com.hinge.standby;

import android.app.Activity;
import android.net.wifi.WifiManager;
import android.os.Looper;

import java.util.WeakHashMap;

/** Track each stopped activity separately. The service's own multicast lock is never touched. */
final class DiscoveryLocks {
    private final HostApi api;
    private final WeakHashMap<Activity, Boolean> stopped = new WeakHashMap<>();
    volatile int releases;
    volatile int restores;

    DiscoveryLocks(HostApi api) {
        this.api = api;
    }

    void stopped(Activity activity) throws ReflectiveOperationException {
        if (Looper.myLooper() != Looper.getMainLooper()) return;
        // Without a working adapter and an existing binding, preserve LAN discovery.
        if (!api.hasWakeBinding(activity.getApplicationContext())) return;
        stopped.putIfAbsent(activity, false);
        acquired(activity);
    }

    void acquired(Activity activity) throws ReflectiveOperationException {
        // Initialization can deliver a late acquire after onStop.
        if (Looper.myLooper() != Looper.getMainLooper() || !stopped.containsKey(activity)) return;
        var lock = (WifiManager.MulticastLock) api.discovery.get(activity);
        if (lock != null && lock.isHeld() && (boolean) api.release.invoke(activity)) {
            stopped.put(activity, true);
            releases++;
        }
    }

    void resumed(Activity activity) throws ReflectiveOperationException {
        if (Looper.myLooper() != Looper.getMainLooper()) return;
        // Remove the marker before calling acquire, which also goes through our hook.
        if (Boolean.TRUE.equals(stopped.remove(activity)) && !activity.isDestroyed()
                && (boolean) api.acquire.invoke(activity)) restores++;
    }
}
