package com.strawing.duckusb

/** Shared constants for the hook and the UI. Both live toggles default ON. */
object Config {
    const val PKG = "com.strawing.duckusb"
    const val PREFS_NAME = "duck_usb_prefs"

    /**
     * Master pause. ANDed over every other gate: while true, no hook body does anything.
     * It does NOT uninstall hooks or unload the native library — those are decided at process
     * load — so it is a pause, not a module off-switch. LSPosed's own switch is the real one.
     * Pushed live over the binder, so pausing takes effect on system_server immediately.
     */
    const val KEY_PAUSED = "paused"

    /** Spoof adb_enabled / adb_wifi_enabled / development_settings_enabled to scoped apps. */
    const val KEY_SPOOF = "spoof_enabled"

    /**
     * Verbose diagnostics: one LSPosed log line per injection (package / process / uid / which
     * guards matched). Invaluable when a hook silently fails to install — that logging is what
     * proved the property spoof was reaching system_server — but it is ~11 lines per boot, so
     * it stays OFF unless you are investigating.
     */
    const val KEY_VERBOSE_LOG = "verbose_log"

    /** Also rewrite cursor reads of the settings tables, so a direct query agrees. */
    const val KEY_COVER_QUERY = "cover_query_path"

    /** Mask persist.sys.usb.config to "mtp" in the property area. Needs root. */
    const val KEY_MASK_USB_PROP = "mask_usb_prop"

    /** Hide the persistent "USB debugging enabled" notification. */
    const val KEY_HIDE_NOTIF = "hide_notif_enabled"

    /**
     * Set once the 1.3.x settings have been copied into the framework's remote preferences.
     * Kept so the import runs exactly once and never overwrites later edits.
     */
    const val KEY_PREFS_IMPORTED = "prefs_imported_v2"

    /** Every boolean setting worth carrying across the move to remote preferences. */
    val BOOLEAN_KEYS: List<String> = listOf(
        KEY_PAUSED, KEY_SPOOF, KEY_VERBOSE_LOG, KEY_HIDE_NOTIF, KEY_COVER_QUERY, KEY_MASK_USB_PROP
    )

    /**
     * OS plumbing that must never be lied to, by either the settings spoof or the property
     * spoof. com.android.mtp is uid 10091 on OP15 — an app uid, so the "uid < 10000" sparing
     * does not reach it. Telling the MTP service sys.usb.state=mtp / init.svc.adbd=stopped is
     * how USB ends up stuck on charge-only. com.oplus.ota is here for a different reason: its
     * EntryActivity.onCreateOptionsMenu removes the "Local install" overflow entry outright
     * when development_settings_enabled reads 0, so spoofing it hides a feature the user needs.
     */
    val SPARE_PACKAGES: Set<String> = setOf(
        "com.strawing.duckusb.zygisk",
        "com.android.mtp",
        "com.android.externalstorage",
        "com.android.storagemanager",
        "com.android.sharedstoragebackup",
        "com.oneplus.filemanager",
        "com.oplus.filemanager",
        "com.oplus.ota",
    )
}
