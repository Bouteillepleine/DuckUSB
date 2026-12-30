# DuckUSB

**English** | [简体中文](README_zh.md)

[![Build APK](https://github.com/Bouteillepleine/DuckUSB/actions/workflows/build.yml/badge.svg)](https://github.com/Bouteillepleine/DuckUSB/actions/workflows/build.yml)

Apps read USB debugging, wireless debugging and Developer Options as OFF while they stay ON. The "USB debugging enabled" notification is hidden.

If DuckUSB works well on your phone, a ⭐ star on this repo helps other people find it. Telling a friend helps too. Thank you!

## Which variant?

| | Xposed | Zygisk |
|---|---|---|
| Needs | LSPosed or Vector (libxposed API 101+) | KernelSU, APatch or Magisk with a Zygisk implementation |
| Install | APK. Enable in LSPosed, tick `System Framework` (`system`), reboot. | Flash the zip (it installs the manager), reboot. |
| Covers | Every app | Apps you choose, or every app |
| Socket hiding | No | Opt-in |

Install one, never both. Remove the other variant and reboot before switching.

## How

One hook in `system_server` on the settings provider's `call` and `query`, rewritten per caller uid. Nothing is injected into the fooled apps, unless the Zygisk "Mask the USB function list" switch is on. Uids below 10000 and the OS file-transfer components read the truth, so adb, MTP and the Settings toggle keep working.

| | |
|---|---|
| `adb_enabled`, `adb_wifi_enabled`, `development_settings_enabled` | `0` |
| `persist.sys.usb.config`, `sys.usb.state` | `adb` dropped in the property area only; the persisted value survives reboot |
| USB debugging notification | swallowed, boot-time one cancelled |
| `USB_STATE` broadcast | `adb` dropped for covered apps, both the sticky copy and live deliveries |
| `/dev/socket/adbd`, `@jdwp-control` | Zygisk, opt-in: node removed and name held, so connects fail like a stopped adbd. Debugger attach stops working. |

## Build

```
git submodule update --init
git -C zygisk/external/LSPlant submodule update --init lsplant/src/main/jni/external/dex_builder
git -C zygisk/external/LSPlant/lsplant/src/main/jni/external/dex_builder submodule update --init external/parallel_hashmap
./gradlew :app:assembleRelease            # Xposed APK
./gradlew :zygisk:zygote:assembleRelease  # Zygisk module zip, manager APK inside
```

JDK 21; Zygisk needs NDK 29, CMake 3.31.6 and the `patch` tool. Unsigned without signing material. `gradle.properties` names a local JDK, set your own with `-Dorg.gradle.java.home=PATH`.

## Releases

Tags `xposed-vX.Y.Z` and `zygisk-vX.Y.Z` publish each variant independently.

## License

GPL-3.0 © XxxY
