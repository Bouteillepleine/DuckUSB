package com.strawing.duckusb

import com.strawing.duckusb.common.PropMask
import com.topjohnwu.superuser.Shell
import java.util.concurrent.Executors

object RootTools {

    const val BOOT_SCRIPT = "/data/adb/service.d/duckusb-usbprop.sh"
    const val PAUSE_FILE = "/data/adb/duckusb-usbprop.paused"
    const val OWNER_FILE = "/data/adb/duckusb-usbprop.pid"
    const val USB_PROP = "persist.sys.usb.config"
    const val USB_SAFE = "mtp"
    const val ADBD_PROP = "init.svc.adbd"
    const val ADBD_SAFE = "stopped"

    val queue = Executors.newSingleThreadExecutor { Thread(it).apply { isDaemon = true } }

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
    private const val WORKER_REV = "DUCKUSB_WORKER=4"
    private const val STOP_WORKER = "pkill -9 -f $BOOT_SCRIPT 2>/dev/null; true"
    private const val SPAWN_WORKER = "setsid sh $BOOT_SCRIPT now </dev/null >/dev/null 2>&1 &"
    private const val START_WORKER = "$STOP_WORKER; $SPAWN_WORKER"
    private const val ENSURE_WORKER = "pgrep -f $BOOT_SCRIPT >/dev/null || $SPAWN_WORKER"

    fun setPropMask(enabled: Boolean): Boolean {
        if (!enabled) {
            return exec("rm -f $BOOT_SCRIPT $OWNER_FILE; $STOP_WORKER").isSuccess
        }
        val masked = BASE_MASK
        val script = """
            mkdir -p /data/adb/service.d
            cat > $BOOT_SCRIPT <<'DUCKUSB_BOOT'
            #!/system/bin/sh
            $WORKER_REV
            if [ "${'$'}1" != now ]; then
                until [ "${'$'}(getprop sys.boot_completed)" = "1" ]; do sleep 1; done
                sleep 30
            fi
            FOUND=
            for d in /data/app/*/${Config.PKG}-* /data/app/${Config.PKG}-*; do
                [ -d "${'$'}d" ] && FOUND=1
            done
            [ -n "${'$'}FOUND" ] || { rm -f $BOOT_SCRIPT $OWNER_FILE $PAUSE_FILE; exit 0; }
            RP=
            for candidate in /data/adb/ksu/bin/resetprop /data/adb/ap/bin/resetprop /data/adb/magisk/resetprop; do
                [ -x "${'$'}candidate" ] && RP="${'$'}candidate" && break
            done
            [ -z "${'$'}RP" ] && RP=${'$'}(command -v resetprop 2>/dev/null)
            [ -z "${'$'}RP" ] && exit 0
            W=0
            MI=10
            "${'$'}RP" -h 2>&1 | grep -q -- "--wait" && W=1
            echo ${'$'}${'$'} > $OWNER_FILE
            while true; do
                read -r OWNER < $OWNER_FILE 2>/dev/null
                [ "${'$'}OWNER" = "${'$'}${'$'}" ] || exit 0
                [ -f $BOOT_SCRIPT ] || exit 0
                [ -f $PAUSE_FILE ] && exit 0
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
        if (written && !exec("[ -f $PAUSE_FILE ]").isSuccess) {
            applyNow()
            exec(START_WORKER)
        }
        return written
    }

    fun upgradeBootScript() {
        if (exec("[ -f $BOOT_SCRIPT ] && ! grep -q '$WORKER_REV' $BOOT_SCRIPT").isSuccess) setPropMask(true)
    }

    fun setPropPaused(paused: Boolean): Boolean {
        val installed = exec("[ -f $BOOT_SCRIPT ]").isSuccess
        return if (paused) {
            exec("touch $PAUSE_FILE; $STOP_WORKER").isSuccess && (!installed || restoreProp())
        } else {
            exec("rm -f $PAUSE_FILE").isSuccess && (!installed || (applyNow() && exec(ENSURE_WORKER).isSuccess))
        }
    }

    fun applyNow(): Boolean {
        val masked = BASE_MASK
        val script = """
            (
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
            )
        """.trimIndent()
        return exec(script).isSuccess
    }

    /**
     * Only ever undoes our own change: the mask is memory-only, so the persisted value is
     * still the truth and a reboot would restore it anyway. sys.usb.* is put back from
     * sys.usb.state's real source, the bound gadget's own function list.
     */
    fun restoreProp(): Boolean = exec(PropMask.RESTORE_SCRIPT).isSuccess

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
