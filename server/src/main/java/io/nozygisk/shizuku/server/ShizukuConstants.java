package io.nozygisk.shizuku.server;

/**
 * Protocol constants compatible with RikkaApps/Shizuku-API 13.1.5.
 * See NOTICE for upstream attribution.
 */
public final class ShizukuConstants {

    public static final int SERVER_VERSION = 13;
    public static final int SERVER_PATCH_VERSION = 6;
    public static final String DAEMON_VERSION_NAME = "v0.1.1-mvp";
    public static final String DAEMON_PROCESS_NAME = "no_zygisk_shizuku_server";
    public static final String DEFAULT_MOD_DIR = "/data/adb/modules/no_zygisk_shizuku";

    // Wire protocol
    public static final String BINDER_DESCRIPTOR = "moe.shizuku.server.IShizukuService";
    public static final int BINDER_TRANSACTION_transact = 1;
    public static final int BINDER_TRANSACTION_attachApplication_legacy = 14;
    public static final int USER_SERVICE_TRANSACTION_destroy = 16777115;

    // Permission & provider delivery (referenced only to match official clients; never declared)
    public static final String PERMISSION_API_V23 = "moe.shizuku.manager.permission.API_V23";
    public static final String METHOD_SEND_BINDER = "sendBinder";
    public static final String METHOD_GET_BINDER = "getBinder";
    public static final String EXTRA_BINDER = "moe.shizuku.privileged.api.intent.extra.BINDER";

    // UserService bundle arguments
    public static final String USER_SERVICE_ARG_TAG = "shizuku:user-service-arg-tag";
    public static final String USER_SERVICE_ARG_COMPONENT = "shizuku:user-service-arg-component";
    public static final String USER_SERVICE_ARG_DEBUGGABLE = "shizuku:user-service-arg-debuggable";
    public static final String USER_SERVICE_ARG_VERSION_CODE = "shizuku:user-service-arg-version-code";
    public static final String USER_SERVICE_ARG_PROCESS_NAME = "shizuku:user-service-arg-process-name";
    public static final String USER_SERVICE_ARG_NO_CREATE = "shizuku:user-service-arg-no-create";
    public static final String USER_SERVICE_ARG_DAEMON = "shizuku:user-service-arg-daemon";
    public static final String USER_SERVICE_ARG_USE_32_BIT_APP_PROCESS = "shizuku:user-service-arg-use-32-bit-app-process";
    public static final String USER_SERVICE_ARG_REMOVE = "shizuku:user-service-remove";
    public static final String USER_SERVICE_ARG_TOKEN = "shizuku:user-service-arg-token";

    // bindApplication reply keys
    public static final String BIND_APPLICATION_SERVER_VERSION = "shizuku:attach-reply-version";
    public static final String BIND_APPLICATION_SERVER_PATCH_VERSION = "shizuku:attach-reply-patch-version";
    public static final String BIND_APPLICATION_SERVER_UID = "shizuku:attach-reply-uid";
    public static final String BIND_APPLICATION_SERVER_SECONTEXT = "shizuku:attach-reply-secontext";
    public static final String BIND_APPLICATION_PERMISSION_GRANTED = "shizuku:attach-reply-permission-granted";
    public static final String BIND_APPLICATION_SHOULD_SHOW_REQUEST_PERMISSION_RATIONALE =
            "shizuku:attach-reply-should-show-request-permission-rationale";

    // requestPermission reply keys
    public static final String REQUEST_PERMISSION_REPLY_ALLOWED = "shizuku:request-permission-reply-allowed";
    public static final String REQUEST_PERMISSION_REPLY_IS_ONETIME = "shizuku:request-permission-reply-is-onetime";

    // attachApplication request keys
    public static final String ATTACH_APPLICATION_PACKAGE_NAME = "shizuku:attach-package-name";
    public static final String ATTACH_APPLICATION_API_VERSION = "shizuku:attach-api-version";

    // Permission flags (matching Shizuku ConfigManager)
    public static final int FLAG_ALLOWED = 1 << 1;
    public static final int FLAG_DENIED = 1 << 2;
    public static final int MASK_PERMISSION = FLAG_ALLOWED | FLAG_DENIED;

    // ActivityManager hidden constants (AOSP values)
    public static final int UID_OBSERVER_GONE = 1 << 1;
    public static final int UID_OBSERVER_IDLE = 1 << 2;
    public static final int UID_OBSERVER_ACTIVE = 1 << 3;
    public static final int UID_OBSERVER_CACHED = 1 << 4;
    public static final int PROCESS_STATE_UNKNOWN = -1;
    public static final int POWER_EXEMPTION_REASON_SHELL = 316;
    public static final int MATCH_UNINSTALLED_PACKAGES = 0x00002000;

    private ShizukuConstants() {
    }
}
