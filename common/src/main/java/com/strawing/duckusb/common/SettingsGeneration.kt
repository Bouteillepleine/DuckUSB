package com.strawing.duckusb.common

import java.lang.reflect.Field

object SettingsGeneration {

    private const val TYPE_GLOBAL = 0
    private const val USER_SYSTEM = 0
    private const val DEVICE_DEFAULT = 0

    fun bump(provider: Any?, names: Collection<String> = Config.SPOOF_KEYS): Boolean {
        if (provider == null) return false
        return runCatching {
            val registry = field(provider, "mSettingsRegistry") ?: return false
            val generations = field(registry, "mGenerationRegistry") ?: return false
            val methods = generations.javaClass.declaredMethods.filter { it.name == "incrementGeneration" }
            val named = methods.firstOrNull {
                val p = it.parameterTypes
                p.size == 2 && p[0].isKeyType() && p[1] == String::class.java
            }
            val plain = methods.firstOrNull {
                val p = it.parameterTypes
                p.size == 1 && p[0].isKeyType()
            }
            val raw = globalKey(provider.javaClass.classLoader)
            val keyType = (named ?: plain)?.parameterTypes?.get(0)
            val key: Any = if (keyType == java.lang.Long.TYPE) raw else raw.toInt()
            val lock = field(provider, "mLock") ?: provider
            synchronized(lock) {
                when {
                    named != null -> {
                        named.isAccessible = true
                        for (name in names) named.invoke(generations, key, name)
                    }
                    plain != null -> {
                        plain.isAccessible = true
                        plain.invoke(generations, key)
                    }
                    else -> return false
                }
            }
            true
        }.getOrDefault(false)
    }

    private fun Class<*>.isKeyType() = this == Integer.TYPE || this == java.lang.Long.TYPE

    private fun globalKey(loader: ClassLoader?): Long = runCatching {
        val make = Class.forName("com.android.providers.settings.SettingsState", false, loader)
            .declaredMethods
            .first { m -> m.name == "makeKey" && m.parameterTypes.all { it == Integer.TYPE } }
            .apply { isAccessible = true }
        val args = arrayOf<Any>(TYPE_GLOBAL, USER_SYSTEM, DEVICE_DEFAULT).copyOf(make.parameterTypes.size)
        (make.invoke(null, *args) as Number).toLong()
    }.getOrDefault(TYPE_GLOBAL.toLong())

    private fun field(target: Any, name: String): Any? {
        var cls: Class<*>? = target.javaClass
        while (cls != null) {
            val current = cls
            val found: Field? = runCatching { current.getDeclaredField(name) }.getOrNull()
            if (found != null) return runCatching { found.apply { isAccessible = true }.get(target) }.getOrNull()
            cls = cls.superclass
        }
        return null
    }
}
