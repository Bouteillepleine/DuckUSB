APK="$MODPATH/manager.apk"
MANAGER=com.strawing.duckusb.zygisk

install_for() {
    OUT=$(pm install -r --user "$1" "$APK" 2>&1)
    case "$OUT" in
        *Success*) ui_print "  Manager installed for user $1"; return 0 ;;
        *VERSION_DOWNGRADE*) ui_print "  User $1 already has a newer manager"; return 0 ;;
        *UPDATE_INCOMPATIBLE*) ui_print "! User $1 has a manager signed with another key. Uninstall it, then flash again" ;;
        *) ui_print "! Manager install failed for user $1: $OUT" ;;
    esac
    return 1
}

if [ ! -f "$APK" ]; then
    ui_print "! manager.apk is missing from this zip"
elif [ "$BOOTMODE" != true ]; then
    ui_print "- Reboot, then tap the module's action button to install the manager"
else
    ui_print "- Installing the DuckUSB manager"
    USERS=""
    for u in $(pm list users 2>/dev/null | sed -n 's/.*UserInfo{\([0-9]*\):.*/\1/p'); do
        [ "$u" = 999 ] && continue
        pm path --user "$u" "$MANAGER" >/dev/null 2>&1 && USERS="$USERS $u"
    done
    [ -n "$USERS" ] || USERS=0
    for u in $USERS; do install_for "$u"; done
fi
