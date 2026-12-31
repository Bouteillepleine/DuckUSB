MODDIR=${0%/*}
LIMIT=300
MASK_INTERVAL=3
IDLE_INTERVAL=10
FP_FILE="$MODDIR/last_fingerprint"
FP=$(getprop ro.build.fingerprint)

trip() {
    echo "$1" > "$MODDIR/disable_hooks"
    chmod 0644 "$MODDIR/disable_hooks"
    log -t DuckUSB "$1, hooks disabled"
}

starts() { S=$(getprop sys.system_server.start_count); case "$S" in ''|*[!0-9]*) S=0 ;; esac; echo "$S"; }

if [ -f "$FP_FILE" ] && [ "$(cat "$FP_FILE" 2>/dev/null)" != "$FP" ]; then
    LIMIT=900
    log -t DuckUSB "build changed since the last boot, allowing ${LIMIT}s to finish"
fi

flag() {
    CONFIG="$MODDIR/config.json"
    [ -f "$CONFIG" ] || return 1
    grep -q "\"$1\"[[:space:]]*:[[:space:]]*true" "$CONFIG" && return 0
    grep -q "\"$1\"[[:space:]]*:" "$CONFIG" && return 1
    case "$1" in spoofSettings|spoofProps|hideNotif|coverQueryPath|hookSystemServer|frameworkMode) return 0 ;; esac
    return 1
}

# system_server reads these once when it starts, so a change only lands after a reboot. Reading
# them live would mask the props while the settings still tell the truth.
BOOT_HOOKS=0
flag frameworkMode && flag hookSystemServer && [ ! -f "$MODDIR/disable_hooks" ] && BOOT_HOOKS=1

# system_server starts before this boot, 0 after a full reboot.
NOTE=$(cat "$MODDIR/starts_base" 2>/dev/null)
FROM=$NOTE
case "$FROM" in ''|*[!0-9]*) FROM=0 ;; esac
[ "$FROM" -le "$(starts)" ] || FROM=0
# A soft reboot leaves this copy running next to the new one, which has a new note.
outdated() { [ "$(cat "$MODDIR/starts_base" 2>/dev/null)" != "$NOTE" ]; }

i=0
while [ "$(getprop sys.boot_completed)" != "1" ]; do
    outdated && exit 0
    i=$((i + 1))
    STARTS=$(($(starts) - FROM))
    if [ "$STARTS" -ge 3 ] && [ ! -f "$MODDIR/disable_hooks" ]; then
        trip "system_server restarted $STARTS times before boot finished"
        setprop ctl.restart zygote
    fi
    if [ "$i" -ge "$LIMIT" ] && [ "$BOOT_HOOKS" = 1 ] && [ ! -f "$MODDIR/disable_hooks" ]; then
        trip "boot did not complete in ${LIMIT}s"
        setprop sys.powerctl reboot
        exit 0
    fi
    sleep 1
done

BASE=$(starts)
sleep 10
rm -f "$MODDIR/boot_attempts"
echo "$FP" > "$FP_FILE"
chmod 0644 "$FP_FILE"
log -t DuckUSB "boot completed, attempt counter cleared"

sh "$MODDIR/describe.sh" 2>/dev/null

# The hooks go in 8 s after boot_completed, so a crash they cause shows up only now.
(
    n=0
    while [ "$n" -lt 150 ]; do
        sleep 2
        n=$((n + 1))
        [ -f "$MODDIR/disable_hooks" ] && exit 0
        outdated && exit 0
        [ "$(starts)" -ge $((BASE + 3)) ] || continue
        trip "system_server restarted 3 times after boot"
        sh "$MODDIR/describe.sh" 2>/dev/null
        setprop ctl.restart zygote
        exit 0
    done
) &

find_resetprop() {
    for candidate in /data/adb/ksu/bin/resetprop /data/adb/ap/bin/resetprop /data/adb/magisk/resetprop; do
        [ -x "$candidate" ] && echo "$candidate" && return 0
    done
    command -v resetprop 2>/dev/null && return 0
    return 1
}

covered() {
    flag frameworkAllApps && return 0
    tr -d ' \t\r\n' < "$MODDIR/config.json" 2>/dev/null | grep -q '"targets":\["'
}

masking() {
    [ "$BOOT_HOOKS" = 1 ] || return 1
    [ -f "$MODDIR/disable_hooks" ] && return 1
    flag paused && return 1
    flag spoofProps && flag spoofSettings && covered
}

case "$(getprop ro.product.cpu.abi)" in
    arm64*) HOLD="$MODDIR/bin/arm64-v8a/duckusb-jdwp" ;;
    *) HOLD="$MODDIR/bin/armeabi-v7a/duckusb-jdwp" ;;
esac

# init recreates /dev/socket/adbd whenever adbd starts, and system_server's adb manager connects
# to it for the "Allow USB debugging?" prompt. The node goes only once that connection shows as
# established: the connection outlives the node, and adbd keeps the fd init handed it.
hide_adbd_node() {
    [ -S /dev/socket/adbd ] || return 0
    grep -q -E ' 03 [0-9]+ /dev/socket/adbd$' /proc/net/unix || return 0
    rm -f /dev/socket/adbd
    log -t DuckUSB "removed /dev/socket/adbd, system_server keeps its connection"
}

holder_running() { pidof duckusb-jdwp >/dev/null 2>&1; }

ADBD_KICKED=0
HELD_FILE="$MODDIR/jdwp_held"
holder_running && touch "$HELD_FILE"
ensure_holder() {
    if ! holder_running; then
        [ -f "$HOLD" ] || { log -t DuckUSB "jdwp holder missing for $(getprop ro.product.cpu.abi)"; return 0; }
        chmod 0755 "$HOLD"
        setsid "$HOLD" </dev/null >/dev/null 2>&1 &
        sleep 1
        log -t DuckUSB "jdwp holder started"
    fi
    [ -f "$HELD_FILE" ] || touch "$HELD_FILE"
    if jdwp_live && [ "$ADBD_KICKED" -lt 3 ]; then
        ADBD_KICKED=$((ADBD_KICKED + 1))
        P=$(pidof adbd)
        [ -n "$P" ] && kill -9 $P && log -t DuckUSB "restarted adbd so the holder takes @jdwp-control"
    fi
}

release_holder() {
    ADBD_KICKED=0
    [ -f "$HELD_FILE" ] || holder_running || return 0
    rm -f "$HELD_FILE"
    for H in $(pidof duckusb-jdwp); do kill -9 "$H"; done
    holder_running && { log -t DuckUSB "could not stop the jdwp holder"; return 0; }
    P=$(pidof adbd)
    if [ -n "$P" ] && ! jdwp_live; then
        kill -9 $P
        log -t DuckUSB "released @jdwp-control, adbd restarted to take it back"
    else
        log -t DuckUSB "released @jdwp-control"
    fi
}

RP=$(find_resetprop) || {
    log -t DuckUSB "no resetprop available, properties left alone"
    exit 0
}

noadb() { echo "$1" | awk -F, '{o="";for(i=1;i<=NF;i++)if($i!="adb"&&$i!="")o=(o==""?$i:o","$i);print(o==""?"mtp":o)}'; }
jdwp_live() { grep -qE ' 00010000 0005 [0-9A-Fa-f]+ [0-9]+ @jdwp-control$' /proc/net/unix 2>/dev/null; }
true_persist() {
    TP=$("$RP" -P persist.sys.usb.config 2>/dev/null)
    case "$TP" in ''|*[!a-z0-9,_]*) TP=$(getprop sys.usb.config) ;; esac
    [ -z "$TP" ] && TP=mtp
    echo "$TP"
}
mask_pairs() {
    CFG=$(getprop sys.usb.config)
    echo "persist.sys.usb.config=$(noadb "$(true_persist)")"
    [ "$(getprop sys.usb.state)" = "$CFG" ] && echo "sys.usb.state=$(noadb "$CFG")"
    if jdwp_live; then
        [ "$(getprop init.svc.adbd)" = stopped ] && pidof adbd >/dev/null 2>&1 && echo "init.svc.adbd=running"
    else
        echo "init.svc.adbd=stopped"
    fi
}
apply_mask() {
    rc=0
    for pair in $(mask_pairs); do
        key=${pair%%=*}
        want=${pair#*=}
        [ "$(getprop $key)" = "$want" ] || "$RP" -n "$key" "$want" || rc=1
    done
    return $rc
}
restore_mask() {
    rc=0
    T=$(true_persist)
    C=$(getprop persist.sys.usb.config)
    [ "$C" != "$T" ] && case "$C" in "$(noadb "$T")"|mtp) "$RP" -n persist.sys.usb.config "$T" || rc=1 ;; esac
    T=$(getprop sys.usb.config)
    [ -z "$T" ] && T=mtp
    C=$(getprop sys.usb.state)
    [ "$C" != "$T" ] && case "$C" in "$(noadb "$T")"|mtp) "$RP" -n sys.usb.state "$T" || rc=1 ;; esac
    [ "$(getprop init.svc.adbd)" = stopped ] && pidof adbd >/dev/null 2>&1 && { "$RP" -n init.svc.adbd running || rc=1; }
    return $rc
}

# A zygote restart reruns this script on KernelSU and gives system_server a fresh adb manager,
# which can no longer reach adbd once its node is gone. Restarting adbd recreates the node.
if flag hideAdbSockets && pidof adbd >/dev/null 2>&1 && [ ! -S /dev/socket/adbd ]; then
    kill -9 $(pidof adbd) && log -t DuckUSB "restarted adbd to recreate /dev/socket/adbd"
fi

WAIT=0
# Read all of it: FinaSU's resetprop aborts when grep closes the pipe early.
case "$("$RP" -h 2>&1)" in *--wait*) WAIT=1 ;; esac

# -n is load-bearing. Going through property_service would fire init's
# "on property:init.svc.adbd=stopped" rule, which clears sys.usb.ffs.ready and takes the USB
# gadget down entirely.
OWNER_FILE="$MODDIR/worker.pid"
echo $$ > "$OWNER_FILE"

uptime_s() { read -r U _ < /proc/uptime; echo "${U%%.*}"; }
# Zygote restarts together with system_server. Its pid is one read, this runs every 3 s.
system_id() { getprop init.svc_debug_pid.zygote | grep . || starts; }
SEEN=$(system_id)
[ "$(starts)" -gt 1 ] && SEEN=
REAL_UNTIL=0
RESTORED=1

# Returns the moment zygote restarts. The loop below can be seconds late for a fast phone.
watch_zygote() {
    while Z=$(getprop init.svc_debug_pid.zygote) && [ -n "$Z" ]; do
        "$RP" -w init.svc_debug_pid.zygote "$Z" >/dev/null 2>&1 || return 0
        read -r OWNER < "$OWNER_FILE" 2>/dev/null
        [ "$OWNER" = "$$" ] || return 0
        restore_mask
        sleep 1
    done
}
[ "$WAIT" = 1 ] && { watch_zygote & }

WAS_MASKING=
while true; do
    read -r OWNER < "$OWNER_FILE" 2>/dev/null
    [ "$OWNER" = "$$" ] || exit 0
    if ! masking; then
        release_holder
        if [ -n "$WAS_MASKING" ] && restore_mask; then
            WAS_MASKING=
            log -t DuckUSB "masking stopped, real usb props restored"
        fi
        sleep "$IDLE_INTERVAL"
        continue
    fi
    WAS_MASKING=1
    # A starting system_server turns USB debugging off when persist.sys.usb.config has no adb.
    NOW=$(getprop init.svc_debug_pid.zygote)
    [ -n "$NOW" ] || NOW=$(starts)
    if [ "$NOW" != "$SEEN" ]; then
        SEEN=$NOW
        REAL_UNTIL=$(($(uptime_s) + 60))
        RESTORED=0
        log -t DuckUSB "system restarted, real usb props for 60 s"
    fi
    if [ "$REAL_UNTIL" -gt 0 ]; then
        [ "$RESTORED" = 1 ] || { restore_mask && RESTORED=1; }
        [ "$(uptime_s)" -lt "$REAL_UNTIL" ] && { sleep 1; continue; }
        REAL_UNTIL=0
    fi
    if flag hideAdbSockets; then
        ensure_holder
        hide_adbd_node
    else
        release_holder
    fi
    [ "$(system_id)" = "$SEEN" ] || continue
    apply_mask
    if [ "$WAIT" = 1 ]; then
        START=$(date +%s)
        "$RP" -w --timeout "$MASK_INTERVAL" init.svc.adbd "$(getprop init.svc.adbd)" >/dev/null 2>&1
        [ "$(( $(date +%s) - START ))" -le 0 ] && sleep 1
        continue
    fi
    sleep "$MASK_INTERVAL"
done
