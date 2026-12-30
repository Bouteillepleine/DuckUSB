package com.strawing.duckusb

import android.app.Notification
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.res.Resources
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import com.strawing.duckusb.common.CallerCheck
import com.strawing.duckusb.common.Config as CommonConfig
import com.strawing.duckusb.common.CursorSpoof
import com.strawing.duckusb.common.SettingsGeneration
import com.strawing.duckusb.common.SpoofRegistry
import com.strawing.duckusb.common.UsbStateMask
import com.strawing.duckusb.service.Bridge
import com.strawing.duckusb.service.DuckService
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface.ModuleLoadedParam
import io.github.libxposed.api.XposedModuleInterface.PackageReadyParam
import io.github.libxposed.api.XposedModuleInterface.SystemServerStartingParam

class DuckUSBModule : XposedModule() {

    companion object {
        private const val TAG = "DuckUSB"

        /**
         * Setting keys we rewrite, each mapped to the value a stock device reports. Shared with
         * the Zygisk variant and with CursorSpoof, which this class also calls — keeping one
         * source of truth is what stops the call path and the cursor path spoofing different
         * key sets.
         */
        private val SPOOF_VALUES = CommonConfig.SPOOF_VALUES

        private val SPOOF_KEYS: Set<String> = CommonConfig.SPOOF_KEYS

        /** First application UID; anything below (root/system/shell) is never lied to. */
        private const val FIRST_APP_UID = 10000

        /** SettingsProvider.call methods that fetch a value we may want to spoof. */
        private val GET_METHODS = CommonConfig.GET_METHODS

        private val LIST_METHODS = setOf("LIST_global", "LIST_secure", "LIST_system")

        /** The concrete settings provider we hook (never the generic ContentProvider$Transport). */
        private const val SETTINGS_PROVIDER = "com.android.providers.settings.SettingsProvider"

        /** Authority is the portable identity; the class name is only a fallback. */
        private const val SETTINGS_AUTHORITY = "settings"

        /** Bundle keys used by the settings-provider call protocol. */
        private const val CALL_VALUE = "value"                 // Settings.NameValueTable.VALUE
        private const val CALL_SETTINGS_LIST = "result_settings_list"

        /** Notification channels the ADB notifications live on (AOSP). */
        private val ADB_CHANNELS = setOf("DEVELOPER", "DEVELOPER_IMPORTANT")
    }

    // ------------------------------------------------------------------ framework plumbing

    /**
     * Remote preferences, written by the UI through the framework service.
     *
     * This replaces XSharedPreferences and its world-readable file. It is not merely a
     * different spelling: the old file had to be readable by every hooked process including
     * system_server, and a module that "looks enabled but does nothing" is exactly what an
     * unreadable prefs file produces. The framework now brokers the value, and it pushes
     * updates rather than making every hook body re-read a file — which is why there is no
     * `reload()` anywhere below.
     *
     * Lazy because [getRemotePreferences] requires the framework to be attached, which happens
     * after construction.
     */
    private val prefs: SharedPreferences by lazy { getRemotePreferences(Config.PREFS_NAME) }

    /** Process name of the process this module instance lives in; set in [onModuleLoaded]. */
    private var processName: String = ""

    /** Verbose per-injection logging; off unless troubleshooting. */
    private fun verboseOn() = prefs.getBoolean(Config.KEY_VERBOSE_LOG, false)

    /** Master pause. Checked by every hook body; the service copy wins when it is live. */
    private fun pausedOn() = prefs.getBoolean(Config.KEY_PAUSED, false)

    private fun spoofOn() = prefs.getBoolean(Config.KEY_SPOOF, true)

    private fun hideNotifOn() = prefs.getBoolean(Config.KEY_HIDE_NOTIF, true)

    private fun logI(msg: String) = log(Log.INFO, TAG, msg)

    private fun logE(msg: String, t: Throwable? = null) =
        if (t == null) log(Log.ERROR, TAG, msg) else log(Log.ERROR, TAG, msg, t)

    /** `XposedHelpers.findClassIfExists` has no modern counterpart; this is what it did. */
    private fun findClass(name: String, cl: ClassLoader): Class<*>? =
        try { Class.forName(name, false, cl) } catch (_: Throwable) { null }

    /**
     * Stand-in for `XposedBridge.hookAllMethods`: hook every declared overload of [name].
     * Returns how many were hooked, which is the only honest way to tell "the class was there
     * but the method was not" from "it worked".
     */
    private fun hookAll(clazz: Class<*>, name: String, hooker: XposedInterface.Hooker): Int {
        var count = 0
        for (m in clazz.declaredMethods) {
            if (m.name != name) continue
            try {
                hook(m).intercept(hooker)
                count++
            } catch (t: Throwable) {
                logE("hook failed ${clazz.name}.$name", t)
            }
        }
        return count
    }

    // ------------------------------------------------------------------ entry points

    override fun onModuleLoaded(param: ModuleLoadedParam) {
        processName = param.processName
        if (verboseOn()) {
            logI("loaded proc=${param.processName} systemServer=${param.isSystemServer} " +
                "uid=${android.os.Process.myUid()} framework=$frameworkName($frameworkVersionCode) API $apiVersion")
        }
    }

    /**
     * system_server. Under the legacy API this was `pkg == "android"`, reached through a
     * package-name comparison that was never dependable; the framework states it outright now.
     */
    override fun onSystemServerStarting(param: SystemServerStartingParam) {
        val cl = param.classLoader
        // Installation follows the toggle: hooks are placed only for the feature that asked
        // for them, so "framework mode only" does not also leave two hooks on
        // NotificationManagerService.
        if (hideNotifOn()) {
            installNotificationSuppressor(cl)
            installSystemServerSuppressor(cl)
        }
        // A0) Framework mode (default off): one server-side hook covers the Settings spoof for
        //     EVERY app — no per-app scope. Gated per-caller by UID so shell/system still see
        //     the truth.
        installFrameworkSettingsSpoof(cl)
        installUsbStateMask(cl)
    }

    /**
     * Every non-system_server package. [PackageReadyParam] rather than `onPackageLoaded` on
     * purpose: it hands over the app's real classloader (the one a custom AppComponentFactory
     * may have swapped in), and it is not gated on API 29 the way `onPackageLoaded` is, so
     * this keeps working down to the module's minSdk.
     */
    override fun onPackageReady(param: PackageReadyParam) {
        val pkg = param.packageName

        if (verboseOn()) {
            logI("package pkg=$pkg proc=$processName uid=${android.os.Process.myUid()}")
        }

        if (pkg == "com.android.systemui" && hideNotifOn()) {
            installNotificationSuppressor(param.classLoader)
        }
    }

    // ================= FRAMEWORK-MODE SETTINGS SPOOF (system_server) =================

    /** The system_server-side service; null until SettingsProvider attaches. */
    @Volatile
    private var service: DuckService? = null

    /** One-shot guard so we hook the provider only once. */
    private var settingsCallHooked = false

    private fun installFrameworkSettingsSpoof(cl: ClassLoader) {
        val cp = findClass("android.content.ContentProvider", cl)
        if (cp == null) {
            logE("ContentProvider not found; framework mode disabled")
            return
        }
        val attachInfo = try {
            cp.getDeclaredMethod("attachInfo",
                Context::class.java, android.content.pm.ProviderInfo::class.java)
        } catch (t: Throwable) {
            logE("ContentProvider.attachInfo not found; framework mode disabled", t)
            return
        }
        try {
            hook(attachInfo).intercept { chain ->
                val result = chain.proceed()
                try {
                    val provider = chain.thisObject
                    // Match on the declared authority, not the class name. A ROM that
                    // subclasses or renames SettingsProvider would fail an equality check and
                    // the hook would silently never install — the same look-enabled /
                    // do-nothing failure that is so hard to diagnose from the UI.
                    // Authority can be a ";"-separated list.
                    val info = chain.args.getOrNull(1) as? android.content.pm.ProviderInfo
                    val isSettings =
                        info?.authority?.split(";")?.any { it.trim() == SETTINGS_AUTHORITY } == true ||
                        provider?.javaClass?.name == SETTINGS_PROVIDER
                    if (isSettings && provider != null) {
                        // attachInfo(Context, ProviderInfo) hands us the system Context
                        // directly — no reflection on a private mContext field needed.
                        (chain.args.getOrNull(0) as? Context)?.let { ctx ->
                            if (service == null) service = DuckService(ctx).apply {
                                paused = pausedOn()
                                spoofSettings = spoofOn()
                                hideNotif = hideNotifOn()
                                onConfigChanged = Runnable {
                                    val bumped = SettingsGeneration.bump(provider)
                                    logI("settings caches of running apps invalidated: $bumped")
                                }
                            }
                        }
                        hookSettingsProviderCall(provider.javaClass)
                    }
                } catch (_: Throwable) {}
                result
            }
            logI("framework mode armed — hooked ContentProvider.attachInfo (awaiting SettingsProvider)")
        } catch (t: Throwable) {
            logE("framework settings spoof (attachInfo) failed", t)
        }
    }

    /** Reflectively hook SettingsProvider.call and .query (>=3 params). One-shot. */
    private fun hookSettingsProviderCall(spClass: Class<*>) {
        if (settingsCallHooked) return
        var count = 0
        var cls: Class<*>? = spClass
        while (cls != null && cls != android.content.ContentProvider::class.java && count == 0) {
            for (m in cls.declaredMethods) {
                try {
                    if (m.name == "call" && m.parameterTypes.size >= 3) {
                        hook(m).intercept(frameworkCallHooker)
                        count++
                    } else if (m.name == "query" && m.parameterTypes.size >= 3) {
                        hook(m).intercept(frameworkQueryHooker)
                        count++
                    }
                } catch (_: Throwable) {}
            }
            cls = cls.superclass
        }
        if (count > 0) {
            settingsCallHooked = true
            SpoofRegistry.publish()
        }
        service?.hookCount = count
        service?.installedAtRealtimeMs = SystemClock.elapsedRealtime()
        logI("framework settings spoof installed: SettingsProvider.call hooks=$count")
    }

    private val frameworkCallHooker = XposedInterface.Hooker { chain ->
        // Capture the remote caller's UID while the binder identity is still set on entry.
        // The legacy version needed a ThreadLocal to carry this from beforeHookedMethod to
        // afterHookedMethod; one interceptor spans both, so the ThreadLocal is gone.
        val uid = try { Binder.getCallingUid() } catch (_: Throwable) { null }

        // Binder bridge: hand the service to our own app, riding this same hook so the
        // framework half adds no extra hook surface. On any mismatch we fall through
        // untouched, so the call is indistinguishable from stock (unknown method -> null).
        val bridged: Bundle? = try {
            val svc = service
            val args = chain.args
            if (svc != null && uid != null && args.size >= 2 &&
                args[0] == Bridge.METHOD && args[1] == Bridge.ARG &&
                svc.isManager(uid)
            ) Bundle().apply { putBinder(Bridge.KEY_BINDER, svc) } else null
        } catch (_: Throwable) { null }

        if (bridged != null) {
            bridged
        } else if (uid == 0 && CommonConfig.isLivePing(chain.args)) {
            Bundle().apply { putString(CALL_VALUE, "1") }
        } else {
            // SettingsProvider returns one shared static NULL_SETTING_BUNDLE for every missing
            // key, so spoofing must never write into the provider's Bundle: copy it first, or a
            // single spoofed read poisons every missing setting system-wide until reboot.
            val result = chain.proceed().let { if (it is Bundle) Bundle(it) else it }
            try {
                if (!CallerCheck.fromSystem(chain.thisObject)) spoofSettingsCall(uid, chain.args, result)
            } catch (_: Throwable) {}
            val filtered =
                if (uid != null) SpoofRegistry.apply(SpoofRegistry.CALL, uid, chain.args, result)
                else null
            filtered ?: result
        }
    }

    /**
     * The cursor path. A detector that queries the settings table directly instead of calling
     * the getter would otherwise read the truth and catch the lie told on the call path.
     */
    private val frameworkQueryHooker = XposedInterface.Hooker { chain ->
        val uid = try { Binder.getCallingUid() } catch (_: Throwable) { null }
        val covered = try {
            uid != null && coverQueryOn() && spoofingForCaller(uid) && !CallerCheck.fromSystem(chain.thisObject)
        } catch (_: Throwable) { false }
        val columns = try { if (covered) CursorSpoof.withName(chain.args) else null } catch (_: Throwable) { null }
        val result = if (columns == null) chain.proceed() else {
            val args = chain.args.toTypedArray()
            args[CursorSpoof.projectionAt(chain.args)] = columns
            chain.proceed(args)
        }
        var replaced: Any? = null
        try {
            if (uid != null && covered) {
                val cursor = result as? Cursor
                if (cursor != null) {
                    val resolver = (chain.thisObject as? android.content.ContentProvider)?.context?.contentResolver
                    replaced = CursorSpoof.rewrite(cursor, CursorSpoof.keyOf(chain.args), resolver, columns != null) {
                        service?.note(uid, "query")
                    }
                }
            }
        } catch (_: Throwable) {}
        val current = replaced ?: result
        val filtered =
            if (uid != null) SpoofRegistry.apply(SpoofRegistry.QUERY, uid, chain.args, current)
            else null
        filtered ?: current
    }

    private fun coverQueryOn() = prefs.getBoolean(Config.KEY_COVER_QUERY, true)

    /** Shared gate for both framework paths: real apps only, never the OS, never our own UI. */
    private fun spoofingForCaller(uid: Int): Boolean {
        if (uid % 100000 < FIRST_APP_UID) return false
        if (service?.isManager(uid) == true) return false
        if (service?.isSpared(uid) == true) return false
        if (service?.paused ?: pausedOn()) return false
        return service?.spoofSettings ?: spoofOn()
    }

    /** The "after" half of the framework call hook: rewrite the value the provider returned. */
    private fun spoofSettingsCall(uid: Int?, args: List<Any?>, result: Any?) {
        if (uid == null) return
        // Only real apps get lied to; root/system/shell (uid<10000 in any user) see truth.
        if (uid % 100000 < FIRST_APP_UID) return

        // The setting key always immediately follows the GET_* method arg, whatever the
        // SettingsProvider.call signature is on this Android version.
        var method: String? = null
        var key: String? = null
        for (i in args.indices) {
            val a = args[i]
            if (a is String && (a in GET_METHODS || a in LIST_METHODS)) {
                method = a
                key = args.getOrNull(i + 1) as? String
                break
            }
        }
        if (method == null) return
        val listing = method in LIST_METHODS
        if (!listing && (key == null || key !in SPOOF_KEYS)) return
        if (service?.isManager(uid) == true) return
        // Never lie to the OS's own file-transfer plumbing: com.android.mtp and friends sit at
        // app uids, so the uid<10000 rule above does not cover them, and spoofing them at boot
        // leaves USB stuck on charge-only.
        if (service?.isSpared(uid) == true) return
        if (service?.paused ?: pausedOn()) return
        // Live config from the service when it's up (a volatile read), else the prefs path.
        if (!(service?.spoofSettings ?: spoofOn())) return

        val bundle = result as? Bundle ?: return
        if (listing) {
            spoofSettingsList(uid, bundle)
            return
        }
        val name = key ?: return
        if (bundle.getString(CALL_VALUE) != null) {
            bundle.putString(CALL_VALUE, SPOOF_VALUES[name] ?: "0")
            service?.note(uid, name)
        }
    }

    private fun spoofSettingsList(uid: Int, bundle: Bundle) {
        val entries = bundle.getStringArrayList(CALL_SETTINGS_LIST) ?: return
        var hit = false
        for (i in entries.indices) {
            val entry = entries[i] ?: continue
            val sep = entry.indexOf('=')
            if (sep <= 0) continue
            val spoofed = SPOOF_VALUES[entry.substring(0, sep)] ?: continue
            entries[i] = entry.substring(0, sep + 1) + spoofed
            hit = true
        }
        if (!hit) return
        bundle.putStringArrayList(CALL_SETTINGS_LIST, entries)
        service?.note(uid, "list")
    }

    // ========================= USB_STATE MASK =========================

    private fun maskUsbOn() = prefs.getBoolean(Config.KEY_MASK_USB_PROP, false)

    private fun installUsbStateMask(cl: ClassLoader) {
        var sticky = 0
        for (name in UsbStateMask.OWNERS) {
            for (method in UsbStateMask.METHODS) sticky += hookIntentMethods(name, method, cl, usbStateHooker)
            if (sticky > 0) break
        }
        var delivery = hookIntentMethods(UsbStateMask.RECORD_CLASS, UsbStateMask.RECEIVER_INTENT, cl, usbDeliveryHooker)
        if (delivery == 0) delivery = hookLegacyDelivery(cl)
        if (sticky > 0 || delivery > 0) logI("usb state mask armed: sticky=$sticky delivery=$delivery")
        else logE("no USB_STATE read route found, usb state mask not armed")
    }

    private fun hookIntentMethods(owner: String, name: String, cl: ClassLoader, hooker: XposedInterface.Hooker): Int {
        val cls = findClass(owner, cl) ?: return 0
        var count = 0
        for (m in cls.declaredMethods) {
            if (m.name != name || m.returnType != Intent::class.java) continue
            try {
                hook(m).intercept(hooker)
                count++
            } catch (t: Throwable) {
                logE("hook failed $owner.$name", t)
            }
        }
        return count
    }

    private fun maskedFor(result: Any?, uid: Int?, key: String): Intent? = try {
        if (uid != null && UsbStateMask.applies(result) && maskUsbOn() && spoofingForCaller(uid)) {
            service?.note(uid, key)
            UsbStateMask.masked(result as Intent)
        } else null
    } catch (_: Throwable) { null }

    private val usbStateHooker = XposedInterface.Hooker { chain ->
        val result = chain.proceed()
        maskedFor(result, Binder.getCallingUid(), "usb_state") ?: result
    }

    // Runs for every broadcast delivery, so the action check comes before anything else.
    private val usbDeliveryHooker = XposedInterface.Hooker { chain ->
        val result = chain.proceed()
        if (!UsbStateMask.applies(result)) result
        else maskedFor(result, UsbStateMask.receiverUid(chain.args.getOrNull(0)), "usb_delivery") ?: result
    }

    private fun hookLegacyDelivery(cl: ClassLoader): Int {
        val cls = findClass(UsbStateMask.LEGACY_QUEUE_CLASS, cl) ?: return 0
        var count = 0
        for (m in cls.declaredMethods) {
            if (m.name != UsbStateMask.LEGACY_DELIVER) continue
            val at = UsbStateMask.intentIndex(m.parameterTypes)
            if (at < 0) continue
            try {
                hook(m).intercept { chain -> legacyDeliver(chain, at, UsbStateMask.processUid(chain.args.getOrNull(0))) }
                count++
            } catch (t: Throwable) {
                logE("hook failed ${cls.name}.${m.name}", t)
            }
        }
        val proxy = findClass(UsbStateMask.LEGACY_MANIFEST_CLASS, cl) ?: return count
        for (m in proxy.declaredMethods) {
            if (m.name != UsbStateMask.LEGACY_MANIFEST_DELIVER) continue
            val at = UsbStateMask.intentIndex(m.parameterTypes)
            val infoAt = UsbStateMask.infoIndex(m.parameterTypes)
            if (at < 0 || infoAt < 0) continue
            try {
                hook(m).intercept { chain -> legacyDeliver(chain, at, UsbStateMask.infoUid(chain.args.getOrNull(infoAt))) }
                count++
            } catch (t: Throwable) {
                logE("hook failed ${proxy.name}.${m.name}", t)
            }
        }
        return count
    }

    private fun legacyDeliver(chain: XposedInterface.Chain, at: Int, uid: Int?): Any? {
        val args = chain.args
        val intent = args.getOrNull(at)
        if (!UsbStateMask.applies(intent)) return chain.proceed()
        val masked = maskedFor(intent, uid, "usb_delivery")
            ?: return chain.proceed()
        val replaced = args.toTypedArray()
        replaced[at] = masked
        return chain.proceed(replaced)
    }

    // ========================= NOTIFICATION SUPPRESSOR =========================

    /** Hook the public wrapper UsbDeviceManager uses: NotificationManager.notify* . */
    private fun installNotificationSuppressor(cl: ClassLoader) {
        val nm = findClass("android.app.NotificationManager", cl) ?: return
        for (m in arrayOf("notify", "notifyAsUser")) hookAll(nm, m, notifHooker)
    }

    /** Deeper chokepoint inside system_server so we catch it whatever path posts it. */
    private fun installSystemServerSuppressor(cl: ClassLoader) {
        val nms = findClass("com.android.server.notification.NotificationManagerService", cl) ?: return
        hookAll(nms, "enqueueNotificationInternal", enqueueHooker)
    }

    private val enqueueHooker = XposedInterface.Hooker { chain ->
        val poster = chain.args.firstOrNull { it is String } as? String
        if (poster in CommonConfig.ADB_POSTERS && swallow(chain.args)) skipped(chain) else chain.proceed()
    }

    private val notifHooker = XposedInterface.Hooker { chain ->
        if (swallow(chain.args)) skipped(chain) else chain.proceed()
    }

    private fun swallow(args: List<Any?>): Boolean {
        val at = args.indexOfFirst { it is Notification }
        if (at < 0) return false
        val svc = service
        if (svc?.paused ?: pausedOn()) return false
        if (!(svc?.hideNotif ?: hideNotifOn())) return false
        return isAdbNotification(args[at] as Notification)
    }

    private fun skipped(chain: XposedInterface.Chain): Any? =
        if ((chain.executable as? java.lang.reflect.Method)?.returnType == java.lang.Boolean.TYPE) false else null

    private fun isAdbNotification(n: Notification): Boolean {
        try {
            if (n.channelId in ADB_CHANNELS) return true
        } catch (_: Throwable) {}
        try {
            val title = n.extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString()
            if (title != null && title in adbTitles) return true
        } catch (_: Throwable) {}
        return false
    }

    /** The ROM's own strings for the USB/Wi-Fi debugging notification titles. */
    private val adbTitles: Set<String> by lazy {
        val res = Resources.getSystem()
        arrayOf("adb_active_notification_title", "adb_wifi_active_notification_title")
            .mapNotNull { name ->
                val id = res.getIdentifier(name, "string", "android")
                if (id != 0) runCatching { res.getString(id) }.getOrNull() else null
            }
            .toSet()
    }
}
