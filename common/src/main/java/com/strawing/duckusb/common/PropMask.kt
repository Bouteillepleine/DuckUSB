package com.strawing.duckusb.common

object PropMask {

    val RESTORE_SCRIPT: String = """
        (
        RP=
        for candidate in /data/adb/ksu/bin/resetprop /data/adb/ap/bin/resetprop /data/adb/magisk/resetprop; do
            [ -x "${'$'}candidate" ] && RP="${'$'}candidate" && break
        done
        [ -z "${'$'}RP" ] && RP=${'$'}(command -v resetprop 2>/dev/null)
        [ -z "${'$'}RP" ] && exit 1
        TRUE_CFG=${'$'}(getprop sys.usb.config)
        [ -z "${'$'}TRUE_CFG" ] && TRUE_CFG=mtp
        TRUE_PERSIST=${'$'}("${'$'}RP" -P persist.sys.usb.config 2>/dev/null)
        case "${'$'}TRUE_PERSIST" in ''|*[!a-z0-9,_]*) TRUE_PERSIST=${'$'}TRUE_CFG ;; esac
        pidof adbd >/dev/null 2>&1 && ADBD=running || ADBD=stopped
        [ "${'$'}(getprop persist.sys.usb.config)" = "mtp" ] && "${'$'}RP" -n persist.sys.usb.config "${'$'}TRUE_PERSIST"
        [ "${'$'}(getprop init.svc.adbd)" = "stopped" ] && "${'$'}RP" -n init.svc.adbd "${'$'}ADBD"
        [ "${'$'}(getprop sys.usb.state)" = "mtp" ] && "${'$'}RP" -n sys.usb.state "${'$'}TRUE_CFG"
        exit 0
        )
    """.trimIndent()
}
