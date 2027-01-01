# NoZygiskShizuku (Phase 1 MVP · v0.1.1)

> **非官方实现声明**：本项目 `NoZygiskShizuku` 是独立开发的**非官方** MVP 原型，仅兼容官方 Shizuku Binder API（`dev.rikka.shizuku:api:13.1.5`），与 `RikkaApps`、`Shizuku`、`Sui` 或 `KernelSU` 官方无隶属或背书关系。引用或适配自 `RikkaApps/Shizuku`（Apache-2.0）与 `RikkaApps/Shizuku-API`（MIT）的协议定义及源码已保留许可证与署名，详见 `LICENSE` 与 `NOTICE`。

---

## 1. 定位与边界

- **无注入方案**：不依赖 Zygisk、LSPosed、ptrace 或 `LD_PRELOAD`。由 KernelSU 模块在 root 下直接通过 `/system/bin/app_process` 启动守护进程（进程名 `no_zygisk_shizuku_server`），经系统 `IActivityManager.getContentProviderExternal` + `IContentProvider.call("sendBinder")` 向客户端的 `ShizukuProvider` 投递 Binder，并监听 `IProcessObserver` / `IUidObserver` 动态补发。
- **不提权、不绕过锁**：本项目本身不包含任何提权或解锁 Bootloader 能力，前提是设备**已具备可用 root**。
- **不修改系统分区**：模块 ZIP 中不包含 `system/` 目录，所有运行时状态与日志均位于 `/data/adb/modules/no_zygisk_shizuku/` 下。
- **零联网、零遥测**：守护进程、脚本、离线 WebUI 及测试客户端 App（无 `INTERNET` 权限）均不包含任何网络请求或外部 CDN 引用。
- **默认拒绝与调用方校验**：客户端连接后默认未授权；守护进程每次校验调用方 `Binder.getCallingUid()` 并通过 `IPackageManager.getPackagesForUid()` 反查真实包名，不信任客户端自报包名。只有用户在 WebUI（或 CLI）中显式批准后写入 `config/grants.conf` 才会放行。
- **无管理器 App 的 UserService 方案**：官方 `ServiceStarter` 依赖官方管理器转发 UserService Binder；本 MVP 利用官方 `dev.rikka.shizuku:provider:13.1.5` 的 `ShizukuProvider` 已内置的 `"getBinder"` 接口（`root` 可调用），由 `UserServiceStarter` 取回本守护进程 Binder、绑定 `linkToDeath`，再通过 `attachUserService` 注册回守护进程。
- **退出保证**：禁用模块（出现 `disable`）、标记卸载（出现 `remove`）、卸载模块（`uninstall.sh`）或删除 `module.prop` 后，守护进程会在约 0.5 秒内主动销毁 UserService 并干净退出；启动守护脚本 `service.sh` 的崩溃守护最多在 300 秒内退避重启 3 次（`5s / 15s / 45s`），避免无限重启刷屏。

---

## 2. 真机验证进度总表（华为 nova 6）

测试环境：**HarmonyOS 4.2（Android 12 底座）/ 临时 Root / KernelSU LKM**

### 已在真机实测通过（v0.1.0，v0.1.1 未改动这些路径的行为）
| 项目 | 实测结果 |
| --- | --- |
| 模块安装与 WebUI 免重启打开 | 在 KernelSU 管理器直接安装 ZIP 后免重启可打开 WebUI；守护进程以 `UID 0`、SELinux 上下文 `u:r:system_server:s0` 运行 |
| Binder 投递与 `attach` | 5 个真实 Shizuku 客户端均收到并完成 attach（`com.novaroot`、`com.ghostlock.app`、`bin.mt.plus`、`io.github.ccch1mneyyy.dsh_app`、`io.nozygisk.shizuku.demo`），未批准客户端保持 `allowed=false` |
| 授权闭环 | `requestPermission` 正常入队，WebUI 批准后客户端收到 `GRANTED` 回调 |
| 守护进程停止与重启 | 停止/重启正常，重启后自动重新投递 Binder |
| UserService 启动与 root 命令执行（v0.1.1） | 批准后连接 `RootProbeUserService` 成功，`process.uid=0`，`id` 输出 `uid=0(root)`，`getprop ro.build.version.sdk` 输出 `31` |

### v0.1.1 变更说明（针对 v0.1.0 唯一失败项）
- **根因**：`v0.1.0` 中 `UserServiceStarter.java` 直接调用 compileOnly stub 声明的 `ActivityThread.systemMain().getSystemContext()`，在 nova 6 上抛出 `java.lang.NoSuchMethodError: No virtual method getSystemContext()Landroid/content/Context; in class Landroid/app/ActivityThread;`，且守护进程未监听子进程退出导致干等 30 秒超时。
- **修复**：
  1. `UserServiceStarter` 改为**全反射链**（移除 `ActivityThread`、`DdmHandleAppName` 直接 stub 调用）：反射调用 `ActivityThread.systemMain()`（失败回退 `currentActivityThread()`），随后依次尝试 ① 反射调用 `getSystemContext()` → ② 反射读取 `mSystemContext` 字段 → ③ 反射调用 `android.app.ContextImpl.createSystemContext(ActivityThread)` 静态方法；每步均打日志记录路径与失败原因。
  2. 同步加固未真机验证的 hidden-stub 调用（`SystemProperties.get/set` 改全反射；`getPackageInfo`、`getApplicationInfo`、`checkUidPermission` 增加 `NoSuchMethodError` 反射兜底），**不改动已真机跑通的 Binder 投递、observer 注册、`getContentProviderExternal`、`callProviderCompat` 路径**。
  3. `UserServiceManager` 在 `spawn` 后启动 `UserServiceWaiter` 守护线程执行 `p.waitFor()`：若子进程在 attach 前提前退出，立即记录 `exitCode`、取消 30 秒超时定时器、清理记录并通知客户端断开。

### 仍待真机验证（v0.1.1 重点验收项）
| 项目 | 预期结果 |
| --- | --- |
| UserService 提前退出即时感知（异常场景） | 若子进程异常退出，守护进程日志立即输出 `exited prematurely before attach (exitCode=...)` 并通知断开，无需等待 30 秒 |
| 未批准状态下拒绝 `bindUserService` | 测试 App 显示 `SecurityException` 拒绝信息且不崩溃 |
| 停止守护进程 / 禁用模块与 Binder 死亡感知 | 停止后无残留进程，测试 App 显示 `Binder 已死亡 (onBinderDead)` 且不崩溃 |
| 深色模式视觉渲染 | WebUI 与测试 App 在系统深色模式下配色（`#171a16` / `#9dbf9f`）、全直角与可读性正常 |

---

## 3. 交付成品清单（工作区根目录）

| 文件 | 用途 |
| --- | --- |
| `NoZygiskShizuku-v0.1.1-ksu.zip` | KernelSU / Magisk / APatch 通用模块包（Phase 1 针对 KernelSU） |
| `NoZygiskShizuku-TestApp-v0.1.1.apk` | 官方 Shizuku API 13.1.5 测试客户端 APK（`versionCode=2`，已对齐并签名，无网络权限） |
| `NoZygiskShizuku-src-v0.1.1.tar.gz` | 完整干净源码压缩包（含 `LICENSE`、`NOTICE`、`scripts/build-all.sh`） |
| `README.md` | 本说明、真机进度表、验收步骤与日志排查手册 |

---

## 4. 华为 nova 6 临时 Root 重要提醒

> **切勿为了安装或升级本模块而重启手机！**  
> 目标设备环境为 **HarmonyOS 4.2（Android 12 底座）/ 临时 Root / KernelSU LKM / SELinux enforcing**。冷重启会丢失临时 root。

- **常规更新/安装（已实测免重启可用）**：在 KernelSU 管理器「模块」→「安装」选择 `NoZygiskShizuku-v0.1.1-ksu.zip`（若出现热安装提示则免重启生效，会自动重启守护进程并保留 `config/grants.conf`）。
  - **注意**：如果安装日志提示**未**启用热安装，**不要点击重启按钮**，请改用下方手动覆盖命令。
- **手动覆盖备选路径（不重启）**：

```sh
su -c '
MODDIR=/data/adb/modules/no_zygisk_shizuku
sh "$MODDIR/control.sh" stop 2>/dev/null || true
cp -af "$MODDIR/config/grants.conf" /tmp/nzs_grants.bak 2>/dev/null || true
unzip -o /sdcard/Download/NoZygiskShizuku-v0.1.1-ksu.zip -d "$MODDIR"
mkdir -p "$MODDIR/config" "$MODDIR/runtime"
[ -f /tmp/nzs_grants.bak ] && cp -af /tmp/nzs_grants.bak "$MODDIR/config/grants.conf" && rm -f /tmp/nzs_grants.bak
chown -R 0:0 "$MODDIR"
chmod 755 "$MODDIR" "$MODDIR"/*.sh "$MODDIR/META-INF/com/google/android/update-binary"
chmod 644 "$MODDIR/module.prop" "$MODDIR/server.dex" "$MODDIR/LICENSE" "$MODDIR/NOTICE"
chmod 700 "$MODDIR/config" "$MODDIR/runtime"
sh "$MODDIR/action.sh" start
sh "$MODDIR/control.sh" status
sh "$MODDIR/control.sh" logs 30
'
```

覆盖安装 `NoZygiskShizuku-TestApp-v0.1.1.apk`（如提示签名冲突，先卸载旧版测试 App 再装新版）。

---

## 5. v0.1.1 重点真机验收步骤

### 验收 A：UserService 与 `id` / `getprop`（重点复测）
1. 在 KernelSU WebUI 确认模块版本显示 `v0.1.1-mvp / v13.6`，状态「运行中」，`UID 0`。
2. 打开「NoZygiskShizuku 测试」，确认收到 Binder（`pingBinder=true`）。
3. 若尚未授权，先点一次「执行 UserService (id & getprop)」→ 预期弹出/显示 `SecurityException` 被拒绝且不崩溃。
4. 点「请求权限」→ 在 WebUI 批准 `io.nozygisk.shizuku.demo` → 返回测试 App 确认收到 `GRANTED`。
5. 再次点击「执行 UserService (id & getprop)」：
   - **预期**：输出 `process.uid = 0`、`cmd id = uid=0(root) gid=0(root) ...`、`cmd getprop ro.build.version.sdk = 31`。
   - **若失败**：立即查看 `userservice.log` 中 `Path 1 / Path 2 / Path 3` 日志及 `daemon.log` 中是否立刻输出 `exited prematurely before attach (exitCode=...)`（不再干等 30 秒）。

### 验收 B：停止守护进程 / 禁用模块与 Binder 死亡感知
1. 在 WebUI 点「停止」（或 `su -c 'sh /data/adb/modules/no_zygisk_shizuku/action.sh stop'`）。
2. 检查 `ps -ef | grep no_zygisk_shizuku` 无残留进程。
3. 切回测试 App → **预期**：徽章变为「已断开」，显示 `Binder 已死亡 (onBinderDead)`，应用未崩溃。
4. 可选：重新启动后 `touch /data/adb/modules/no_zygisk_shizuku/disable`，等待 2 秒确认进程退出，测试完删除 `disable`。

### 验收 C：深色模式渲染检查
- 将手机切换至深色模式，分别打开 WebUI 与测试 App 并截图，确认背景 `#171a16`、主色 `#9dbf9f`、纯直角、无文字溢出或对比度问题。

---

## 6. CLI 兜底命令

```sh
su -c 'sh /data/adb/modules/no_zygisk_shizuku/control.sh status'
su -c 'sh /data/adb/modules/no_zygisk_shizuku/control.sh status-json'
su -c 'sh /data/adb/modules/no_zygisk_shizuku/control.sh approve <UID> io.nozygisk.shizuku.demo'
su -c 'sh /data/adb/modules/no_zygisk_shizuku/control.sh deny <UID> io.nozygisk.shizuku.demo'
su -c 'sh /data/adb/modules/no_zygisk_shizuku/control.sh revoke <UID> io.nozygisk.shizuku.demo'
su -c 'sh /data/adb/modules/no_zygisk_shizuku/control.sh resend'
su -c 'sh /data/adb/modules/no_zygisk_shizuku/control.sh stop'
su -c 'sh /data/adb/modules/no_zygisk_shizuku/control.sh restart'
```

---

## 7. 失败排查与需要贴回的日志

关键文件路径：
- `/data/adb/modules/no_zygisk_shizuku/runtime/daemon.log`
- `/data/adb/modules/no_zygisk_shizuku/runtime/userservice.log`
- `/data/adb/modules/no_zygisk_shizuku/runtime/supervisor.log`
- `/data/adb/modules/no_zygisk_shizuku/runtime/state.json`
- `/data/adb/modules/no_zygisk_shizuku/runtime/pending.json`
- `/data/adb/modules/no_zygisk_shizuku/config/grants.conf`

一键采集命令：

```sh
su -c '
MODDIR=/data/adb/modules/no_zygisk_shizuku
echo "=== ENV ==="
id; getenforce; getprop ro.build.version.sdk; getprop ro.build.version.release
echo "=== VERSION ==="
cat "$MODDIR/module.prop"
echo "=== PROCESS ==="
ps -ef | grep -E "no_zygisk_shizuku|rootprobe" | grep -v grep || true
echo "=== STATUS JSON ==="
sh "$MODDIR/control.sh" status-json
echo "=== USERSERVICE LOG (last 100) ==="
tail -n 100 "$MODDIR/runtime/userservice.log" 2>/dev/null || echo "(no userservice.log)"
echo "=== DAEMON LOG (last 120) ==="
tail -n 120 "$MODDIR/runtime/daemon.log" 2>/dev/null || echo "(no daemon.log)"
echo "=== LOGCAT ==="
logcat -d -t 200 | grep -iE "NoZygisk|Shizuku|BinderContainer|app_process|avc: denied" | tail -n 120 || true
'
```

---

## 8. 源码构建说明（云端或本地复现）

环境要求：JDK 17+（云端已实测 OpenJDK 21）、Gradle 8.8、Android SDK（`platforms/android-34`、`build-tools/35.0.0`）。

```sh
cd NoZygiskShizuku
bash scripts/build-all.sh
```
