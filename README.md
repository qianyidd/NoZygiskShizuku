# NoZygiskShizuku (Phase 1 MVP · v0.1.2)

> **非官方实现声明**：本项目 `NoZygiskShizuku` 是独立开发的**非官方** MVP 原型，仅兼容官方 Shizuku Binder API（`dev.rikka.shizuku:api:13.1.5`），与 `RikkaApps`、`Shizuku`、`Sui` 或 `KernelSU` 官方无隶属或背书关系。引用或适配自 `RikkaApps/Shizuku`（Apache-2.0）与 `RikkaApps/Shizuku-API`（MIT）的协议定义及源码已保留许可证与署名，详见 `LICENSE` 与 `NOTICE`。

---

## 1. 定位与授权模型（v0.1.2）

- **无注入方案**：不依赖 Zygisk、LSPosed、ptrace 或 `LD_PRELOAD`。由 KernelSU 模块在 root 下直接通过 `/system/bin/app_process` 启动守护进程（进程名 `no_zygisk_shizuku_server`），经系统 `IActivityManager.getContentProviderExternal` + `IContentProvider.call("sendBinder")` 向客户端的 `ShizukuProvider` 投递 Binder，并监听 `IProcessObserver` / `IUidObserver` 动态补发。
- **全应用列表手动开关授权（v0.1.2 新授权方式）**：
  - WebUI 打开即默认列出手机上**全部已安装 App**（默认筛选为「全部」），顶部支持按**应用名、包名、UID** 实时搜索，并提供 **全部 / Shizuku 客户端 / 已授权** 三个筛选。
  - 每行显示应用名（解析失败自动回退包名）、包名、UID、`Shizuku` 徽章（声明 `moe.shizuku.manager.permission.API_V23`）、`系统` 徽章、以及 `曾请求` 徽章（客户端曾调用 `requestPermission` 但尚未授权时提示）。
  - 排序规则：**已授权优先 → 其次 Shizuku 客户端 → 其余按应用名**。
  - 复用 `config/grants.conf`（`<uid> <packageName> <allow|deny> <updatedAtMs>`）与 `control.sh approve/deny/revoke`，不另造存储。拨开即批准（**支持给未运行 / 未 attach 的 App 预先授权**，之后 attach 直接 `allowed=true`），拨关即撤销并销毁其 UserService。
  - 兼容保留 `requestPermission` 协议：已授权直接回调 `GRANTED`；未授权不自动批准、不弹窗，仅记录最近请求时间并在 WebUI 显示「曾请求」标记；若该客户端正在运行且有未完成请求，在 WebUI 拨开开关后守护进程会立即 `dispatchRequestPermissionResult` 回调它。
- **状态与列表分离**：守护进程后台线程扫描包写入独立的 `runtime/apps.json`（打开页面、`刷新列表`、或检测到 `/data/system/packages.list` 变更时刷新），`runtime/state.json` 保持精简供 4 秒轮询使用；搜索与筛选在前端内存完成（60ms 防抖），避免轮询卡顿。
- **安全边界不变**：默认全部拒绝；授权只认 `Binder.getCallingUid()` + `IPackageManager.getPackagesForUid()` 核验结果，不信任客户端自报包名；特权入口门禁（`transactRemote`、`newProcess`、`getSystemProperty`/`setSystemProperty`、`addUserService`/`removeUserService` 等）未放松；零联网、零遥测、不修改系统分区。
- **退出保证**：禁用模块（出现 `disable`）、标记卸载（出现 `remove`）、卸载模块（`uninstall.sh`）或删除 `module.prop` 后，守护进程会在约 0.5 秒内销毁 UserService 并干净退出。

---

## 2. 真机验证进度总表（华为 nova 6）

测试环境：**HarmonyOS 4.2（Android 12 底座）/ 临时 Root / KernelSU LKM**

### 已在真机实测通过（v0.1.0 实测，相关底层路径未改）
| 项目 | 实测结果 |
| --- | --- |
| 模块安装与 WebUI 免重启打开 | 在 KernelSU 管理器直接安装 ZIP 后免重启可打开 WebUI；守护进程以 `UID 0`、SELinux 上下文 `u:r:system_server:s0` 运行 |
| Binder 投递与 `attach` | 5 个真实 Shizuku 客户端均收到并完成 attach（`com.novaroot`、`com.ghostlock.app`、`bin.mt.plus`、`io.github.ccch1mneyyy.dsh_app`、`io.nozygisk.shizuku.demo`），未批准客户端保持 `allowed=false` |
| 守护进程停止与重启 | 停止/重启正常，重启后自动重新投递 Binder |

> 注：旧版「待批准队列」授权闭环曾在 v0.1.0 验证通过；v0.1.2 已切换为「全部已安装应用列表 + 手动开关」新授权方式，新授权流程需重新真机验证。

### 待真机验证（v0.1.2 验收重点）
| 项目 | 预期结果 |
| --- | --- |
| **新授权方式（v0.1.2）**：WebUI 全量应用列表 | 打开 WebUI 直接看到全部已安装 App（此前扫描 312 个包），应用名显示正常或回退包名；搜索框按应用名/包名/UID 实时过滤流畅；能搜到测试 App 与 MT 管理器；默认「全部」，切换「Shizuku 客户端 / 已授权」计数准确 |
| **新授权方式（v0.1.2）**：手动开关与预授权 | 拨开测试 App 开关后立即变为 `GRANTED`；拨关后被拒绝并销毁 UserService；给一个未运行的 Shizuku 客户端预先拨开开关，打开它直接处于已授权状态 |
| **新授权方式（v0.1.2）**：`曾请求` 标记 | 未授权客户端调用 `requestPermission` 后，对应应用行出现 `曾请求` 标记；拨开开关后运行中客户端收到回调且标记清除 |
| UserService 启动与 root 命令执行（含 v0.1.1 反射链修复） | 批准后连接 `RootProbeUserService`，`id` 输出 `uid=0`，`getprop ro.build.version.sdk` 输出 `31`；若子进程异常退出，`daemon.log` 立即记录 `exitCode` 并通知断开（无需干等 30 秒） |
| 停止守护进程 / 禁用模块与 Binder 死亡感知 | 停止后无残留进程，测试 App 显示 `Binder 已死亡 (onBinderDead)` 且不崩溃 |
| 深色模式视觉渲染 | WebUI 与测试 App 在系统深色模式下配色（`#171a16` / `#9dbf9f`）、全直角与可读性正常 |

---

## 3. 交付成品清单（v0.1.2 · 不改动测试 App APK）

| 文件 | 用途 |
| --- | --- |
| `NoZygiskShizuku-v0.1.2-ksu.zip` | KernelSU / Magisk / APatch 通用模块包（`v0.1.2-mvp` / `versionCode=102`） |
| `NoZygiskShizuku-src-v0.1.2.tar.gz` | 完整干净源码压缩包（含 `LICENSE`、`NOTICE`、`scripts/build-all.sh`） |
| `README.md` | 本说明、真机进度表、验收步骤与日志排查手册 |

> **测试 App APK 未改动**：请继续使用上一版本交付的 `NoZygiskShizuku-TestApp-v0.1.1.apk` 进行验收。

---

## 4. 华为 nova 6 临时 Root 重要提醒

> **切勿为了安装或升级本模块而重启手机！**  
> 目标设备环境为 **HarmonyOS 4.2（Android 12 底座）/ 临时 Root / KernelSU LKM / SELinux enforcing**。冷重启会丢失临时 root。

- **常规更新/安装（已实测免重启可用）**：在 KernelSU 管理器「模块」→「安装」选择 `NoZygiskShizuku-v0.1.2-ksu.zip`（支持热安装时免重启生效，会自动重启守护进程并保留 `config/grants.conf`）。若日志提示未启用热安装，**不要点重启**，改用下方手动覆盖命令。
- **手动覆盖备选路径（不重启）**：

```sh
su -c '
MODDIR=/data/adb/modules/no_zygisk_shizuku
sh "$MODDIR/control.sh" stop 2>/dev/null || true
cp -af "$MODDIR/config/grants.conf" /tmp/nzs_grants.bak 2>/dev/null || true
unzip -o /sdcard/Download/NoZygiskShizuku-v0.1.2-ksu.zip -d "$MODDIR"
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

---

## 5. v0.1.2 真机验收步骤

1. 打开 KernelSU WebUI，确认版本显示 `v0.1.2-mvp / v13.6`，状态「运行中」，`UID 0`。
2. 在「应用授权」面板确认默认筛选为「全部」，直接列出手机上全部已安装 App，能通过搜索框搜到测试 App（`io.nozygisk.shizuku.demo`）和 MT 管理器（`bin.mt.plus`），切换「Shizuku 客户端」「已授权」筛选并检查排序（已授权 → Shizuku 客户端 → 应用名）。
3. 先保持测试 App 开关关闭：打开测试 App，点「执行 UserService (id & getprop)」预期被拒绝（`SecurityException`）；再点「请求权限」后回到 WebUI 确认测试 App 行出现 `曾请求` 标记。
4. 在 WebUI **拨开**测试 App 开关：确认测试 App 立即收到 `GRANTED` 回调，再次点「执行 UserService (id & getprop)」确认输出 `uid=0` 与 `31`。
5. 在 WebUI **拨关**测试 App 开关：确认再调用 UserService 被拒绝且原 UserService 已销毁。
6. 预授权测试：保持另一个 Shizuku 客户端（如 `bin.mt.plus` 或其他未运行客户端）处于未运行状态，在 WebUI 提前拨开它的开关，再打开该 App，确认直接已授权。
7. 停止守护进程，确认无残留进程且测试 App 显示 `Binder 已死亡 (onBinderDead)` 不崩溃；切换深色模式截图检查配色与全直角样式。

---

## 6. CLI 兜底命令

```sh
su -c 'sh /data/adb/modules/no_zygisk_shizuku/control.sh status'
su -c 'sh /data/adb/modules/no_zygisk_shizuku/control.sh status-json'
su -c 'sh /data/adb/modules/no_zygisk_shizuku/control.sh apps-json | head -c 500; echo'
su -c 'sh /data/adb/modules/no_zygisk_shizuku/control.sh refresh-apps | head -c 500; echo'
su -c 'sh /data/adb/modules/no_zygisk_shizuku/control.sh approve <UID> io.nozygisk.shizuku.demo'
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
- `/data/adb/modules/no_zygisk_shizuku/runtime/state.json`（小状态）
- `/data/adb/modules/no_zygisk_shizuku/runtime/apps.json`（全量应用列表）
- `/data/adb/modules/no_zygisk_shizuku/config/grants.conf`

一键采集命令：

```sh
su -c '
MODDIR=/data/adb/modules/no_zygisk_shizuku
echo "=== VERSION & SIZES ==="
cat "$MODDIR/module.prop"
ls -lh "$MODDIR/runtime/state.json" "$MODDIR/runtime/apps.json" "$MODDIR/config/grants.conf" 2>/dev/null || true
echo "=== PROCESS ==="
ps -ef | grep -E "no_zygisk_shizuku|rootprobe" | grep -v grep || true
echo "=== STATUS JSON ==="
sh "$MODDIR/control.sh" status-json
echo "=== USERSERVICE LOG (last 80) ==="
tail -n 80 "$MODDIR/runtime/userservice.log" 2>/dev/null || echo "(no userservice.log)"
echo "=== DAEMON LOG (last 100) ==="
tail -n 100 "$MODDIR/runtime/daemon.log" 2>/dev/null || echo "(no daemon.log)"
echo "=== GRANTS CONF ==="
cat "$MODDIR/config/grants.conf" 2>/dev/null || echo "(no grants.conf)"
'
```

---

## 8. 源码构建说明（云端或本地复现）

```sh
cd NoZygiskShizuku
bash scripts/build-all.sh --module-only   # 仅构建模块 ZIP 与源码包（跳过测试 APK）
```
