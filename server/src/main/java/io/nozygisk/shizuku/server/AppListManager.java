package io.nozygisk.shizuku.server;

import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Scans installed packages on a dedicated background thread and writes a separate
 * runtime/apps.json file so runtime/state.json stays small for periodic WebUI polling.
 */
public final class AppListManager {

    public static final class AppEntry {
        public final int uid;
        public final int userId;
        public final String packageName;
        public final String label;
        public final boolean system;
        public final boolean shizuku;

        public AppEntry(int uid, int userId, String packageName, String label, boolean system, boolean shizuku) {
            this.uid = uid;
            this.userId = userId;
            this.packageName = packageName;
            this.label = label;
            this.system = system;
            this.shizuku = shizuku;
        }
    }

    public static final class Summary {
        public final int total;
        public final int shizukuCount;
        public final long appsUpdatedAt;

        public Summary(int total, int shizukuCount, long appsUpdatedAt) {
            this.total = total;
            this.shizukuCount = shizukuCount;
            this.appsUpdatedAt = appsUpdatedAt;
        }
    }

    private final File appsJsonFile;
    private final DaemonLogger log;
    private final ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "AppListScannerThread");
        t.setDaemon(true);
        return t;
    });

    private final Object lock = new Object();
    private final Map<String, String> labelCache = new HashMap<>();
    private List<AppEntry> cachedApps = new ArrayList<>();
    private int shizukuCount = 0;
    private long appsUpdatedAt = 0L;
    private volatile PackageManager cachedPm;

    public AppListManager(File modDir, DaemonLogger log) {
        this.appsJsonFile = new File(modDir, "runtime/apps.json");
        this.log = log;
        File parent = appsJsonFile.getParentFile();
        if (parent != null && !parent.exists()) {
            //noinspection ResultOfMethodCallIgnored
            parent.mkdirs();
        }
    }

    public void setPackageManager(PackageManager pm) {
        this.cachedPm = pm;
    }

    public Summary getSummary() {
        synchronized (lock) {
            return new Summary(cachedApps.size(), shizukuCount, appsUpdatedAt);
        }
    }

    public void refreshAsync(String reason, NoZygiskShizukuService service) {
        executor.execute(() -> {
            long start = System.currentTimeMillis();
            List<AppEntry> scanned = scanInstalledApps();
            int shizCount = 0;
            for (AppEntry e : scanned) {
                if (e.shizuku) {
                    shizCount++;
                }
            }
            long now = System.currentTimeMillis();
            synchronized (lock) {
                cachedApps = scanned;
                shizukuCount = shizCount;
                appsUpdatedAt = now;
            }
            writeAppsJson(scanned, now, service);
            log.i("AppList refreshed (reason=%s): total=%d, shizuku=%d, took=%dms",
                    reason, scanned.size(), shizCount, (System.currentTimeMillis() - start));
            if (service != null) {
                service.writeStateSnapshot();
            }
        });
    }

    /**
     * Fast rewrite of runtime/apps.json using the cached app list and current live
     * grants / requestedAt / attached states, without re-scanning IPackageManager.
     */
    public void rewriteAppsJsonFromCache(NoZygiskShizukuService service) {
        List<AppEntry> copy;
        long updatedAt;
        synchronized (lock) {
            if (cachedApps.isEmpty() && appsUpdatedAt == 0L) {
                return;
            }
            copy = new ArrayList<>(cachedApps);
            updatedAt = appsUpdatedAt;
        }
        writeAppsJson(copy, updatedAt, service);
    }

    private List<AppEntry> scanInstalledApps() {
        Map<String, AppEntry> dedup = new LinkedHashMap<>();
        PackageManager pm = cachedPm;
        List<Integer> userIds = HiddenApis.getUserIds(log);

        for (int userId : userIds) {
            List<PackageInfo> packages = HiddenApis.getInstalledPackagesWithPermissions(userId, log);
            for (PackageInfo pi : packages) {
                if (pi == null || pi.packageName == null || pi.packageName.isEmpty() || pi.applicationInfo == null) {
                    continue;
                }
                ApplicationInfo ai = pi.applicationInfo;
                int uid = ai.uid;
                String pkg = pi.packageName;
                String key = uid + ":" + pkg;
                if (dedup.containsKey(key)) {
                    continue;
                }
                boolean isSystem = (ai.flags & (ApplicationInfo.FLAG_SYSTEM | ApplicationInfo.FLAG_UPDATED_SYSTEM_APP)) != 0;
                boolean isShizuku = requestsApiV23(pi);
                String label = resolveLabel(pm, pi, ai);
                dedup.put(key, new AppEntry(uid, userId, pkg, label, isSystem, isShizuku));
            }
        }
        return new ArrayList<>(dedup.values());
    }

    private String resolveLabel(PackageManager pm, PackageInfo pi, ApplicationInfo ai) {
        String cacheKey = pi.packageName + ":" + pi.lastUpdateTime;
        synchronized (lock) {
            String cached = labelCache.get(cacheKey);
            if (cached != null && !cached.isEmpty()) {
                return cached;
            }
        }

        String resolved = null;
        try {
            if (ai.nonLocalizedLabel != null && ai.nonLocalizedLabel.length() > 0) {
                String s = ai.nonLocalizedLabel.toString().trim();
                if (!s.isEmpty()) {
                    resolved = s;
                }
            }
        } catch (Throwable ignored) {
        }

        if (resolved == null && pm != null) {
            try {
                CharSequence cs = ai.loadLabel(pm);
                if (cs != null && cs.length() > 0) {
                    String s = cs.toString().trim();
                    if (!s.isEmpty()) {
                        resolved = s;
                    }
                }
            } catch (Throwable ignored) {
            }
        }

        if (resolved == null || resolved.isEmpty()) {
            resolved = pi.packageName;
        } else {
            // Only cache resolved labels when PM succeeded or nonLocalizedLabel existed
            synchronized (lock) {
                labelCache.put(cacheKey, resolved);
            }
        }
        return resolved;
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

    private void writeAppsJson(List<AppEntry> entries, long updatedAt, NoZygiskShizukuService service) {
        try {
            JSONArray arr = new JSONArray();
            int shizCount = 0;
            for (AppEntry e : entries) {
                if (e.shizuku) {
                    shizCount++;
                }
                JSONObject o = new JSONObject();
                o.put("uid", e.uid);
                o.put("userId", e.userId);
                o.put("packageName", e.packageName);
                o.put("label", e.label);
                o.put("system", e.system);
                o.put("shizuku", e.shizuku);
                o.put("allowed", service != null && service.isPackageAllowed(e.uid, e.packageName));
                o.put("requestedAt", service != null ? service.getRequestedAt(e.uid, e.packageName) : 0L);
                o.put("attached", service != null && service.isPackageAttached(e.uid, e.packageName));
                arr.put(o);
            }
            JSONObject root = new JSONObject();
            root.put("updatedAt", updatedAt);
            root.put("total", entries.size());
            root.put("shizukuCount", shizCount);
            root.put("apps", arr);
            writeAtomic(appsJsonFile, root.toString());
        } catch (JSONException ignored) {
        }
    }

    private void writeAtomic(File target, String content) {
        File parent = target.getParentFile();
        if (parent != null && !parent.exists()) {
            //noinspection ResultOfMethodCallIgnored
            parent.mkdirs();
        }
        File tmp = new File(target.getAbsolutePath() + ".tmp");
        try (OutputStreamWriter w = new OutputStreamWriter(
                new FileOutputStream(tmp, false), StandardCharsets.UTF_8)) {
            w.write(content);
            w.write('\n');
            w.flush();
        } catch (IOException e) {
            log.w("Failed writing " + tmp.getName(), e);
            return;
        }
        if (!tmp.renameTo(target)) {
            try (OutputStreamWriter w = new OutputStreamWriter(
                    new FileOutputStream(target, false), StandardCharsets.UTF_8)) {
                w.write(content);
                w.write('\n');
                w.flush();
            } catch (IOException e) {
                log.w("Fallback write failed for " + target.getName(), e);
            }
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
        }
    }
}
