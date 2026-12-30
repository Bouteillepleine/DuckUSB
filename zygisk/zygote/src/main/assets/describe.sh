MODDIR=${0%/*}
PROP="$MODDIR/module.prop"
CONFIG="$MODDIR/config.json"
BASE="Hides USB debugging, wireless debugging and Developer Options from chosen apps."

[ -f "$PROP" ] || exit 0

flag() {
    [ -f "$CONFIG" ] || return 1
    grep -q "\"$1\"[[:space:]]*:[[:space:]]*true" "$CONFIG" && return 0
    grep -q "\"$1\"[[:space:]]*:" "$CONFIG" && return 1
    case "$1" in spoofSettings|spoofProps|hideNotif|coverQueryPath|hookSystemServer|frameworkMode) return 0 ;; esac
    return 1
}

covered() {
    flag frameworkAllApps && return 0
    tr -d ' \t\r\n' < "$CONFIG" | grep -q '"targets":\["'
}

if [ -f "$MODDIR/disable_hooks" ]; then
    STATUS="⛔ Hooks disabled"
    WHY=$(head -n 1 "$MODDIR/disable_hooks" 2>/dev/null)
    [ -n "$WHY" ] || WHY="by the kill switch"
    DETAIL="$WHY. Every app reads the truth. Open DuckUSB, turn the kill switch off, then reboot"
elif ! [ -f "$CONFIG" ]; then
    STATUS="⚠️ No configuration"
    DETAIL="$BASE"
elif flag paused; then
    STATUS="⏸️ Paused"
    DETAIL="Everything reads the truth until you unpause"
elif ! flag frameworkMode || ! flag hookSystemServer; then
    STATUS="⚠️ Framework mode off"
    DETAIL="Nothing is spoofing. Turn it on in the app, then reboot"
elif ! flag spoofSettings; then
    STATUS="⚠️ Settings spoof off"
    DETAIL="The hook is live but the settings spoof is switched off"
else
    STATUS="✅ Active"
    if flag frameworkAllApps; then
        DETAIL="Every app reads USB debugging as off"
    else
        DETAIL="Selected apps read USB debugging as off"
    fi
    flag hideNotif && DETAIL="$DETAIL · notification hidden"
    covered && flag spoofProps && DETAIL="$DETAIL · usb prop masked"
    covered && flag spoofProps && flag hideAdbSockets && DETAIL="$DETAIL · adbd sockets hidden"
fi

DESC="[$STATUS] $DETAIL. Checked $(date '+%d %b %H:%M')."

TMP="$MODDIR/.module.prop.new"
awk -v d="$DESC" '/^description=/ { print "description=" d; found = 1; next } { print }
    END { if (!found) print "description=" d }' "$PROP" > "$TMP" 2>/dev/null || exit 0
[ -s "$TMP" ] || { rm -f "$TMP"; exit 0; }
mv -f "$TMP" "$PROP"
