package com.strawing.duckusb.common

import android.os.SystemClock

object SystemStart {

    /** Since system_server started. Android 8 and 9 do not note that, there it is since the full boot. */
    fun sinceMs(): Long {
        val start = runCatching {
            Class.forName("android.os.SystemProperties").getMethod("get", String::class.java)
                .invoke(null, "sys.system_server.start_elapsed") as String
        }.getOrNull()?.toLongOrNull() ?: 0L
        return SystemClock.elapsedRealtime() - start
    }
}
