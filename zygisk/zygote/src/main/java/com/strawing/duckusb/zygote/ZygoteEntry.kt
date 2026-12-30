package com.strawing.duckusb.zygote

import com.strawing.duckusb.common.Config
import com.strawing.duckusb.zygote.util.Logx
import com.strawing.duckusb.zygote.util.ModuleConfig
import com.strawing.duckusb.zygote.util.NativeLib
import com.v7878.zygisk.ZygoteLoader

object ZygoteEntry {

    @JvmStatic
    fun premain() {
        try {
            val moduleDir = ZygoteLoader.getModuleDir()
            ModuleConfig.load(moduleDir)
            val pkg = ZygoteLoader.getPackageName()
            if (pkg == Config.SYSTEM_SERVER_PACKAGE) {
                if (!ModuleConfig.disabled && ModuleConfig.config.hookSystemServer) NativeLib.load(moduleDir)
                return
            }
            AppPart.preSpecialize(pkg)
        } catch (t: Throwable) {
            Logx.e("premain failed", t)
        }
    }

    @JvmStatic
    fun main() {
        try {
            val pkg = ZygoteLoader.getPackageName()
            Logx.v { "injected into $pkg (${ZygoteLoader.getProcessName()})" }
            if (pkg == Config.SYSTEM_SERVER_PACKAGE) SystemServerPart.init()
        } catch (t: Throwable) {
            Logx.e("main failed", t)
        }
    }
}
