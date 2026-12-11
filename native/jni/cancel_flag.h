#pragma once

#include <atomic>
#include <mutex>

/* Set by nativeCancel, polled between steps by the job entry points
 * (nativeDecryptCia, nativeProcessNds). Every job clears it at start,
 * so a cancel pressed while no job was running -- or left over from a
 * cancelled job -- never poisons the next job. Defined in
 * cia3ds_jni.cpp. */
extern std::atomic<bool> g_cancel;

/* Serializes the entry points that run a job or extract/preview with
 * ctrtool (nativeDecryptCia, nativeProcessNds, nativePreview, the TWL
 * branch of nativeNdsInfo): they share g_cancel, the process-global
 * stdout/stderr redirection in StdoutCapture, and fixed staging dirs
 * under tmpDir. nativeCancel never takes it (it only stores to the
 * atomic, so it can interrupt a running job); the pure sniffs
 * (nativeIsTwlCia, nativeIsNdsRomPrefix, nativeVersion, the non-TWL
 * path of nativeNdsInfo) touch none of that state and stay lock-free.
 * Defined in cia3ds_jni.cpp. */
extern std::mutex g_process_mutex;
