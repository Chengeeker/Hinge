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

/** Private, version-checked Hinge members. No Android hidden APIs. */
final class HostApi {
    final Method start, destroy, stop, resume, acquire, release, diagnostics;
    final Field discovery;
    private final Method bound, scan;
    private final Field companion, scanner;

    HostApi(ClassLoader loader) throws ReflectiveOperationException {
        String prefix = HostIdentity.PACKAGE + ".";
        Class<?> service = loader.loadClass(prefix + "HingeForegroundService");
        Class<?> activity = loader.loadClass(prefix + "MainActivity");
        Class<?> broker = loader.loadClass(prefix + "HingeNativeConnectionBroker");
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
        diagnostics = method(broker, "readDiagnostics", String.class);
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

    boolean rearm(Context host) throws ReflectiveOperationException {
        if (!hasWakeBinding(host)) return false;
        scan.invoke(scanner.get(null), host);
        return true;
    }
}
