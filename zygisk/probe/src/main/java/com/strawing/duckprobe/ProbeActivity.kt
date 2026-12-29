package com.strawing.duckprobe

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.database.Cursor
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.util.Log

private const val TAG = "DuckProbe"

class Probe(private val resolver: ContentResolver) {

    private val keys = listOf(
        "adb_enabled",
        "adb_wifi_enabled",
        "development_settings_enabled",
        "adb_allowed_connection_time",
        "verifier_verify_adb_installs",
        "stay_on_while_plugged_in"
    )
    private val props = listOf("sys.usb.config", "sys.usb.state", "init.svc.adbd", "persist.sys.usb.config")

    fun run() {
        for (key in keys) {
            Log.i(
                TAG,
                "$key getString=${getter(key)} path=${pathQuery(key)} selection=${selectionQuery(key)} bulk=${bulkQuery(key)}"
            )
        }
        for (prop in props) {
            Log.i(TAG, "$prop native=${property(prop)} exec=${execGetprop(prop)}")
        }
        Log.i(TAG, "raw GET_system adb_wifi_enabled ${rawCall("GET_system", "adb_wifi_enabled", false)}")
        for (key in keys) {
            Log.i(TAG, "raw GET_global $key ${rawCall("GET_global", key, true)}")
        }
    }

    private fun rawCall(method: String, key: String, track: Boolean): String = try {
        val extras = if (track) Bundle().apply { putString("_track_generation", "") } else null
        val result = resolver.call(Uri.parse("content://settings"), method, key, extras)
        "value=${result?.getString("value")} index=${result?.getInt("_generation_index", -99)}"
    } catch (t: Throwable) {
        "err:${t.javaClass.simpleName}"
    }

    private fun getter(key: String): String = try {
        Settings.Global.getString(resolver, key) ?: "null"
    } catch (t: Throwable) {
        "err:${t.javaClass.simpleName}"
    }

    private fun pathQuery(key: String): String = try {
        resolver.query(Uri.parse("content://settings/global/$key"), null, null, null, null)
            .use { readValue(it, key) }
    } catch (t: Throwable) {
        "err:${t.javaClass.simpleName}"
    }

    private fun selectionQuery(key: String): String = try {
        resolver.query(
            Uri.parse("content://settings/global"),
            null,
            "name=?",
            arrayOf(key),
            null,
        ).use { readValue(it, key) }
    } catch (t: Throwable) {
        "err:${t.javaClass.simpleName}"
    }

    private fun bulkQuery(key: String): String = try {
        resolver.query(Uri.parse("content://settings/global"), null, null, null, null)
            .use { readValue(it, key) }
    } catch (t: Throwable) {
        "err:${t.javaClass.simpleName}"
    }

    private fun readValue(cursor: Cursor?, key: String): String {
        if (cursor == null) return "nocursor"
        val nameIdx = cursor.getColumnIndex("name")
        val valueIdx = cursor.getColumnIndex("value")
        if (valueIdx < 0) return "nocolumn"
        while (cursor.moveToNext()) {
            if (nameIdx < 0 || cursor.getString(nameIdx) == key) {
                return cursor.getString(valueIdx) ?: "null"
            }
        }
        return "absent"
    }

    private fun property(key: String): String = try {
        val clazz = Class.forName("android.os.SystemProperties")
        val get = clazz.getMethod("get", String::class.java)
        (get.invoke(null, key) as? String)?.ifEmpty { "empty" } ?: "null"
    } catch (t: Throwable) {
        "err:${t.javaClass.simpleName}"
    }

    private fun execGetprop(key: String): String = try {
        val process = ProcessBuilder("/system/bin/getprop", key).redirectErrorStream(true).start()
        val text = process.inputStream.bufferedReader().readText().trim()
        process.waitFor()
        text.ifEmpty { "empty" }
    } catch (t: Throwable) {
        "err:${t.javaClass.simpleName}"
    }
}

class ProbeReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        Probe(context.contentResolver).run()
    }
}

private fun describe(intent: Intent?): String {
    val extras = intent?.extras ?: return "null"
    return extras.keySet().sorted().joinToString(" ") { "$it=${extras.get(it)}" }
}

// Both USB_STATE read routes: the stored sticky copy, and the initial delivery to a real receiver.
private fun probeUsbState(context: Context) {
    val filter = IntentFilter("android.hardware.usb.action.USB_STATE")
    Log.i(TAG, "usb_state sticky: ${describe(context.registerReceiver(null, filter))}")
    val receiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, intent: Intent) {
            Log.i(TAG, "usb_state delivery (initial=$isInitialStickyBroadcast): ${describe(intent)}")
            c.unregisterReceiver(this)
        }
    }
    if (Build.VERSION.SDK_INT >= 33) {
        context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
    } else {
        context.registerReceiver(receiver, filter)
    }
}

class ProbeActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Probe(contentResolver).run()
        probeUsbState(applicationContext)
        finish()
    }
}
