package com.strawing.duckusb.common

import android.content.ContentProvider
import android.os.Binder
import android.os.Process
import java.lang.reflect.Field
import java.lang.reflect.Method

object CallerCheck {

    @Volatile
    private var unchecked: Method? = null

    @Volatile
    private var callingField: Field? = null

    @Volatile
    private var missing = false

    fun fromSystem(provider: Any?): Boolean {
        if (missing || provider !is ContentProvider) return false
        val pkg = callingPackage(provider) ?: return false
        if (pkg != Config.SYSTEM_SERVER_PACKAGE) return false
        if (Binder.getCallingUid() == Process.SYSTEM_UID) return true
        return Throwable().stackTrace.none { it.className == IPC_ENTRY }
    }

    private fun callingPackage(provider: ContentProvider): String? {
        unchecked?.let { return runCatching { it.invoke(provider) as? String }.getOrNull() }
        callingField?.let { return fromThreadLocal(it, provider) }
        try {
            val m = ContentProvider::class.java.getDeclaredMethod("getCallingPackageUnchecked")
                .apply { isAccessible = true }
            unchecked = m
            return runCatching { m.invoke(provider) as? String }.getOrNull()
        } catch (_: NoSuchMethodException) {
        } catch (_: Throwable) {
            return null
        }
        return try {
            val f = ContentProvider::class.java.getDeclaredField("mCallingPackage").apply { isAccessible = true }
            callingField = f
            fromThreadLocal(f, provider)
        } catch (_: Throwable) {
            missing = true
            null
        }
    }

    private fun fromThreadLocal(field: Field, provider: ContentProvider): String? = try {
        when (val v = (field.get(provider) as? ThreadLocal<*>)?.get()) {
            is String -> v
            is android.util.Pair<*, *> -> v.first as? String
            else -> null
        }
    } catch (_: Throwable) {
        null
    }

    private const val IPC_ENTRY = "android.content.ContentProviderNative"
}
