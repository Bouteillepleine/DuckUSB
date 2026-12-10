package com.strawing.duckusb

import com.topjohnwu.superuser.Shell

object RootTools {

    const val BOOT_SCRIPT = "/data/adb/service.d/duckusb-usbprop.sh"
    const val USB_PROP = "persist.sys.usb.config"
    const val USB_SAFE = "mtp"
    const val ADBD_PROP = "init.svc.adbd"
    const val ADBD_SAFE = "stopped"

    // sys.usb.config stays out of this: init's "on property:sys.usb.config=*" rules act on it
    // and reconfigure the gadget. sys.usb.state has no init consumer, and masking it keeps the
    // three readable values consistent, because a half-masked set is its own tell.
    private const val BASE_MASK = "$USB_PROP=$USB_SAFE $ADBD_PROP=$ADBD_SAFE sys.usb.state=mtp"

    init {
        Shell.enableVerboseLogging = false
        Shell.setDefaultBuilder(
            Shell.Builder.create()
                .setFlags(Shell.FLAG_MOUNT_MASTER or Shell.FLAG_REDIRECT_STDERR)
                .setTimeout(20)
        )
    }

    class Snapshot(
        val rootAvailable: Boolean,
        val settings: Map<String, String>,
        val props: Map<String, String>,
        val propMaskInstalled: Boolean,
    )

    fun warm() {
        runCatching { Shell.getShell() }
    }

    fun available(): Boolean = try {
        Shell.getShell().isRoot
    } catch (_: Throwable) {
        false
    }

    fun snapshot(settingKeys: List<String>, propKeys: List<String>): Snapshot {
        val script = buildString {
            append("[ -f $BOOT_SCRIPT ] && echo 'mask=1' || echo 'mask=0'\n")
            append("echo '#settings'\n")
            append("PATTERN='^(")
            append(settingKeys.joinToString("|"))
            append(")='\n")
            append("cmd settings list global 2>/dev/null | grep -E \"\$PATTERN\" || ")
            append("settings list global 2>/dev/null | grep -E \"\$PATTERN\"\n")
            append("echo '#props'\n")
            for (key in propKeys) append("echo '$key='\$(getprop $key)\n")
        }
        val rooted = try { Shell.getShell().isRoot } catch (_: Throwable) { false }
        val result = exec(script)
        if (!result.isSuccess && result.out.isEmpty()) {
            return Snapshot(false, emptyMap(), emptyMap(), false)
        }
        val settings = LinkedHashMap<String, String>()
        val props = LinkedHashMap<String, String>()
        var masked = false
        var section = ""
        for (raw in result.out) {
            val line = raw.trim()
            if (line.startsWith("#")) {
                section = line
                continue
            }
            when (section) {
                "#settings" -> line.split("=", limit = 2).let { if (it.size == 2) settings[it[0]] = it[1] }
                "#props" -> line.split("=", limit = 2).let { if (it.size == 2) props[it[0]] = it[1] }
                else -> if (line == "mask=1") masked = true
            }
        }
        return Snapshot(rooted, settings, props, masked)
    }

    /**
     * Values are changed in the property area only, never in
     * /data/property/persistent_properties: init seeds sys.usb.config from the persisted
     * value at boot, so writing mtp to disk would bring USB up with no adb interface.
     *
     * -n is load-bearing for init.svc.adbd too. Going through property_service would fire
     * init's "on property:init.svc.adbd=stopped" rule, which clears sys.usb.ffs.ready and
     * takes the USB gadget down entirely.
     *
     * The script re-applies for the life of the boot rather than a fixed number of passes,
     * because init rewrites init.svc.* whenever the service changes state. It parks on
     * resetprop -w, which returns the moment init rewrites the key, so the mask is restored in
     * milliseconds instead of up to a minute; the timeout is only a floor, and a resetprop
     * without -w falls back to it.
     */
    fun setPropMask(enabled: Boolean): Boolean {
        if (!enabled) {
            return exec("rm -f $BOOT_SCRIPT").isSuccess
        }
        val masked = BASE_MASK
        val script = """
            mkdir -p /data/adb/service.d
            cat > $BOOT_SCRIPT <<'DUCKUSB_BOOT'
            #!/system/bin/sh
            until [ "${'$'}(getprop sys.boot_completed)" = "1" ]; do sleep 1; done
            sleep 30
            FOUND=
            for d in /data/app/*/${Config.PKG}-* /data/app/${Config.PKG}-*; do
                [ -d "${'$'}d" ] && FOUND=1
            done
            [ -n "${'$'}FOUND" ] || { rm -f $BOOT_SCRIPT; exit 0; }
            RP=
            for candidate in /data/adb/ksu/bin/resetprop /data/adb/ap/bin/resetprop /data/adb/magisk/resetprop; do
                [ -x "${'$'}candidate" ] && RP="${'$'}candidate" && break
            done
            [ -z "${'$'}RP" ] && RP=${'$'}(command -v resetprop 2>/dev/null)
            [ -z "${'$'}RP" ] && exit 0
            W=0
            MI=10
            "${'$'}RP" -h 2>&1 | grep -q -- "--wait" && W=1
            while true; do
                for pair in $masked; do
                    key=${'$'}{pair%%=*}
                    want=${'$'}{pair#*=}
                    [ "${'$'}(getprop ${'$'}key)" = "${'$'}want" ] || "${'$'}RP" -n "${'$'}key" "${'$'}want"
                done
                if [ "${'$'}W" = 1 ]; then
                    START=${'$'}(date +%s)
                    "${'$'}RP" -w --timeout ${'$'}MI $ADBD_PROP "${'$'}(getprop $ADBD_PROP)" >/dev/null 2>&1
                    [ "${'$'}(( ${'$'}(date +%s) - START ))" -le 0 ] && sleep 1
                    continue
                fi
                sleep ${'$'}MI
            done
            DUCKUSB_BOOT
            chmod 0755 $BOOT_SCRIPT
        """.trimIndent()
        val written = exec(script).isSuccess
        applyNow()
        return written
    }

    fun upgradeBootScript() {
        if (exec("[ -f $BOOT_SCRIPT ] && ! grep -q 'FOUND=' $BOOT_SCRIPT").isSuccess) setPropMask(true)
    }

    fun applyNow(): Boolean {
        val masked = BASE_MASK
        val script = """
            RP=
            for candidate in /data/adb/ksu/bin/resetprop /data/adb/ap/bin/resetprop /data/adb/magisk/resetprop; do
                [ -x "${'$'}candidate" ] && RP="${'$'}candidate" && break
            done
            [ -z "${'$'}RP" ] && RP=${'$'}(command -v resetprop 2>/dev/null)
            [ -z "${'$'}RP" ] && exit 1
            for pair in $masked; do
                key=${'$'}{pair%%=*}
                want=${'$'}{pair#*=}
                "${'$'}RP" -n "${'$'}key" "${'$'}want"
            done
        """.trimIndent()
        return exec(script).isSuccess
    }

    /**
     * Only ever undoes our own change: the mask is memory-only, so the persisted value is
     * still the truth and a reboot would restore it anyway. sys.usb.* is put back from
     * sys.usb.state's real source, the bound gadget's own function list.
     */
    fun restoreProp(): Boolean = exec(
        """
        RP=
        for candidate in /data/adb/ksu/bin/resetprop /data/adb/ap/bin/resetprop /data/adb/magisk/resetprop; do
            [ -x "${'$'}candidate" ] && RP="${'$'}candidate" && break
        done
        [ -z "${'$'}RP" ] && exit 1
        TRUE_CFG=${'$'}(getprop sys.usb.config)
        [ -z "${'$'}TRUE_CFG" ] && TRUE_CFG=$USB_SAFE
        TRUE_PERSIST=${'$'}("${'$'}RP" -P $USB_PROP 2>/dev/null)
        case "${'$'}TRUE_PERSIST" in ''|*[!a-z0-9,_]*) TRUE_PERSIST=${'$'}TRUE_CFG ;; esac
        pidof adbd >/dev/null 2>&1 && ADBD=running || ADBD=$ADBD_SAFE
        [ "${'$'}(getprop $USB_PROP)" = "$USB_SAFE" ] && "${'$'}RP" -n $USB_PROP "${'$'}TRUE_PERSIST"
        [ "${'$'}(getprop $ADBD_PROP)" = "$ADBD_SAFE" ] && "${'$'}RP" -n $ADBD_PROP "${'$'}ADBD"
        [ "${'$'}(getprop sys.usb.state)" = "mtp" ] && "${'$'}RP" -n sys.usb.state "${'$'}TRUE_CFG"
        exit 0
        """.trimIndent()
    ).isSuccess

    private fun exec(vararg commands: String): Shell.Result = try {
        Shell.cmd(*commands).exec()
    } catch (_: Throwable) {
        FAILED
    }

    private val FAILED = object : Shell.Result() {
        override fun getOut(): MutableList<String> = ArrayList()
        override fun getErr(): MutableList<String> = ArrayList()
        override fun getCode(): Int = -1
    }
}
