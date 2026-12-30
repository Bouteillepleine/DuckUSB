package com.strawing.duckusb.common

import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.ResolveInfo
import java.lang.reflect.Field

/**
 * The sticky USB_STATE broadcast lists the gadget functions as boolean extras, so "adb" stays
 * readable after the USB props are masked. Both variants rewrite it in system_server, on the two
 * routes an app can read it by:
 *  - registerReceiver(null, ...) returns AMS's stored sticky Intent ([OWNERS]/[METHOD]);
 *  - a real receiver gets each delivery, the initial sticky one included, from
 *    BroadcastRecord.getReceiverIntent(receiver) ([RECORD_CLASS]/[RECEIVER_INTENT]).
 */
object UsbStateMask {

    val METHODS = arrayOf("registerReceiverWithFeature", "registerReceiver")

    val OWNERS = arrayOf(
        "com.android.server.am.ActivityManagerService",
        "com.android.server.am.BroadcastController",
    )

    const val RECORD_CLASS = "com.android.server.am.BroadcastRecord"
    const val RECEIVER_INTENT = "getReceiverIntent"

    const val LEGACY_QUEUE_CLASS = "com.android.server.am.BroadcastQueue"
    const val LEGACY_DELIVER = "performReceiveLocked"
    const val LEGACY_MANIFEST_CLASS = "android.app.IApplicationThread\$Stub\$Proxy"
    const val LEGACY_MANIFEST_DELIVER = "scheduleReceiver"

    @Volatile
    private var processUid: Field? = null

    fun intentIndex(params: Array<Class<*>>): Int = params.indexOfFirst { it == Intent::class.java }

    fun infoIndex(params: Array<Class<*>>): Int = params.indexOfFirst { it == ActivityInfo::class.java }

    fun infoUid(info: Any?): Int? = (info as? ActivityInfo)?.applicationInfo?.uid

    fun processUid(app: Any?): Int? {
        if (app == null) return null
        return try {
            val field = processUid ?: app.javaClass.getDeclaredField("uid")
                .apply { isAccessible = true }
                .also { processUid = it }
            field.getInt(app)
        } catch (_: Throwable) {
            null
        }
    }

    private const val ACTION_USB_STATE = "android.hardware.usb.action.USB_STATE"
    private const val FUNCTION_ADB = "adb"
    private const val FUNCTION_MTP = "mtp"

    private val FUNCTIONS = arrayOf("mtp", "ptp", "rndis", "midi", "accessory", "audio_source", "ncm", "uvc")

    @Volatile
    private var owningUid: Field? = null

    fun applies(result: Any?): Boolean {
        val intent = result as? Intent ?: return false
        return intent.action == ACTION_USB_STATE && intent.getBooleanExtra(FUNCTION_ADB, false)
    }

    /** The result is shared system_server state, so this masks a copy, never the original. */
    fun masked(sticky: Intent): Intent {
        val copy = Intent(sticky)
        copy.removeExtra(FUNCTION_ADB)
        // Keep it in step with sys.usb.state, which both variants mask to mtp.
        if (FUNCTIONS.none { copy.getBooleanExtra(it, false) }) copy.putExtra(FUNCTION_MTP, true)
        return copy
    }

    /** BroadcastFilter for a runtime receiver, ResolveInfo for a manifest one. */
    fun receiverUid(receiver: Any?): Int? {
        if (receiver == null) return null
        if (receiver is ResolveInfo) return receiver.activityInfo?.applicationInfo?.uid
        return try {
            val field = owningUid ?: receiver.javaClass.getDeclaredField("owningUid")
                .apply { isAccessible = true }
                .also { owningUid = it }
            field.getInt(receiver)
        } catch (_: Throwable) {
            null
        }
    }
}
