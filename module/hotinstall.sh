#!/system/bin/sh
# KernelSU Hot Install run script (only invoked when KSU_HAS_HOT_INSTALL=true)
MODDIR=${0%/*}
case "$MODDIR" in
  "$0") MODDIR="." ;;
esac

sh "$MODDIR/control.sh" restart
