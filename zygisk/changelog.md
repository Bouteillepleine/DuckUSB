## 2.2.6
- Fixes a crash at boot next to Vector or another module that hooks the same Android function (#19)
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
