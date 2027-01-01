package io.nozygisk.shizuku.server;

import android.content.Intent;
import android.os.Binder;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Parcel;
import android.os.RemoteException;
import android.system.Os;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import moe.shizuku.server.IRemoteProcess;
import moe.shizuku.server.IShizukuApplication;
import moe.shizuku.server.IShizukuService;
import moe.shizuku.server.IShizukuServiceConnection;

/**
 * Core Shizuku-API v13 compatible Binder service running as root (uid=0) inside app_process.
 *
 * Security model:
 * - Default deny: clients start unprivileged until explicitly approved in config/grants.conf.
 * - Never trusts client-claimed package names; always verifies against
 *   IPackageManager.getPackagesForUid(Binder.getCallingUid()).
 * - attachUserService() and exit() are strictly restricted to callers with uid == Os.getuid() (root).
 */
public final class NoZygiskShizukuService extends IShizukuService.Stub {

    private static final class ClientRecord {
        final int uid;
        final int pid;
        final IShizukuApplication app;
        final String packageName;
        final List<String> verifiedPackages;
        final int apiVersion;
        volatile boolean allowed;
        IBinder.DeathRecipient deathRecipient;

        ClientRecord(int uid, int pid, IShizukuApplication app, String packageName,
                     List<String> verifiedPackages, int apiVersion, boolean allowed) {
            this.uid = uid;
            this.pid = pid;
            this.app = app;
            this.packageName = packageName;
            this.verifiedPackages = new ArrayList<>(verifiedPackages);
            this.apiVersion = apiVersion;
            this.allowed = allowed;
        }

        void dispatchPermissionResult(int requestCode, boolean granted, DaemonLogger log) {
            Bundle data = new Bundle();
            data.putBoolean(ShizukuConstants.REQUEST_PERMISSION_REPLY_ALLOWED, granted);
            try {
                app.dispatchRequestPermissionResult(requestCode, data);
            } catch (Throwable tr) {
                log.w("dispatchRequestPermissionResult failed for %s (uid=%d, pid=%d): %s",
                        packageName, uid, pid, tr.getMessage());
            }
        }
    }

    private final File modDir;
    private final DaemonLogger log;
    private final AuthStore authStore;
    private final UserServiceManager userServiceManager;
    private final long startedAtMs;
    private final int serverPid;
    private final int serverUid;
    private final String secontext;
    private final Runnable shutdownCallback;

    private final Object clientsLock = new Object();
    private final List<ClientRecord> clients = new ArrayList<>();
    private final Map<String, AuthStore.PendingRequest> pendingRequests = new LinkedHashMap<>();
    private final Map<String, Long> lastRequestedAtByApp = new LinkedHashMap<>();
    private volatile AppListManager appListManager;

    public NoZygiskShizukuService(
            File modDir,
            Handler mainHandler,
            DaemonLogger log,
            AuthStore authStore,
            long startedAtMs,
            String secontext,
            Runnable shutdownCallback) {
        this.modDir = modDir;
        this.log = log;
        this.authStore = authStore;
        this.startedAtMs = startedAtMs;
        this.serverPid = Os.getpid();
        this.serverUid = Os.getuid();
        this.secontext = secontext;
        this.shutdownCallback = shutdownCallback;
        this.userServiceManager = new UserServiceManager(modDir, mainHandler, log, this::writeStateSnapshot);
        writeStateSnapshot();
    }

    public void setAppListManager(AppListManager appListManager) {
        this.appListManager = appListManager;
    }

    public boolean isPackageAllowed(int uid, String pkg) {
        return authStore.isAllowedForApp(uid, pkg);
    }

    public long getRequestedAt(int uid, String pkg) {
        synchronized (clientsLock) {
            Long ts = lastRequestedAtByApp.get(uid + ":" + pkg);
            return ts == null ? 0L : ts;
        }
    }

    public boolean isPackageAttached(int uid, String pkg) {
        synchronized (clientsLock) {
            for (ClientRecord r : clients) {
                if (r.uid == uid && pkg.equals(r.packageName) && r.app.asBinder().pingBinder()) {
                    return true;
                }
            }
        }
        return false;
    }

    public boolean hasAliveClient(int uid) {
        synchronized (clientsLock) {
            for (ClientRecord r : clients) {
                if (r.uid == uid && r.app.asBinder().pingBinder()) {
                    return true;
                }
            }
        }
        return false;
    }

    public void destroyAllUserServices() {
        userServiceManager.destroyAll();
    }

    public void markStopped() {
        authStore.markStoppedState(serverPid, serverUid, secontext, modDir.getAbsolutePath(), startedAtMs);
    }

    /**
     * Reloads grants.conf if changed and applies decisions to live clients,
     * pending permission requests, and active UserServices.
     */
    public void syncAuthChanges(boolean forceSnapshot) {
        boolean changed = authStore.syncIfChanged();
        if (!changed) {
            if (forceSnapshot) {
                writeStateSnapshot();
            }
            return;
        }

        List<String> revokedPackages = new ArrayList<>();
        List<ClientRecord> toNotifyAllowed = new ArrayList<>();
        List<Integer> toNotifyAllowedCodes = new ArrayList<>();
        List<ClientRecord> toNotifyDenied = new ArrayList<>();
        List<Integer> toNotifyDeniedCodes = new ArrayList<>();

        synchronized (clientsLock) {
            for (AuthStore.GrantEntry g : authStore.listGrants()) {
                if (g.allowed) {
                    lastRequestedAtByApp.remove(g.uid + ":" + g.packageName);
                }
            }

            for (ClientRecord c : clients) {
                boolean prev = c.allowed;
                boolean now = authStore.isAllowed(c.uid, c.verifiedPackages);
                c.allowed = now;
                if (prev && !now) {
                    log.i("Permission REVOKED for %s (uid=%d, pid=%d)", c.packageName, c.uid, c.pid);
                    revokedPackages.add(c.packageName);
                } else if (!prev && now) {
                    log.i("Permission GRANTED for %s (uid=%d, pid=%d)", c.packageName, c.uid, c.pid);
                    lastRequestedAtByApp.remove(c.uid + ":" + c.packageName);
                }
            }

            Iterator<Map.Entry<String, AuthStore.PendingRequest>> it = pendingRequests.entrySet().iterator();
            while (it.hasNext()) {
                AuthStore.PendingRequest req = it.next().getValue();
                AuthStore.GrantEntry entry = authStore.getEntry(req.uid, req.packages);
                if (entry != null && (entry.allowed || entry.updatedAtMs >= req.requestedAtMs)) {
                    it.remove();
                    if (entry.allowed) {
                        lastRequestedAtByApp.remove(req.uid + ":" + req.packageName);
                        for (String p : req.packages) {
                            lastRequestedAtByApp.remove(req.uid + ":" + p);
                        }
                    }
                    for (ClientRecord c : clients) {
                        if (c.uid == req.uid && c.pid == req.pid) {
                            c.allowed = entry.allowed;
                            if (entry.allowed) {
                                toNotifyAllowed.add(c);
                                toNotifyAllowedCodes.add(req.requestCode);
                            } else {
                                toNotifyDenied.add(c);
                                toNotifyDeniedCodes.add(req.requestCode);
                            }
                        }
                    }
                }
            }
        }

        for (String pkg : revokedPackages) {
            userServiceManager.removeUserServicesForPackage(pkg);
        }
        for (int i = 0; i < toNotifyAllowed.size(); i++) {
            toNotifyAllowed.get(i).dispatchPermissionResult(toNotifyAllowedCodes.get(i), true, log);
        }
        for (int i = 0; i < toNotifyDenied.size(); i++) {
            toNotifyDenied.get(i).dispatchPermissionResult(toNotifyDeniedCodes.get(i), false, log);
        }
        AppListManager alm = this.appListManager;
        if (alm != null) {
            alm.rewriteAppsJsonFromCache(this);
        }
        writeStateSnapshot();
    }

    public void writeStateSnapshot() {
        List<ClientRecord> clientsCopy;
        List<AuthStore.PendingRequest> pendingCopy;
        Map<String, Long> requestedCopy;
        synchronized (clientsLock) {
            clientsCopy = new ArrayList<>(clients);
            pendingCopy = new ArrayList<>(pendingRequests.values());
            requestedCopy = new LinkedHashMap<>(lastRequestedAtByApp);
        }

        authStore.writePendingJson(pendingCopy);

        try {
            JSONObject root = new JSONObject();
            root.put("running", true);
            root.put("pid", serverPid);
            root.put("uid", serverUid);
            root.put("secontext", secontext);
            root.put("apiVersion", ShizukuConstants.SERVER_VERSION);
            root.put("patchVersion", ShizukuConstants.SERVER_PATCH_VERSION);
            root.put("versionName", ShizukuConstants.DAEMON_VERSION_NAME);
            root.put("moduleDir", modDir.getAbsolutePath());
            root.put("startedAt", startedAtMs);
            root.put("updatedAt", System.currentTimeMillis());

            JSONArray cliArr = new JSONArray();
            for (ClientRecord c : clientsCopy) {
                JSONObject o = new JSONObject();
                o.put("uid", c.uid);
                o.put("pid", c.pid);
                o.put("packageName", c.packageName);
                o.put("allowed", c.allowed);
                o.put("apiVersion", c.apiVersion);
                cliArr.put(o);
            }
            root.put("attachedClients", cliArr);

            JSONArray pendArr = new JSONArray();
            Map<String, Boolean> pendingKeySet = new LinkedHashMap<>();
            for (AuthStore.PendingRequest p : pendingCopy) {
                pendingKeySet.put(p.uid + ":" + p.packageName, Boolean.TRUE);
                JSONObject o = new JSONObject();
                o.put("uid", p.uid);
                o.put("pid", p.pid);
                o.put("packageName", p.packageName);
                JSONArray pk = new JSONArray();
                for (String s : p.packages) {
                    pk.put(s);
                }
                o.put("packages", pk);
                o.put("requestCode", p.requestCode);
                o.put("requestedAt", p.requestedAtMs);
                pendArr.put(o);
            }
            root.put("pendingRequests", pendArr);

            JSONArray reqArr = new JSONArray();
            for (Map.Entry<String, Long> e : requestedCopy.entrySet()) {
                String k = e.getKey();
                int idx = k.indexOf(':');
                if (idx <= 0 || idx >= k.length() - 1) {
                    continue;
                }
                int rUid;
                try {
                    rUid = Integer.parseInt(k.substring(0, idx));
                } catch (NumberFormatException ignored) {
                    continue;
                }
                String rPkg = k.substring(idx + 1);
                JSONObject o = new JSONObject();
                o.put("uid", rUid);
                o.put("packageName", rPkg);
                o.put("requestedAt", e.getValue());
                o.put("pending", pendingKeySet.containsKey(k));
                reqArr.put(o);
            }
            root.put("requestedApps", reqArr);

            JSONArray usArr = new JSONArray();
            for (String k : userServiceManager.listActiveKeys()) {
                usArr.put(k);
            }
            root.put("activeUserServices", usArr);
            root.put("grants", authStore.buildGrantsJson());

            JSONObject summaryObj = new JSONObject();
            AppListManager alm = this.appListManager;
            if (alm != null) {
                AppListManager.Summary sum = alm.getSummary();
                summaryObj.put("total", sum.total);
                summaryObj.put("shizukuCount", sum.shizukuCount);
                summaryObj.put("appsUpdatedAt", sum.appsUpdatedAt);
            } else {
                summaryObj.put("total", 0);
                summaryObj.put("shizukuCount", 0);
                summaryObj.put("appsUpdatedAt", 0L);
            }
            root.put("appsSummary", summaryObj);

            authStore.writeStateJson(root);
        } catch (JSONException ignored) {
        }
    }

    private void enforceCallingPermission(String func) {
        int callingUid = Binder.getCallingUid();
        int callingPid = Binder.getCallingPid();
        if (callingUid == serverUid) {
            return;
        }
        syncAuthChanges(false);
        ClientRecord rec = findClient(callingUid, callingPid);
        if (rec == null) {
            String msg = "Permission Denial: " + func + " from uid=" + callingUid + " pid=" + callingPid + " is not an attached client";
            log.w(msg);
            throw new SecurityException(msg);
        }
        // Re-check against verified package list on disk-backed store (default deny).
        boolean allowed = authStore.isAllowed(callingUid, rec.verifiedPackages);
        rec.allowed = allowed;
        if (!allowed) {
            String msg = "Permission Denial: " + func + " from " + rec.packageName + " (uid=" + callingUid + ", pid=" + callingPid + ") not approved";
            log.w(msg);
            throw new SecurityException(msg);
        }
    }

    private ClientRecord findClient(int uid, int pid) {
        synchronized (clientsLock) {
            for (ClientRecord r : clients) {
                if (r.uid == uid && r.pid == pid) {
                    return r;
                }
            }
        }
        return null;
    }

    private ClientRecord requireClient(int uid, int pid) {
        ClientRecord r = findClient(uid, pid);
        if (r == null) {
            throw new IllegalStateException("Caller (uid=" + uid + ", pid=" + pid + ") is not an attached client");
        }
        return r;
    }

    private void transactRemote(Parcel data, Parcel reply, int flags) throws RemoteException {
        enforceCallingPermission("transactRemote");

        IBinder targetBinder = data.readStrongBinder();
        if (targetBinder == null) {
            throw new IllegalArgumentException("target binder is null");
        }
        int targetCode = data.readInt();
        ClientRecord rec = findClient(Binder.getCallingUid(), Binder.getCallingPid());
        int targetFlags = (rec != null && rec.apiVersion >= 13) ? data.readInt() : flags;

        Parcel newData = Parcel.obtain();
        try {
            newData.appendFrom(data, data.dataPosition(), data.dataAvail());
            long identity = Binder.clearCallingIdentity();
            try {
                targetBinder.transact(targetCode, newData, reply, targetFlags);
            } finally {
                Binder.restoreCallingIdentity(identity);
            }
        } finally {
            newData.recycle();
        }
    }

    @Override
    public boolean onTransact(int code, Parcel data, Parcel reply, int flags) throws RemoteException {
        if (code == ShizukuConstants.BINDER_TRANSACTION_transact) {
            data.enforceInterface(ShizukuConstants.BINDER_DESCRIPTOR);
            transactRemote(data, reply, flags);
            return true;
        } else if (code == ShizukuConstants.BINDER_TRANSACTION_attachApplication_legacy) {
            // Compatibility with Shizuku API v11/v12 clients
            data.enforceInterface(ShizukuConstants.BINDER_DESCRIPTOR);
            IBinder binder = data.readStrongBinder();
            String pkg = data.readString();
            Bundle args = new Bundle();
            args.putString(ShizukuConstants.ATTACH_APPLICATION_PACKAGE_NAME, pkg);
            args.putInt(ShizukuConstants.ATTACH_APPLICATION_API_VERSION, -1);
            attachApplication(IShizukuApplication.Stub.asInterface(binder), args);
            reply.writeNoException();
            return true;
        }
        return super.onTransact(code, data, reply, flags);
    }

    @Override
    public int getVersion() {
        enforceCallingPermission("getVersion");
        return ShizukuConstants.SERVER_VERSION;
    }

    @Override
    public int getUid() {
        enforceCallingPermission("getUid");
        return serverUid;
    }

    @Override
    public int checkPermission(String permission) throws RemoteException {
        enforceCallingPermission("checkPermission");
        return HiddenApis.checkUidPermission(permission, serverUid);
    }

    @Override
    public IRemoteProcess newProcess(String[] cmd, String[] env, String dir) {
        enforceCallingPermission("newProcess");
        try {
            Process p = Runtime.getRuntime().exec(cmd, env, dir != null ? new File(dir) : null);
            ClientRecord rec = findClient(Binder.getCallingUid(), Binder.getCallingPid());
            IBinder token = rec != null ? rec.app.asBinder() : null;
            return new RemoteProcessHolder(p, token);
        } catch (IOException e) {
            throw new IllegalStateException(e.getMessage());
        }
    }

    @Override
    public String getSELinuxContext() {
        enforceCallingPermission("getSELinuxContext");
        return secontext;
    }

    @Override
    public String getSystemProperty(String name, String defaultValue) {
        enforceCallingPermission("getSystemProperty");
        return HiddenApis.getSystemProperty(name, defaultValue);
    }

    @Override
    public void setSystemProperty(String name, String value) {
        enforceCallingPermission("setSystemProperty");
        HiddenApis.setSystemProperty(name, value);
    }

    @Override
    public int addUserService(IShizukuServiceConnection conn, Bundle args) {
        enforceCallingPermission("addUserService");
        ClientRecord rec = findClient(Binder.getCallingUid(), Binder.getCallingPid());
        int apiVer = rec != null ? rec.apiVersion : ShizukuConstants.SERVER_VERSION;
        return userServiceManager.addUserService(conn, args, apiVer);
    }

    @Override
    public int removeUserService(IShizukuServiceConnection conn, Bundle args) {
        enforceCallingPermission("removeUserService");
        return userServiceManager.removeUserService(conn, args);
    }

    @Override
    public void requestPermission(int requestCode) {
        int callingUid = Binder.getCallingUid();
        int callingPid = Binder.getCallingPid();
        if (callingUid == serverUid || callingPid == serverPid) {
            return;
        }

        ClientRecord rec = requireClient(callingUid, callingPid);
        List<String> verified = HiddenApis.getPackagesForUid(callingUid, log);
        if (!verified.contains(rec.packageName)) {
            throw new SecurityException("Verified package mismatch for uid=" + callingUid);
        }

        syncAuthChanges(false);
        if (authStore.isAllowed(callingUid, verified)) {
            rec.allowed = true;
            synchronized (clientsLock) {
                lastRequestedAtByApp.remove(callingUid + ":" + rec.packageName);
            }
            log.i("requestPermission(%d) auto-replied ALLOWED for already-approved %s (uid=%d)",
                    requestCode, rec.packageName, callingUid);
            rec.dispatchPermissionResult(requestCode, true, log);
            AppListManager alm = this.appListManager;
            if (alm != null) {
                alm.rewriteAppsJsonFromCache(this);
            }
            writeStateSnapshot();
            return;
        }

        long now = System.currentTimeMillis();
        String pKey = callingUid + ":" + callingPid;
        String appKey = callingUid + ":" + rec.packageName;
        synchronized (clientsLock) {
            lastRequestedAtByApp.put(appKey, now);
            pendingRequests.put(pKey, new AuthStore.PendingRequest(
                    callingUid, callingPid, rec.packageName, verified, requestCode, now));
        }
        log.i("Permission request recorded (awaiting manual toggle in WebUI): %s (uid=%d, pid=%d, requestCode=%d)",
                rec.packageName, callingUid, callingPid, requestCode);
        AppListManager alm = this.appListManager;
        if (alm != null) {
            alm.rewriteAppsJsonFromCache(this);
        }
        writeStateSnapshot();
    }

    @Override
    public boolean checkSelfPermission() {
        int callingUid = Binder.getCallingUid();
        int callingPid = Binder.getCallingPid();
        if (callingUid == serverUid || callingPid == serverPid) {
            return true;
        }
        syncAuthChanges(false);
        ClientRecord rec = requireClient(callingUid, callingPid);
        boolean allowed = authStore.isAllowed(callingUid, rec.verifiedPackages);
        rec.allowed = allowed;
        return allowed;
    }

    @Override
    public boolean shouldShowRequestPermissionRationale() {
        int callingUid = Binder.getCallingUid();
        int callingPid = Binder.getCallingPid();
        if (callingUid == serverUid || callingPid == serverPid) {
            return false;
        }
        syncAuthChanges(false);
        ClientRecord rec = requireClient(callingUid, callingPid);
        return authStore.isDenied(callingUid, rec.verifiedPackages);
    }

    @Override
    public void attachApplication(IShizukuApplication application, Bundle args) {
        if (application == null || args == null) {
            return;
        }
        String requestedPkg = args.getString(ShizukuConstants.ATTACH_APPLICATION_PACKAGE_NAME);
        if (requestedPkg == null || requestedPkg.isEmpty()) {
            throw new SecurityException("missing attach package name");
        }
        int apiVersion = args.getInt(ShizukuConstants.ATTACH_APPLICATION_API_VERSION, -1);

        int callingUid = Binder.getCallingUid();
        int callingPid = Binder.getCallingPid();

        // Always verify claimed package name against system PackageManager.
        List<String> verifiedPackages = HiddenApis.getPackagesForUid(callingUid, log);
        if (!verifiedPackages.contains(requestedPkg)) {
            log.w("REJECTED attachApplication: claimed pkg '%s' does not belong to uid=%d (actual=%s)",
                    requestedPkg, callingUid, verifiedPackages.toString());
            throw new SecurityException("Package " + requestedPkg + " does not belong to uid " + callingUid);
        }

        syncAuthChanges(false);
        boolean allowed = authStore.isAllowed(callingUid, verifiedPackages);
        boolean denied = authStore.isDenied(callingUid, verifiedPackages);

        ClientRecord rec = new ClientRecord(callingUid, callingPid, application, requestedPkg, verifiedPackages, apiVersion, allowed);
        IBinder appBinder = application.asBinder();
        rec.deathRecipient = () -> {
            synchronized (clientsLock) {
                clients.remove(rec);
                pendingRequests.remove(callingUid + ":" + callingPid);
            }
            log.i("Client died: %s (uid=%d, pid=%d)", requestedPkg, callingUid, callingPid);
            writeStateSnapshot();
        };

        try {
            appBinder.linkToDeath(rec.deathRecipient, 0);
        } catch (RemoteException e) {
            log.w("attachApplication linkToDeath failed for " + requestedPkg, e);
            return;
        }

        synchronized (clientsLock) {
            Iterator<ClientRecord> it = clients.iterator();
            while (it.hasNext()) {
                ClientRecord old = it.next();
                if (old.uid == callingUid && old.pid == callingPid) {
                    try {
                        old.app.asBinder().unlinkToDeath(old.deathRecipient, 0);
                    } catch (Throwable ignored) {
                    }
                    it.remove();
                }
            }
            clients.add(rec);
        }

        log.i("Client attached: %s (uid=%d, pid=%d, api=%d, allowed=%s)",
                requestedPkg, callingUid, callingPid, apiVersion, allowed);

        int replyServerVersion = (apiVersion == -1) ? 12 : ShizukuConstants.SERVER_VERSION;
        Bundle reply = new Bundle();
        reply.putInt(ShizukuConstants.BIND_APPLICATION_SERVER_UID, serverUid);
        reply.putInt(ShizukuConstants.BIND_APPLICATION_SERVER_VERSION, replyServerVersion);
        reply.putInt(ShizukuConstants.BIND_APPLICATION_SERVER_PATCH_VERSION, ShizukuConstants.SERVER_PATCH_VERSION);
        reply.putString(ShizukuConstants.BIND_APPLICATION_SERVER_SECONTEXT, secontext);
        reply.putBoolean(ShizukuConstants.BIND_APPLICATION_PERMISSION_GRANTED, allowed);
        reply.putBoolean(ShizukuConstants.BIND_APPLICATION_SHOULD_SHOW_REQUEST_PERMISSION_RATIONALE, denied);

        try {
            application.bindApplication(reply);
        } catch (Throwable tr) {
            log.w("bindApplication callback failed for " + requestedPkg, tr);
        }
        writeStateSnapshot();
    }

    @Override
    public void exit() {
        if (Binder.getCallingUid() != serverUid) {
            throw new SecurityException("Permission Denial: exit() restricted to root daemon uid");
        }
        log.i("exit() invoked by root caller");
        if (shutdownCallback != null) {
            shutdownCallback.run();
        }
    }

    @Override
    public void attachUserService(IBinder binder, Bundle options) {
        if (Binder.getCallingUid() != serverUid) {
            log.w("REJECTED attachUserService from non-root uid=%d", Binder.getCallingUid());
            throw new SecurityException("Permission Denial: attachUserService restricted to root");
        }
        userServiceManager.attachUserService(binder, options);
    }

    @Override
    public void dispatchPackageChanged(Intent intent) {
        // Sui-only method; no-op in Phase 1 MVP.
    }

    @Override
    public boolean isHidden(int uid) {
        // Sui-only method; no-op in Phase 1 MVP.
        return false;
    }

    @Override
    public void dispatchPermissionConfirmationResult(int requestUid, int requestPid, int requestCode, Bundle data) {
        // Managed exclusively via config/grants.conf (WebUI / control.sh); reject untrusted Binder callers.
        if (Binder.getCallingUid() != serverUid) {
            log.w("REJECTED dispatchPermissionConfirmationResult from non-root uid=%d", Binder.getCallingUid());
            return;
        }
        syncAuthChanges(true);
    }

    @Override
    public int getFlagsForUid(int uid, int mask) {
        if (Binder.getCallingUid() != serverUid) {
            throw new SecurityException("Permission Denial: getFlagsForUid restricted to root");
        }
        syncAuthChanges(false);
        List<String> pkgs = HiddenApis.getPackagesForUid(uid, log);
        Boolean decision = authStore.getDecision(uid, pkgs);
        if (Boolean.TRUE.equals(decision)) {
            return ShizukuConstants.FLAG_ALLOWED & mask;
        }
        if (Boolean.FALSE.equals(decision)) {
            return ShizukuConstants.FLAG_DENIED & mask;
        }
        return 0;
    }

    @Override
    public void updateFlagsForUid(int uid, int mask, int value) {
        if (Binder.getCallingUid() != serverUid) {
            throw new SecurityException("Permission Denial: updateFlagsForUid restricted to root");
        }
        log.w("updateFlagsForUid ignored in MVP; use config/grants.conf or WebUI");
    }
}
