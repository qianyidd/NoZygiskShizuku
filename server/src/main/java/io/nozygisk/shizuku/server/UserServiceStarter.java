package io.nozygisk.shizuku.server;

import android.content.Context;
import android.content.IContentProvider;
import android.os.Bundle;
import android.os.IBinder;
import android.os.Looper;
import android.os.UserHandle;
import android.util.Log;

import java.io.File;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;

import moe.shizuku.api.BinderContainer;
import moe.shizuku.server.IShizukuService;

/**
 * Entrypoint spawned by UserServiceManager in a dedicated root app_process.
 *
 * Uses full reflection for ActivityThread / system Context / DdmHandleAppName /
 * UserHandle / createPackageContextAsUser so OEM framework differences cannot
 * trigger compile-time hidden-stub NoSuchMethodError crashes.
 *
 * Unlike official Shizuku (which sends the UserService binder back via the Shizuku Manager app's
 * ContentProvider), NoZygiskShizuku has no Manager app. Instead, it retrieves the live daemon
 * binder from the client's own official ShizukuProvider via METHOD_GET_BINDER ("getBinder"),
 * links to its death so the child exits cleanly if the daemon dies, and calls
 * IShizukuService.attachUserService(serviceBinder, options).
 */
public final class UserServiceStarter {

    private static final String TAG = "NoZygiskUserService";

    // Hold strong reference so DeathRecipient stays registered for process lifetime.
    @SuppressWarnings("FieldCanBeLocal")
    private static IBinder sServerBinder;

    public static void main(String[] args) {
        if (Looper.getMainLooper() == null) {
            Looper.prepareMainLooper();
        }

        String debugName = null;
        String token = null;
        String pkg = null;
        String cls = null;
        String modDir = ShizukuConstants.DEFAULT_MOD_DIR;
        int uid = -1;

        for (String arg : args) {
            if (arg.startsWith("--debug-name=")) {
                debugName = arg.substring("--debug-name=".length());
            } else if (arg.startsWith("--token=")) {
                token = arg.substring("--token=".length());
            } else if (arg.startsWith("--package=")) {
                pkg = arg.substring("--package=".length());
            } else if (arg.startsWith("--class=")) {
                cls = arg.substring("--class=".length());
            } else if (arg.startsWith("--uid=")) {
                uid = Integer.parseInt(arg.substring("--uid=".length()));
            } else if (arg.startsWith("--moddir=")) {
                modDir = arg.substring("--moddir=".length());
            }
        }

        DaemonLogger log = new DaemonLogger(new File(modDir, "runtime/userservice.log"), "UserServiceStarter");

        if (token == null || pkg == null || cls == null || uid < 0) {
            log.e("Missing required args: token=%s pkg=%s cls=%s uid=%d", token, pkg, cls, uid);
            System.exit(2);
            return;
        }

        setAppNameReflect(debugName != null ? debugName : (pkg + ":user_service"), log);

        log.i("Starting UserService %s/%s for uid=%d", pkg, cls, uid);

        IBinder serviceBinder;
        try {
            Context systemContext = obtainSystemContext(log);
            int userId = HiddenApis.getUserId(uid);
            UserHandle userHandle = createUserHandle(userId, log);
            int flags = Context.CONTEXT_INCLUDE_CODE | Context.CONTEXT_IGNORE_SECURITY;

            Context pkgContext = createPackageContextAsUser(systemContext, pkg, flags, userHandle, log);
            if (pkgContext == null) {
                throw new IllegalStateException("createPackageContextAsUser returned null");
            }

            ClassLoader classLoader = pkgContext.getClassLoader();
            Class<?> serviceClass = classLoader.loadClass(cls);
            try {
                Constructor<?> ctorWithContext = serviceClass.getConstructor(Context.class);
                serviceBinder = (IBinder) ctorWithContext.newInstance(pkgContext);
                log.i("Instantiated %s via (Context) constructor", cls);
            } catch (ReflectiveOperationException ignored) {
                Constructor<?> ctor = serviceClass.getConstructor();
                serviceBinder = (IBinder) ctor.newInstance();
                log.i("Instantiated %s via no-arg constructor", cls);
            }
            if (serviceBinder == null) {
                throw new IllegalStateException("UserService constructor produced null binder");
            }
        } catch (Throwable tr) {
            log.e("Failed instantiating UserService " + pkg + "/" + cls, tr);
            System.exit(3);
            return;
        }

        if (!attachToDaemon(serviceBinder, token, pkg, HiddenApis.getUserId(uid), log)) {
            log.e("Failed attaching UserService %s/%s to daemon", pkg, cls);
            System.exit(4);
            return;
        }

        log.i("UserService %s/%s attached and looping", pkg, cls);
        Looper.loop();
        System.exit(0);
    }

    private static void setAppNameReflect(String appName, DaemonLogger log) {
        try {
            Class<?> ddmClass = Class.forName("android.ddm.DdmHandleAppName");
            Method m = ddmClass.getMethod("setAppName", String.class, int.class);
            m.invoke(null, appName, 0);
        } catch (Throwable tr) {
            log.w("DdmHandleAppName.setAppName reflection ignored: %s", tr.toString());
        }
    }

    private static Context obtainSystemContext(DaemonLogger log) {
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
            log.i("ActivityThread.systemMain() returned %s", activityThread == null ? "null" : activityThread.getClass().getName());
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
            throw new IllegalStateException("ActivityThread instance is null (both systemMain and currentActivityThread failed)");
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

    private static UserHandle createUserHandle(int userId, DaemonLogger log) throws ReflectiveOperationException {
        try {
            Method of = UserHandle.class.getMethod("of", int.class);
            UserHandle uh = (UserHandle) of.invoke(null, userId);
            log.i("Created UserHandle(%d) via UserHandle.getMethod('of')", userId);
            return uh;
        } catch (Throwable t1) {
            log.w("UserHandle.getMethod('of') failed: %s", t1.toString());
        }

        try {
            Method of = UserHandle.class.getDeclaredMethod("of", int.class);
            of.setAccessible(true);
            UserHandle uh = (UserHandle) of.invoke(null, userId);
            log.i("Created UserHandle(%d) via UserHandle.getDeclaredMethod('of')", userId);
            return uh;
        } catch (Throwable t2) {
            log.w("UserHandle.getDeclaredMethod('of') failed: %s", t2.toString());
        }

        Constructor<UserHandle> ctor = UserHandle.class.getDeclaredConstructor(int.class);
        ctor.setAccessible(true);
        UserHandle uh = ctor.newInstance(userId);
        log.i("Created UserHandle(%d) via UserHandle(int) declared constructor", userId);
        return uh;
    }

    private static Context createPackageContextAsUser(
            Context systemContext, String pkg, int flags, UserHandle userHandle, DaemonLogger log)
            throws ReflectiveOperationException {
        Method createPkgCtx;
        try {
            createPkgCtx = systemContext.getClass().getMethod(
                    "createPackageContextAsUser", String.class, int.class, UserHandle.class);
            log.i("Resolved createPackageContextAsUser on %s", systemContext.getClass().getName());
        } catch (NoSuchMethodException e) {
            log.w("getMethod(createPackageContextAsUser) on %s failed, falling back to Context.getDeclaredMethod",
                    systemContext.getClass().getName());
            createPkgCtx = Context.class.getDeclaredMethod(
                    "createPackageContextAsUser", String.class, int.class, UserHandle.class);
            createPkgCtx.setAccessible(true);
        }
        return (Context) createPkgCtx.invoke(systemContext, pkg, flags, userHandle);
    }

    private static boolean attachToDaemon(
            IBinder serviceBinder, String token, String pkg, int userId, DaemonLogger log) {
        String authority = pkg + ".shizuku";
        for (int attempt = 1; attempt <= 3; attempt++) {
            IContentProvider provider = null;
            try {
                provider = HiddenApis.getContentProviderExternal(authority, userId);
                if (provider == null) {
                    log.w("Attempt %d: provider %s (user %d) is null", attempt, authority, userId);
                } else if (!provider.asBinder().pingBinder()) {
                    log.w("Attempt %d: provider %s is dead", attempt, authority);
                } else {
                    log.i("Attempt %d: acquired provider %s, calling getBinder...", attempt, authority);
                    Bundle reply = HiddenApis.callProviderCompat(
                            provider, authority, ShizukuConstants.METHOD_GET_BINDER, null, new Bundle(), log);
                    if (reply != null) {
                        reply.setClassLoader(BinderContainer.class.getClassLoader());
                        BinderContainer container = reply.getParcelable(ShizukuConstants.EXTRA_BINDER);
                        if (container != null && container.binder != null && container.binder.pingBinder()) {
                            log.i("Attempt %d: received live daemon binder, invoking attachUserService...", attempt);
                            sServerBinder = container.binder;
                            sServerBinder.linkToDeath(() -> {
                                Log.i(TAG, "Daemon died, exiting UserService");
                                log.i("Daemon died, exiting UserService %s", pkg);
                                System.exit(0);
                            }, 0);

                            Bundle options = new Bundle();
                            options.putString(ShizukuConstants.USER_SERVICE_ARG_TOKEN, token);
                            IShizukuService service = IShizukuService.Stub.asInterface(sServerBinder);
                            service.attachUserService(serviceBinder, options);
                            log.i("Attempt %d: attachUserService succeeded", attempt);
                            return true;
                        } else {
                            log.w("Attempt %d: getBinder reply had no live BinderContainer", attempt);
                        }
                    } else {
                        log.w("Attempt %d: getBinder returned null bundle", attempt);
                    }
                }
            } catch (Throwable tr) {
                log.e("Attempt " + attempt + " failed talking to " + authority, tr);
            } finally {
                if (provider != null) {
                    HiddenApis.removeContentProviderExternal(authority);
                }
            }

            if (attempt < 3) {
                try {
                    Thread.sleep(200L);
                } catch (InterruptedException ignored) {
                    return false;
                }
            }
        }
        return false;
    }

    private UserServiceStarter() {
    }
}
