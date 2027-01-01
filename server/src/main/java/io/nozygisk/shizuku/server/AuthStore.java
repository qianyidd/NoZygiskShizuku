package io.nozygisk.shizuku.server;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Authorization configuration store backed by config/grants.conf.
 *
 * Format per line:
 *   <uid> <packageName> <allow|deny> <updatedAtMs>
 *
 * Default policy: DENY. A caller is allowed ONLY when an explicit "allow" entry
 * exists matching BOTH Binder.getCallingUid() and a package verified via
 * IPackageManager.getPackagesForUid(uid).
 */
public final class AuthStore {

    public static final class GrantEntry {
        public final int uid;
        public final String packageName;
        public final boolean allowed;
        public final long updatedAtMs;

        public GrantEntry(int uid, String packageName, boolean allowed, long updatedAtMs) {
            this.uid = uid;
            this.packageName = packageName;
            this.allowed = allowed;
            this.updatedAtMs = updatedAtMs;
        }
    }

    public static final class PendingRequest {
        public final int uid;
        public final int pid;
        public final String packageName;
        public final List<String> packages;
        public final int requestCode;
        public final long requestedAtMs;

        public PendingRequest(int uid, int pid, String packageName, List<String> packages, int requestCode, long requestedAtMs) {
            this.uid = uid;
            this.pid = pid;
            this.packageName = packageName;
            this.packages = new ArrayList<>(packages);
            this.requestCode = requestCode;
            this.requestedAtMs = requestedAtMs;
        }
    }

    private final File grantsFile;
    private final File pendingJsonFile;
    private final File stateJsonFile;
    private final DaemonLogger log;

    private final Object lock = new Object();
    private final Map<String, GrantEntry> grants = new LinkedHashMap<>();
    private long lastModified = -1L;
    private long lastLength = -1L;
    private boolean loadedOnce = false;

    public AuthStore(File modDir, DaemonLogger log) {
        this.grantsFile = new File(modDir, "config/grants.conf");
        this.pendingJsonFile = new File(modDir, "runtime/pending.json");
        this.stateJsonFile = new File(modDir, "runtime/state.json");
        this.log = log;
        ensureParent(grantsFile);
        ensureParent(pendingJsonFile);
        ensureParent(stateJsonFile);
        reloadLocked();
    }

    private static void ensureParent(File f) {
        File p = f.getParentFile();
        if (p != null && !p.exists()) {
            //noinspection ResultOfMethodCallIgnored
            p.mkdirs();
        }
    }

    private static String key(int uid, String packageName) {
        return uid + ":" + packageName;
    }

    /**
     * Checks whether grants.conf has changed on disk and reloads it if so.
     *
     * @return true if the file was reloaded.
     */
    public boolean syncIfChanged() {
        synchronized (lock) {
            long mod = grantsFile.exists() ? grantsFile.lastModified() : -2L;
            long len = grantsFile.exists() ? grantsFile.length() : -2L;
            if (!loadedOnce || mod != lastModified || len != lastLength) {
                reloadLocked();
                return true;
            }
            return false;
        }
    }

    private void reloadLocked() {
        loadedOnce = true;
        grants.clear();
        if (!grantsFile.exists()) {
            lastModified = -2L;
            lastLength = -2L;
            return;
        }
        lastModified = grantsFile.lastModified();
        lastLength = grantsFile.length();

        try (BufferedReader br = new BufferedReader(new InputStreamReader(
                new FileInputStream(grantsFile), StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) {
                String trimmed = line.trim();
                if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                    continue;
                }
                String[] parts = trimmed.split("\\s+");
                if (parts.length < 3) {
                    continue;
                }
                int uid;
                try {
                    uid = Integer.parseInt(parts[0]);
                } catch (NumberFormatException e) {
                    continue;
                }
                String pkg = parts[1];
                String status = parts[2];
                if (!isValidPackageName(pkg)) {
                    continue;
                }
                boolean allowed;
                if ("allow".equalsIgnoreCase(status)) {
                    allowed = true;
                } else if ("deny".equalsIgnoreCase(status)) {
                    allowed = false;
                } else {
                    continue;
                }
                long updatedAt = 0L;
                if (parts.length >= 4) {
                    try {
                        updatedAt = Long.parseLong(parts[3]);
                    } catch (NumberFormatException ignored) {
                    }
                }
                grants.put(key(uid, pkg), new GrantEntry(uid, pkg, allowed, updatedAt));
            }
        } catch (IOException e) {
            log.w("Failed reading grants.conf", e);
        }
    }

    public static boolean isValidPackageName(String pkg) {
        if (pkg == null || pkg.isEmpty() || pkg.length() > 255) {
            return false;
        }
        for (int i = 0; i < pkg.length(); i++) {
            char c = pkg.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z')
                    || (c >= 'A' && c <= 'Z')
                    || (c >= '0' && c <= '9')
                    || c == '.' || c == '_';
            if (!ok) {
                return false;
            }
        }
        return true;
    }

    public GrantEntry getEntry(int uid, List<String> verifiedPackages) {
        synchronized (lock) {
            GrantEntry latestDeny = null;
            for (String pkg : verifiedPackages) {
                GrantEntry entry = grants.get(key(uid, pkg));
                if (entry != null) {
                    if (entry.allowed) {
                        return entry;
                    }
                    if (latestDeny == null || entry.updatedAtMs >= latestDeny.updatedAtMs) {
                        latestDeny = entry;
                    }
                }
            }
            return latestDeny;
        }
    }

    public Boolean getDecision(int uid, List<String> verifiedPackages) {
        GrantEntry entry = getEntry(uid, verifiedPackages);
        return entry == null ? null : Boolean.valueOf(entry.allowed);
    }

    public boolean isAllowed(int uid, List<String> verifiedPackages) {
        return Boolean.TRUE.equals(getDecision(uid, verifiedPackages));
    }

    public boolean isDenied(int uid, List<String> verifiedPackages) {
        return Boolean.FALSE.equals(getDecision(uid, verifiedPackages));
    }

    public boolean isAllowedForApp(int uid, String packageName) {
        synchronized (lock) {
            GrantEntry entry = grants.get(key(uid, packageName));
            return entry != null && entry.allowed;
        }
    }

    public List<GrantEntry> listGrants() {
        synchronized (lock) {
            return Collections.unmodifiableList(new ArrayList<>(grants.values()));
        }
    }

    public void writePendingJson(List<PendingRequest> pending) {
        JSONArray arr = new JSONArray();
        for (PendingRequest req : pending) {
            try {
                JSONObject o = new JSONObject();
                o.put("uid", req.uid);
                o.put("pid", req.pid);
                o.put("packageName", req.packageName);
                JSONArray pkgs = new JSONArray();
                for (String p : req.packages) {
                    pkgs.put(p);
                }
                o.put("packages", pkgs);
                o.put("requestCode", req.requestCode);
                o.put("requestedAt", req.requestedAtMs);
                arr.put(o);
            } catch (JSONException ignored) {
            }
        }
        writeAtomic(pendingJsonFile, arr.toString());
    }

    public void writeStateJson(JSONObject state) {
        writeAtomic(stateJsonFile, state.toString());
    }

    public void markStoppedState(int pid, int uid, String secontext, String modDir, long startedAtMs) {
        try {
            JSONObject root = new JSONObject();
            root.put("running", false);
            root.put("pid", pid);
            root.put("uid", uid);
            root.put("secontext", secontext);
            root.put("apiVersion", ShizukuConstants.SERVER_VERSION);
            root.put("patchVersion", ShizukuConstants.SERVER_PATCH_VERSION);
            root.put("versionName", ShizukuConstants.DAEMON_VERSION_NAME);
            root.put("moduleDir", modDir);
            root.put("startedAt", startedAtMs);
            root.put("updatedAt", System.currentTimeMillis());
            root.put("attachedClients", new JSONArray());
            root.put("pendingRequests", new JSONArray());
            root.put("requestedApps", new JSONArray());
            root.put("activeUserServices", new JSONArray());
            root.put("grants", buildGrantsJson());
            JSONObject summary = new JSONObject();
            summary.put("total", 0);
            summary.put("shizukuCount", 0);
            summary.put("appsUpdatedAt", 0L);
            root.put("appsSummary", summary);
            writeStateJson(root);
            writePendingJson(Collections.emptyList());
        } catch (JSONException ignored) {
        }
    }

    public JSONArray buildGrantsJson() {
        JSONArray arr = new JSONArray();
        for (GrantEntry g : listGrants()) {
            try {
                JSONObject o = new JSONObject();
                o.put("uid", g.uid);
                o.put("packageName", g.packageName);
                o.put("status", g.allowed ? "allow" : "deny");
                o.put("updatedAt", g.updatedAtMs);
                arr.put(o);
            } catch (JSONException ignored) {
            }
        }
        return arr;
    }

    private void writeAtomic(File target, String content) {
        ensureParent(target);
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
