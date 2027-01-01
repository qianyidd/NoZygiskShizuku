package io.nozygisk.shizuku.demo;

import android.app.Activity;
import android.content.ComponentName;
import android.content.ServiceConnection;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.os.IBinder;
import android.view.View;
import android.widget.Button;
import android.widget.TextView;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

import rikka.shizuku.Shizuku;

/**
 * Minimal offline test client built strictly on official dev.rikka.shizuku:api:13.1.5
 * and dev.rikka.shizuku:provider:13.1.5 with zero local Shizuku modifications.
 */
public class MainActivity extends Activity {

    private static final int REQUEST_CODE_PERM = 1001;

    private TextView tvBinderBadge;
    private TextView tvBinderState;
    private TextView tvServerUid;
    private TextView tvServerVersion;
    private TextView tvPermissionState;
    private TextView tvOutput;

    private Button btnRequestPerm;
    private Button btnRefresh;
    private Button btnBindProbe;
    private Button btnUnbindProbe;

    private volatile boolean binderDeadFlag = false;
    private volatile boolean permRequestedPending = false;
    private volatile boolean userServiceBound = false;
    private IRootProbeService probeService;
    private Shizuku.UserServiceArgs userServiceArgs;

    private final SimpleDateFormat timeFmt = new SimpleDateFormat("HH:mm:ss", Locale.US);

    private final Shizuku.OnBinderReceivedListener binderReceivedListener = () -> runOnUiThread(() -> {
        binderDeadFlag = false;
        appendLog("收到服务端 Binder (onBinderReceived)");
        refreshStatus();
    });

    private final Shizuku.OnBinderDeadListener binderDeadListener = () -> runOnUiThread(() -> {
        binderDeadFlag = true;
        userServiceBound = false;
        probeService = null;
        permRequestedPending = false;
        appendLog("检测到 Binder 死亡 (onBinderDead)，应用保持运行未崩溃");
        refreshStatus();
    });

    private final Shizuku.OnRequestPermissionResultListener permissionResultListener =
            (requestCode, grantResult) -> runOnUiThread(() -> {
                if (requestCode == REQUEST_CODE_PERM) {
                    permRequestedPending = false;
                    boolean granted = grantResult == PackageManager.PERMISSION_GRANTED;
                    appendLog("收到权限回调 requestCode=" + requestCode + " -> " + (granted ? "已授权 (GRANTED)" : "已拒绝 (DENIED)"));
                    refreshStatus();
                }
            });

    private final ServiceConnection userServiceConnection = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder service) {
            userServiceBound = true;
            if (service == null || !service.pingBinder()) {
                appendLog("UserService 已连接但 Binder 不可用");
                return;
            }
            probeService = IRootProbeService.Stub.asInterface(service);
            appendLog("UserService 连接成功: " + name.flattenToShortString());
            appendLog("正在通过 UserService 执行 id 与 getprop ro.build.version.sdk ...");
            new Thread(() -> {
                try {
                    String result = probeService.runProbe();
                    runOnUiThread(() -> {
                        appendLog("--- UserService 输出 ---\n" + result + "\n------------------------");
                        refreshStatus();
                    });
                } catch (Throwable t) {
                    runOnUiThread(() -> appendLog("UserService 调用失败: " + t.getClass().getSimpleName() + ": " + t.getMessage()));
                }
            }, "ProbeRunner").start();
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            userServiceBound = false;
            probeService = null;
            runOnUiThread(() -> {
                appendLog("UserService 已断开: " + (name != null ? name.flattenToShortString() : "null"));
                refreshStatus();
            });
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        tvBinderBadge = findViewById(R.id.tvBinderBadge);
        tvBinderState = findViewById(R.id.tvBinderState);
        tvServerUid = findViewById(R.id.tvServerUid);
        tvServerVersion = findViewById(R.id.tvServerVersion);
        tvPermissionState = findViewById(R.id.tvPermissionState);
        tvOutput = findViewById(R.id.tvOutput);

        btnRequestPerm = findViewById(R.id.btnRequestPerm);
        btnRefresh = findViewById(R.id.btnRefresh);
        btnBindProbe = findViewById(R.id.btnBindProbe);
        btnUnbindProbe = findViewById(R.id.btnUnbindProbe);

        userServiceArgs = new Shizuku.UserServiceArgs(
                new ComponentName(getPackageName(), RootProbeUserService.class.getName()))
                .daemon(false)
                .processNameSuffix("rootprobe")
                .debuggable(false)
                .version(1);

        btnRequestPerm.setOnClickListener(this::onClickRequestPerm);
        btnRefresh.setOnClickListener(v -> {
            appendLog("手动刷新状态");
            refreshStatus();
        });
        btnBindProbe.setOnClickListener(this::onClickBindProbe);
        btnUnbindProbe.setOnClickListener(this::onClickUnbindProbe);

        Shizuku.addBinderReceivedListenerSticky(binderReceivedListener);
        Shizuku.addBinderDeadListener(binderDeadListener);
        Shizuku.addRequestPermissionResultListener(permissionResultListener);

        appendLog("测试客户端已启动（官方 Shizuku API 13.1.5，包名=" + getPackageName() + "）");
        appendLog("本应用无网络权限，等待守护进程推送 Binder ...");
        refreshStatus();
    }

    @Override
    protected void onDestroy() {
        Shizuku.removeBinderReceivedListener(binderReceivedListener);
        Shizuku.removeBinderDeadListener(binderDeadListener);
        Shizuku.removeRequestPermissionResultListener(permissionResultListener);
        try {
            if (userServiceBound && Shizuku.pingBinder()) {
                Shizuku.unbindUserService(userServiceArgs, userServiceConnection, true);
            }
        } catch (Throwable ignored) {
        }
        super.onDestroy();
    }

    private void onClickRequestPerm(View v) {
        if (!safePingBinder()) {
            appendLog("无法请求权限：当前未收到活跃 Binder");
            refreshStatus();
            return;
        }
        try {
            if (Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED) {
                appendLog("当前已拥有 Shizuku 授权（PERMISSION_GRANTED）");
                refreshStatus();
                return;
            }
            permRequestedPending = true;
            Shizuku.requestPermission(REQUEST_CODE_PERM);
            appendLog("已发起 requestPermission(" + REQUEST_CODE_PERM + ")，请到 KernelSU WebUI 点击批准后查看回调");
            refreshStatus();
        } catch (Throwable t) {
            permRequestedPending = false;
            appendLog("请求权限异常: " + t.getClass().getSimpleName() + ": " + t.getMessage());
        }
    }

    private void onClickBindProbe(View v) {
        if (!safePingBinder()) {
            appendLog("无法绑定 UserService：当前未收到活跃 Binder");
            refreshStatus();
            return;
        }
        try {
            appendLog("尝试调用 Shizuku.bindUserService (未批准时应被服务端拒绝) ...");
            Shizuku.bindUserService(userServiceArgs, userServiceConnection);
        } catch (SecurityException se) {
            appendLog("已按预期被拒绝 (SecurityException): " + se.getMessage());
            refreshStatus();
        } catch (Throwable t) {
            appendLog("bindUserService 调用异常: " + t.getClass().getSimpleName() + ": " + t.getMessage());
            refreshStatus();
        }
    }

    private void onClickUnbindProbe(View v) {
        try {
            if (!safePingBinder()) {
                userServiceBound = false;
                probeService = null;
                appendLog("Binder 已不活跃，已重置本地 UserService 状态");
                refreshStatus();
                return;
            }
            Shizuku.unbindUserService(userServiceArgs, userServiceConnection, true);
            userServiceBound = false;
            probeService = null;
            appendLog("已调用 unbindUserService(remove=true)");
            refreshStatus();
        } catch (Throwable t) {
            appendLog("销毁 UserService 异常: " + t.getClass().getSimpleName() + ": " + t.getMessage());
        }
    }

    private boolean safePingBinder() {
        try {
            return Shizuku.pingBinder();
        } catch (Throwable t) {
            return false;
        }
    }

    private void refreshStatus() {
        boolean alive = safePingBinder();
        if (alive) {
            binderDeadFlag = false;
            tvBinderBadge.setText("已连接");
            tvBinderBadge.setBackgroundResource(R.drawable.bg_badge_ok);
            tvBinderBadge.setTextColor(getColor(R.color.nzs_primary));
            tvBinderState.setText("已接收 / 存活 (pingBinder=true)");

            try {
                tvServerUid.setText(String.valueOf(Shizuku.getUid()));
            } catch (Throwable t) {
                tvServerUid.setText("读取失败: " + t.getClass().getSimpleName());
            }

            try {
                tvServerVersion.setText("v" + Shizuku.getVersion() + "." + Shizuku.getServerPatchVersion());
            } catch (Throwable t) {
                tvServerVersion.setText("读取失败: " + t.getClass().getSimpleName());
            }

            try {
                int perm = Shizuku.checkSelfPermission();
                if (perm == PackageManager.PERMISSION_GRANTED) {
                    tvPermissionState.setText("已授权 (GRANTED)");
                } else if (permRequestedPending) {
                    tvPermissionState.setText("未授权（已请求，待 WebUI 批准）");
                } else {
                    tvPermissionState.setText("未授权 (DENIED)");
                }
            } catch (Throwable t) {
                tvPermissionState.setText("检查异常: " + t.getClass().getSimpleName());
            }
        } else {
            if (binderDeadFlag) {
                tvBinderBadge.setText("已断开");
                tvBinderBadge.setBackgroundResource(R.drawable.bg_badge_danger);
                tvBinderBadge.setTextColor(getColor(R.color.nzs_danger));
                tvBinderState.setText("Binder 已死亡 (onBinderDead)");
            } else {
                tvBinderBadge.setText("未连接");
                tvBinderBadge.setBackgroundResource(R.drawable.bg_badge_neutral);
                tvBinderBadge.setTextColor(getColor(R.color.nzs_muted));
                tvBinderState.setText("未收到 (pingBinder=false)");
            }
            tvServerUid.setText("--");
            tvServerVersion.setText("--");
            tvPermissionState.setText("--");
        }
    }

    private void appendLog(String msg) {
        String line = "[" + timeFmt.format(new Date()) + "] " + msg + "\n";
        CharSequence existing = tvOutput.getText();
        String combined = existing == null ? line : existing.toString() + line;
        if (combined.length() > 10000) {
            combined = combined.substring(combined.length() - 8000);
        }
        tvOutput.setText(combined);
    }
}
