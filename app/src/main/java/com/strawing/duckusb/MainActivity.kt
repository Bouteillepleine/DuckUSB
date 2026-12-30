package com.strawing.duckusb

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.widget.LinearLayout
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.color.DynamicColors
import com.strawing.duckusb.service.DuckServiceClient
import com.strawing.duckusb.ui.DuckUi
import com.strawing.duckusb.ui.Health
import com.strawing.duckusb.ui.Theming
import io.github.libxposed.service.XposedService

class MainActivity : AppCompatActivity() {

    private companion object {
        const val PREF_RECORDS_EXPANDED = "svc_records_expanded"
        const val STATE_TAB = "tab"
        val PROP_KEYS =
            listOf("persist.sys.usb.config", "sys.usb.state", "sys.usb.config", "init.svc.adbd")
        val SETTING_KEYS = com.strawing.duckusb.common.Config.SPOOF_KEYS.toList()
    }

    private lateinit var prefs: SharedPreferences
    private lateinit var ui: DuckUi

    private var tab = DuckUi.TAB_STATUS
    private var usingRemotePrefs = false
    private var recordsOpen = false

    private var svcState: Bundle? = null
    private var svcRecords: List<Bundle> = emptyList()
    private var rootSettings: Map<String, String> = emptyMap()
    private var serviceSettings: Map<String, String> = emptyMap()
    private var rootProps: Map<String, String> = emptyMap()
    private var realProps: Map<String, String> = emptyMap()
    private var zygiskInstalled = false
    private var updateUrl: String? = null
    private var rootAvailable = false
    private var propMaskInstalled = false
    private var hookWithoutBridge = false
    private var updateLabel: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        DynamicColors.applyToActivityIfAvailable(this)
        super.onCreate(savedInstanceState)
        Theming.restore(this)

        prefs = resolvePrefs()
        savedInstanceState?.getInt(STATE_TAB, 0)?.takeIf { it != 0 }?.let { tab = it }
        recordsOpen = prefs.getBoolean(PREF_RECORDS_EXPANDED, false)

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

    private val serviceListener: (XposedService?) -> Unit = { svc ->
        runOnUiThread {
            if ((svc != null) != usingRemotePrefs && !isFinishing) recreate()
        }
    }

    override fun onStart() {
        super.onStart()
        DuckApp.addListener(serviceListener)
    }

    override fun onStop() {
        DuckApp.removeListener(serviceListener)
        super.onStop()
    }

    // ------------------------------------------------------------------ data

    private fun reload() {
        render()
        background {
            val state = DuckServiceClient.get(this)?.let { runCatching { it.state }.getOrNull() }
            val records = DuckServiceClient.get(this)
                ?.let { runCatching { it.records }.getOrNull() }
                .orEmpty()
                .sortedByDescending { it.getInt("count") }
            val truth = DuckServiceClient.get(this)?.let {
                runCatching { it.getTrueSettings(SETTING_KEYS.toTypedArray()) }.getOrNull()
            }
            if (usingRemotePrefs && state != null && (state.getBoolean("paused") != flag(Config.KEY_PAUSED, false) ||
                    state.getBoolean("spoofSettings") != flag(Config.KEY_SPOOF, true))
            ) pushConfig()
            var noBridge = false
            if (usingRemotePrefs) {
                RootTools.queue.submit {
                    val live = state != null || RootTools.hookLive()
                    noBridge = state == null && live
                    if (!live) RootTools.stopMask() else RootTools.setPropPaused(propsPaused())
                }.get()
            }
            val snapshot = RootTools.snapshot(SETTING_KEYS, PROP_KEYS)
            if (usingRemotePrefs && snapshot.rootAvailable) {
                val wanted = flag(Config.KEY_MASK_USB_PROP, false)
                if (wanted != snapshot.propMaskInstalled) {
                    RootTools.queue.submit {
                        RootTools.setPropMask(wanted)
                        if (wanted) RootTools.setPropPaused(propsPaused()) else RootTools.restoreProp()
                    }.get()
                }
            }
            runOnUiThread {
                serviceSettings = truth?.let { bundle ->
                    SETTING_KEYS.mapNotNull { key ->
                        bundle.getString(key)?.takeIf { it.isNotEmpty() }?.let { key to it }
                    }.toMap()
                } ?: emptyMap()
                svcState = state
                svcRecords = records
                rootAvailable = snapshot.rootAvailable
                rootSettings = snapshot.settings
                rootProps = snapshot.props
                realProps = snapshot.realProps
                zygiskInstalled = snapshot.zygiskInstalled
                propMaskInstalled = snapshot.propMaskInstalled
                hookWithoutBridge = noBridge
                render()
            }
        }
    }

    private fun background(work: () -> Unit) {
        Thread { runCatching(work) }.apply { isDaemon = true }.start()
    }

    private fun serialized(work: () -> Unit) {
        RootTools.queue.execute { runCatching(work) }
    }

    private fun frameworkLive(): Boolean = svcState != null

    private fun flag(key: String, default: Boolean): Boolean = prefs.getBoolean(key, default)

    private fun setFlag(key: String, value: Boolean) {
        prefs.edit()?.putBoolean(key, value)?.apply()
        background { pushConfig() }
    }

    /** One at a time, each with the values of now, so an older push can't land last. */
    private fun pushConfig() = synchronized(DuckServiceClient) {
        DuckServiceClient.pushConfig(
            this,
            flag(Config.KEY_PAUSED, false),
            flag(Config.KEY_SPOOF, true),
            flag(Config.KEY_HIDE_NOTIF, true),
        )
    }

    // ------------------------------------------------------------------ render

    private fun render() {
        ui.setHeader(getString(R.string.app_name)) { recreate() }
        renderContent()
    }

    private fun renderContent() {
        ui.content.removeAllViews()
        when (tab) {
            DuckUi.TAB_BEHAVIOUR -> {
                ui.content.addView(ui.sectionLabel("Behaviour"))
                ui.content.addView(controlsCard())
                ui.content.addView(ui.sectionLabel("Coverage"))
                ui.content.addView(coverageCard())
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
                if (needsReboot() && rootAvailable) ui.content.addView(ui.linkRow("Reboot now") { confirmReboot() })
                if (zygiskInstalled) ui.content.addView(ui.noteRow(
                    "The Zygisk variant of DuckUSB is also installed and enabled. Use one variant only: " +
                        "disable or remove the other, then reboot."
                ))
                ui.content.addView(ui.sectionLabel("Module"))
                ui.content.addView(infoCard())
                ui.content.addView(ui.footer("Xposed module · changes to the notification hook apply on reboot"))
            }
        }
    }

    private fun propsPaused(): Boolean =
        flag(Config.KEY_PAUSED, false) || !flag(Config.KEY_SPOOF, true)

    private fun syncPropPause() {
        if (!flag(Config.KEY_MASK_USB_PROP, false)) return
        serialized {
            if (!RootTools.setPropPaused(propsPaused())) runOnUiThread {
                Toast.makeText(this, "Root didn't answer, so the USB props weren't changed.", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun statusCard(): View {
        val paused = flag(Config.KEY_PAUSED, false)
        val spoofing = frameworkLive() && !paused && flag(Config.KEY_SPOOF, true)
        val health = when {
            paused -> Health.PAUSED
            spoofing -> Health.GOOD
            else -> Health.BAD
        }
        val title = when {
            DuckApp.service == null -> "LSPosed doesn't see DuckUSB"
            systemScoped() == false -> "Not scoped to System Framework"
            hookWithoutBridge -> "This build isn't recognised"
            !frameworkLive() -> "Waiting for a reboot"
            paused -> "Paused"
            !flag(Config.KEY_SPOOF, true) -> "Settings spoof is off"
            else -> "Working"
        }
        val detail = when {
            DuckApp.service == null -> "Enable DuckUSB in LSPosed or Vector, then reboot."
            systemScoped() == false -> "In LSPosed, tick System Framework (package: system) in DuckUSB's scope, then reboot."
            hookWithoutBridge -> "The hook is live, but it only talks to the release build. Install DuckUSB from the release page or LSPosed's repository."
            !frameworkLive() -> "DuckUSB is enabled and scoped. Reboot to load the hook."
            paused -> "Everything reads the truth. Unpause any time, no reboot needed."
            !flag(Config.KEY_SPOOF, true) -> "The hook is live but the settings spoof is switched off."
            else -> "Every app reads USB debugging as off."
        }
        return ui.heroCard(title, detail, health, "Pause", paused, true) { checked ->
            setFlag(Config.KEY_PAUSED, checked)
            syncPropPause()
            renderContent()
        }
    }

    private fun needsReboot(): Boolean = DuckApp.service != null && systemScoped() != false && !frameworkLive()

    private fun confirmReboot() {
        com.google.android.material.dialog.MaterialAlertDialogBuilder(this)
            .setTitle("Reboot now?")
            .setMessage("The phone restarts right away.")
            .setPositiveButton("Reboot") { _, _ -> serialized { RootTools.reboot() } }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun copyReport() {
        Toast.makeText(this, "Collecting…", Toast.LENGTH_SHORT).show()
        background {
            val root = if (rootAvailable) RootTools.queue.submit<String> { RootTools.report() }.get() else "no root"
            val text = buildString {
                appendLine("DuckUSB Xposed ${appVersion()} (${appVersionCode()})")
                appendLine("Framework: ${frameworkName() ?: "none"} API ${frameworkApi() ?: "?"}")
                appendLine("Scope: ${moduleScope?.joinToString() ?: "unknown"}")
                appendLine("Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}), ${Build.MANUFACTURER} ${Build.MODEL}, ${Build.DISPLAY}")
                appendLine("Hook live: ${frameworkLive()}, hooks: ${svcState?.getInt("hookCount")}, apps spoofed: ${svcRecords.size}")
                appendLine(
                    "Prefs: paused=${flag(Config.KEY_PAUSED, false)} spoof=${flag(Config.KEY_SPOOF, true)} " +
                        "hideNotif=${flag(Config.KEY_HIDE_NOTIF, true)} coverQuery=${flag(Config.KEY_COVER_QUERY, true)} " +
                        "verbose=${flag(Config.KEY_VERBOSE_LOG, false)} propMask=$propMaskInstalled"
                )
                appendLine("## readings (app sees / real)")
                for (key in SETTING_KEYS) appendLine("$key ${globalSetting(key)} / ${serviceSettings[key] ?: rootSettings[key]}")
                for (key in PROP_KEYS) appendLine("$key ${systemProperty(key)} / ${realProps[key]}")
                appendLine(root)
            }
            runOnUiThread {
                val clip = getSystemService(android.content.ClipboardManager::class.java)
                clip?.setPrimaryClip(android.content.ClipData.newPlainText("DuckUSB report", text))
                Toast.makeText(this, "Report copied. It includes your settings, module list and DuckUSB log; read it before posting it anywhere.", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun infoCard(): View {
        val card = ui.outlinedCard()
        val col = ui.column(10, 10)
        col.addView(ui.infoRow("Module version", appVersion()))
        col.addView(ui.infoRow("Hook engine", frameworkName() ?: "Xposed"))
        col.addView(ui.infoRow("System Framework scoped", when (systemScoped()) {
            true -> "yes"
            false -> "no"
            null -> "unknown"
        }))
        col.addView(ui.infoRow("Hook live", if (frameworkLive()) "yes" else "no"))
        col.addView(ui.infoRow("Root", if (rootAvailable) "available" else "no"))
        col.addView(ui.infoRow("Android", "${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})"))
        col.addView(ui.infoRow("Device", "${Build.MANUFACTURER} ${Build.MODEL}"))
        card.addView(col)
        return card
    }

    private fun controlsCard(): View {
        val card = ui.outlinedCard()
        val col = ui.column(6, 6)
        col.addView(ui.toggleRow(
            DuckUi.Icons.usb, "Spoof USB debugging",
            "adb_enabled · adb_wifi_enabled · Developer Options → 0",
            flag(Config.KEY_SPOOF, true),
        ) { setFlag(Config.KEY_SPOOF, it); syncPropPause(); renderContent() })
        col.addView(ui.thinDivider())
        col.addView(ui.toggleRow(
            DuckUi.Icons.query, "Cover the query path",
            "Also rewrites cursor reads of the settings tables, so a direct query agrees with the getter.",
            flag(Config.KEY_COVER_QUERY, true),
        ) { setFlag(Config.KEY_COVER_QUERY, it) })
        col.addView(ui.thinDivider())
        col.addView(ui.toggleRow(
            DuckUi.Icons.notification, "Hide the notification",
            "Swallows the persistent USB debugging notification. Needs a reboot.",
            flag(Config.KEY_HIDE_NOTIF, true),
        ) { setFlag(Config.KEY_HIDE_NOTIF, it) })
        col.addView(ui.thinDivider())
        col.addView(ui.toggleRow(
            DuckUi.Icons.tag, "Mask the USB config property",
            "persist.sys.usb.config and sys.usb.state drop adb from their function list, in the property area itself so every read route agrees. init.svc.adbd stays running, because adbd's debugger socket still answers and a stopped adbd that answers is a contradiction detectors flag. Follows Pause and the USB debugging spoof; turning it off puts the real values back. Needs root." +
                if (rootAvailable) "" else " Root isn't answering, so the props can't be checked right now.",
            flag(Config.KEY_MASK_USB_PROP, false),
        ) { wanted ->
            propMaskInstalled = wanted
            setFlag(Config.KEY_MASK_USB_PROP, wanted)
            renderContent()
            serialized {
                val ok = if (wanted) {
                    RootTools.setPropMask(true) && RootTools.setPropPaused(propsPaused())
                } else {
                    val removed = RootTools.setPropMask(false)
                    if (removed && !RootTools.restoreProp()) runOnUiThread {
                        Toast.makeText(this, "The mask is off, but the real values didn't come back. A reboot restores them.", Toast.LENGTH_LONG).show()
                    }
                    removed
                }
                runOnUiThread {
                    if (!ok) {
                        setFlag(Config.KEY_MASK_USB_PROP, !wanted)
                        propMaskInstalled = !wanted
                        Toast.makeText(
                            this@MainActivity,
                            "Needs root — grant DuckUSB superuser access, then try again.",
                            Toast.LENGTH_LONG,
                        ).show()
                    }
                    reload()
                }
            }
        })
        col.addView(ui.thinDivider())
        col.addView(ui.toggleRow(
            DuckUi.Icons.log, "Verbose log",
            "One logcat line per spoofed read. Off unless you are investigating.",
            flag(Config.KEY_VERBOSE_LOG, false),
        ) { setFlag(Config.KEY_VERBOSE_LOG, it) })
        col.addView(ui.thinDivider())
        col.addView(updateRow())
        card.addView(col)
        return card
    }

    private fun updateRow(): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, ui.dp(12), 0, ui.dp(6))
        }
        row.addView(ui.bodyText(updateLabel ?: "Check GitHub for a newer release."))
        updateUrl?.let { url ->
            row.addView(ui.linkRow("Download") {
                runCatching { startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(url))) }
            })
        }
        row.addView(ui.linkRow("Check for updates") {
            updateLabel = "Checking…"
            renderContent()
            background {
                val result = Updater.check(appVersionCode(), frameworkApi())
                val url = (result as? Updater.Result.Available)?.downloadUrl?.takeIf { it.startsWith("https://") }
                val text = when (result) {
                    is Updater.Result.Available -> "Version ${result.versionName} is available."
                    is Updater.Result.Blocked ->
                        "Version ${result.versionName} needs Xposed API ${result.needsApi}; this framework offers ${result.hasApi}."
                    Updater.Result.UpToDate -> "Up to date."
                    is Updater.Result.Failed -> "Check failed: ${result.reason}"
                }
                runOnUiThread { updateLabel = text; updateUrl = url; renderContent() }
            }
        })
        return row
    }

    private fun coverageCard(): View {
        val card = ui.outlinedCard()
        val col = ui.column(16, 16)
        col.addView(ui.bodyText(
            "Every app on the device reads USB debugging as off. The lie is told once in " +
                "system_server, so nothing is injected into the apps being fooled and there is " +
                "no scope list to maintain."
        ))
        if (systemScoped() == false) {
            col.addView(ui.noteRow(
                "DuckUSB is not scoped to System Framework, so the hook cannot install. " +
                    "Tick it in LSPosed and reboot."
            ))
        }
        card.addView(col)
        return card
    }

    private fun diagnosticsCard(): View {
        val card = ui.outlinedCard()
        val col = ui.column()
        val state = svcState
        if (state == null) {
            col.addView(ui.bodyText(
                "The system_server service is not answering. Either the module is not enabled, " +
                    "System Framework is not in its scope, or it has not been through a reboot yet."
            ))
            card.addView(col)
            return card
        }
        col.addView(ui.statRow("service version", state.getInt("version").toString()))
        col.addView(ui.statRow("provider hooks", state.getInt("hookCount").toString()))
        col.addView(ui.statRow("active since", "${state.getLong("installedAtRealtimeMs") / 1000}s after boot"))
        col.addView(ui.statRow("apps spoofed", svcRecords.size.toString()))
        col.addView(ui.thinDivider())
        col.addView(ui.expander("Callers lied to since boot (${svcRecords.size})", recordsOpen) {
            recordsOpen = !recordsOpen
            prefs.edit()?.putBoolean(PREF_RECORDS_EXPANDED, recordsOpen)?.apply()
            renderContent()
        })
        if (recordsOpen) {
            if (svcRecords.isEmpty()) {
                col.addView(ui.noteRow("Nothing yet. An app has to read one of the keys first."))
            } else {
                col.addView(ui.linkRow("Clear") {
                    background {
                        DuckServiceClient.get(this)?.let { runCatching { it.clearRecords() } }
                        runOnUiThread { reload() }
                    }
                })
            }
            for (record in svcRecords) {
                col.addView(ui.callerRow(
                    record.getString("label") ?: "uid ${record.getInt("uid")}",
                    record.getInt("count"),
                    shortKeys(record.getString("keys").orEmpty()),
                ))
            }
        }
        card.addView(col)
        return card
    }

    private fun readingsCard(): View {
        val card = ui.outlinedCard()
        val col = ui.column()
        for (key in SETTING_KEYS) {
            col.addView(ui.readingRow(key, globalSetting(key), serviceSettings[key] ?: rootSettings[key]))
        }
        col.addView(ui.thinDivider())
        for (key in PROP_KEYS) {
            col.addView(ui.readingRow(key, rootProps[key] ?: systemProperty(key), realProps[key]))
        }
        col.addView(ui.noteRow(
            "Settings: left is what this app reads, right is the real value from system_server. " +
                "DuckUSB never spoofs itself, so a mismatch there means something else is spoofing this app. " +
                "Properties: left is what every app reads, right is the real value (needs root). " +
                "A mismatch there is the USB property mask at work. * means inferred from sys.usb.config."
        ))
        card.addView(col)
        return card
    }

    private fun shortKeys(keys: String): String = keys
        .split(", ")
        .joinToString(", ") {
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

    // ------------------------------------------------------------------ plumbing

    private fun resolvePrefs(): SharedPreferences {
        DuckApp.service?.let { svc ->
            runCatching { svc.getRemotePreferences(Config.PREFS_NAME) }.getOrNull()?.let { remote ->
                usingRemotePrefs = true
                importLegacyPrefs(remote)
                return remote
            }
        }
        usingRemotePrefs = false
        return getSharedPreferences(Config.PREFS_NAME, Context.MODE_PRIVATE)
    }

    private fun importLegacyPrefs(remote: SharedPreferences) {
        if (remote.getBoolean(Config.KEY_PREFS_IMPORTED, false)) return
        @Suppress("DEPRECATION")
        val legacy = runCatching {
            getSharedPreferences(Config.PREFS_NAME, Context.MODE_WORLD_READABLE)
        }.getOrElse {
            runCatching { getSharedPreferences(Config.PREFS_NAME, Context.MODE_PRIVATE) }.getOrNull()
        }
        val edit = remote.edit() ?: return
        legacy?.let {
            for (key in Config.BOOLEAN_KEYS) {
                if (it.contains(key)) edit.putBoolean(key, it.getBoolean(key, false))
            }
        }
        edit.putBoolean(Config.KEY_PREFS_IMPORTED, true).apply()
    }

    private val moduleScope: List<String>? by lazy {
        runCatching { DuckApp.service?.scope }.getOrNull()
    }

    private fun systemScoped(): Boolean? =
        moduleScope?.any { it == "system" }

    private fun frameworkName(): String? = runCatching {
        DuckApp.service?.let { "${it.frameworkName} ${it.frameworkVersion}" }
    }.getOrNull()

    private fun frameworkApi(): Int? = runCatching { DuckApp.service?.apiVersion }.getOrNull()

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

    private fun appVersionCode(): Long = try {
        androidx.core.content.pm.PackageInfoCompat.getLongVersionCode(packageManager.getPackageInfo(packageName, 0))
    } catch (_: Throwable) {
        0L
    }
}
