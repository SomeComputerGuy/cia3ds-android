/* SPDX-License-Identifier: GPL-3.0-only */

#pragma once

#include <atomic>
#include <mutex>

/* Set by nativeCancel, cleared by nativeClearCancel, polled between
 * steps by the job entry points (nativeDecryptCia, nativeProcessNds)
 * and by nativeNdsInfo's slow (staging/extraction) paths, which poll
 * it alongside their own per-call sniff token (jni_util.h
 * CancelPoller: set in Kotlin from invokeOnCompletion of a bare
 * child job of the sniff caller, never via this flag, so a cancelled sniff cannot
 * poison a job queued behind it). Kotlin
 * clears it under nativeJobMutex immediately before the native call
 * -- in runNative for the jobs, and in ndsInfo for the sniff (whose
 * wrapper bypasses runNative) -- so a cancel pressed while no job
 * was running, or left over from a cancelled job, never poisons the
 * next caller, and a stop pressed for a job queued on
 * g_process_mutex behind a preview or sniff is not lost to an
 * entry-point clear after the lock. No native entry point clears it
 * itself; nativePreview never clears or polls it. Defined in
 * cia3ds_jni.cpp. */
extern std::atomic<bool> g_cancel;

/* Serializes the entry points that run a job or extract/preview with
 * ctrtool (nativeDecryptCia, nativeProcessNds, nativePreview): they
 * share g_cancel, the process-global stdout/stderr redirection in
 * StdoutCapture, and fixed staging dirs under tmpDir. nativeCancel
 * never takes it (it only stores to the atomic, so it can interrupt
 * a running job). The slow (staging/extraction) paths of
 * nativeNdsInfo -- the pipe staging and the TWL extraction -- take
 * the lock likewise; only the pread sniff of a regular fd (and the
 * prefix tests nativeIsTwlCia/nativeIsNdsRomPrefix) touch none of
 * that state and stay lock-free.
 * Defined in cia3ds_jni.cpp. */
extern std::mutex g_process_mutex;
