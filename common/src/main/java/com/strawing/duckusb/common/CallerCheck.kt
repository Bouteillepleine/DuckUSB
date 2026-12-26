package com.strawing.duckusb.common

import android.content.ContentProvider
import java.lang.reflect.Method

object CallerCheck {

    @Volatile
    private var unchecked: Method? = null

    @Volatile
    private var missing = false

    fun fromSystem(provider: Any?): Boolean {
        if (missing || provider !is ContentProvider) return false
        return try {
            val m = unchecked ?: ContentProvider::class.java.getDeclaredMethod("getCallingPackageUnchecked")
                .apply { isAccessible = true }
                .also { unchecked = it }
            m.invoke(provider) == Config.SYSTEM_SERVER_PACKAGE
        } catch (_: NoSuchMethodException) {
            missing = true
            false
        } catch (_: Throwable) {
            false
        }
    }
}
