package com.hinge.standby;

import android.app.Activity;
import android.app.Service;
import android.app.Application;
import android.os.Build;
import android.util.Log;

import java.lang.reflect.Method;

import io.github.libxposed.api.XposedModule;

/** All intercepted methods belong to Hinge. No platform hooks, remote settings or hot reload. */
public final class StandbyModule extends XposedModule {
    private static final String TAG = "HingeStandby";
    private String process;
    private volatile boolean installed;
    private volatile boolean trusted;


    @Override
    public void onModuleLoaded(ModuleLoadedParam param) {
        process = param.isSystemServer() ? null : param.getProcessName();
    }

    @Override
    public synchronized void onPackageReady(PackageReadyParam param) {
        if (installed || Build.VERSION.SDK_INT < 34 ||
                !StandbyPolicy.inScope(process == null, process, param.getPackageName(),
                        param.isFirstPackage())) return;
        try {
            ClassLoader loader = param.getClassLoader();
            Class<?> config = loader.loadClass(HostIdentity.PACKAGE + ".BuildConfig");
            int version = config.getField("VERSION_CODE").getInt(null);
            if (!StandbyPolicy.supports(version)) return;
            if (StandbyPolicy.usesHostBridge(version)) {
                // The host owns its lifecycle and all Android API calls. One application-local
                // callback also covers a process first created by a companion device event.
                Method create = loader.loadClass(HostIdentity.PACKAGE + ".HingeApplication")
                        .getDeclaredMethod("onCreate");
                Method activate = loader.loadClass(HostIdentity.PACKAGE + ".HingeStandby")
                        .getDeclaredMethod("activate", Application.class);
                if (create.getReturnType() != void.class || activate.getReturnType() != void.class
                        || !java.lang.reflect.Modifier.isStatic(activate.getModifiers())) return;
                after(create, target -> {
                    Application host = (Application) target;
                    if (HostIdentity.PACKAGE.equals(host.getPackageName()) && HostIdentity.isTrusted(host)) {
                        activate.invoke(null, host);
                    }
                });
                installed = true;
                return;
            }

            // Resolve the entire private contract before installing any callbacks. If an API
            // is missing or a later registration fails, every installed hook is pass-through.
            HostApi api = new HostApi(loader);
            DiscoveryLocks locks = new DiscoveryLocks(api);
            BluetoothRecovery recovery = new BluetoothRecovery(api);
            hook(api.start).intercept(chain -> {
                Object result = chain.proceed();
                if (installed && Integer.valueOf(Service.START_STICKY).equals(result)) {
                    try {
                        Service service = (Service) chain.getThisObject();
                        if (!trusted) trusted = HostIdentity.PACKAGE.equals(service.getPackageName())
                                && HostIdentity.isTrusted(service);
                        if (trusted) recovery.attach(service, chain.getArg(0) == null);
                    } catch (Exception | LinkageError ignored) {
                        // Foreground service and normal discovery continue independently.
                    }
                }
                return result;
            });
            after(api.destroy, target -> recovery.detach((Service) target));
            after(api.stop, target -> {
                if (trusted && recovery.attached()) locks.stopped((Activity) target);
            });
            after(api.resume, target -> {
                if (trusted) locks.resumed((Activity) target);
            });
            after(api.acquire, target -> {
                if (trusted) locks.acquired((Activity) target);
            });

            hook(api.diagnostics).intercept(chain -> {
                Object original = chain.proceed();
                if (!installed || !trusted) return original;
                return "hinge_standby v1"
                        + " discoveryReleases=" + locks.releases
                        + " discoveryRestores=" + locks.restores
                        + " bleRearmRequests=" + recovery.requests + "\n" + original;
            });
            installed = true;
        } catch (Throwable error) {
            Log.w(TAG, "Inactive: host or framework mismatch (" + error.getClass().getSimpleName() + ")");
        }
    }

    private interface Action {
        void run(Object target) throws Exception;
    }

    private void after(Method method, Action action) {
        hook(method).intercept(chain -> {
            Object result = chain.proceed();
            if (installed) {
                try {
                    action.run(chain.getThisObject());
                } catch (Exception | LinkageError ignored) {
                    // Never turn a successful host lifecycle call into a failure.
                }
            }
            return result;
        });
    }
}
