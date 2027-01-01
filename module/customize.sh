# NoZygiskShizuku customize.sh (sourced by KernelSU/Magisk/APatch installer)
MODID=no_zygisk_shizuku
OLD_MODDIR="/data/adb/modules/$MODID"

ui_print "========================================"
ui_print "  NoZygiskShizuku v0.1.2-mvp (非官方实现)"
ui_print "  无 Zygisk / 无注入 / 无网络 / 默认拒绝授权"
ui_print "========================================"
ui_print "- 提示: 临时 Root 设备请勿盲目重启手机!"
ui_print "- 若管理器不支持热安装，请参考 README 采用免重启手动试运行路径。"

mkdir -p "$MODPATH/config" "$MODPATH/runtime"

# Preserve existing grants.conf on upgrade
if [ -f "$OLD_MODDIR/config/grants.conf" ] && [ ! -f "$MODPATH/config/grants.conf" ]; then
  cp -af "$OLD_MODDIR/config/grants.conf" "$MODPATH/config/grants.conf"
  ui_print "- 已保留现有授权名单 config/grants.conf"
fi

if [ ! -f "$MODPATH/config/grants.conf" ]; then
  cat > "$MODPATH/config/grants.conf" <<'EOF'
# NoZygiskShizuku 授权配置文件（默认拒绝）
# 格式: <uid> <packageName> <allow|deny> <updatedAtMs>
# 建议通过 WebUI 开关或 control.sh approve/deny/revoke 维护，勿随意手改。
EOF
fi

# Permissions (do NOT chcon webroot/; KernelSU manages webroot context itself)
set_perm "$MODPATH/module.prop" 0 0 0644
set_perm "$MODPATH/server.dex" 0 0 0644
set_perm "$MODPATH/control.sh" 0 0 0755
set_perm "$MODPATH/service.sh" 0 0 0755
set_perm "$MODPATH/action.sh" 0 0 0755
set_perm "$MODPATH/hotinstall.sh" 0 0 0755
set_perm "$MODPATH/uninstall.sh" 0 0 0755
set_perm "$MODPATH/emulated-soft-reboot.sh" 0 0 0755
set_perm "$MODPATH/config" 0 0 0700
set_perm "$MODPATH/config/grants.conf" 0 0 0600
set_perm "$MODPATH/runtime" 0 0 0700

if [ "${KSU_HAS_HOT_INSTALL:-}" = "true" ]; then
  ui_print "- 检测到 KernelSU 支持热安装，已请求免重启应用 (hotinstall.sh)"
  export MODULE_HOT_INSTALL_REQUEST=true
  export MODULE_HOT_RUN_SCRIPT=hotinstall.sh
else
  ui_print "- 当前环境未声明 KSU_HAS_HOT_INSTALL=true"
  ui_print "- 若您使用临时 Root，切勿重启；请参照 README 直接解压到模块目录运行 action.sh"
fi
