# Xposed entry point (named in assets/xposed_init) must be kept.
-keep class com.strawing.duckusb.DuckUSBModule { *; }
-keepnames class com.strawing.duckusb.** { *; }
