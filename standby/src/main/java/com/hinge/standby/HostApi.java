package com.hinge.standby;

import android.Manifest;
import android.annotation.SuppressLint;
import android.bluetooth.BluetoothManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.wifi.WifiManager;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** Private, version-checked Hinge members. No Android hidden APIs. */
final class HostApi {
    final Method start, destroy, stop, resume, acquire, release, retry, diagnostics;
    final Field discovery;
    private final Method active, peerId, bound, scan;
    private final Field standby, queue, attempts, context, companion, scanner;

    HostApi(ClassLoader loader) throws ReflectiveOperationException {
        String prefix = HostIdentity.PACKAGE + ".";
        Class<?> service = loader.loadClass(prefix + "HingeForegroundService");
        Class<?> activity = loader.loadClass(prefix + "MainActivity");
        Class<?> broker = loader.loadClass(prefix + "HingeNativeConnectionBroker");
        Class<?> peer = loader.loadClass(prefix + "NativePeerConfig");
        Class<?> manager = loader.loadClass(prefix + "HingeCompanionManager");
        Class<?> receiver = loader.loadClass(prefix + "HingeBleWakeReceiver");
        Class<?> helper = loader.loadClass(prefix + "HingeBleWakeReceiver$Companion");
        start = method(service, "onStartCommand", int.class, Intent.class, int.class, int.class);
        destroy = method(service, "onDestroy", void.class);
        stop = method(activity, "onStop", void.class);
        resume = method(activity, "onResume", void.class);
        acquire = method(activity, "acquireDiscoveryMulticastLock", boolean.class);
        release = method(activity, "releaseDiscoveryMulticastLock", boolean.class);
        discovery = field(activity, "discoveryMulticastLock", WifiManager.MulticastLock.class);
        retry = method(broker, "scheduleReconnect", void.class, peer, Long.class, boolean.class);
        active = method(broker, "hasActiveWork", boolean.class);
        diagnostics = method(broker, "readDiagnostics", String.class);
        standby = field(broker, "lowPowerStandby", boolean.class);
        queue = field(broker, "queuedTasks", ConcurrentHashMap.class);
        attempts = field(broker, "reconnectAttempts", ConcurrentHashMap.class);
        context = field(broker, "appContext", Context.class);
        peerId = method(peer, "getDeviceId", String.class);
        companion = field(manager, "INSTANCE", manager);
        bound = method(manager, "boundPayload$app", byte[].class, Context.class);
        scanner = field(receiver, "Companion", helper);
        scan = method(helper, "start", void.class, Context.class);
    }

    private static Method method(Class<?> owner, String name, Class<?> result, Class<?>... types)
            throws ReflectiveOperationException {
        Method method = owner.getDeclaredMethod(name, types);
        if (method.getReturnType() != result) throw new NoSuchMethodException(name);
        method.setAccessible(true);
        return method;
    }

    private static Field field(Class<?> owner, String name, Class<?> expected)
            throws ReflectiveOperationException {
        Field field = owner.getDeclaredField(name);
        if (field.getType() != expected) throw new NoSuchFieldException(name);
        field.setAccessible(true);
        return field;
    }

    @SuppressLint("MissingPermission") // Access is checked against Hinge's own context.
    private static boolean available(Context host) {
        if (host.checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) != PackageManager.PERMISSION_GRANTED)
            return false;
        var manager = host.getSystemService(BluetoothManager.class);
        var adapter = manager == null ? null : manager.getAdapter();
        return adapter != null && adapter.getBluetoothLeScanner() != null;
    }

    private byte[] binding(Context host) throws ReflectiveOperationException {
        return available(host) ? (byte[]) bound.invoke(companion.get(null), host) : null;
    }

    boolean hasWakeBinding(Context host) throws ReflectiveOperationException {
        return binding(host) != null;
    }

    boolean shouldBackOff(Object broker, Object peer) throws Exception {
        if (!standby.getBoolean(broker)) return false;
        String id = (String) peerId.invoke(peer);
        Object count = ((Map<?, ?>) attempts.get(broker)).get(id);
        if (!(count instanceof Integer previous) || previous < 4) return false;
        Context host = (Context) context.get(broker);
        if (!StandbyPolicy.sameHost(binding(host), id)) return false;
        // Recheck after Bluetooth IPC, in case a foreground/transfer event arrived meanwhile.
        return StandbyPolicy.canBackOff(standby.getBoolean(broker),
                (boolean) active.invoke(broker), !((Map<?, ?>) queue.get(broker)).isEmpty(), previous);
    }

    boolean rearm(Context host) throws ReflectiveOperationException {
        if (!hasWakeBinding(host)) return false;
        scan.invoke(scanner.get(null), host);
        return true;
    }
}
