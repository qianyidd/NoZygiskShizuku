package io.nozygisk.shizuku.server;

import android.content.Context;
import android.ddm.DdmHandleAppName;
import android.os.Handler;
import android.os.Looper;
import android.system.Os;

import java.io.File;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Daemon entrypoint launched by KernelSU module scripts under root app_process:
 *   CLASSPATH=<modDir>/server.dex /system/bin/app_process /system/bin \
 *       --nice-name=no_zygisk_shizuku_server io.nozygisk.shizuku.server.Main <modDir>
 */
public final class Main {

    private static final long MONITOR_INTERVAL_MS = 500L;
    private static final long HEARTBEAT_MS = 5_000L;

    public static void main(String[] args) {
        String modDirPath = (args != null && args.length > 0 && args[0] != null && !args[0].isEmpty())
                ? args[0]
                : ShizukuConstants.DEFAULT_MOD_DIR;
        File modDir = new File(modDirPath);
        File runtimeDir = new File(modDir, "runtime");
        File configDir = new File(modDir, "config");
        //noinspection ResultOfMethodCallIgnored
        runtimeDir.mkdirs();
        //noinspection ResultOfMethodCallIgnored
        configDir.mkdirs();

        DaemonLogger log = new DaemonLogger(new File(runtimeDir, "daemon.log"), "Main");
        long startedAt = System.currentTimeMillis();
        String secontext = HiddenApis.getSELinuxContextSafe();

        try {
            DdmHandleAppName.setAppName(ShizukuConstants.DAEMON_PROCESS_NAME, 0);
        } catch (Throwable ignored) {
        }

        log.i("Starting NoZygiskShizuku daemon %s (API %d.%d), pid=%d, uid=%d, secontext=%s, modDir=%s",
                ShizukuConstants.DAEMON_VERSION_NAME,
                ShizukuConstants.SERVER_VERSION,
                ShizukuConstants.SERVER_PATCH_VERSION,
                Os.getpid(),
                Os.getuid(),
                secontext,
                modDir.getAbsolutePath());

        if (Os.getuid() != 0) {
            log.w("Daemon is running with uid=%d (expected 0/root); provider access and UserService may fail.",
                    Os.getuid());
        }

        if (shouldExitForModuleState(modDir)) {
            log.i("Module is disabled or removed (disable/remove/missing module.prop); exiting cleanly.");
            System.exit(0);
            return;
        }

        Looper.prepareMainLooper();
        Handler mainHandler = new Handler(Looper.myLooper());

        HiddenApis.waitSystemService("package", log);
        HiddenApis.waitSystemService(Context.ACTIVITY_SERVICE, log);
        HiddenApis.waitSystemService(Context.USER_SERVICE, log);

        AuthStore authStore = new AuthStore(modDir, log);
        AtomicBoolean shuttingDown = new AtomicBoolean(false);
        NoZygiskShizukuService[] serviceRef = new NoZygiskShizukuService[1];

        Runnable cleanShutdown = () -> {
            if (!shuttingDown.compareAndSet(false, true)) {
                return;
            }
            NoZygiskShizukuService svc = serviceRef[0];
            if (svc != null) {
                log.i("Clean shutdown: destroying UserServices and updating state...");
                try {
                    svc.destroyAllUserServices();
                } catch (Throwable ignored) {
                }
                try {
                    svc.markStopped();
                } catch (Throwable ignored) {
                }
            }
            File pidFile = new File(runtimeDir, "daemon.pid");
            if (pidFile.exists()) {
                //noinspection ResultOfMethodCallIgnored
                pidFile.delete();
            }
            log.i("NoZygiskShizuku daemon stopped cleanly.");
            System.exit(0);
        };

        NoZygiskShizukuService service = new NoZygiskShizukuService(
                modDir, mainHandler, log, authStore, startedAt, secontext, cleanShutdown);
        serviceRef[0] = service;

        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            if (shuttingDown.compareAndSet(false, true)) {
                log.i("Shutdown hook triggered (SIGTERM/exit)");
                try {
                    service.destroyAllUserServices();
                } catch (Throwable ignored) {
                }
                try {
                    service.markStopped();
                } catch (Throwable ignored) {
                }
                File pidFile = new File(runtimeDir, "daemon.pid");
                if (pidFile.exists()) {
                    //noinspection ResultOfMethodCallIgnored
                    pidFile.delete();
                }
            }
        }, "DaemonShutdownHook"));

        AppListManager appListManager = new AppListManager(modDir, log);
        service.setAppListManager(appListManager);

        BinderDelivery delivery = new BinderDelivery(service, log, service::hasAliveClient);
        delivery.registerObservers();
        mainHandler.post(delivery::sendBinderToAllClients);
        mainHandler.post(() -> {
            try {
                Context sysCtx = SystemContextHelper.obtainSystemContext(log);
                if (sysCtx != null) {
                    appListManager.setPackageManager(sysCtx.getPackageManager());
                    log.i("AppListManager initialized PackageManager for app labels.");
                }
            } catch (Throwable tr) {
                log.w("AppListManager could not obtain system Context (labels will fall back to package names): %s",
                        tr.toString());
            }
            appListManager.refreshAsync("startup", service);
        });

        File resendTrigger = new File(runtimeDir, "resend.trigger");
        File refreshAppsTrigger = new File(runtimeDir, "refresh_apps.trigger");
        File packagesListFile = new File("/data/system/packages.list");
        Thread monitor = new Thread(() -> {
            long lastHeartbeat = System.currentTimeMillis();
            long lastPkgCheck = System.currentTimeMillis();
            long lastPkgScanFallback = System.currentTimeMillis();
            long lastPkgMod = packagesListFile.canRead() ? packagesListFile.lastModified() : -1L;
            long lastPkgLen = packagesListFile.canRead() ? packagesListFile.length() : -1L;
            while (!shuttingDown.get()) {
                try {
                    Thread.sleep(MONITOR_INTERVAL_MS);
                } catch (InterruptedException e) {
                    return;
                }
                if (shouldExitForModuleState(modDir)) {
                    log.i("Detected module disable/remove; initiating clean exit.");
                    cleanShutdown.run();
                    return;
                }
                if (resendTrigger.exists()) {
                    //noinspection ResultOfMethodCallIgnored
                    resendTrigger.delete();
                    log.i("resend.trigger detected; re-broadcasting Binder to Shizuku clients.");
                    delivery.sendBinderToAllClients();
                }
                if (refreshAppsTrigger.exists()) {
                    //noinspection ResultOfMethodCallIgnored
                    refreshAppsTrigger.delete();
                    log.i("refresh_apps.trigger detected; rescanning installed apps.");
                    appListManager.refreshAsync("manual_trigger", service);
                    lastPkgScanFallback = System.currentTimeMillis();
                }
                long now = System.currentTimeMillis();
                if ((now - lastPkgCheck) >= 2_000L) {
                    lastPkgCheck = now;
                    if (packagesListFile.canRead()) {
                        long mod = packagesListFile.lastModified();
                        long len = packagesListFile.length();
                        if (lastPkgMod != -1L && (mod != lastPkgMod || len != lastPkgLen)) {
                            log.i("Detected package change via /data/system/packages.list; rescanning apps.");
                            appListManager.refreshAsync("packages_changed", service);
                        }
                        lastPkgMod = mod;
                        lastPkgLen = len;
                    } else if ((now - lastPkgScanFallback) >= 60_000L) {
                        lastPkgScanFallback = now;
                        appListManager.refreshAsync("periodic_fallback", service);
                    }
                }
                boolean needHeartbeat = (now - lastHeartbeat) >= HEARTBEAT_MS;
                service.syncAuthChanges(needHeartbeat);
                if (needHeartbeat) {
                    lastHeartbeat = now;
                }
            }
        }, "DaemonMonitor");
        monitor.setDaemon(true);
        monitor.start();

        log.i("Daemon ready; entering main Looper.");
        Looper.loop();
    }

    private static boolean shouldExitForModuleState(File modDir) {
        return new File(modDir, "disable").exists()
                || new File(modDir, "remove").exists()
                || !new File(modDir, "module.prop").exists();
    }

    private Main() {
    }
}
