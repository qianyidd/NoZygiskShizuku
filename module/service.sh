#!/system/bin/sh
# Boot-time late_start service script for KernelSU/Magisk/APatch
MODDIR=${0%/*}
case "$MODDIR" in
  "$0") MODDIR="." ;;
esac

if [ -f "$MODDIR/disable" ] || [ -f "$MODDIR/remove" ] || [ ! -f "$MODDIR/module.prop" ]; then
  exit 0
fi

mkdir -p "$MODDIR/runtime"
sh "$MODDIR/control.sh" supervise </dev/null >>"$MODDIR/runtime/supervisor.log" 2>&1 &
