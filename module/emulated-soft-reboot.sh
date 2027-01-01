#!/system/bin/sh
# Cleanly stop daemon before KernelSU emulated soft reboot
MODDIR=${0%/*}
case "$MODDIR" in
  "$0") MODDIR="." ;;
esac

if [ -f "$MODDIR/control.sh" ]; then
  sh "$MODDIR/control.sh" stop >/dev/null 2>&1 || true
fi
