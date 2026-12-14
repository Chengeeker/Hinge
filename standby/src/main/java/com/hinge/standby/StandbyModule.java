package com.hinge.standby;

import android.app.Activity;
import android.app.Service;
import android.os.Build;
import android.util.Log;

import java.lang.reflect.Method;
import java.util.concurrent.atomic.AtomicInteger;

import io.github.libxposed.api.XposedModule;

/** All intercepted methods belong to Hinge. No platform hooks, remote settings or hot reload. */
public final class StandbyModule extends XposedModule {
    private static final String TAG = "HingeStandby";
    private String process;
    private volatile boolean installed;
    private volatile boolean trusted;
    private final AtomicInteger slowerRetries = new AtomicInteger();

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
            if (!StandbyPolicy.supports(config.getField("VERSION_CODE").getInt(null))) return;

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

            hook(api.retry).intercept(chain -> {
                Object[] changed = null;
                if (installed && trusted && StandbyPolicy.automatic(chain.getArg(1), chain.getArg(2))) {
                    try {
                        if (api.shouldBackOff(chain.getThisObject(), chain.getArg(0))) {
                            changed = new Object[]{chain.getArg(0), StandbyPolicy.IDLE_RETRY_MS, false};
                            slowerRetries.incrementAndGet();
                        }
                    } catch (Exception | LinkageError ignored) {
                        // Missing host state or revoked Bluetooth access leaves the host delay intact.
                    }
                }
                // Never catch and repeat the original call, even if it throws.
                return changed == null ? chain.proceed() : chain.proceed(changed);
            });

            hook(api.diagnostics).intercept(chain -> {
                Object original = chain.proceed();
                if (!installed || !trusted) return original;
                return "hinge_standby v1 slowRetryRequests=" + slowerRetries.get()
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
