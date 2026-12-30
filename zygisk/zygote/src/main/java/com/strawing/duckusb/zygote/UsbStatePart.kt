package com.strawing.duckusb.zygote

import android.content.Intent
import android.os.Binder
import com.strawing.duckusb.common.UsbStateMask
import com.strawing.duckusb.zygote.hook.Frame
import com.strawing.duckusb.zygote.hook.XHook
import com.strawing.duckusb.zygote.util.Logx
import com.strawing.duckusb.zygote.util.ModuleConfig

object UsbStatePart {

    @Volatile
    private var seen = false

    fun arm(loader: ClassLoader?) {
        armSticky(loader)
        armDelivery(loader)
    }

    private fun armSticky(loader: ClassLoader?) {
        for (name in UsbStateMask.OWNERS) {
            val cls = XHook.findClass(name, loader) ?: continue
            var count = 0
            for (m in XHook.methodsOf(cls)) {
                if (m.name !in UsbStateMask.METHODS || m.returnType != Intent::class.java) continue
                if (XHook.hook(m, ::onRegister)) count++
            }
            if (count > 0) {
                Logx.i("usb state mask armed: $count methods on $name")
                return
            }
        }
        Logx.e("no sticky registration method found, sticky reads not masked")
    }

    private fun armDelivery(loader: ClassLoader?) {
        val cls = XHook.findClass(UsbStateMask.RECORD_CLASS, loader)
        var count = 0
        if (cls != null) {
            for (m in XHook.methodsOf(cls)) {
                if (m.name != UsbStateMask.RECEIVER_INTENT || m.returnType != Intent::class.java) continue
                if (XHook.hook(m, ::onReceiverIntent)) count++
            }
        }
        if (count == 0) count = armLegacyDelivery(loader)
        if (count > 0) Logx.i("usb state delivery mask armed: $count methods")
        else Logx.e("no receiver intent method found, deliveries not masked")
    }

    private fun armLegacyDelivery(loader: ClassLoader?): Int {
        val cls = XHook.findClass(UsbStateMask.LEGACY_QUEUE_CLASS, loader) ?: return 0
        var count = 0
        for (m in XHook.methodsOf(cls)) {
            if (m.name != UsbStateMask.LEGACY_DELIVER) continue
            val at = UsbStateMask.intentIndex(m.parameterTypes)
            if (at < 0) continue
            if (XHook.hook(m) { f -> onLegacyDeliver(f, at) }) count++
        }
        val proxy = XHook.findClass(UsbStateMask.LEGACY_MANIFEST_CLASS, loader) ?: return count
        for (m in XHook.methodsOf(proxy)) {
            if (m.name != UsbStateMask.LEGACY_MANIFEST_DELIVER) continue
            val at = UsbStateMask.intentIndex(m.parameterTypes)
            val infoAt = UsbStateMask.infoIndex(m.parameterTypes)
            if (at < 0 || infoAt < 0) continue
            if (XHook.hook(m) { f -> onManifestDeliver(f, at, infoAt) }) count++
        }
        return count
    }

    private fun onManifestDeliver(f: Frame, at: Int, infoAt: Int) {
        val intent = f.arg(at)
        if (UsbStateMask.applies(intent) && live()) {
            val uid = UsbStateMask.infoUid(f.arg(infoAt))
            if (uid != null && FrameworkPart.isTarget(uid)) {
                f.setArg(at, UsbStateMask.masked(intent as Intent))
                FrameworkPart.service?.note(uid, "usb_delivery")
            }
        }
        f.proceed()
    }

    private fun onLegacyDeliver(f: Frame, at: Int) {
        val intent = f.arg(at)
        if (UsbStateMask.applies(intent) && live()) {
            val uid = UsbStateMask.processUid(f.arg(0))
            if (uid != null && FrameworkPart.isTarget(uid)) {
                f.setArg(at, UsbStateMask.masked(intent as Intent))
                FrameworkPart.service?.note(uid, "usb_delivery")
            }
        }
        f.proceed()
    }

    private fun live(): Boolean {
        val config = ModuleConfig.config
        return !ModuleConfig.disabled && !config.paused && config.spoofProps && config.frameworkMode &&
            config.spoofSettings
    }

    private fun onRegister(f: Frame) {
        f.proceed()
        val sticky = f.result
        if (!UsbStateMask.applies(sticky) || !live()) return
        mask(f, sticky as Intent, Binder.getCallingUid(), "usb_state")
    }

    // Runs for every broadcast delivery, so the action check comes before anything else.
    private fun onReceiverIntent(f: Frame) {
        f.proceed()
        val intent = f.result
        if (!UsbStateMask.applies(intent) || !live()) return
        val uid = UsbStateMask.receiverUid(f.arg(0)) ?: return
        mask(f, intent as Intent, uid, "usb_delivery")
    }

    private fun mask(f: Frame, intent: Intent, uid: Int, key: String) {
        if (!FrameworkPart.isTarget(uid)) return
        f.result = UsbStateMask.masked(intent)
        FrameworkPart.service?.note(uid, key)
        if (!seen) {
            seen = true
            Logx.i("usb state mask live")
        }
    }
}
