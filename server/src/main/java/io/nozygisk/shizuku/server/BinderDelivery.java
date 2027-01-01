package io.nozygisk.shizuku.server;

import android.app.IProcessObserver;
import android.app.IUidObserver;
import android.content.IContentProvider;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.os.IBinder;
import android.os.Parcel;
import android.os.RemoteException;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import moe.shizuku.api.BinderContainer;

/**
 * Discovers Shizuku-API clients (packages requesting moe.shizuku.manager.permission.API_V23)
 * and delivers the daemon Binder through each client's ShizukuProvider#call("sendBinder").
 * Uses zero process injection.
 */
public final class BinderDelivery {

    public interface ClientStateCallback {
        boolean hasAliveClient(int uid);
    }

    private final IBinder serviceBinder;
    private final DaemonLogger log;
    private final ClientStateCallback stateCallback;
    private final ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "BinderDeliveryThread");
        t.setDaemon(true);
        return t;
    });

    private final Set<Integer> deliveredUids = new HashSet<>();
    private final Set<Integer> activeForegroundPids = new HashSet<>();

    public BinderDelivery(IBinder serviceBinder, DaemonLogger log, ClientStateCallback stateCallback) {
        this.serviceBinder = serviceBinder;
        this.log = log;
        this.stateCallback = stateCallback;
    }

    public void registerObservers() {
        try {
            HiddenApis.registerProcessObserver(new ProcessObserverImpl());
            log.i("Registered IProcessObserver");
        } catch (Throwable tr) {
            log.w("registerProcessObserver failed: " + tr.getMessage());
        }

        if (Build.VERSION.SDK_INT >= 24) {
            int flags = ShizukuConstants.UID_OBSERVER_GONE
                    | ShizukuConstants.UID_OBSERVER_IDLE
                    | ShizukuConstants.UID_OBSERVER_ACTIVE;
            if (Build.VERSION.SDK_INT >= 27) {
                flags |= ShizukuConstants.UID_OBSERVER_CACHED;
            }
            try {
                HiddenApis.registerUidObserver(new UidObserverImpl(), flags,
                        ShizukuConstants.PROCESS_STATE_UNKNOWN, null);
                log.i("Registered IUidObserver");
            } catch (Throwable tr) {
                log.w("registerUidObserver failed: " + tr.getMessage());
            }
        }
    }

    public void sendBinderToAllClients() {
        executor.execute(() -> {
            log.i("Scanning installed packages for Shizuku API clients...");
            int sent = 0;
            for (int userId : HiddenApis.getUserIds(log)) {
                List<PackageInfo> packages = HiddenApis.getInstalledPackagesWithPermissions(userId, log);
                log.i("User %d: scanned %d packages", userId, packages.size());
                for (PackageInfo pi : packages) {
                    if (pi == null || pi.packageName == null || !requestsApiV23(pi)) {
                        continue;
                    }
                    if (sendBinderToPackage(pi.packageName, userId)) {
                        sent++;
                    }
                }
            }
            log.i("Initial Binder broadcast complete: delivered=%d", sent);
        });
    }

    private void onPotentialClientActive(int uid, String source) {
        if (uid < 10000) {
            return;
        }
        if (stateCallback.hasAliveClient(uid)) {
            return;
        }
        synchronized (deliveredUids) {
            if (!deliveredUids.add(uid)) {
                return;
            }
        }
        executor.execute(() -> {
            List<String> pkgs = HiddenApis.getPackagesForUid(uid, log);
            int userId = HiddenApis.getUserId(uid);
            boolean deliveredAny = false;
            for (String pkg : pkgs) {
                PackageInfo pi = HiddenApis.getPackageInfo(pkg, PackageManager.GET_PERMISSIONS, userId, log);
                if (pi == null || !requestsApiV23(pi)) {
                    continue;
                }
                log.i("Observer (%s) delivering Binder to %s (uid=%d, user=%d)", source, pkg, uid, userId);
                if (sendBinderToPackage(pkg, userId)) {
                    deliveredAny = true;
                }
            }
            if (!deliveredAny) {
                synchronized (deliveredUids) {
                    deliveredUids.remove(uid);
                }
            }
        });
    }

    private void clearUid(int uid) {
        synchronized (deliveredUids) {
            deliveredUids.remove(uid);
        }
    }

    private static boolean requestsApiV23(PackageInfo pi) {
        if (pi.requestedPermissions == null) {
            return false;
        }
        for (String perm : pi.requestedPermissions) {
            if (ShizukuConstants.PERMISSION_API_V23.equals(perm)) {
                return true;
            }
        }
        return false;
    }

    private boolean sendBinderToPackage(String packageName, int userId) {
        HiddenApis.addPowerSaveTempWhitelistApp(packageName, 30_000L, userId, log);
        String authority = packageName + ".shizuku";
        IContentProvider provider = null;
        try {
            provider = HiddenApis.getContentProviderExternal(authority, userId);
            if (provider == null) {
                log.w("Provider is null for %s (user %d)", authority, userId);
                return false;
            }
            if (!provider.asBinder().pingBinder()) {
                log.w("Provider binder is dead for %s (user %d)", authority, userId);
                return false;
            }

            Bundle extra = new Bundle();
            extra.putParcelable(ShizukuConstants.EXTRA_BINDER, new BinderContainer(serviceBinder));
            Bundle reply = HiddenApis.callProviderCompat(
                    provider, authority, ShizukuConstants.METHOD_SEND_BINDER, null, extra, log);
            if (reply != null) {
                log.i("Delivered Binder to %s (user %d)", packageName, userId);
                return true;
            } else {
                log.w("sendBinder returned null bundle for %s (user %d)", packageName, userId);
                return false;
            }
        } catch (Throwable tr) {
            log.w("Failed delivering Binder to %s (user %d): %s", packageName, userId, tr.getMessage());
            return false;
        } finally {
            if (provider != null) {
                HiddenApis.removeContentProviderExternal(authority);
            }
        }
    }

    private final class ProcessObserverImpl extends IProcessObserver.Stub {
        @Override
        public void onForegroundActivitiesChanged(int pid, int uid, boolean foregroundActivities) {
            if (!foregroundActivities) {
                return;
            }
            synchronized (activeForegroundPids) {
                if (!activeForegroundPids.add(pid)) {
                    return;
                }
            }
            clearUid(uid);
            onPotentialClientActive(uid, "foreground");
        }

        @Override
        public void onProcessDied(int pid, int uid) {
            synchronized (activeForegroundPids) {
                activeForegroundPids.remove(pid);
            }
            clearUid(uid);
        }

        @Override
        public void onProcessStateChanged(int pid, int uid, int procState) {
            // Deprecated on API 26+, kept for stub compatibility.
        }

        @Override
        public void onForegroundServicesChanged(int pid, int uid, int serviceTypes) {
            // No-op.
        }

        @Override
        public void onProcessStarted(int pid, int processUid, int packageUid, String packageName, String processName) {
            if (!stateCallback.hasAliveClient(packageUid)) {
                clearUid(packageUid);
                onPotentialClientActive(packageUid, "processStarted");
            }
        }

        @Override
        public boolean onTransact(int code, Parcel data, Parcel reply, int flags) throws RemoteException {
            try {
                return super.onTransact(code, data, reply, flags);
            } catch (Throwable tr) {
                return true;
            }
        }
    }

    private final class UidObserverImpl extends IUidObserver.Stub {
        @Override
        public void onUidGone(int uid) {
            onUidGone(uid, false);
        }

        @Override
        public void onUidGone(int uid, boolean disabled) {
            clearUid(uid);
        }

        @Override
        public void onUidActive(int uid) {
            onPotentialClientActive(uid, "uidActive");
        }

        @Override
        public void onUidIdle(int uid) {
            onUidIdle(uid, false);
        }

        @Override
        public void onUidIdle(int uid, boolean disabled) {
            onPotentialClientActive(uid, "uidIdle");
        }

        @Override
        public void onUidStateChanged(int uid, int procState) {
        }

        @Override
        public void onUidStateChanged(int uid, int procState, long procStateSeq) {
        }

        @Override
        public void onUidStateChanged(int uid, int procState, long procStateSeq, int capability) {
        }

        @Override
        public void onUidCachedChanged(int uid, boolean cached) {
            if (!cached) {
                onPotentialClientActive(uid, "uidUncached");
            }
        }

        @Override
        public void onUidProcAdjChanged(int uid, int adj) {
        }

        @Override
        public boolean onTransact(int code, Parcel data, Parcel reply, int flags) throws RemoteException {
            try {
                return super.onTransact(code, data, reply, flags);
            } catch (Throwable tr) {
                return true;
            }
        }
    }
}
