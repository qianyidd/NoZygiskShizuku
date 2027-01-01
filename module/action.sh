#!/system/bin/sh
# Manual start/stop entrypoint (KernelSU Manager Action button & CLI)
MODDIR=${0%/*}
case "$MODDIR" in
  "$0") MODDIR="." ;;
esac

if [ "$#" -gt 0 ]; then
  exec sh "$MODDIR/control.sh" "$@"
fi

echo "=== NoZygiskShizuku Action ==="
if sh "$MODDIR/control.sh" status >/dev/null 2>&1; then
  sh "$MODDIR/control.sh" stop
else
  sh "$MODDIR/control.sh" start
fi
echo "--- 当前状态 ---"
sh "$MODDIR/control.sh" status || true
echo "--- 最近日志 ---"
sh "$MODDIR/control.sh" logs 12 || true
