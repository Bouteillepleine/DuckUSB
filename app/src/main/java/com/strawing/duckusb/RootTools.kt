package com.strawing.duckusb

import com.strawing.duckusb.common.Config as CommonConfig
import com.strawing.duckusb.common.PropMask
import com.topjohnwu.superuser.Shell
import java.util.concurrent.Executors

object RootTools {

    const val BOOT_SCRIPT = "/data/adb/service.d/duckusb-usbprop.sh"
    const val PAUSE_FILE = "/data/adb/duckusb-usbprop.paused"
    const val OWNER_FILE = "/data/adb/duckusb-usbprop.pid"
    const val HOLD_FILE = "/data/adb/duckusb-usbprop.hold"

    val queue = Executors.newSingleThreadExecutor { Thread(it).apply { isDaemon = true } }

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
        val realProps: Map<String, String> = emptyMap(),
        val zygiskInstalled: Boolean = false,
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
            append("echo '#real'\n")
            append(PropMask.FIND_RESETPROP).append("\n")
            append("[ -n \"\$RP\" ] && echo \"persist.sys.usb.config=\$(\"\$RP\" -P persist.sys.usb.config 2>/dev/null)\"\n")
            append(PropMask.FUNCS).append("\n")
            append(PropMask.REAL_STATE).append("\n")
            append("echo \"sys.usb.config=\$(getprop sys.usb.config)\"\n")
            append("pidof adbd >/dev/null 2>&1 && echo init.svc.adbd=running || echo init.svc.adbd=stopped\n")
            append("echo '#other'\n")
            append("[ -d /data/adb/modules/duckusb_zygisk ] && [ ! -f /data/adb/modules/duckusb_zygisk/disable ] && echo zygisk=1\n")
        }
        val rooted = try { Shell.getShell().isRoot } catch (_: Throwable) { false }
        val result = exec(script)
        if (!result.isSuccess && result.out.isEmpty()) {
            return Snapshot(false, emptyMap(), emptyMap(), false)
        }
        val settings = LinkedHashMap<String, String>()
        val props = LinkedHashMap<String, String>()
        val real = LinkedHashMap<String, String>()
        var masked = false
        var zygisk = false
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
                "#real" -> line.split("=", limit = 2).let { if (it.size == 2 && it[1].isNotEmpty()) real[it[0]] = it[1] }
                "#other" -> if (line == "zygisk=1") zygisk = true
                else -> if (line == "mask=1") masked = true
            }
        }
        return Snapshot(rooted, settings, props, masked, real, zygisk)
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
    private const val WORKER_REV = "DUCKUSB_WORKER=9"
    private const val STOP_WORKER =
        "read -r P < $OWNER_FILE 2>/dev/null && grep -q duckusb-usbprop /proc/\$P/cmdline 2>/dev/null && " +
            "kill -9 -- -\$P 2>/dev/null; pkill -9 -f $BOOT_SCRIPT 2>/dev/null; true"
    private const val SPAWN_WORKER = "DUCKUSB_GROUP=1 setsid sh $BOOT_SCRIPT now </dev/null >/dev/null 2>&1 &"
    private const val START_WORKER = "$STOP_WORKER; $SPAWN_WORKER"
    private const val ENSURE_WORKER = "pgrep -f $BOOT_SCRIPT >/dev/null || $SPAWN_WORKER"

    private val WORKER: String = """
        #!/system/bin/sh
        $WORKER_REV
        if [ -z "¤DUCKUSB_GROUP" ]; then
            DUCKUSB_GROUP=1 exec setsid sh "¤0" "¤@"
        fi
        if [ "¤1" != now ]; then
            until [ "¤(getprop sys.boot_completed)" = "1" ]; do sleep 1; done
            sleep 5
        fi
        pkg_present() {
            for d in /data/app/*/${Config.PKG}-* /data/app/${Config.PKG}-*; do
                [ -d "¤d" ] && return 0
            done
            return 1
        }
        pkg_present || { rm -f $BOOT_SCRIPT $OWNER_FILE $PAUSE_FILE; exit 0; }
        @@RESETPROP@@
        [ -z "¤RP" ] && exit 0
        @@FUNCS@@
        hook_live() {
            content call --uri content://settings/global --method GET_global --arg ${CommonConfig.LIVE_KEY} 2>/dev/null | grep -q 'value=1'
        }
        if ! hook_live; then
            [ "¤1" != now ] && sleep 20
            hook_live || { restore_mask; log -t DuckUSB "xposed hook not live, usb props left real"; exit 0; }
        fi
        W=0
        MI=3
        N=0
        # Read all of it: FinaSU's resetprop aborts when grep closes the pipe early.
        case "¤("¤RP" -h 2>&1)" in *--wait*) W=1 ;; esac
        starts() { S=¤(getprop sys.system_server.start_count); case "¤S" in ''|*[!0-9]*) S=0 ;; esac; echo "¤S"; }
        uptime_s() { read -r U _ < /proc/uptime; echo "¤{U%%.*}"; }
        # Zygote restarts together with system_server. Its pid is one read, this runs every 3 s.
        system_id() { getprop init.svc_debug_pid.zygote | grep . || starts; }
        SEEN=¤(system_id)
        [ "¤(starts)" -gt 1 ] && SEEN=
        UNTIL=0
        RESTORED=1
        echo ¤¤ > $OWNER_FILE
        # Returns the moment zygote restarts. The loop below can be seconds late for a fast phone.
        watch_zygote() {
            while Z=¤(getprop init.svc_debug_pid.zygote) && [ -n "¤Z" ]; do
                "¤RP" -w init.svc_debug_pid.zygote "¤Z" >/dev/null 2>&1 || return 0
                read -r OWNER < $OWNER_FILE 2>/dev/null
                [ "¤OWNER" = "¤¤" ] || return 0
                restore_mask
                sleep 1
            done
        }
        [ "¤W" = 1 ] && { watch_zygote & }
        while true; do
            read -r OWNER < $OWNER_FILE 2>/dev/null
            [ "¤OWNER" = "¤¤" ] || exit 0
            [ -f $BOOT_SCRIPT ] || exit 0
            [ -f $PAUSE_FILE ] && exit 0
            N=¤((N + 1))
            if [ "¤N" -ge 20 ]; then
                N=0
                pkg_present || { restore_mask; rm -f $BOOT_SCRIPT $OWNER_FILE $PAUSE_FILE; exit 0; }
            fi
            # A starting system_server turns USB debugging off when persist.sys.usb.config has no adb.
            NOW=¤(getprop init.svc_debug_pid.zygote)
            [ -n "¤NOW" ] || NOW=¤(starts)
            if [ "¤NOW" != "¤SEEN" ]; then
                SEEN=¤NOW
                UNTIL=¤((¤(uptime_s) + 60))
                RESTORED=0
                echo "¤UNTIL" > $HOLD_FILE
            fi
            if [ "¤UNTIL" -gt 0 ]; then
                [ "¤RESTORED" = 1 ] || { restore_mask && RESTORED=1; }
                [ "¤(uptime_s)" -lt "¤UNTIL" ] && { sleep 1; continue; }
                UNTIL=0
                rm -f $HOLD_FILE
                hook_live || { restore_mask; log -t DuckUSB "xposed hook gone after a restart, usb props left real"; exit 0; }
            fi
            [ "¤(system_id)" = "¤SEEN" ] || continue
            apply_mask
            if [ "¤W" = 1 ]; then
                START=¤(date +%s)
                "¤RP" -w --timeout ¤MI init.svc.adbd "¤(getprop init.svc.adbd)" >/dev/null 2>&1
                [ "¤(( ¤(date +%s) - START ))" -le 0 ] && sleep 1
                continue
            fi
            sleep ¤MI
        done
    """.trimIndent().replace('¤', '$')
        .replace("@@RESETPROP@@", PropMask.FIND_RESETPROP)
        .replace("@@FUNCS@@", PropMask.FUNCS)

    fun setPropMask(enabled: Boolean): Boolean {
        if (!available()) return false
        if (!enabled) {
            return exec("$STOP_WORKER; rm -f $BOOT_SCRIPT $OWNER_FILE $HOLD_FILE").isSuccess
        }
        val script = "mkdir -p /data/adb/service.d\ncat > $BOOT_SCRIPT <<'DUCKUSB_BOOT'\n$WORKER\nDUCKUSB_BOOT\nchmod 0755 $BOOT_SCRIPT"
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
        if (!available()) return false
        val installed = exec("[ -f $BOOT_SCRIPT ]").isSuccess
        return if (paused) {
            exec("touch $PAUSE_FILE; $STOP_WORKER").isSuccess && (!installed || restoreProp())
        } else {
            val removed = exec("rm -f $PAUSE_FILE").isSuccess
            if (!installed) return removed
            val applied = applyNow()
            val started = exec(ENSURE_WORKER).isSuccess
            removed && applied && started
        }
    }

    private const val LIVE_PING =
        "content call --uri content://settings/global --method GET_global --arg ${CommonConfig.LIVE_KEY} 2>/dev/null | grep -q 'value=1'"

    fun hookLive(): Boolean = available() && exec(LIVE_PING).isSuccess

    // A hook that is not live yet, or a system that restarted less than 60 s ago, is no error: the worker masks later.
    fun applyNow(): Boolean = available() && exec(
        "(\n$LIVE_PING || exit 0\n" +
            "read -r H < $HOLD_FILE 2>/dev/null && read -r U _ < /proc/uptime && [ \"\${U%%.*}\" -lt \"\$H\" ] && exit 0\n" +
            PropMask.APPLY_SCRIPT + "\n)"
    ).isSuccess

    /** Real values until the hook is live, without the pause file that would outlast the reboot. */
    fun stopMask() {
        if (available() && exec("[ -f $BOOT_SCRIPT ]").isSuccess) {
            exec(STOP_WORKER)
            restoreProp()
        }
    }

    /**
     * Only ever undoes our own change: the mask is memory-only, so the persisted value is
     * still the truth and a reboot would restore it anyway. sys.usb.* is put back from
     * sys.usb.state's real source, the bound gadget's own function list.
     */
    fun restoreProp(): Boolean = available() && exec(PropMask.RESTORE_SCRIPT).isSuccess

    fun reboot(): Boolean = exec("svc power reboot || reboot").isSuccess

    fun report(): String {
        val script = """
            echo "## worker"
            ls -l $BOOT_SCRIPT $PAUSE_FILE $OWNER_FILE 2>&1
            grep -o 'DUCKUSB_WORKER=[0-9]*' $BOOT_SCRIPT 2>/dev/null
            echo "workers: ¤(pgrep -f $BOOT_SCRIPT | tr '\n' ' ')"
            echo "## props"
            @@RESETPROP@@
            for k in persist.sys.usb.config sys.usb.config sys.usb.state init.svc.adbd; do echo "¤k=¤(getprop ¤k)"; done
            [ -n "¤RP" ] && echo "real persist.sys.usb.config=¤("¤RP" -P persist.sys.usb.config 2>/dev/null)"
            echo "adbd pid: ¤(pidof adbd)"
            grep jdwp-control /proc/net/unix
            ls -l /dev/socket/adbd 2>&1
            echo "## modules"
            ls /data/adb/modules 2>&1 | tr '\n' ' '
            echo
            echo "## log"
            logcat -d -b main,system -s DuckUSB 2>/dev/null | tail -n 60
        """.trimIndent().replace('¤', '$').replace("@@RESETPROP@@", PropMask.FIND_RESETPROP)
        return exec(script).out.joinToString("\n")
    }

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
