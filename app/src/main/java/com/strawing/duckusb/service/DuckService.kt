package com.strawing.duckusb.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Binder
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.SystemClock
import android.os.UserHandle
import android.util.ArrayMap
import android.util.SparseBooleanArray
import com.strawing.duckusb.Config
import com.strawing.duckusb.IDuckService
import com.strawing.duckusb.common.Config as CommonConfig

/**
 * Lives in system_server. Holds the live config the hooks read, and records which UIDs
 * were actually lied to, so the UI can prove the framework half is running.
 *
 * Deliberately has NO handler thread and NO blocking hand-off: every call is a volatile
 * read or a short critical section, executed inline on the binder thread. (NoAbleism posts
 * to a HandlerThread and blocks the binder thread on an untimed CountDownLatch — that is a
 * way to wedge system_server binder threads, and none of this work needs it.)
 */
class DuckService(private val context: Context) : IDuckService.Stub() {

    companion object {
        /** Bump when the interface changes so the UI can warn about a stale service. */
        const val VERSION = 2

        /** Hard cap so a hostile/chatty device can't grow this without bound. */
        private const val MAX_RECORDS = 256

    }

    // ---- live config: hooks read these instead of re-parsing XSharedPreferences ----
    @Volatile var paused = false
    @Volatile var spoofSettings = true
    @Volatile var hideNotif = true

    // ---- liveness/diagnostics surfaced to the UI ----
    @Volatile var onConfigChanged: Runnable? = null

    @Volatile var hookCount = 0
    @Volatile var installedAtRealtimeMs = 0L

    private class Rec(
        var count: Int = 0,
        var lastMs: Long = 0L,
        val keys: MutableSet<String> = HashSet(3),
    )

    private val lock = Any()
    private val records = ArrayMap<Int, Rec>()

    private val managerCert: ByteArray by lazy {
        CommonConfig.MANAGER_CERT_SHA256.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    }

    private val managerCache = SparseBooleanArray()
    private val spareCache = SparseBooleanArray()

    @Volatile
    private var watching = false

    private var epoch = 0

    private fun enforceCaller() {
        val uid = Binder.getCallingUid()
        if (!isManager(uid)) throw SecurityException("DuckUSB: caller uid $uid is not the module")
    }

    fun isManager(uid: Int): Boolean = cached(managerCache, uid) { pm, packages ->
        Config.PKG in packages && (Build.VERSION.SDK_INT < Build.VERSION_CODES.P || debugBuild(pm) ||
            pm.hasSigningCertificate(uid, managerCert, PackageManager.CERT_INPUT_SHA256))
    }

    private fun debugBuild(pm: PackageManager): Boolean = runCatching {
        pm.getApplicationInfo(Config.PKG, 0).flags and ApplicationInfo.FLAG_DEBUGGABLE != 0
    }.getOrDefault(false)

    fun isSpared(uid: Int): Boolean = cached(spareCache, uid) { _, packages ->
        packages.any { it in Config.SPARE_PACKAGES }
    }

    private inline fun cached(
        cache: SparseBooleanArray,
        uid: Int,
        resolve: (PackageManager, Array<String>) -> Boolean,
    ): Boolean {
        watchPackages()
        val seen = synchronized(lock) {
            val i = cache.indexOfKey(uid)
            if (i >= 0) return cache.valueAt(i)
            epoch
        }
        val token = Binder.clearCallingIdentity()
        val value = try {
            val pm = context.packageManager
            val packages = pm.getPackagesForUid(uid)
            packages != null && resolve(pm, packages)
        } catch (_: Throwable) {
            return false
        } finally {
            Binder.restoreCallingIdentity(token)
        }
        synchronized(lock) { if (epoch == seen) cache.put(uid, value) }
        return value
    }

    private fun watchPackages() {
        if (watching) return
        watching = true
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_PACKAGE_ADDED)
            addAction(Intent.ACTION_PACKAGE_REMOVED)
            addAction(Intent.ACTION_PACKAGE_REPLACED)
            addDataScheme("package")
        }
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context?, intent: Intent?) {
                synchronized(lock) {
                    epoch++
                    managerCache.clear()
                    spareCache.clear()
                }
            }
        }
        val token = Binder.clearCallingIdentity()
        try {
            val all = UserHandle::class.java.getField("ALL").get(null)
            Context::class.java.getMethod(
                "registerReceiverAsUser", BroadcastReceiver::class.java, UserHandle::class.java,
                IntentFilter::class.java, String::class.java, Handler::class.java,
            ).invoke(context, receiver, all, filter, null, null)
        } catch (_: Throwable) {
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
                } else {
                    context.registerReceiver(receiver, filter)
                }
            }.onFailure { watching = false }
        } finally {
            Binder.restoreCallingIdentity(token)
        }
    }

    /** Called from the settings hook when a caller is actually spoofed. Keep it O(1). */
    fun note(uid: Int, key: String) {
        synchronized(lock) {
            var r = records[uid]
            if (r == null) {
                if (records.size >= MAX_RECORDS) return
                r = Rec()
                records[uid] = r
            }
            r.count++
            r.lastMs = SystemClock.elapsedRealtime()
            r.keys.add(key)
        }
    }

    override fun getVersion(): Int = VERSION

    override fun getState(): Bundle {
        enforceCaller()
        return Bundle().apply {
            putInt("version", VERSION)
            putInt("hookCount", hookCount)
            putLong("installedAtRealtimeMs", installedAtRealtimeMs)
            putLong("nowRealtimeMs", SystemClock.elapsedRealtime())
            putBoolean("paused", paused)
            putBoolean("spoofSettings", spoofSettings)
            putBoolean("hideNotif", hideNotif)
            putInt("recordCount", synchronized(lock) { records.size })
        }
    }

    /** Live config push from the UI — replaces the XSharedPreferences round-trip. */
    override fun pushConfig(config: Bundle?) {
        enforceCaller()
        config ?: return
        if (config.containsKey("paused")) paused = config.getBoolean("paused")
        if (config.containsKey("spoofSettings")) spoofSettings = config.getBoolean("spoofSettings")
        if (config.containsKey("hideNotif")) hideNotif = config.getBoolean("hideNotif")
        onConfigChanged?.run()
    }

    override fun getRecords(): List<Bundle> {
        enforceCaller()
        // Snapshot under the lock, then resolve names outside it.
        val uids = IntArray(synchronized(lock) { records.size })
        val counts = IntArray(uids.size)
        val lasts = LongArray(uids.size)
        val keys = arrayOfNulls<String>(uids.size)
        synchronized(lock) {
            for (i in 0 until records.size) {
                uids[i] = records.keyAt(i)
                val r = records.valueAt(i)
                counts[i] = r.count
                lasts[i] = r.lastMs
                keys[i] = r.keys.sorted().joinToString(", ")
            }
        }

        // PackageManager lookups need system identity, not the caller's.
        val token = Binder.clearCallingIdentity()
        try {
            val pm = context.packageManager
            return uids.indices.map { i ->
                val pkg = runCatching { pm.getPackagesForUid(uids[i])?.firstOrNull() }.getOrNull()
                val label = pkg?.let {
                    runCatching {
                        pm.getApplicationLabel(
                            pm.getApplicationInfo(it, PackageManager.MATCH_UNINSTALLED_PACKAGES)
                        ).toString()
                    }.getOrNull()
                }
                Bundle().apply {
                    putInt("uid", uids[i])
                    putInt("userId", uids[i] / 100000)
                    putString("packageName", pkg ?: "unknown")
                    putString("label", label ?: pkg ?: "unknown")
                    putString("keys", keys[i].orEmpty())
                    putInt("count", counts[i])
                    putLong("lastRealtimeMs", lasts[i])
                }
            }
        } finally {
            Binder.restoreCallingIdentity(token)
        }
    }

    override fun clearRecords() {
        enforceCaller()
        synchronized(lock) { records.clear() }
    }

    /**
     * The unspoofed values, read here in system_server where nothing lies to us. Lets the UI
     * show the real device state without needing root.
     */
    override fun getTrueSettings(keys: Array<out String>?): Bundle {
        enforceCaller()
        val out = Bundle()
        if (keys == null) return out
        val token = Binder.clearCallingIdentity()
        try {
            for (key in keys) {
                if (key.isNullOrEmpty() || key !in com.strawing.duckusb.common.Config.SPOOF_KEYS) continue
                val value = runCatching {
                    android.provider.Settings.Global.getString(context.contentResolver, key)
                }.getOrNull()
                out.putString(key, value ?: "")
            }
        } finally {
            Binder.restoreCallingIdentity(token)
        }
        return out
    }
}
