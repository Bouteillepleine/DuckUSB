MODDIR=${0%/*}
PKG=com.strawing.duckusb.zygisk

sh "$MODDIR/describe.sh" 2>/dev/null

USER_ID=$(am get-current-user 2>/dev/null)
[ -n "$USER_ID" ] || USER_ID=0

if ! pm path --user "$USER_ID" "$PKG" >/dev/null 2>&1; then
    if [ ! -f "$MODDIR/manager.apk" ]; then
        echo "DuckUSB manager is not installed. Install the app first."
        exit 1
    fi
    echo "Installing the DuckUSB manager"
    if ! pm install -r --user "$USER_ID" "$MODDIR/manager.apk" 2>&1 | grep -q Success; then
        echo "The manager did not install. Flash the module again from a root manager."
        exit 1
    fi
fi

if am start -n "$PKG/.MainActivity" --user "$USER_ID" >/dev/null 2>&1; then
    echo "Opening DuckUSB"
    exit 0
fi

if monkey -p "$PKG" -c android.intent.category.LAUNCHER 1 >/dev/null 2>&1; then
    echo "Opening DuckUSB"
    exit 0
fi

echo "The manager did not start. Open DuckUSB from the launcher."
exit 1
