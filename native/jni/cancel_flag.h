#pragma once

#include <atomic>

/* Set by nativeCancel, polled between steps by both JNI entry points.
 * Defined in cia3ds_jni.cpp. */
extern std::atomic<bool> g_cancel;
