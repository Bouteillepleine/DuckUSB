MODDIR=${0%/*}
LIMIT=300
MASK_INTERVAL=10
FP_FILE="$MODDIR/last_fingerprint"
FP=$(getprop ro.build.fingerprint)

if [ -f "$FP_FILE" ] && [ "$(cat "$FP_FILE" 2>/dev/null)" != "$FP" ]; then
    LIMIT=900
    log -t DuckUSB "build changed since the last boot, allowing ${LIMIT}s to finish"
fi

i=0
while [ "$(getprop sys.boot_completed)" != "1" ]; do
    i=$((i + 1))
    if [ "$i" -ge "$LIMIT" ]; then
        touch "$MODDIR/disable_hooks"
        chmod 0644 "$MODDIR/disable_hooks"
        log -t DuckUSB "boot did not complete in ${LIMIT}s, hooks disabled"
        setprop sys.powerctl reboot
        exit 0
    fi
    sleep 1
done

sleep 10
rm -f "$MODDIR/boot_attempts"
echo "$FP" > "$FP_FILE"
chmod 0644 "$FP_FILE"
log -t DuckUSB "boot completed, attempt counter cleared"

sh "$MODDIR/describe.sh" 2>/dev/null

find_resetprop() {
    for candidate in /data/adb/ksu/bin/resetprop /data/adb/ap/bin/resetprop /data/adb/magisk/resetprop; do
        [ -x "$candidate" ] && echo "$candidate" && return 0
    done
    command -v resetprop 2>/dev/null && return 0
    return 1
}

flag() {
    CONFIG="$MODDIR/config.json"
    [ -f "$CONFIG" ] || return 1
    grep -q "\"$1\"[[:space:]]*:[[:space:]]*true" "$CONFIG"
}

masked_list() {
    [ -f "$MODDIR/disable_hooks" ] && return 1
    flag paused && return 1
    flag spoofProps || return 1
    flag hookSystemServer || return 1
    flag frameworkMode || return 1
    flag spoofSettings || return 1
    # sys.usb.config stays out of this: init's "on property:sys.usb.config=*" rules act on it
    # and reconfigure the gadget, so masking it drops the adb function. sys.usb.state has no
    # init consumer - init only ever writes it as an echo of sys.usb.config - and masking it
    # keeps the three readable values consistent, because a half-masked set is its own tell.
    LIST="persist.sys.usb.config=mtp init.svc.adbd=stopped sys.usb.state=mtp"
    echo "$LIST"
    return 0
}

# init recreates /dev/socket/adbd whenever adbd starts, and system_server's adb manager connects
# to it for the "Allow USB debugging?" prompt. The node goes only once that connection shows as
# established: the connection outlives the node, and adbd keeps the fd init handed it.
hide_adbd_node() {
    [ -S /dev/socket/adbd ] || return 0
    grep -q -E ' 03 [0-9]+ /dev/socket/adbd$' /proc/net/unix || return 0
    rm -f /dev/socket/adbd
    log -t DuckUSB "removed /dev/socket/adbd, system_server keeps its connection"
}

JDWP_HELD=1
release_jdwp() {
    [ "$JDWP_HELD" = 1 ] || return 0
    JDWP_HELD=0
    pidof duckusb-jdwp >/dev/null 2>&1 || return 0
    pkill -x duckusb-jdwp 2>/dev/null
    log -t DuckUSB "released @jdwp-control, the socket switch is off"
}

RESETPROP=$(find_resetprop) || {
    log -t DuckUSB "no resetprop available, properties left alone"
    exit 0
}

# resetprop -w parks on the property's own futex until the key is written again, so the mask
# comes back in milliseconds instead of up to MASK_INTERVAL seconds. Flags have to precede the
# positionals - "-w KEY VALUE --timeout N" is rejected by the parser - and a build without it
# falls back to the plain interval.
restore_props() {
    TRUE_CFG=$(getprop sys.usb.config)
    [ -z "$TRUE_CFG" ] && TRUE_CFG=mtp
    TRUE_PERSIST=$("$RESETPROP" -P persist.sys.usb.config 2>/dev/null)
    case "$TRUE_PERSIST" in ''|*[!a-z0-9,_]*) TRUE_PERSIST=$TRUE_CFG ;; esac
    pidof adbd >/dev/null 2>&1 && ADBD=running || ADBD=stopped
    [ "$(getprop persist.sys.usb.config)" = "mtp" ] && "$RESETPROP" -n persist.sys.usb.config "$TRUE_PERSIST"
    [ "$(getprop init.svc.adbd)" = "stopped" ] && "$RESETPROP" -n init.svc.adbd "$ADBD"
    [ "$(getprop sys.usb.state)" = "mtp" ] && "$RESETPROP" -n sys.usb.state "$TRUE_CFG"
    log -t DuckUSB "masking stopped, real usb props restored"
}

WAIT=0
"$RESETPROP" -h 2>&1 | grep -q -- "--wait" && WAIT=1

# Runs for the life of the boot, not a fixed number of passes: init rewrites init.svc.* on
# every service state change, so a USB mode switch or a stop/start of adbd unmasks it again.
#
# -n is load-bearing. Going through property_service would fire init's
# "on property:init.svc.adbd=stopped" rule, which clears sys.usb.ffs.ready and takes the USB
# gadget down entirely.
OWNER_FILE="$MODDIR/worker.pid"
echo $$ > "$OWNER_FILE"

PREV_MASKED=
while true; do
    read -r OWNER < "$OWNER_FILE" 2>/dev/null
    [ "$OWNER" = "$$" ] || exit 0
    MASKED=$(masked_list) || MASKED=
    [ -n "$PREV_MASKED" ] && [ -z "$MASKED" ] && restore_props
    PREV_MASKED=$MASKED
    if [ -n "$MASKED" ] && flag hideAdbSockets; then
        hide_adbd_node
    else
        release_jdwp
    fi
    if [ -n "$MASKED" ]; then
        WAIT_KEY=
        for pair in $MASKED; do
            key=${pair%%=*}
            want=${pair#*=}
            if [ "$(getprop $key)" != "$want" ]; then
                "$RESETPROP" -n "$key" "$want"
                log -t DuckUSB "$key now reads $(getprop $key) in memory"
            fi
            [ "$key" = "init.svc.adbd" ] && WAIT_KEY=$key
        done
        if [ "$WAIT" = 1 ] && [ -n "$WAIT_KEY" ]; then
            # Every adbd restart - USB reconnect, function switch, adb usb/tcpip - rewrites this
            # key, and that is the same event that makes init rewrite sys.usb.state.
            START=$(date +%s)
            "$RESETPROP" -w --timeout "$MASK_INTERVAL" "$WAIT_KEY" "$(getprop $WAIT_KEY)" >/dev/null 2>&1
            # The wait is woken by our own -n write as well, so bound the loop if the key flaps.
            [ "$(( $(date +%s) - START ))" -le 0 ] && sleep 1
            continue
        fi
    fi
    sleep "$MASK_INTERVAL"
done
