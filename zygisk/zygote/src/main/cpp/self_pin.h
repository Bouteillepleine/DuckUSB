#pragma once

#include <atomic>
#include <dlfcn.h>

inline const char *&pin_self_error() {
    static const char *err = nullptr;
    return err;
}

inline std::atomic<bool> &pin_self_done() {
    static std::atomic<bool> done{false};
    return done;
}

inline bool pin_self_at(const char *path) {
    if (pin_self_done().load()) return true;
    if (path != nullptr && dlopen(path, RTLD_NOW | RTLD_NODELETE) != nullptr) {
        pin_self_done().store(true);
        return true;
    }
    const char *e = dlerror();
    pin_self_error() = e != nullptr ? e : "dlopen failed";
    return false;
}

inline bool pin_self() {
    if (pin_self_done().load()) return true;
    Dl_info info{};
    if (dladdr(reinterpret_cast<const void *>(&pin_self), &info) == 0 || info.dli_fname == nullptr) {
        pin_self_error() = "dladdr gave no path for this image";
        return false;
    }
    return pin_self_at(info.dli_fname);
}
