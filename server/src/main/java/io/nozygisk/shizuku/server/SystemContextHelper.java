package io.nozygisk.shizuku.server;

import android.content.Context;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

/**
 * Shared full-reflection helper for obtaining Android's system Context inside app_process.
 * Avoids direct calls to compile-time hidden stubs (which throw NoSuchMethodError on ROMs
 * whose ActivityThread signatures differ).
 */
public final class SystemContextHelper {

    public static Context obtainSystemContext(DaemonLogger log) {
        Class<?> atClass;
        try {
            atClass = Class.forName("android.app.ActivityThread");
        } catch (Throwable tr) {
            throw new IllegalStateException("Failed to load android.app.ActivityThread", tr);
        }

        Object activityThread = null;
        try {
            Method systemMain = atClass.getMethod("systemMain");
            activityThread = systemMain.invoke(null);
            log.i("ActivityThread.systemMain() returned %s",
                    activityThread == null ? "null" : activityThread.getClass().getName());
        } catch (Throwable tr) {
            log.w("ActivityThread.systemMain() reflection failed: %s", tr.toString());
        }

        if (activityThread == null) {
            try {
                Method currentAt = atClass.getMethod("currentActivityThread");
                activityThread = currentAt.invoke(null);
                log.i("ActivityThread.currentActivityThread() returned %s",
                        activityThread == null ? "null" : activityThread.getClass().getName());
            } catch (Throwable tr) {
                log.w("ActivityThread.currentActivityThread() reflection failed: %s", tr.toString());
            }
        }

        if (activityThread == null) {
            throw new IllegalStateException(
                    "ActivityThread instance is null (both systemMain and currentActivityThread failed)");
        }

        // Path 1: reflection invoke getSystemContext()
        String err1;
        try {
            Method getSysCtx;
            try {
                getSysCtx = atClass.getMethod("getSystemContext");
            } catch (NoSuchMethodException e) {
                getSysCtx = atClass.getDeclaredMethod("getSystemContext");
                getSysCtx.setAccessible(true);
            }
            Object ctx = getSysCtx.invoke(activityThread);
            if (ctx instanceof Context) {
                log.i("Obtained system Context via ActivityThread.getSystemContext() (reflection)");
                return (Context) ctx;
            }
            err1 = "returned " + (ctx == null ? "null" : ctx.getClass().getName());
            log.w("Path 1 (getSystemContext reflection) unusable: %s", err1);
        } catch (Throwable tr) {
            err1 = tr.toString();
            log.w("Path 1 (getSystemContext reflection) failed: %s", err1);
        }

        // Path 2: reflection read mSystemContext field
        String err2;
        try {
            Field f = atClass.getDeclaredField("mSystemContext");
            f.setAccessible(true);
            Object ctx = f.get(activityThread);
            if (ctx instanceof Context) {
                log.i("Obtained system Context via ActivityThread.mSystemContext field");
                return (Context) ctx;
            }
            err2 = "field value was " + (ctx == null ? "null" : ctx.getClass().getName());
            log.w("Path 2 (mSystemContext field) unusable: %s", err2);
        } catch (Throwable tr) {
            err2 = tr.toString();
            log.w("Path 2 (mSystemContext field) failed: %s", err2);
        }

        // Path 3: reflection invoke ContextImpl.createSystemContext(ActivityThread)
        String err3;
        try {
            Class<?> ciClass = Class.forName("android.app.ContextImpl");
            Method createSysCtx = ciClass.getDeclaredMethod("createSystemContext", atClass);
            createSysCtx.setAccessible(true);
            Object ctx = createSysCtx.invoke(null, activityThread);
            if (ctx instanceof Context) {
                log.i("Obtained system Context via ContextImpl.createSystemContext(ActivityThread)");
                return (Context) ctx;
            }
            err3 = "returned " + (ctx == null ? "null" : ctx.getClass().getName());
            log.w("Path 3 (ContextImpl.createSystemContext) unusable: %s", err3);
        } catch (Throwable tr) {
            err3 = tr.toString();
            log.w("Path 3 (ContextImpl.createSystemContext) failed: %s", err3);
        }

        String summary = "Unable to obtain system Context via all 3 reflection paths: "
                + "[1 getSystemContext: " + err1 + "] "
                + "[2 mSystemContext: " + err2 + "] "
                + "[3 ContextImpl.createSystemContext: " + err3 + "]";
        log.e(summary);
        throw new IllegalStateException(summary);
    }

    private SystemContextHelper() {
    }
}
