package com.strawing.duckusb.zygote.util

import android.os.Build
import android.os.ParcelFileDescriptor
import android.system.Os
import com.strawing.duckusb.zygote.hook.Native
import java.io.File

object NativeLib {

    private const val LIB_NAME = "libduckusb.so"
    private const val MEMFD_NAME = "jit-zygote-cache"

    @Volatile
    private var loaded = false

    private fun abiFolder(): String =
        if (android.os.Process.is64Bit()) "arm64-v8a" else "armeabi-v7a"

    fun load(moduleDir: String?, anonymous: Boolean = false): Boolean {
        if (loaded) return true
        if (moduleDir == null) {
            Logx.e("module dir unavailable, cannot load the native library")
            return false
        }
        val lib = File(File(File(moduleDir, "lib"), abiFolder()), LIB_NAME)
        if (!lib.exists()) {
            Logx.e("$LIB_NAME missing at ${lib.path}")
            return false
        }
        if (anonymous) {
            loaded = loadAnonymous(lib)
            return loaded
        }
        return try {
            System.load(lib.path)
            loaded = true
            true
        } catch (t: Throwable) {
            Logx.e("$LIB_NAME did not load", t)
            false
        }
    }

    private fun loadAnonymous(lib: File): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            Logx.i("no memfd before Android 11, $LIB_NAME stays unloaded in apps")
            return false
        }
        val pfd = try {
            val fd = Os.memfd_create(MEMFD_NAME, 0)
            try {
                ParcelFileDescriptor.dup(fd)
            } finally {
                Os.close(fd)
            }
        } catch (t: Throwable) {
            Logx.e("memfd_create failed", t)
            return false
        }
        return try {
            val bytes = lib.readBytes()
            var off = 0
            while (off < bytes.size) off += Os.write(pfd.fileDescriptor, bytes, off, bytes.size - off)
            val path = "/proc/self/fd/${pfd.fd}"
            System.load(path)
            Native.pinSelf(path)
        } catch (t: Throwable) {
            Logx.e("$LIB_NAME did not load from memory", t)
            false
        } finally {
            runCatching { pfd.close() }
        }
    }
}
