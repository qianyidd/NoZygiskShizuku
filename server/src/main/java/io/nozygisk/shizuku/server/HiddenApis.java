package io.nozygisk.shizuku.server;

import android.app.ContentProviderHolder;
import android.app.IActivityManager;
import android.app.IProcessObserver;
import android.app.IUidObserver;
import android.content.AttributionSource;
import android.content.IContentProvider;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.ParceledListSlice;
import android.content.pm.UserInfo;
import android.os.Build;
import android.os.Bundle;
import android.os.IBinder;
import android.os.IDeviceIdleController;
import android.os.IUserManager;
import android.os.RemoteException;
import android.os.SELinux;
import android.os.ServiceManager;
import android.permission.IPermissionManager;
import android.system.Os;

import java.io.BufferedReader;
import java.io.FileReader;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Minimal hidden-API compatibility helpers for Android 7–16+ (primary target: Android 12 / API 31).
 * No external dependencies; hidden-stub classes are compileOnly and never packaged into server.dex.
 */
public final class HiddenApis {

    private HiddenApis() {
    }

    public static void waitSystemService(String name, DaemonLogger log) {
        int waited = 0;
        while (true) {
            try {
                if (ServiceManager.getService(name) != null) {
                    return;
                }
            } catch (Throwable t) {
                log.w("ServiceManager.getService(" + name + ") threw: " + t.getMessage());
            }
            if (waited % 5 == 0) {
                log.i("Waiting for system service '%s' (%ds)...", name, waited);
            }
            try {
                Thread.sleep(1000L);
            } catch (InterruptedException ignored) {
                return;
            }
            waited++;
        }
    }

    private static IActivityManager getAM() {
        IBinder b = ServiceManager.getService("activity");
        return b == null ? null : IActivityManager.Stub.asInterface(b);
    }

    private static android.content.pm.IPackageManager getPM() {
        IBinder b = ServiceManager.getService("package");
        return b == null ? null : android.content.pm.IPackageManager.Stub.asInterface(b);
    }

    private static IUserManager getUM() {
        IBinder b = ServiceManager.getService("user");
        return b == null ? null : IUserManager.Stub.asInterface(b);
    }

    private static IPermissionManager getPermM() {
        if (Build.VERSION.SDK_INT < 30) {
            return null;
        }
        IBinder b = ServiceManager.getService("permissionmgr");
        return b == null ? null : IPermissionManager.Stub.asInterface(b);
    }

    private static IDeviceIdleController getDeviceIdle() {
        if (Build.VERSION.SDK_INT < 30) {
            return null;
        }
        IBinder b = ServiceManager.getService("deviceidle");
        return b == null ? null : IDeviceIdleController.Stub.asInterface(b);
    }

    public static List<Integer> getUserIds(DaemonLogger log) {
        Set<Integer> ids = new LinkedHashSet<>();
        try {
            IUserManager um = getUM();
            if (um != null) {
                List<UserInfo> users;
                if (Build.VERSION.SDK_INT >= 30) {
                    try {
                        users = um.getUsers(true, true, true);
                    } catch (NoSuchMethodError e) {
                        users = um.getUsers(true);
                    }
                } else {
                    users = um.getUsers(true);
                }
                if (users != null) {
                    for (UserInfo info : users) {
                        if (info != null) {
                            ids.add(info.id);
                        }
                    }
                }
            }
        } catch (Throwable t) {
            log.w("getUserIds failed, falling back to user 0: " + t.getMessage());
        }
        if (ids.isEmpty()) {
            ids.add(0);
        }
        return new ArrayList<>(ids);
    }

    @SuppressWarnings("unchecked")
    public static List<PackageInfo> getInstalledPackagesWithPermissions(int userId, DaemonLogger log) {
        android.content.pm.IPackageManager pm = getPM();
        if (pm == null) {
            return Collections.emptyList();
        }
        int flags = PackageManager.GET_PERMISSIONS;
        try {
            ParceledListSlice<PackageInfo> slice;
            if (Build.VERSION.SDK_INT >= 33) {
                slice = pm.getInstalledPackages((long) flags, userId);
            } else {
                slice = pm.getInstalledPackages(flags, userId);
            }
            if (slice != null && slice.getList() != null) {
                return slice.getList();
            }
        } catch (NoSuchMethodError e) {
            // Reflection fallback for future SDK return-type changes (e.g., PackageInfoList)
            log.w("getInstalledPackages direct call failed, trying reflection: " + e.getMessage());
            try {
                Method m = pm.getClass().getMethod("getInstalledPackages", long.class, int.class);
                Object result = m.invoke(pm, (long) flags, userId);
                if (result != null) {
                    Method getList = result.getClass().getMethod("getList");
                    Object list = getList.invoke(result);
                    if (list instanceof List<?>) {
                        return (List<PackageInfo>) list;
                    }
                }
            } catch (Throwable inner) {
                log.e("getInstalledPackages reflection fallback failed", inner);
            }
        } catch (Throwable t) {
            log.e("getInstalledPackages failed for user " + userId, t);
        }
        return Collections.emptyList();
    }

    public static PackageInfo getPackageInfo(String pkg, long flags, int userId, DaemonLogger log) {
        android.content.pm.IPackageManager pm = getPM();
        if (pm == null || pkg == null) {
            return null;
        }
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                return pm.getPackageInfo(pkg, flags, userId);
            } else {
                return pm.getPackageInfo(pkg, (int) flags, userId);
            }
        } catch (NoSuchMethodError e) {
            if (log != null) {
                log.w("getPackageInfo direct call threw NoSuchMethodError for %s, trying reflection: %s", pkg, e.getMessage());
            }
            Object result = invokePmPkgMethodReflect(pm, "getPackageInfo", pkg, flags, userId, log);
            return result instanceof PackageInfo ? (PackageInfo) result : null;
        } catch (Throwable t) {
            if (log != null) {
                log.w("getPackageInfo failed for %s (user %d): %s", pkg, userId, t.getMessage());
            }
            return null;
        }
    }

    public static ApplicationInfo getApplicationInfo(String pkg, long flags, int userId) {
        android.content.pm.IPackageManager pm = getPM();
        if (pm == null || pkg == null) {
            return null;
        }
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                return pm.getApplicationInfo(pkg, flags, userId);
            } else {
                return pm.getApplicationInfo(pkg, (int) flags, userId);
            }
        } catch (NoSuchMethodError e) {
            Object result = invokePmPkgMethodReflect(pm, "getApplicationInfo", pkg, flags, userId, null);
            return result instanceof ApplicationInfo ? (ApplicationInfo) result : null;
        } catch (Throwable t) {
            return null;
        }
    }

    private static Object invokePmPkgMethodReflect(
            Object pm, String methodName, String pkg, long flags, int userId, DaemonLogger log) {
        try {
            Method mLong = pm.getClass().getMethod(methodName, String.class, long.class, int.class);
            return mLong.invoke(pm, pkg, flags, userId);
        } catch (Throwable ignored) {
        }
        try {
            Method mInt = pm.getClass().getMethod(methodName, String.class, int.class, int.class);
            return mInt.invoke(pm, pkg, (int) flags, userId);
        } catch (Throwable tr) {
            if (log != null) {
                log.w("Reflection fallback %s(%s, user=%d) failed: %s", methodName, pkg, userId, tr.toString());
            }
            return null;
        }
    }

    public static List<String> getPackagesForUid(int uid, DaemonLogger log) {
        android.content.pm.IPackageManager pm = getPM();
        if (pm == null) {
            return Collections.emptyList();
        }
        try {
            String[] pkgs = pm.getPackagesForUid(uid);
            if (pkgs == null || pkgs.length == 0) {
                return Collections.emptyList();
            }
            List<String> out = new ArrayList<>(pkgs.length);
            for (String p : pkgs) {
                if (p != null && !p.isEmpty()) {
                    out.add(p);
                }
            }
            return out;
        } catch (Throwable t) {
            if (log != null) {
                log.w("getPackagesForUid(%d) failed: %s", uid, t.getMessage());
            }
            return Collections.emptyList();
        }
    }

    public static int checkUidPermission(String permName, int uid) throws RemoteException {
        if (uid == 0) {
            return PackageManager.PERMISSION_GRANTED;
        }
        if (Build.VERSION.SDK_INT == 30) {
            IPermissionManager permM = getPermM();
            if (permM != null) {
                try {
                    return permM.checkUidPermission(permName, uid);
                } catch (LinkageError e) {
                    Integer reflected = checkUidPermissionReflect(permM, permName, uid);
                    if (reflected != null) {
                        return reflected;
                    }
                }
            }
        }
        android.content.pm.IPackageManager pm = getPM();
        if (pm == null) {
            return PackageManager.PERMISSION_DENIED;
        }
        try {
            return pm.checkUidPermission(permName, uid);
        } catch (LinkageError e) {
            Integer reflected = checkUidPermissionReflect(pm, permName, uid);
            if (reflected != null) {
                return reflected;
            }
            IPermissionManager permM = getPermM();
            if (permM != null) {
                reflected = checkUidPermissionReflect(permM, permName, uid);
                if (reflected != null) {
                    return reflected;
                }
            }
            return PackageManager.PERMISSION_DENIED;
        }
    }

    private static Integer checkUidPermissionReflect(Object target, String permName, int uid) {
        try {
            Method m = target.getClass().getMethod("checkUidPermission", String.class, int.class);
            Object res = m.invoke(target, permName, uid);
            if (res instanceof Integer) {
                return (Integer) res;
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    public static String getSystemProperty(String name, String defaultValue) {
        try {
            Class<?> sp = Class.forName("android.os.SystemProperties");
            Method m = sp.getMethod("get", String.class, String.class);
            Object res = m.invoke(null, name, defaultValue);
            return res instanceof String ? (String) res : defaultValue;
        } catch (Throwable tr) {
            throw new IllegalStateException("SystemProperties.get reflection failed: " + tr.toString(), tr);
        }
    }

    public static void setSystemProperty(String name, String value) {
        try {
            Class<?> sp = Class.forName("android.os.SystemProperties");
            Method m = sp.getMethod("set", String.class, String.class);
            m.invoke(null, name, value);
        } catch (Throwable tr) {
            throw new IllegalStateException("SystemProperties.set reflection failed: " + tr.toString(), tr);
        }
    }

    public static void addPowerSaveTempWhitelistApp(String pkg, long durationMs, int userId, DaemonLogger log) {
        try {
            IDeviceIdleController dic = getDeviceIdle();
            if (dic == null) {
                return;
            }
            if (Build.VERSION.SDK_INT >= 31) {
                dic.addPowerSaveTempWhitelistApp(pkg, durationMs, userId,
                        ShizukuConstants.POWER_EXEMPTION_REASON_SHELL, "shell");
            } else {
                dic.addPowerSaveTempWhitelistApp(pkg, durationMs, userId, "shell");
            }
        } catch (Throwable t) {
            if (log != null) {
                log.w("addPowerSaveTempWhitelistApp(%s, u%d) ignored: %s", pkg, userId, t.getMessage());
            }
        }
    }

    public static IContentProvider getContentProviderExternal(String authority, int userId) throws RemoteException {
        IActivityManager am = getAM();
        if (am == null) {
            throw new IllegalStateException("activity service is null");
        }
        ContentProviderHolder holder;
        if (Build.VERSION.SDK_INT >= 29) {
            // Pass token=null so system_server uses refcount instead of BinderProxy HashMap key.
            holder = am.getContentProviderExternal(authority, userId, null, authority);
        } else {
            holder = am.getContentProviderExternal(authority, userId, null);
        }
        return holder != null ? holder.provider : null;
    }

    public static void removeContentProviderExternal(String authority) {
        try {
            IActivityManager am = getAM();
            if (am != null) {
                am.removeContentProviderExternal(authority, null);
            }
        } catch (Throwable ignored) {
        }
    }

    public static Bundle callProviderCompat(
            IContentProvider provider,
            String authority,
            String method,
            String arg,
            Bundle extras,
            DaemonLogger log) throws RemoteException {
        if (Build.VERSION.SDK_INT >= 31) {
            try {
                AttributionSource attr = new AttributionSource.Builder(Os.getuid())
                        .setPackageName(null)
                        .build();
                return provider.call(attr, authority, method, arg, extras);
            } catch (LinkageError e) {
                if (log != null) {
                    log.w("callProviderCompat API31 AttributionSource overload failed, falling back to API30: " + e.getMessage());
                }
                return provider.call((String) null, (String) null, authority, method, arg, extras);
            } catch (SecurityException | IllegalArgumentException e) {
                if (log != null) {
                    log.w("callProviderCompat with null package failed (%s), retrying with package='android'", e.getMessage());
                }
                AttributionSource attr = new AttributionSource.Builder(Os.getuid())
                        .setPackageName("android")
                        .build();
                return provider.call(attr, authority, method, arg, extras);
            }
        } else if (Build.VERSION.SDK_INT == 30) {
            return provider.call((String) null, (String) null, authority, method, arg, extras);
        } else if (Build.VERSION.SDK_INT == 29) {
            return provider.call((String) null, authority, method, arg, extras);
        } else {
            return provider.call((String) null, method, arg, extras);
        }
    }

    public static void registerProcessObserver(IProcessObserver observer) throws RemoteException {
        IActivityManager am = getAM();
        if (am != null) {
            am.registerProcessObserver(observer);
        }
    }

    public static void registerUidObserver(IUidObserver observer, int which, int cutpoint, String callingPackage)
            throws RemoteException {
        IActivityManager am = getAM();
        if (am != null) {
            am.registerUidObserver(observer, which, cutpoint, callingPackage);
        }
    }

    public static int getUserId(int uid) {
        return uid / 100000;
    }

    public static int getAppId(int uid) {
        return uid % 100000;
    }

    public static String getSELinuxContextSafe() {
        try {
            String ctx = SELinux.getContext();
            if (ctx != null && !ctx.isEmpty()) {
                return ctx.trim();
            }
        } catch (Throwable ignored) {
        }
        try (BufferedReader br = new BufferedReader(new FileReader("/proc/self/attr/current"))) {
            String line = br.readLine();
            if (line != null) {
                return line.replace("\0", "").trim();
            }
        } catch (Throwable ignored) {
        }
        return "unknown";
    }
}
