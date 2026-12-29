package com.strawing.duckusb.common

import android.content.ContentProvider
import android.os.Binder
import android.os.Process
import java.lang.reflect.Method

object CallerCheck {

    @Volatile
    private var unchecked: Method? = null

    @Volatile
    private var missing = false

    fun fromSystem(provider: Any?): Boolean {
        if (missing || provider !is ContentProvider) return false
        val pkg = try {
            val m = unchecked ?: ContentProvider::class.java.getDeclaredMethod("getCallingPackageUnchecked")
                .apply { isAccessible = true }
                .also { unchecked = it }
            m.invoke(provider)
        } catch (_: NoSuchMethodException) {
            missing = true
            return false
        } catch (_: Throwable) {
            return false
        }
        if (pkg != Config.SYSTEM_SERVER_PACKAGE) return false
        if (Binder.getCallingUid() == Process.SYSTEM_UID) return true
        return Throwable().stackTrace.none { it.className == IPC_ENTRY }
    }

    private const val IPC_ENTRY = "android.content.ContentProviderNative"
}
