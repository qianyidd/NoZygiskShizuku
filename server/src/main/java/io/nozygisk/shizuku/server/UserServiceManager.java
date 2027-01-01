package io.nozygisk.shizuku.server;

import android.content.ComponentName;
import android.content.pm.PackageInfo;
import android.os.Binder;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Parcel;
import android.os.RemoteCallbackList;

import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import moe.shizuku.server.IShizukuServiceConnection;

/**
 * Manages UserService records and spawns dedicated root app_process instances via ProcessBuilder
 * (no shell command string interpolation).
 */
public final class UserServiceManager {

    private static final long START_TIMEOUT_MS = 30_000L;

    public interface Listener {
        void onUserServicesChanged();
    }

    private final File modDir;
    private final File serverDex;
    private final File userServiceLog;
    private final Handler mainHandler;
    private final DaemonLogger log;
    private final Listener listener;
    private final ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "UserServiceLauncher");
        t.setDaemon(true);
        return t;
    });

    private final Map<String, Record> records = new LinkedHashMap<>();

    private final class Record {
        final String key;
        final String packageName;
        final int versionCode;
        final String token;
        final IBinder.DeathRecipient deathRecipient;
        private final class CallbackList extends RemoteCallbackList<IShizukuServiceConnection> {
            @Override
            public void onCallbackDied(IShizukuServiceConnection callback) {
                if (daemon || getRegisteredCallbackCount() != 0) {
                    return;
                }
                log.i("UserService %s non-daemon and no callbacks left; removing", key);
                removeRecord(Record.this);
            }
        }

        final RemoteCallbackList<IShizukuServiceConnection> callbacks;

        boolean daemon;
        boolean starting;
        IBinder service;
        Process process;
        Runnable timeoutTask;

        Record(String key, String packageName, int versionCode, boolean daemon) {
            this.key = key;
            this.packageName = packageName;
            this.versionCode = versionCode;
            this.daemon = daemon;
            this.token = UUID.randomUUID().toString() + "-" + System.currentTimeMillis();
            this.callbacks = new CallbackList();
            this.deathRecipient = () -> {
                log.i("UserService binder died for %s", key);
                removeRecord(Record.this);
            };
        }

        void startTimeout() {
            starting = true;
            timeoutTask = () -> {
                synchronized (UserServiceManager.this) {
                    if (starting && service == null) {
                        log.w("UserService %s timed out waiting to start (%dms)", key, START_TIMEOUT_MS);
                        removeRecordLocked(Record.this);
                    }
                }
            };
            mainHandler.postDelayed(timeoutTask, START_TIMEOUT_MS);
        }

        void setBinder(IBinder binder) {
            if (timeoutTask != null) {
                mainHandler.removeCallbacks(timeoutTask);
            }
            starting = false;
            service = binder;
            try {
                binder.linkToDeath(deathRecipient, 0);
            } catch (Throwable tr) {
                log.w("linkToDeath failed for UserService " + key + ": " + tr.getMessage());
            }
            broadcastConnected();
        }

        void broadcastConnected() {
            int count = callbacks.beginBroadcast();
            try {
                for (int i = 0; i < count; i++) {
                    try {
                        callbacks.getBroadcastItem(i).connected(service);
                    } catch (Throwable tr) {
                        log.w("connected() callback failed for %s: %s", key, tr.getMessage());
                    }
                }
            } finally {
                callbacks.finishBroadcast();
            }
        }

        void destroy() {
            if (timeoutTask != null) {
                mainHandler.removeCallbacks(timeoutTask);
            }
            if (service != null) {
                try {
                    service.unlinkToDeath(deathRecipient, 0);
                } catch (Throwable ignored) {
                }
                if (service.pingBinder()) {
                    Parcel data = Parcel.obtain();
                    Parcel reply = Parcel.obtain();
                    try {
                        data.writeInterfaceToken(service.getInterfaceDescriptor());
                        service.transact(ShizukuConstants.USER_SERVICE_TRANSACTION_destroy, data, reply, IBinder.FLAG_ONEWAY);
                    } catch (Throwable tr) {
                        log.w("destroy transact failed for %s: %s", key, tr.getMessage());
                    } finally {
                        data.recycle();
                        reply.recycle();
                    }
                }
            }
            int count = callbacks.beginBroadcast();
            try {
                for (int i = 0; i < count; i++) {
                    try {
                        callbacks.getBroadcastItem(i).died();
                    } catch (Throwable ignored) {
                    }
                }
            } finally {
                callbacks.finishBroadcast();
            }
            callbacks.kill();
            if (process != null) {
                try {
                    process.destroy();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    public UserServiceManager(File modDir, Handler mainHandler, DaemonLogger log, Listener listener) {
        this.modDir = modDir;
        this.serverDex = new File(modDir, "server.dex");
        this.userServiceLog = new File(modDir, "runtime/userservice.log");
        this.mainHandler = mainHandler;
        this.log = log;
        this.listener = listener;
        File parent = userServiceLog.getParentFile();
        if (parent != null && !parent.exists()) {
            //noinspection ResultOfMethodCallIgnored
            parent.mkdirs();
        }
    }

    private PackageInfo ensureCallingPackageOwnership(String packageName, int callingUid) {
        int appId = HiddenApis.getAppId(callingUid);
        int userId = HiddenApis.getUserId(callingUid);
        PackageInfo pi = HiddenApis.getPackageInfo(
                packageName, ShizukuConstants.MATCH_UNINSTALLED_PACKAGES, userId, log);
        if (pi == null || pi.applicationInfo == null) {
            throw new SecurityException("unable to find package " + packageName);
        }
        if (HiddenApis.getAppId(pi.applicationInfo.uid) != appId) {
            throw new SecurityException("package " + packageName + " is not owned by uid " + callingUid);
        }
        return pi;
    }

    public int addUserService(IShizukuServiceConnection conn, Bundle options, int callingApiVersion) {
        Objects.requireNonNull(conn, "connection is null");
        Objects.requireNonNull(options, "options is null");

        int callingUid = Binder.getCallingUid();
        ComponentName componentName = options.getParcelable(ShizukuConstants.USER_SERVICE_ARG_COMPONENT);
        Objects.requireNonNull(componentName, "component is null");
        String packageName = Objects.requireNonNull(componentName.getPackageName(), "package is null");
        ensureCallingPackageOwnership(packageName, callingUid);

        String className = Objects.requireNonNull(componentName.getClassName(), "class is null");
        int versionCode = options.getInt(ShizukuConstants.USER_SERVICE_ARG_VERSION_CODE, 1);
        String tag = options.getString(ShizukuConstants.USER_SERVICE_ARG_TAG);
        String processSuffix = options.getString(ShizukuConstants.USER_SERVICE_ARG_PROCESS_NAME);
        if (processSuffix == null || processSuffix.isEmpty()) {
            processSuffix = "user_service";
        }
        boolean noCreate = options.getBoolean(ShizukuConstants.USER_SERVICE_ARG_NO_CREATE, false);
        boolean daemon = options.getBoolean(ShizukuConstants.USER_SERVICE_ARG_DAEMON, true);
        boolean use32Bits = options.getBoolean(ShizukuConstants.USER_SERVICE_ARG_USE_32_BIT_APP_PROCESS, false);
        boolean debug = options.getBoolean(ShizukuConstants.USER_SERVICE_ARG_DEBUGGABLE, false);

        String key = packageName + ":" + (tag != null ? tag : className);

        synchronized (this) {
            Record existing = records.get(key);
            if (noCreate) {
                if (existing != null) {
                    existing.callbacks.register(conn);
                    if (existing.service != null && existing.service.pingBinder()) {
                        existing.broadcastConnected();
                        return callingApiVersion >= 13 ? existing.versionCode : 0;
                    }
                }
                return callingApiVersion >= 13 ? -1 : 1;
            }

            if (existing != null) {
                if (existing.versionCode == versionCode
                        && (existing.starting || (existing.service != null && existing.service.pingBinder()))) {
                    existing.daemon = daemon;
                    existing.callbacks.register(conn);
                    if (existing.service != null && existing.service.pingBinder()) {
                        existing.broadcastConnected();
                    }
                    return 0;
                }
                removeRecordLocked(existing);
            }

            Record rec = new Record(key, packageName, versionCode, daemon);
            rec.callbacks.register(conn);
            records.put(key, rec);
            rec.startTimeout();
            notifyChanged();

            final String finalSuffix = processSuffix;
            executor.execute(() -> spawnUserService(rec, packageName, className, finalSuffix, callingUid, use32Bits, debug));
            return 0;
        }
    }

    public int removeUserService(IShizukuServiceConnection conn, Bundle options) {
        Objects.requireNonNull(options, "options is null");
        ComponentName componentName = options.getParcelable(ShizukuConstants.USER_SERVICE_ARG_COMPONENT);
        Objects.requireNonNull(componentName, "component is null");

        int callingUid = Binder.getCallingUid();
        String packageName = Objects.requireNonNull(componentName.getPackageName(), "package is null");
        ensureCallingPackageOwnership(packageName, callingUid);

        String className = Objects.requireNonNull(componentName.getClassName(), "class is null");
        String tag = options.getString(ShizukuConstants.USER_SERVICE_ARG_TAG);
        String key = packageName + ":" + (tag != null ? tag : className);
        boolean remove = options.containsKey(ShizukuConstants.USER_SERVICE_ARG_REMOVE)
                ? options.getBoolean(ShizukuConstants.USER_SERVICE_ARG_REMOVE)
                : true;

        synchronized (this) {
            Record rec = records.get(key);
            if (rec == null) {
                return 1;
            }
            if (remove) {
                removeRecordLocked(rec);
            } else if (conn != null) {
                rec.callbacks.unregister(conn);
            }
        }
        return 0;
    }

    public void attachUserService(IBinder binder, Bundle options) {
        Objects.requireNonNull(binder, "binder is null");
        Objects.requireNonNull(options, "options is null");
        String token = Objects.requireNonNull(options.getString(ShizukuConstants.USER_SERVICE_ARG_TOKEN), "token is null");

        synchronized (this) {
            for (Record rec : records.values()) {
                if (rec.token.equals(token)) {
                    log.i("UserService attached for %s", rec.key);
                    rec.setBinder(binder);
                    notifyChanged();
                    return;
                }
            }
        }
        throw new IllegalArgumentException("unknown UserService token");
    }

    public void removeUserServicesForPackage(String packageName) {
        List<Record> toRemove = new ArrayList<>();
        synchronized (this) {
            for (Record rec : records.values()) {
                if (rec.packageName.equals(packageName)) {
                    toRemove.add(rec);
                }
            }
            for (Record rec : toRemove) {
                log.i("Removing UserService %s (permission revoked or package stopped)", rec.key);
                removeRecordLocked(rec);
            }
        }
    }

    public void destroyAll() {
        List<Record> all;
        synchronized (this) {
            all = new ArrayList<>(records.values());
            records.clear();
        }
        for (Record rec : all) {
            rec.destroy();
        }
        notifyChanged();
    }

    public List<String> listActiveKeys() {
        synchronized (this) {
            return Collections.unmodifiableList(new ArrayList<>(records.keySet()));
        }
    }

    private void removeRecord(Record rec) {
        synchronized (this) {
            removeRecordLocked(rec);
        }
    }

    private void removeRecordLocked(Record rec) {
        if (records.remove(rec.key) == rec) {
            rec.destroy();
            notifyChanged();
        }
    }

    private void notifyChanged() {
        if (listener != null) {
            listener.onUserServicesChanged();
        }
    }

    private void spawnUserService(
            Record rec,
            String packageName,
            String className,
            String processSuffix,
            int callingUid,
            boolean use32Bits,
            boolean debug) {
        String appProcess = "/system/bin/app_process";
        if (use32Bits && new File("/system/bin/app_process32").exists()) {
            appProcess = "/system/bin/app_process32";
        }
        String processName = packageName + ":" + processSuffix;

        List<String> cmd = new ArrayList<>();
        cmd.add(appProcess);
        cmd.add("/system/bin");
        cmd.add("--nice-name=" + processName);
        cmd.add("io.nozygisk.shizuku.server.UserServiceStarter");
        cmd.add("--token=" + rec.token);
        cmd.add("--package=" + packageName);
        cmd.add("--class=" + className);
        cmd.add("--uid=" + callingUid);
        cmd.add("--moddir=" + modDir.getAbsolutePath());
        if (debug) {
            cmd.add("--debug-name=" + processName);
        }

        try {
            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.directory(new File("/system/bin"));
            pb.environment().put("CLASSPATH", serverDex.getAbsolutePath());
            pb.redirectErrorStream(true);
            pb.redirectOutput(ProcessBuilder.Redirect.appendTo(userServiceLog));
            log.i("Spawning UserService process: %s (%s/%s)", processName, packageName, className);
            Process p = pb.start();
            synchronized (this) {
                if (records.get(rec.key) == rec) {
                    rec.process = p;
                } else {
                    p.destroy();
                    return;
                }
            }
            Thread waiter = new Thread(() -> {
                try {
                    int exitCode = p.waitFor();
                    synchronized (UserServiceManager.this) {
                        if (records.get(rec.key) != rec) {
                            log.i("UserService process %s exited (exitCode=%d) after record removal", rec.key, exitCode);
                            return;
                        }
                        if (rec.service == null) {
                            log.e("UserService process %s exited prematurely before attach (exitCode=%d); cleaning up immediately and notifying client",
                                    rec.key, exitCode);
                        } else {
                            log.w("UserService process %s exited (exitCode=%d); cleaning up record", rec.key, exitCode);
                        }
                        removeRecordLocked(rec);
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }, "UserServiceWaiter-" + rec.key);
            waiter.setDaemon(true);
            waiter.start();
        } catch (Throwable tr) {
            log.e("Failed spawning UserService " + rec.key, tr);
            removeRecord(rec);
        }
    }
}
