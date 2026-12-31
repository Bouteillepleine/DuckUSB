package com.strawing.duckusb.zygisk

import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.View
import androidx.appcompat.app.AppCompatActivity
import com.strawing.duckusb.common.Bridge
import com.strawing.duckusb.common.Config
import com.strawing.duckusb.common.DuckConfig
import com.strawing.duckusb.ui.DuckUi
import com.strawing.duckusb.ui.Health
import com.strawing.duckusb.ui.Theming

class MainActivity : AppCompatActivity() {

    private companion object {
        const val STATE_TAB = "tab"
        const val XPOSED_PKG = "com.strawing.duckusb"
        val PROP_KEYS =
            listOf("persist.sys.usb.config", "sys.usb.state", "sys.usb.config", "init.svc.adbd")
    }

    private lateinit var ui: DuckUi

    private var tab = DuckUi.TAB_STATUS
    private var config = DuckConfig()
    private var configLoaded = false
    private var configMissing = false
    private var confirmed = DuckConfig()
    private var editRev = 0
    private var rootAvailable = false
    private var moduleInstalled = false
    private var hooksKilled = false
    private var live = false
    private var serviceState: Bundle? = null
    private var records: List<Bundle> = emptyList()
    private var recordsOpen = false
    private var zygiskFlavor = "unknown"
    private var moduleVersion: String? = null
    private var rootSettings: Map<String, String> = emptyMap()
    private var serviceSettings: Map<String, String> = emptyMap()
    private var rootProps: Map<String, String> = emptyMap()
    private var realProps: Map<String, String> = emptyMap()
    private var moduleDisabled = false
    private var disableReason: String? = null
    private var xposedInstalled = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Theming.restore(this)
        savedInstanceState?.getInt(STATE_TAB, 0)?.takeIf { it != 0 }?.let { tab = it }
        ui = DuckUi(this)
        setContentView(ui.scaffold(onTabSelected = { tab = it; renderContent() }, startTab = tab))
        render()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(STATE_TAB, tab)
    }

    override fun onResume() {
        super.onResume()
        reload()
    }

    // ------------------------------------------------------------------ data

    private fun reload() {
        live = runCatching { System.getProperty(Config.LIVE_PROPERTY) != null }.getOrDefault(false)
        render()
        val rev = editRev
        queued {
            val snapshot = Root.snapshot(Config.SPOOF_KEYS.toList(), PROP_KEYS)
            val state = ServiceClient.state(this)
            val callers = ServiceClient.records(this)
                .sortedByDescending { it.getInt(Bridge.REC_COUNT) }
            val truth = ServiceClient.trueSettings(this, Config.SPOOF_KEYS.toTypedArray())
            val xposed = runCatching { packageManager.getPackageInfo(XPOSED_PKG, 0); true }.getOrDefault(false)
            runOnUiThread {
                realProps = snapshot.realProps
                moduleDisabled = snapshot.moduleDisabled
                disableReason = snapshot.disableReason
                xposedInstalled = xposed
                rootAvailable = snapshot.rootAvailable
                moduleInstalled = snapshot.moduleInstalled
                hooksKilled = snapshot.hooksKilled
                // A switch changed since this read started is newer than what it read.
                snapshot.config?.takeIf { rev == editRev }?.let {
                    config = it
                    confirmed = it.copy(targets = LinkedHashSet(it.targets))
                    configLoaded = true
                }
                configMissing = snapshot.rootAvailable && snapshot.moduleInstalled && snapshot.config == null
                moduleVersion = snapshot.moduleVersion
                zygiskFlavor = snapshot.zygisk
                rootSettings = snapshot.settings
                rootProps = snapshot.props
                serviceState = state
                records = callers
                serviceSettings = truth
                render()
            }
        }
    }

    private fun background(work: () -> Unit) {
        Thread { runCatching(work) }.apply { isDaemon = true }.start()
    }

    private fun queued(work: () -> Unit) {
        Root.writer.execute { runCatching(work) }
    }

    private fun serviceLive(): Boolean = serviceState != null

    private fun save() {
        if (!configLoaded) {
            config = confirmed.copy(targets = LinkedHashSet(confirmed.targets))
            renderContent()
            toast("Module config not read yet, change undone")
            return
        }
        val snapshot = config.copy(targets = LinkedHashSet(config.targets))
        val rev = ++editRev
        Root.writer.execute {
            runCatching {
                if (!Root.writeConfig(snapshot)) {
                    val onDisk = Root.readConfig()
                    runOnUiThread {
                        if (rev == editRev) {
                            config = onDisk ?: confirmed.copy(targets = LinkedHashSet(confirmed.targets))
                            renderContent()
                        }
                        toast("Could not write the module config, change undone")
                    }
                    return@runCatching
                }
                runOnUiThread { confirmed = snapshot.copy(targets = LinkedHashSet(snapshot.targets)) }
                Root.syncPackages(snapshot)
                if (!snapshot.masksProps()) Root.restoreProps()
                Root.refreshDescription()
                ServiceClient.push(this, snapshot)
            }
        }
    }

    private fun writeDefaults() {
        val defaults = DuckConfig()
        queued {
            val ok = Root.writeConfig(defaults) && Root.syncPackages(defaults)
            if (ok) Root.refreshDescription()
            runOnUiThread {
                toast(if (ok) "Default settings written" else "Could not write the module config")
                reload()
            }
        }
    }

    private fun toast(text: String) {
        android.widget.Toast.makeText(this, text, android.widget.Toast.LENGTH_LONG).show()
    }

    // ------------------------------------------------------------------ render

    private fun render() {
        ui.setHeader(getString(R.string.app_name)) { render() }
        renderContent()
    }

    private fun renderContent() {
        ui.content.removeAllViews()
        when (tab) {
            DuckUi.TAB_BEHAVIOUR -> {
                if (configMissing) {
                    ui.content.addView(ui.noteRow("The module config is missing or unreadable, so these switches are locked."))
                    ui.content.addView(ui.linkRow("Write the default settings") { writeDefaults() })
                }
                ui.content.addView(ui.sectionLabel("Behaviour"))
                ui.content.addView(controlsCard())
                ui.content.addView(ui.sectionLabel("Coverage"))
                ui.content.addView(scopeCard())
            }
            DuckUi.TAB_DIAGNOSTICS -> {
                ui.content.addView(ui.sectionLabel("Diagnostics"))
                ui.content.addView(diagnosticsCard())
                ui.content.addView(ui.linkRow("Refresh") { reload() })
                ui.content.addView(ui.linkRow("Copy a report for a bug") { copyReport() })
                ui.content.addView(ui.sectionLabel("What this app sees vs the device"))
                ui.content.addView(readingsCard())
            }
            else -> {
                ui.content.addView(statusCard())
                if (needsReboot()) ui.content.addView(ui.linkRow("Reboot now") { confirmReboot() })
                versionDrift()?.let { ui.content.addView(ui.noteRow(it)) }
                if (xposedInstalled) ui.content.addView(ui.noteRow(
                    "The Xposed variant of DuckUSB is also installed. Use one variant only: " +
                        "uninstall the other, then reboot."
                ))
                ui.content.addView(ui.sectionLabel("Module"))
                ui.content.addView(infoCard())
                ui.content.addView(
                    ui.footer(
                        "Module id ${Config.MODULE_ID} · framework and notification changes " +
                            "apply on reboot"
                    )
                )
            }
        }
    }

    private fun statusCard(): View {
        val spoofing = serviceLive() && !config.paused && config.spoofSettings
        val healthy = rootAvailable && moduleInstalled && !hooksKilled && spoofing
        val health = when {
            config.paused -> Health.PAUSED
            healthy -> Health.GOOD
            else -> Health.BAD
        }
        val title = when {
            !rootAvailable -> "No root access"
            !moduleInstalled -> "Module not installed"
            moduleDisabled -> "Module is disabled"
            hooksKilled -> "Hooks disabled"
            config.paused -> "Paused"
            !config.hookSystemServer || !config.frameworkMode -> "Framework mode is off"
            !serviceLive() -> "Reboot needed"
            !config.spoofSettings -> "Settings spoof is off"
            else -> "Working"
        }
        val detail = when {
            !rootAvailable -> "Grant root in your root manager so the app can read and write the module configuration."
            !moduleInstalled -> "Flash the module zip, then reboot."
            moduleDisabled -> "Enable DuckUSB in your root manager, then reboot."
            hooksKilled -> "${killReason()}. Every app reads the truth. Turn the Kill switch off on the Behaviour tab, then reboot."
            config.paused -> "Everything reads the truth. Unpause any time, no reboot needed."
            !config.hookSystemServer || !config.frameworkMode -> "Nothing is spoofing. Turn framework mode on in the Behaviour tab, then reboot."
            !serviceLive() -> "Framework mode is on but its hook is not live in system_server. Nothing is spoofing until you reboot."
            !config.spoofSettings -> "The hook is live but the settings spoof is switched off."
            config.frameworkAllApps -> "Hook live in system_server, covering every app"
            config.targets.isEmpty() -> "Hook live, but no app is chosen yet. Pick some under Coverage on the Behaviour tab."
            else -> "Hook live in system_server, covering ${config.targets.size} app(s)"
        }
        return ui.heroCard(title, detail, health, "Pause", config.paused, configLoaded && moduleInstalled && !moduleDisabled) { checked ->
            config.paused = checked
            save()
            renderContent()
        }
    }

    private fun killReason(): String = disableReason?.replaceFirstChar { it.uppercase() } ?: "The Kill switch is on"

    private fun needsReboot(): Boolean = rootAvailable && moduleInstalled && !moduleDisabled && !hooksKilled &&
        config.frameworkMode && config.hookSystemServer && !serviceLive()

    private fun versionDrift(): String? {
        val module = moduleVersion?.removePrefix("v")?.trim() ?: return null
        val manager = appVersion().removePrefix("v").trim()
        if (manager == "?" || module == manager) return null
        return "The module is $module but this app is $manager. Install the matching zip and app from the same release."
    }

    private fun confirmReboot() {
        com.google.android.material.dialog.MaterialAlertDialogBuilder(this)
            .setTitle("Reboot now?")
            .setMessage("The phone restarts right away.")
            .setPositiveButton("Reboot") { _, _ -> queued { Root.reboot() } }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun copyReport() {
        toast("Collecting…")
        queued {
            val root = if (rootAvailable) Root.report() else "no root"
            val text = buildString {
                appendLine("DuckUSB Zygisk manager ${appVersion()}, module ${moduleVersion ?: "not installed"}")
                appendLine("Zygisk: $zygiskFlavor, injected here: $live")
                appendLine("Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}), ${Build.MANUFACTURER} ${Build.MODEL}, ${Build.DISPLAY}")
                appendLine("Service live: ${serviceLive()}, hooks: ${serviceState?.getInt(Bridge.STATE_HOOKS)}, apps spoofed: ${records.size}")
                appendLine("## readings (app sees / real)")
                for (key in Config.SPOOF_KEYS) appendLine("$key ${globalSetting(key)} / ${serviceSettings[key] ?: rootSettings[key]}")
                for (key in PROP_KEYS) appendLine("$key ${rootProps[key]} / ${realProps[key]}")
                appendLine(root)
            }
            runOnUiThread {
                val clip = getSystemService(android.content.ClipboardManager::class.java)
                clip?.setPrimaryClip(android.content.ClipData.newPlainText("DuckUSB report", text))
                toast("Report copied. It includes your settings, module list and DuckUSB log; read it before posting it anywhere.")
            }
        }
    }

    private fun infoCard(): View {
        val card = ui.outlinedCard()
        val col = ui.column(10, 10)
        col.addView(ui.infoRow("Module version", moduleVersion ?: "not installed"))
        col.addView(ui.infoRow("Manager version", appVersion()))
        col.addView(ui.infoRow("Hook engine", "LSPlant + Dobby"))
        col.addView(ui.infoRow("Zygisk", zygiskFlavor))
        col.addView(ui.infoRow("Injected here", if (live) "yes" else "no"))
        col.addView(ui.infoRow("Android", "${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})"))
        col.addView(ui.infoRow("Device", "${Build.MANUFACTURER} ${Build.MODEL}"))
        card.addView(col)
        return card
    }

    private fun diagnosticsCard(): View {
        val card = ui.outlinedCard()
        val col = ui.column()
        val state = serviceState
        if (state == null) {
            col.addView(
                ui.bodyText(
                    "The system_server service is not answering. Either framework mode is off, " +
                        "or the module has not been through a reboot yet."
                )
            )
            card.addView(col)
            return card
        }
        col.addView(ui.statRow("service version", state.getInt(Bridge.STATE_VERSION).toString()))
        col.addView(ui.statRow("provider hooks", state.getInt(Bridge.STATE_HOOKS).toString()))
        col.addView(
            ui.statRow("active since", "${state.getLong(Bridge.STATE_INSTALLED_AT) / 1000}s after system start")
        )
        col.addView(ui.statRow("apps spoofed", records.size.toString()))
        col.addView(
            ui.statRow("notifications swallowed", state.getInt(Bridge.STATE_NOTIF_BLOCKED).toString())
        )
        col.addView(ui.thinDivider())
        col.addView(ui.expander("Callers lied to since boot (${records.size})", recordsOpen) {
            recordsOpen = !recordsOpen
            renderContent()
        })
        if (recordsOpen) {
            if (records.isEmpty()) {
                col.addView(ui.noteRow("Nothing yet. An app has to read one of the keys first."))
            }
            for (record in records) {
                val uid = record.getInt(Bridge.REC_UID)
                val count = record.getInt(Bridge.REC_COUNT)
                val keys = record.getStringArrayList(Bridge.REC_KEYS).orEmpty()
                col.addView(ui.callerRow(labelForUid(uid), count, shortKeys(keys)))
            }
            if (records.isNotEmpty()) {
                col.addView(ui.linkRow("Clear") {
                    records = emptyList()
                    renderContent()
                    background {
                        ServiceClient.clearRecords(this@MainActivity)
                        runOnUiThread { reload() }
                    }
                })
            }
        }
        card.addView(col)
        return card
    }

    private fun readingsCard(): View {
        val card = ui.outlinedCard()
        val col = ui.column()
        for (key in Config.SPOOF_KEYS) {
            col.addView(ui.readingRow(key, globalSetting(key), serviceSettings[key] ?: rootSettings[key]))
        }
        col.addView(ui.thinDivider())
        for (key in PROP_KEYS) {
            col.addView(ui.readingRow(key, rootProps[key] ?: systemProperty(key), realProps[key]))
        }
        col.addView(
            ui.noteRow(
                "Settings: left is what this app reads, right is the real value from system_server. " +
                    "DuckUSB never spoofs itself, so a mismatch there means something else is spoofing this app. " +
                    "Properties: left is what every app reads, right is the real value. " +
                    "A mismatch there is the USB property mask at work. * means inferred from sys.usb.config."
            )
        )
        card.addView(col)
        return card
    }

    private fun controlsCard(): View {
        val card = ui.outlinedCard()
        val col = ui.column(6, 6)
        col.addView(ui.toggleRow(
            DuckUi.Icons.framework, "Framework mode",
            "The lie is told in system_server. Nothing is injected into the apps being fooled, unless Mask the USB function list is on. Needs a reboot.",
            config.frameworkMode,
            configLoaded,
        ) {
            config.frameworkMode = it
            config.hookSystemServer = it || config.hideNotif
            save()
            renderContent()
        })
        col.addView(ui.thinDivider())
        col.addView(ui.toggleRow(
            DuckUi.Icons.allApps, "Cover every app",
            "No scope list at all. Shell, system uids and the file-transfer apps still read the truth.",
            config.frameworkAllApps,
            configLoaded,
        ) {
            config.frameworkAllApps = it
            save()
            renderContent()
        })
        col.addView(ui.thinDivider())
        col.addView(ui.toggleRow(
            DuckUi.Icons.usb, "Spoof USB debugging",
            "adb_enabled · adb_wifi_enabled · Developer Options → 0",
            config.spoofSettings,
            configLoaded,
        ) {
            config.spoofSettings = it
            save()
            renderContent()
        })
        col.addView(ui.thinDivider())
        col.addView(ui.toggleRow(
            DuckUi.Icons.query, "Cover the query path",
            "Also rewrites cursor reads of the settings tables, so a direct query agrees with the getter.",
            config.coverQueryPath,
            configLoaded,
        ) {
            config.coverQueryPath = it
            save()
        })
        col.addView(ui.thinDivider())
        col.addView(ui.toggleRow(
            DuckUi.Icons.notification, "Hide the notification",
            "Swallows the persistent USB debugging notification. Needs a reboot.",
            config.hideNotif,
            configLoaded,
        ) {
            config.hideNotif = it
            config.hookSystemServer = it || config.frameworkMode
            save()
            renderContent()
        })
        col.addView(ui.thinDivider())
        col.addView(ui.toggleRow(
            DuckUi.Icons.tag, "Mask the USB config property",
            "persist.sys.usb.config and sys.usb.state drop adb from their function list, in the property area itself so every read route agrees. sys.usb.config is left alone, so adbd keeps running. init.svc.adbd reads stopped only while adbd's debugger socket is held too (see Hide the adbd sockets); otherwise it stays running, because a stopped adbd that still answers is a contradiction detectors flag. The USB state broadcast drops adb for covered apps too. Follows Pause and the USB debugging spoof; turning it off puts the real values back. Only masks once some app is covered.",
            config.spoofProps,
            configLoaded,
        ) {
            config.spoofProps = it
            save()
            renderContent()
        })
        col.addView(ui.thinDivider())
        col.addView(ui.toggleRow(
            DuckUi.Icons.allApps, "Mask the USB function list",
            "sys.usb.config reads mtp inside scoped apps only, via a libc read hook. It is the one USB property that cannot be masked globally, because init reconfigures the gadget from it. The others are already masked for every app by the USB config property switch. COST: this injects the scoped apps and leaves an inline patch in their libc, which memory scanners can see. Leave it off unless something reads sys.usb.config directly." +
                if (config.frameworkAllApps) " Not available with Cover every app: it needs a list of apps to inject." else "",
            config.spoofUsbState && !config.frameworkAllApps,
            configLoaded && !config.frameworkAllApps,
        ) {
            config.spoofUsbState = it
            save()
            renderContent()
        })
        col.addView(ui.thinDivider())
        col.addView(ui.toggleRow(
            DuckUi.Icons.usb, "Hide the adbd sockets",
            "Removes the /dev/socket/adbd node once system_server has connected to it, and holds adbd's @jdwp-control name, so connect probes agree with init.svc.adbd reading stopped. Takes effect within seconds: adbd restarts once, so adb reconnects. Only needed where the kernel does not hide them already. Nothing is injected. COST: debugger attach and adb jdwp stop working while it is on. Needs the USB config property mask.",
            config.hideAdbSockets,
            configLoaded,
        ) {
            config.hideAdbSockets = it
            save()
            renderContent()
        })
        col.addView(ui.thinDivider())
        col.addView(ui.toggleRow(
            DuckUi.Icons.log, "Verbose log",
            "One logcat line per spoofed read. Off unless you are investigating.",
            config.verboseLog,
            configLoaded,
        ) {
            config.verboseLog = it
            save()
        })
        col.addView(ui.thinDivider())
        col.addView(ui.toggleRow(
            DuckUi.Icons.power, "Kill switch",
            if (hooksKilled) "${killReason()}. Turn it off, then reboot, to load the hooks again."
            else "Disables every hook on the next boot without uninstalling.",
            hooksKilled,
            rootAvailable && moduleInstalled,
        ) {
            hooksKilled = it
            renderContent()
            queued {
                val ok = Root.setHooksKilled(it)
                if (ok && it) Root.restoreProps()
                Root.refreshDescription()
                runOnUiThread {
                    if (!ok) {
                        hooksKilled = !it
                        toast("Could not change the Kill switch")
                    } else if (!it) disableReason = null
                    renderContent()
                }
            }
        })
        card.addView(col)
        return card
    }

    private fun scopeCard(): View {
        val card = ui.outlinedCard()
        val col = ui.column(16, 16)
        col.addView(ui.bodyText(when {
            config.frameworkAllApps -> "Every app on the device reads USB debugging as off. No list to maintain."
            config.targets.isEmpty() -> "No app is covered yet. Pick the detectors you want to fool, or turn on \"Cover every app\"."
            else -> "${config.targets.size} app(s) covered. The rest of the device reads the truth."
        }))
        if (!config.frameworkAllApps) {
            col.addView(ui.linkRow("Choose apps") {
                // The list may change there: nothing is saved from here until it is read again.
                configLoaded = false
                editRev++
                startActivity(Intent(this@MainActivity, ScopeActivity::class.java))
            })
        }
        card.addView(col)
        return card
    }

    // ------------------------------------------------------------------ plumbing

    private fun shortKeys(keys: List<String>): String = keys.joinToString(", ") {
        when (it) {
            "development_settings_enabled" -> "dev"
            "adb_wifi_enabled" -> "adb_wifi"
            "adb_enabled" -> "adb"
            "adb_allowed_connection_time" -> "adb_timeout"
            "verifier_verify_adb_installs" -> "adb_verify"
            "stay_on_while_plugged_in" -> "stay_awake"
            else -> it
        }
    }

    private fun labelForUid(uid: Int): String {
        val packages = runCatching { packageManager.getPackagesForUid(uid) }.getOrNull()
        val pkg = packages?.firstOrNull() ?: return "uid $uid"
        return runCatching {
            packageManager.getApplicationLabel(packageManager.getApplicationInfo(pkg, 0)).toString()
        }.getOrDefault(pkg)
    }

    private fun globalSetting(key: String): String = try {
        Settings.Global.getString(contentResolver, key) ?: "—"
    } catch (_: Throwable) {
        "—"
    }

    private fun systemProperty(key: String): String = try {
        val clazz = Class.forName("android.os.SystemProperties")
        val get = clazz.getMethod("get", String::class.java)
        (get.invoke(null, key) as? String).orEmpty().ifEmpty { "—" }
    } catch (_: Throwable) {
        "—"
    }

    private fun appVersion(): String = try {
        packageManager.getPackageInfo(packageName, 0).versionName ?: "?"
    } catch (_: Throwable) {
        "?"
    }
}
