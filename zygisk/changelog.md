## 2.2.8
- Soft reboots no longer turn the hooks off (#24)
- A soft reboot no longer leaves one more helper process running
- Diagnostics: "active since" counts from the last system start, also after a soft reboot

## 2.2.7
- The zip installs the manager; the action button reinstalls it if missing
- The in-app hook loads from memory, nothing from the module folder is mapped
- sys.usb.config keeps its real functions minus adb in covered apps
- USB_STATE masked for manifest receivers on Android 8-13
- The prop mask waits out a system restart and retries a failed restore
- Cover every app leaves SystemUI alone
- Xposed: rechecks the hook after a restart, stops leftover waiters, reports root failures
- Manager: switches wait for the config, default config button, kill switch reports failures, TalkBack labels
- Config keys from newer versions survive a save

## 2.2.6
- Fixes a crash at boot next to Vector or another module that hooks the same Android function (#19)
- USB debugging no longer turns itself off after a soft reboot or a system crash
- The boot guard also catches a crash that starts after boot, and no longer reboots a slow phone once the hooks are off
- Fixes a rare crash when a call arrives while a settings or broadcast hook goes live
- Covers query forms that still showed the real settings, and 32-bit apps
- Android 10 and 11: hides the notification and masks USB_STATE
- Manager: a fast change can no longer save an older list over a newer one, the kill switch survives a pending update
- The USB_STATE mask follows its switch without a reboot
- No more crash report at each boot on FinaSU

## 2.2.5
- Fixes the Duck Detector JDWP contradiction (#17): init.svc.adbd stays real while adbd answers
- Hide the adbd sockets works live, adbd gets its socket back when turned off
- Framework mode on by default; prop mask only once an app is covered
- Masks drop adb from the real USB function list
- Boot guard on system_server restarts, with the reason on the module card
- Manager: cause-specific status, reboot button, real values, bug report, version drift warning

## 2.2.4
- Settings caches refresh on Android 17
- Pause, the spoof switch and the prop mask apply live, with the real props restored
- One prop worker survives the root manager rerunning service scripts
- Boot guard no longer trips while the module is disabled
- Real generation indices on spoofed reads; refused reads stay refused
- Update channel for root managers

## 2.2.3
- Checks for the jdwp holder once per boot
