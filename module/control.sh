#!/system/bin/sh
# NoZygiskShizuku lifecycle & WebUI backend controller (pure POSIX / BusyBox ash)
set -u

SCRIPT_DIR=${0%/*}
case "$SCRIPT_DIR" in
  "$0") SCRIPT_DIR="." ;;
esac
MODDIR=$(cd "$SCRIPT_DIR" 2>/dev/null && pwd) || MODDIR="$SCRIPT_DIR"

CONFIGDIR="$MODDIR/config"
RUNTIMEDIR="$MODDIR/runtime"
DEXFILE="$MODDIR/server.dex"
PIDFILE="$RUNTIMEDIR/daemon.pid"
SUPPIDFILE="$RUNTIMEDIR/supervisor.pid"
LOGFILE="$RUNTIMEDIR/daemon.log"
USLOGFILE="$RUNTIMEDIR/userservice.log"
SUPLOGFILE="$RUNTIMEDIR/supervisor.log"
STATEFILE="$RUNTIMEDIR/state.json"
PENDINGFILE="$RUNTIMEDIR/pending.json"
APPSFILE="$RUNTIMEDIR/apps.json"
GRANTSFILE="$CONFIGDIR/grants.conf"
STOPFLAG="$RUNTIMEDIR/manual.stop"
RESENDFLAG="$RUNTIMEDIR/resend.trigger"
REFRESHAPPSFLAG="$RUNTIMEDIR/refresh_apps.trigger"
CRASHFILE="$RUNTIMEDIR/crash.state"

PROC_NAME="no_zygisk_shizuku_server"
MAIN_CLASS="io.nozygisk.shizuku.server.Main"
MAX_LOG_BYTES=524288
MAX_CRASH_RESTARTS=3
CRASH_WINDOW_SEC=300

ensure_dirs() {
  mkdir -p "$CONFIGDIR" "$RUNTIMEDIR"
  chmod 700 "$CONFIGDIR" "$RUNTIMEDIR" 2>/dev/null || true
  if [ ! -f "$GRANTSFILE" ]; then
    cat > "$GRANTSFILE" <<'EOF'
# NoZygiskShizuku 授权配置文件（默认拒绝）
# 格式: <uid> <packageName> <allow|deny> <updatedAtMs>
EOF
    chmod 600 "$GRANTSFILE" 2>/dev/null || true
  fi
}

now_ms() {
  ms=$(date +%s%3N 2>/dev/null || echo "")
  case "$ms" in
    ''|*[!0-9]*)
      s=$(date +%s 2>/dev/null || echo 0)
      echo $((s * 1000 + 999))
      ;;
    *)
      echo "$ms"
      ;;
  esac
}

ts_now() {
  date '+%Y-%m-%d %H:%M:%S' 2>/dev/null || echo "unknown-time"
}

rotate_log() {
  f="$1"
  if [ -f "$f" ]; then
    sz=$(wc -c < "$f" 2>/dev/null | tr -d ' ')
    case "$sz" in
      ''|*[!0-9]*) sz=0 ;;
    esac
    if [ "$sz" -gt "$MAX_LOG_BYTES" ]; then
      mv -f "$f" "${f}.old" 2>/dev/null || : > "$f"
    fi
  fi
}

log_msg() {
  ensure_dirs
  rotate_log "$LOGFILE"
  printf '%s [I/control.sh] %s\n' "$(ts_now)" "$1" >> "$LOGFILE"
}

is_pid_ours() {
  pid="$1"
  case "$pid" in
    ''|*[!0-9]*) return 1 ;;
  esac
  [ -d "/proc/$pid" ] || return 1
  if [ -r "/proc/$pid/cmdline" ]; then
    cmdline=$(tr '\0' ' ' < "/proc/$pid/cmdline" 2>/dev/null || true)
    case "$cmdline" in
      *"$PROC_NAME"*|*"$MAIN_CLASS"*) return 0 ;;
    esac
  fi
  return 1
}

get_pid() {
  if [ -f "$PIDFILE" ]; then
    pid=$(cat "$PIDFILE" 2>/dev/null | tr -d ' \r\n')
    if is_pid_ours "$pid"; then
      echo "$pid"
      return 0
    fi
  fi
  return 1
}

is_module_blocked() {
  [ -f "$MODDIR/disable" ] || [ -f "$MODDIR/remove" ] || [ ! -f "$MODDIR/module.prop" ]
}

json_escape() {
  # Escapes backslash, double quote, and strips control chars
  printf '%s' "$1" | sed 's/\\/\\\\/g; s/"/\\"/g' | tr -d '\r\n\t'
}

prop_val() {
  key="$1"
  if [ -f "$MODDIR/module.prop" ]; then
    grep "^${key}=" "$MODDIR/module.prop" 2>/dev/null | head -n 1 | cut -d= -f2- | tr -d '\r'
  fi
}

build_fallback_json() {
  ver=$(prop_val version)
  [ -z "$ver" ] && ver="v0.1.2-mvp"
  sectx=$(cat /proc/self/attr/current 2>/dev/null | tr -d '\0\r\n' || echo "unknown")
  uid=$(id -u 2>/dev/null || echo "-1")
  blocked="false"
  is_module_blocked && blocked="true"

  grants_json="["
  first=1
  if [ -f "$GRANTSFILE" ]; then
    while IFS= read -r line || [ -n "$line" ]; do
      case "$line" in
        ''|\#*) continue ;;
      esac
      set -- $line
      [ "$#" -lt 3 ] && continue
      g_uid="$1"
      g_pkg="$2"
      g_status="$3"
      g_ts="${4:-0}"
      validate_uid "$g_uid" || continue
      validate_pkg "$g_pkg" || continue
      case "$g_status" in
        allow|deny) ;;
        *) continue ;;
      esac
      case "$g_ts" in
        ''|*[!0-9]*) g_ts=0 ;;
      esac
      if [ "$first" -eq 0 ]; then
        grants_json="${grants_json},"
      fi
      first=0
      grants_json="${grants_json}{\"uid\":${g_uid},\"packageName\":\"$(json_escape "$g_pkg")\",\"status\":\"${g_status}\",\"updatedAt\":${g_ts}}"
    done < "$GRANTSFILE"
  fi
  grants_json="${grants_json}]"

  printf '{"running":false,"pid":0,"uid":%s,"secontext":"%s","apiVersion":13,"patchVersion":6,"versionName":"%s","moduleDir":"%s","moduleBlocked":%s,"startedAt":0,"updatedAt":%s,"attachedClients":[],"pendingRequests":[],"requestedApps":[],"activeUserServices":[],"grants":%s,"appsSummary":{"total":0,"shizukuCount":0,"appsUpdatedAt":0}}\n' \
    "$uid" "$(json_escape "$sectx")" "$(json_escape "$ver")" "$(json_escape "$MODDIR")" "$blocked" "$(now_ms)" "$grants_json"
}

validate_uid() {
  case "$1" in
    ''|*[!0-9]*) return 1 ;;
  esac
  return 0
}

validate_pkg() {
  pkg="$1"
  [ -n "$pkg" ] || return 1
  case "$pkg" in
    *[!a-zA-Z0-9._]*) return 1 ;;
  esac
  return 0
}

update_grant() {
  uid="$1"
  pkg="$2"
  action="$3" # allow | deny | remove
  ensure_dirs

  if ! validate_uid "$uid"; then
    echo "ERROR: invalid uid '$uid'" >&2
    return 1
  fi
  if ! validate_pkg "$pkg"; then
    echo "ERROR: invalid package '$pkg'" >&2
    return 1
  fi

  tmp="${GRANTSFILE}.tmp.$$"
  {
    printf '# NoZygiskShizuku 授权配置文件（默认拒绝）\n'
    printf '# 格式: <uid> <packageName> <allow|deny> <updatedAtMs>\n'
    if [ -f "$GRANTSFILE" ]; then
      while IFS= read -r line || [ -n "$line" ]; do
        case "$line" in
          ''|\#*) continue ;;
        esac
        set -- $line
        [ "$#" -lt 3 ] && continue
        if [ "$1" = "$uid" ] && [ "$2" = "$pkg" ]; then
          continue
        fi
        printf '%s\n' "$line"
      done < "$GRANTSFILE"
    fi
    if [ "$action" = "allow" ] || [ "$action" = "deny" ]; then
      printf '%s %s %s %s\n' "$uid" "$pkg" "$action" "$(now_ms)"
    fi
  } > "$tmp"

  chmod 600 "$tmp" 2>/dev/null || true
  mv -f "$tmp" "$GRANTSFILE"
  log_msg "grant updated: uid=$uid pkg=$pkg action=$action"
  echo "OK: uid=$uid pkg=$pkg -> $action"
}

do_start() {
  ensure_dirs

  if is_module_blocked; then
    msg="Module is disabled or removed (disable/remove flag or missing module.prop); refusing to start."
    log_msg "$msg"
    echo "$msg"
    return 1
  fi

  if [ ! -f "$DEXFILE" ]; then
    msg="Missing $DEXFILE"
    log_msg "$msg"
    echo "$msg"
    return 1
  fi

  if existing_pid=$(get_pid); then
    echo "Already running (pid=$existing_pid)."
    return 0
  fi

  rm -f "$STOPFLAG" "$PIDFILE"
  rotate_log "$LOGFILE"
  id_info=$(id 2>/dev/null || echo "unknown")
  ctx_info=$(cat /proc/self/attr/current 2>/dev/null | tr -d '\0\r\n' || echo "unknown")
  log_msg "Starting daemon: moddir=$MODDIR caller='$id_info' secontext='$ctx_info'"

  APP_PROCESS="/system/bin/app_process"
  if [ ! -x "$APP_PROCESS" ]; then
    APP_PROCESS="/system/bin/app_process64"
  fi
  if [ ! -x "$APP_PROCESS" ]; then
    msg="app_process not found"
    log_msg "$msg"
    echo "$msg"
    return 1
  fi

  CLASSPATH="$DEXFILE" "$APP_PROCESS" /system/bin \
    --nice-name="$PROC_NAME" \
    "$MAIN_CLASS" "$MODDIR" \
    </dev/null >>"$LOGFILE" 2>&1 &
  daemon_pid=$!
  echo "$daemon_pid" > "$PIDFILE"

  # Wait up to 3s to confirm process stays alive
  waited=0
  while [ "$waited" -lt 6 ]; do
    sleep 0.5 2>/dev/null || sleep 1
    if ! kill -0 "$daemon_pid" 2>/dev/null; then
      rm -f "$PIDFILE"
      log_msg "Daemon exited prematurely (pid=$daemon_pid). Check $LOGFILE"
      echo "FAILED: daemon exited early (check $LOGFILE)"
      return 1
    fi
    waited=$((waited + 1))
  done

  echo "Started NoZygiskShizuku daemon (pid=$daemon_pid)."
  return 0
}

stop_supervisor() {
  if [ -f "$SUPPIDFILE" ]; then
    spid=$(cat "$SUPPIDFILE" 2>/dev/null | tr -d ' \r\n')
    case "$spid" in
      ''|*[!0-9]*) ;;
      *)
        if [ -d "/proc/$spid" ]; then
          scmd=$(tr '\0' ' ' < "/proc/$spid/cmdline" 2>/dev/null || true)
          case "$scmd" in
            *control.sh*supervise*)
              kill -TERM "$spid" 2>/dev/null || true
              ;;
          esac
        fi
        ;;
    esac
    rm -f "$SUPPIDFILE"
  fi
}

do_stop() {
  ensure_dirs
  touch "$STOPFLAG"
  stop_supervisor

  stopped=0
  if pid=$(get_pid); then
    log_msg "Stopping daemon (pid=$pid)..."
    kill -TERM "$pid" 2>/dev/null || true
    waited=0
    while [ "$waited" -lt 6 ]; do
      if ! kill -0 "$pid" 2>/dev/null; then
        stopped=1
        break
      fi
      sleep 0.5 2>/dev/null || sleep 1
      waited=$((waited + 1))
    done
    if [ "$stopped" -eq 0 ] && kill -0 "$pid" 2>/dev/null; then
      log_msg "Daemon did not exit on SIGTERM; sending SIGKILL (pid=$pid)"
      kill -KILL "$pid" 2>/dev/null || true
      stopped=1
    fi
  fi

  rm -f "$PIDFILE"
  # Rewrite stopped fallback snapshot so WebUI reflects stopped state immediately
  build_fallback_json > "${STATEFILE}.tmp.$$" && mv -f "${STATEFILE}.tmp.$$" "$STATEFILE"
  : > "${PENDINGFILE}.tmp.$$" && printf '[]\n' > "${PENDINGFILE}.tmp.$$" && mv -f "${PENDINGFILE}.tmp.$$" "$PENDINGFILE"

  if [ "$stopped" -eq 1 ]; then
    echo "Stopped NoZygiskShizuku daemon."
  else
    echo "NoZygiskShizuku daemon was not running."
  fi
  return 0
}

do_status() {
  ensure_dirs
  if pid=$(get_pid); then
    echo "STATUS: RUNNING"
    echo "PID: $pid"
    if [ -f "$STATEFILE" ]; then
      echo "STATE_FILE: $STATEFILE"
    fi
    return 0
  else
    echo "STATUS: STOPPED"
    if is_module_blocked; then
      echo "NOTE: module is disabled or marked for removal"
    fi
    return 1
  fi
}

do_status_json() {
  ensure_dirs
  if get_pid >/dev/null 2>&1 && [ -s "$STATEFILE" ]; then
    cat "$STATEFILE"
    return 0
  fi
  build_fallback_json
  return 0
}

do_logs() {
  target="$1"
  lines="${2:-80}"
  case "$lines" in
    ''|*[!0-9]*) lines=80 ;;
  esac
  if [ "$lines" -gt 400 ]; then
    lines=400
  fi
  if [ -f "$target" ]; then
    tail -n "$lines" "$target" 2>/dev/null
  else
    echo "(日志文件尚未生成: $target)"
  fi
}

do_clear_logs() {
  ensure_dirs
  : > "$LOGFILE"
  : > "$USLOGFILE"
  : > "$SUPLOGFILE"
  log_msg "Logs cleared via control.sh"
  echo "OK: logs cleared"
}

do_resend() {
  ensure_dirs
  if ! get_pid >/dev/null 2>&1; then
    echo "Daemon is not running."
    return 1
  fi
  touch "$RESENDFLAG"
  log_msg "Requested Binder re-broadcast via resend.trigger"
  echo "OK: resend trigger queued"
}

do_supervise() {
  ensure_dirs
  # Prevent duplicate supervisors
  if [ -f "$SUPPIDFILE" ]; then
    old=$(cat "$SUPPIDFILE" 2>/dev/null | tr -d ' \r\n')
    if [ -n "$old" ] && [ "$old" != "$$" ] && [ -d "/proc/$old" ]; then
      ocmd=$(tr '\0' ' ' < "/proc/$old/cmdline" 2>/dev/null || true)
      case "$ocmd" in
        *control.sh*supervise*)
          echo "Supervisor already running (pid=$old)"
          return 0
          ;;
      esac
    fi
  fi
  echo "$$" > "$SUPPIDFILE"
  rm -f "$STOPFLAG"

  # Wait for Android boot completion
  while [ "$(getprop sys.boot_completed 2>/dev/null || echo 0)" != "1" ]; do
    if is_module_blocked || [ -f "$STOPFLAG" ]; then
      rm -f "$SUPPIDFILE"
      exit 0
    fi
    sleep 2
  done

  restarts=0
  window_start=$(date +%s 2>/dev/null || echo 0)

  while true; do
    if is_module_blocked || [ -f "$STOPFLAG" ]; then
      echo "$(ts_now) [supervisor] stopping due to disable/remove/manual.stop"
      break
    fi

    if ! get_pid >/dev/null 2>&1; then
      now=$(date +%s 2>/dev/null || echo 0)
      if [ $((now - window_start)) -gt "$CRASH_WINDOW_SEC" ]; then
        restarts=0
        window_start="$now"
      fi

      if [ "$restarts" -ge "$MAX_CRASH_RESTARTS" ]; then
        echo "$(ts_now) [supervisor] hit max restarts ($MAX_CRASH_RESTARTS in ${CRASH_WINDOW_SEC}s); halting to avoid log spam"
        log_msg "Supervisor halted after $MAX_CRASH_RESTARTS crashes within ${CRASH_WINDOW_SEC}s."
        printf 'halted %s\n' "$now" > "$CRASHFILE"
        break
      fi

      if [ "$restarts" -gt 0 ]; then
        case "$restarts" in
          1) backoff=5 ;;
          2) backoff=15 ;;
          *) backoff=45 ;;
        esac
        echo "$(ts_now) [supervisor] daemon crashed; backoff ${backoff}s before restart #$((restarts + 1))"
        sleep "$backoff"
        if is_module_blocked || [ -f "$STOPFLAG" ]; then
          break
        fi
      fi

      if do_start >>"$SUPLOGFILE" 2>&1; then
        restarts=$((restarts + 1))
        printf 'running %s %s\n' "$restarts" "$window_start" > "$CRASHFILE"
      else
        restarts=$((restarts + 1))
        echo "$(ts_now) [supervisor] start failed (attempt $restarts/$MAX_CRASH_RESTARTS)"
      fi
    fi

    sleep 5
  done

  rm -f "$SUPPIDFILE"
}

apps_json_stamp() {
  if [ -s "$APPSFILE" ]; then
    head -c 256 "$APPSFILE" 2>/dev/null | sed -n 's/.*"updatedAt":\([0-9][0-9]*\).*/\1/p' | head -n 1
  else
    echo ""
  fi
}

do_apps_json() {
  ensure_dirs
  if [ -s "$APPSFILE" ]; then
    cat "$APPSFILE"
    return 0
  fi
  printf '{"updatedAt":0,"total":0,"shizukuCount":0,"apps":[]}\n'
  return 0
}

do_refresh_apps() {
  ensure_dirs
  if ! get_pid >/dev/null 2>&1; then
    echo "Daemon is not running; cannot rescan installed apps." >&2
    return 1
  fi
  old_stamp=$(apps_json_stamp)
  touch "$REFRESHAPPSFLAG"
  log_msg "Requested app list rescan via refresh_apps.trigger"

  waited=0
  while [ "$waited" -lt 10 ]; do
    sleep 0.5 2>/dev/null || sleep 1
    new_stamp=$(apps_json_stamp)
    if [ -n "$new_stamp" ] && [ "$new_stamp" != "$old_stamp" ] && [ "$new_stamp" != "0" ]; then
      cat "$APPSFILE"
      return 0
    fi
    waited=$((waited + 1))
  done

  if [ -s "$APPSFILE" ]; then
    cat "$APPSFILE"
    return 0
  fi
  printf '{"updatedAt":0,"total":0,"shizukuCount":0,"apps":[]}\n'
  return 0
}

cmd="${1:-status}"
case "$cmd" in
  start) do_start ;;
  stop) do_stop ;;
  restart)
    do_stop
    sleep 1
    do_start
    ;;
  status) do_status ;;
  status-json) do_status_json ;;
  apps-json) do_apps_json ;;
  refresh-apps) do_refresh_apps ;;
  logs) do_logs "$LOGFILE" "${2:-80}" ;;
  uslogs) do_logs "$USLOGFILE" "${2:-80}" ;;
  clear-logs) do_clear_logs ;;
  approve)
    [ "$#" -ge 3 ] || { echo "Usage: $0 approve <uid> <packageName>" >&2; exit 2; }
    update_grant "$2" "$3" "allow"
    ;;
  deny|revoke)
    [ "$#" -ge 3 ] || { echo "Usage: $0 $cmd <uid> <packageName>" >&2; exit 2; }
    update_grant "$2" "$3" "deny"
    ;;
  remove-grant)
    [ "$#" -ge 3 ] || { echo "Usage: $0 remove-grant <uid> <packageName>" >&2; exit 2; }
    update_grant "$2" "$3" "remove"
    ;;
  resend) do_resend ;;
  supervise) do_supervise ;;
  *)
    echo "Usage: $0 {start|stop|restart|status|status-json|apps-json|refresh-apps|logs [n]|uslogs [n]|clear-logs|approve <uid> <pkg>|deny <uid> <pkg>|revoke <uid> <pkg>|remove-grant <uid> <pkg>|resend}" >&2
    exit 2
    ;;
esac
