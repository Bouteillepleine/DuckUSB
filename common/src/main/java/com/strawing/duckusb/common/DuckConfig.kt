package com.strawing.duckusb.common

import org.json.JSONArray
import org.json.JSONObject

data class DuckConfig(
    var paused: Boolean = false,
    var spoofSettings: Boolean = true,
    var spoofProps: Boolean = true,
    var spoofUsbState: Boolean = false,
    var hideAdbSockets: Boolean = false,
    var hideNotif: Boolean = true,
    var coverQueryPath: Boolean = true,
    var verboseLog: Boolean = false,
    var hookSystemServer: Boolean = true,
    var frameworkMode: Boolean = true,
    var frameworkAllApps: Boolean = false,
    var targets: MutableSet<String> = LinkedHashSet(),
    private val raw: String? = null,
) {

    fun masksProps(): Boolean =
        !paused && spoofProps && hookSystemServer && frameworkMode && spoofSettings &&
            (frameworkAllApps || targets.isNotEmpty())

    fun isTarget(pkg: String?): Boolean {
        if (pkg == null) return false
        if (pkg in Config.SPARE_PACKAGES) return false
        return pkg in targets
    }

    fun toJson(): String {
        val o = runCatching { raw?.let { JSONObject(it) } }.getOrNull() ?: JSONObject()
        o.put(KEY_VERSION, VERSION)
        o.put(KEY_PAUSED, paused)
        o.put(KEY_SPOOF_SETTINGS, spoofSettings)
        o.put(KEY_SPOOF_PROPS, spoofProps)
        o.put(KEY_SPOOF_USB_STATE, spoofUsbState)
        o.put(KEY_HIDE_ADB_SOCKETS, hideAdbSockets)
        o.put(KEY_HIDE_NOTIF, hideNotif)
        o.put(KEY_COVER_QUERY, coverQueryPath)
        o.put(KEY_VERBOSE, verboseLog)
        o.put(KEY_HOOK_SYSTEM_SERVER, hookSystemServer)
        o.put(KEY_FRAMEWORK_MODE, frameworkMode)
        o.put(KEY_FRAMEWORK_ALL_APPS, frameworkAllApps)
        o.put(KEY_TARGETS, JSONArray(targets.toList()))
        return o.toString(2)
    }

    companion object {
        const val VERSION = 1

        private const val KEY_VERSION = "version"
        private const val KEY_PAUSED = "paused"
        private const val KEY_SPOOF_SETTINGS = "spoofSettings"
        private const val KEY_SPOOF_PROPS = "spoofProps"
        private const val KEY_SPOOF_USB_STATE = "spoofUsbState"
        private const val KEY_HIDE_ADB_SOCKETS = "hideAdbSockets"
        private const val KEY_HIDE_NOTIF = "hideNotif"
        private const val KEY_COVER_QUERY = "coverQueryPath"
        private const val KEY_VERBOSE = "verboseLog"
        private const val KEY_HOOK_SYSTEM_SERVER = "hookSystemServer"
        private const val KEY_FRAMEWORK_MODE = "frameworkMode"
        private const val KEY_FRAMEWORK_ALL_APPS = "frameworkAllApps"
        private const val KEY_TARGETS = "targets"

        fun parse(text: String?): DuckConfig = parseOrNull(text) ?: DuckConfig()

        /** Null when there is nothing to read or it is not valid, so nobody saves defaults over it. */
        fun parseOrNull(text: String?): DuckConfig? {
            if (text.isNullOrBlank()) return null
            return try {
                val o = JSONObject(text)
                val targets = LinkedHashSet<String>()
                o.optJSONArray(KEY_TARGETS)?.let { arr ->
                    for (i in 0 until arr.length()) {
                        arr.optString(i)?.takeIf { it.isNotEmpty() }?.let(targets::add)
                    }
                }
                DuckConfig(
                    paused = o.optBoolean(KEY_PAUSED, false),
                    spoofSettings = o.optBoolean(KEY_SPOOF_SETTINGS, true),
                    spoofProps = o.optBoolean(KEY_SPOOF_PROPS, true),
                    spoofUsbState = o.optBoolean(KEY_SPOOF_USB_STATE, false),
                    hideAdbSockets = o.optBoolean(KEY_HIDE_ADB_SOCKETS, false),
                    hideNotif = o.optBoolean(KEY_HIDE_NOTIF, true),
                    coverQueryPath = o.optBoolean(KEY_COVER_QUERY, true),
                    verboseLog = o.optBoolean(KEY_VERBOSE, false),
                    hookSystemServer = o.optBoolean(KEY_HOOK_SYSTEM_SERVER, true),
                    frameworkMode = o.optBoolean(KEY_FRAMEWORK_MODE, true),
                    frameworkAllApps = o.optBoolean(KEY_FRAMEWORK_ALL_APPS, false),
                    targets = targets,
                    raw = text,
                )
            } catch (_: Throwable) {
                null
            }
        }
    }
}
