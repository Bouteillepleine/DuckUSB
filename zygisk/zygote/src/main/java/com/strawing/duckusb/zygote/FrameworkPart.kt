package com.strawing.duckusb.zygote

import android.content.BroadcastReceiver
import android.content.ContentProvider
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.database.Cursor
import android.os.Binder
import android.os.Build
import android.os.Bundle
import android.util.SparseBooleanArray
import com.strawing.duckusb.common.Bridge
import com.strawing.duckusb.common.Config
import com.strawing.duckusb.zygote.hook.BridgeRegistry
import com.strawing.duckusb.common.SettingsGeneration
import com.strawing.duckusb.common.SpoofRegistry
import com.strawing.duckusb.common.SystemStart
import com.strawing.duckusb.zygote.hook.Frame
import com.strawing.duckusb.zygote.hook.XHook
import com.strawing.duckusb.zygote.service.DuckService
import com.strawing.duckusb.common.CallerCheck
import com.strawing.duckusb.common.CursorSpoof
import com.strawing.duckusb.zygote.util.Logx
import com.strawing.duckusb.zygote.util.ModuleConfig

object FrameworkPart {

    private const val SETTINGS_PROVIDER = "com.android.providers.settings.SettingsProvider"

    @Volatile
    var context: Context? = null
        private set

    @Volatile
    var service: DuckService? = null
        private set

    @Volatile
    var lent = false
        private set

    @Volatile
    private var provider: Any? = null

    @Volatile
    private var callSeen = false

    @Volatile
    private var querySeen = false

    private val lock = Any()
    private val targetCache = SparseBooleanArray()
    private var targetGeneration = 0

    fun arm() {
        val provider = runCatching { localProvider() }.getOrNull() as? ContentProvider ?: run {
            Logx.e("settings provider not found, framework mode not armed")
            return
        }
        context = runCatching { provider.context }.getOrNull()
        if (context == null) {
            Logx.e("settings provider has no context, framework mode not armed")
            return
        }
        this.provider = provider

        service = DuckService(context!!)
        watchPackages(context!!)
        var count = 0
        for (m in XHook.methodsOf(provider.javaClass)) {
            when {
                m.name == "call" && m.parameterCount >= 3 -> if (XHook.hook(m, ::onCall)) count++
                m.name == "query" && m.parameterCount >= 3 -> if (XHook.hook(m, ::onQuery)) count++
            }
        }
        service?.hookCount = count
        service?.installedAtRealtimeMs = SystemStart.sinceMs()
        if (count > 0) {
            BridgeRegistry.publish(Bridge.METHOD, ownBridge)
            SpoofRegistry.publish()
        } else {
            BridgeRegistry.registerWithOwner(Bridge.METHOD, ownBridge)
            lent = SpoofRegistry.registerWithOwner(Config.MODULE_ID, ownFilter)
        }
        Logx.i("framework mode armed: $count methods on ${provider.javaClass.name}, lent=$lent")
        refreshClients()
    }

    /** After a restart of the system boot_completed is still 1, so the provider can be missing. */
    fun awaitProvider() {
        repeat(60) {
            if (runCatching { localProvider() }.getOrNull() != null) return
            Thread.sleep(1000)
        }
    }

    fun refreshClients() {
        val bumped = SettingsGeneration.bump(provider)
        Logx.i("settings caches of running apps ${if (bumped) "invalidated" else "could not be invalidated"}")
    }

    private fun localProvider(): Any? {
        val thread = Class.forName("android.app.ActivityThread")
            .getDeclaredMethod("currentActivityThread")
            .apply { isAccessible = true }
            .invoke(null) ?: return null
        val field = thread.javaClass.getDeclaredField("mLocalProvidersByName")
            .apply { isAccessible = true }
        val map = field.get(thread) as? Map<*, *> ?: return null
        for (record in map.values) {
            if (record == null) continue
            val local = runCatching {
                record.javaClass.getDeclaredField("mLocalProvider")
                    .apply { isAccessible = true }
                    .get(record)
            }.getOrNull() ?: continue
            val names = runCatching {
                record.javaClass.getDeclaredField("mNames")
                    .apply { isAccessible = true }
                    .get(record) as? Array<*>
            }.getOrNull()
            if (names?.any { it == Config.SETTINGS_AUTHORITY } == true ||
                local.javaClass.name == SETTINGS_PROVIDER
            ) {
                return local
            }
        }
        return null
    }

    fun invalidateTargets() {
        synchronized(lock) {
            targetCache.clear()
            targetGeneration++
        }
    }

    private fun watchPackages(context: Context) {
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_PACKAGE_ADDED)
            addAction(Intent.ACTION_PACKAGE_REMOVED)
            addAction(Intent.ACTION_PACKAGE_REPLACED)
            addDataScheme("package")
        }
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context?, intent: Intent?) = invalidateTargets()
        }
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                context.registerReceiver(receiver, filter)
            }
        }.onFailure { Logx.e("package watcher not registered, target cache clears on config push only", it) }
    }

    private fun spoofing(): Boolean {
        val config = ModuleConfig.config
        return !ModuleConfig.disabled && !config.paused &&
            config.spoofSettings && config.frameworkMode
    }

    fun isTarget(uid: Int): Boolean {
        val generation = synchronized(lock) { targetGeneration }
        val config = ModuleConfig.config
        if (config.targets.isEmpty() && !config.frameworkAllApps) return false
        val appId = uid % Config.PER_USER_RANGE
        if (appId < Config.FIRST_APP_UID) return false
        synchronized(lock) {
            val i = targetCache.indexOfKey(uid)
            if (i >= 0) return targetCache.valueAt(i)
        }
        val token = Binder.clearCallingIdentity()
        val packages = try {
            context?.packageManager?.getPackagesForUid(uid)
        } catch (_: Throwable) {
            null
        } finally {
            Binder.restoreCallingIdentity(token)
        } ?: return false
        if (packages.any { it == Config.PKG }) return false
        if (packages.any { it in Config.SPARE_PACKAGES }) {
            synchronized(lock) { if (targetGeneration == generation) targetCache.put(uid, false) }
            return false
        }
        val target = if (config.frameworkAllApps) {
            packages.none { it == Config.SYSTEM_UI_PACKAGE } || packages.any { config.isTarget(it) }
        } else {
            packages.any { config.isTarget(it) }
        }
        synchronized(lock) { if (targetGeneration == generation) targetCache.put(uid, target) }
        return target
    }

    private fun callingUid(): Int? = try {
        Binder.getCallingUid()
    } catch (_: Throwable) {
        null
    }

    private val ownBridge = java.lang.reflect.InvocationHandler { _, _, args ->
        val uid = args?.getOrNull(0) as? Int
        val svc = service
        if (uid == null || svc == null || !svc.isManager(uid)) {
            null
        } else {
            Bundle().apply { putBinder(Bridge.KEY_BINDER, svc) }
        }
    }

    private fun matchesBridge(args: List<Any?>): Boolean {
        for (i in 0 until args.size - 1) {
            if (args[i] == Bridge.METHOD && args[i + 1] == Bridge.ARG) return true
        }
        return false
    }

    private fun onCall(f: Frame) {
        if (!callSeen) {
            callSeen = true
            Logx.i("framework call hook live")
        }
        val svc = service
        val uidNow = callingUid()
        if (svc != null && uidNow != null && matchesBridge(f.args) && svc.isManager(uidNow)) {
            f.result = Bundle().apply { putBinder(Bridge.KEY_BINDER, svc) }
            return
        }
        if (uidNow != null) {
            val foreign = BridgeRegistry.serve(f.args, uidNow)
            if (foreign != null) {
                f.result = foreign
                return
            }
        }
        f.proceed()
        val uid = callingUid() ?: return
        if (CallerCheck.fromSystem(f.thisObject)) return
        runCatching { spoofCall(uid, f.args, f.result)?.let { f.result = it } }
            .onFailure { Logx.e("framework call spoof failed", it) }
        SpoofRegistry.apply(SpoofRegistry.CALL, uid, f.args, f.result)?.let { f.result = it }
    }

    private fun findGetKey(args: List<Any?>): Pair<String, String?>? {
        for (i in args.indices) {
            val a = args[i]
            if (a is String && (a in Config.GET_METHODS || a in Config.LIST_METHODS)) {
                return a to (args.getOrNull(i + 1) as? String)
            }
        }
        return null
    }

    fun spoofCall(uid: Int, args: List<Any?>, result: Any?): Any? {
        if (!spoofing()) return null
        val (method, key) = findGetKey(args) ?: return null
        if (!isTarget(uid)) return null
        val original = result as? Bundle ?: return null
        if (method in Config.LIST_METHODS) return spoofSettingsList(uid, original)
        if (key == null) return null
        val spoofed = Config.SPOOF_VALUES[key] ?: return null
        if (original.getString(Config.CALL_VALUE) == null) return null
        val bundle = Bundle(original)
        bundle.putString(Config.CALL_VALUE, spoofed)
        service?.note(uid, key)
        Logx.v { "framework spoofed $key for uid $uid" }
        return bundle
    }

    private fun spoofSettingsList(uid: Int, bundle: Bundle): Any? {
        val entries = bundle.getStringArrayList(Config.CALL_SETTINGS_LIST) ?: return null
        var hit = false
        for (i in entries.indices) {
            val entry = entries[i] ?: continue
            val sep = entry.indexOf('=')
            if (sep <= 0) continue
            val spoofed = Config.SPOOF_VALUES[entry.substring(0, sep)] ?: continue
            entries[i] = entry.substring(0, sep + 1) + spoofed
            hit = true
        }
        if (!hit) return null
        bundle.putStringArrayList(Config.CALL_SETTINGS_LIST, entries)
        service?.note(uid, "list")
        Logx.v { "framework spoofed a settings list for uid $uid" }
        return bundle
    }

    private fun onQuery(f: Frame) {
        if (!querySeen) {
            querySeen = true
            Logx.i("framework query hook live")
        }
        val uid = callingUid()
        if (uid == null || CallerCheck.fromSystem(f.thisObject)) {
            f.proceed()
            return
        }
        val named = coversQuery(uid) && addName(f)
        f.proceed()
        runCatching { spoofQuery(uid, f.args, f.result, named)?.let { f.result = it } }
            .onFailure { Logx.e("framework query spoof failed", it) }
        SpoofRegistry.apply(SpoofRegistry.QUERY, uid, f.args, f.result)?.let { f.result = it }
    }

    private fun coversQuery(uid: Int): Boolean =
        spoofing() && ModuleConfig.config.coverQueryPath && isTarget(uid)

    private fun addName(f: Frame): Boolean = runCatching {
        val columns = CursorSpoof.withName(f.args) ?: return false
        f.setArg(CursorSpoof.projectionAt(f.args), columns)
        true
    }.getOrDefault(false)

    fun spoofQuery(uid: Int, args: List<Any?>, result: Any?, named: Boolean = false): Any? {
        if (!named && !coversQuery(uid)) return null
        val cursor = result as? Cursor ?: return null
        return CursorSpoof.rewrite(cursor, CursorSpoof.keyOf(args), context?.contentResolver, named) {
            service?.note(uid, "query")
            Logx.v { "framework spoofed a cursor for uid $uid" }
        }
    }

    val ownFilter = java.lang.reflect.InvocationHandler { _, _, args ->
        val kind = args?.getOrNull(0) as? String
        val uid = args?.getOrNull(1) as? Int
        val callArgs = (args?.getOrNull(2) as? Array<*>)?.toList() ?: emptyList<Any?>()
        val result = args?.getOrNull(3)
        when {
            uid == null -> null
            kind == SpoofRegistry.CALL -> spoofCall(uid, callArgs, result)
            kind == SpoofRegistry.QUERY -> spoofQuery(uid, callArgs, result)
            else -> null
        }
    }
}
