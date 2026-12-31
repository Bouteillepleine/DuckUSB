MODDIR=${0%/*}
[ -f "$MODDIR/disable" ] && exit 0
COUNT_FILE="$MODDIR/boot_attempts"
MAX=3

COUNT=0
[ -f "$COUNT_FILE" ] && COUNT=$(cat "$COUNT_FILE" 2>/dev/null)
case "$COUNT" in
    ''|*[!0-9]*) COUNT=0 ;;
esac

COUNT=$((COUNT + 1))
echo "$COUNT" > "$COUNT_FILE"
chmod 0644 "$COUNT_FILE"
# A soft reboot runs this again but keeps the count of system_server starts, so note where it stands.
getprop sys.system_server.start_count > "$MODDIR/starts_base"

if [ "$COUNT" -ge "$MAX" ]; then
    echo "$COUNT boots in a row did not finish" > "$MODDIR/disable_hooks"
    chmod 0644 "$MODDIR/disable_hooks"
    log -t DuckUSB "boot attempt $COUNT reached the limit, hooks disabled"
fi

# Hold @jdwp-control before adbd binds it (src/main/native/jdwp_hold.c). adbd starts on `boot`,
# after this script, so the name is taken first; adbd logs the failed bind and keeps serving.
# service.sh takes over once the boot completes and restarts the holder whenever it is needed.
flag() {
    [ -f "$CONFIG" ] || return 1
    grep -q "\"$1\"[[:space:]]*:[[:space:]]*true" "$CONFIG" && return 0
    grep -q "\"$1\"[[:space:]]*:" "$CONFIG" && return 1
    case "$1" in spoofSettings|spoofProps|hideNotif|coverQueryPath|hookSystemServer|frameworkMode) return 0 ;; esac
    return 1
}

sockets_wanted() {
    CONFIG="$MODDIR/config.json"
    [ -f "$MODDIR/disable_hooks" ] && return 1
    [ -f "$CONFIG" ] || return 1
    flag paused && return 1
    for key in hideAdbSockets spoofProps hookSystemServer frameworkMode spoofSettings; do
        flag "$key" || return 1
    done
    flag frameworkAllApps && return 0
    tr -d ' \t\r\n' < "$CONFIG" | grep -q '"targets":\["'
}

# after a soft reboot the holder is still there
if sockets_wanted && ! pidof duckusb-jdwp >/dev/null 2>&1; then
    case "$(getprop ro.product.cpu.abi)" in
        arm64*) HOLD="$MODDIR/bin/arm64-v8a/duckusb-jdwp" ;;
        *) HOLD="$MODDIR/bin/armeabi-v7a/duckusb-jdwp" ;;
    esac
    if [ -f "$HOLD" ]; then
        chmod 0755 "$HOLD"
        setsid "$HOLD" </dev/null >/dev/null 2>&1 &
        sleep 0.2
        if grep -qE ' 00000000 0005 [0-9A-Fa-f]+ [0-9]+ @jdwp-control$' /proc/net/unix; then
            log -t DuckUSB "holding @jdwp-control before adbd starts"
        else
            log -t DuckUSB "jdwp holder started but @jdwp-control is not held yet"
        fi
    else
        log -t DuckUSB "jdwp holder missing for $(getprop ro.product.cpu.abi)"
    fi
fi
