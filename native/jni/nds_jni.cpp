/* JNI surface for NDS/DSi ROMs. The actual transforms live in
 * patch/nds_core.cpp (shared with the host test driver); this file is
 * the staging/progress/log plumbing around them, mirroring
 * cia3ds_jni.cpp. Return codes (0 ok, 13 cancelled,
 * 20 not an NDS/DSi ROM, 21 op not applicable, 22 IO error,
 * 23 secure-area verification failed, 24 DSiWare CIA extraction or
 * TMD hash verification failed). A DSiWare (TWL) CIA input is
 * extracted to its SRL first (twl_cia.cpp) and then handled exactly
 * like that cart dump. */
#include <jni.h>

#include <atomic>
#include <cerrno>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <mutex>
#include <string>
#include <vector>

#include "cancel_flag.h"
#include "copy_file.h"
#include "jni_util.h"
#include "metadata_sniff.h"
#include "nds_core.h"
#include "twl_cia.h"

namespace {

/* Jobs are serialized on g_process_mutex (cancel_flag.h), shared
 * with the 3DS entry point; see there for what it guards. */

/* Stages a DSiWare (TWL) CIA fd under work (which must exist) and
 * extracts its SRL content there, verifying it against the TMD hash
 * in meta. On success srl_path holds work/content.srl. Return codes
 * match twl_cia_extract_srl (0, 13, 22, 24). */
int extract_twl_srl(int fd, const std::string &seeddb_path,
                    const std::string &work, const SniffedMetadata &meta,
                    const std::function<void(const std::string &)> &log,
                    const std::function<void(int)> &progress,
                    const std::function<bool()> &cancelled,
                    std::string &srl_path) {
    auto stage_progress = [&](int pct) {
        if (progress) progress(pct * 40 / 100);
    };
    CopyOutcome stage_out;
    CopyOptions stage_opts;
    stage_opts.progress = stage_progress;
    stage_opts.cancelled = cancelled;
    if (!copy_fd_to_path(fd, work + "/input.cia", stage_out, stage_opts)) {
        return stage_out.cancelled ? 13 : 22;
    }
    if (progress) progress(40);
    int rc = twl_cia_extract_srl(work + "/input.cia", seeddb_path, work,
                                 meta.content0_sha256, log, cancelled,
                                 srl_path);
    if (progress) progress(60);
    return rc;
}

/* Builds the Kotlin-side NdsInfoResult (text, icon) nativeNdsInfo
 * returns, so info and banner icon come back from the one call that
 * sniffed the ROM -- for a DSiWare CIA, from the one extraction that
 * call already made. */
jobject make_nds_info_result(JNIEnv *env, const std::string &text,
                             const uint32_t *pixels, bool has_icon) {
    jclass cls = env->FindClass("io/github/cia3ds/jni/Cia3ds$NdsInfoResult");
    if (!cls) return nullptr;
    jmethodID ctor = env->GetMethodID(cls, "<init>", "()V");
    jobject result = ctor ? env->NewObject(cls, ctor) : nullptr;
    if (!result) {
        env->DeleteLocalRef(cls);
        return nullptr;
    }
    jstring jtext = new_string_or_empty(env, text.c_str());
    jfieldID ft = env->GetFieldID(cls, "text", "Ljava/lang/String;");
    if (ft && jtext) env->SetObjectField(result, ft, jtext);
    if (jtext) env->DeleteLocalRef(jtext);
    if (has_icon) {
        jintArray arr = env->NewIntArray(32 * 32);
        if (arr) {
            env->SetIntArrayRegion(arr, 0, 32 * 32, (jint *)pixels);
            jfieldID fi = env->GetFieldID(cls, "icon", "[I");
            if (fi) env->SetObjectField(result, fi, arr);
            env->DeleteLocalRef(arr);
        } else if (env->ExceptionCheck()) {
            env->ExceptionClear();
        }
    }
    env->DeleteLocalRef(cls);
    return result;
}

} // namespace

extern "C" JNIEXPORT jobject JNICALL
Java_io_github_cia3ds_jni_Cia3ds_nativeNdsInfo(
    JNIEnv *env, jobject /*thiz*/, jint inFd,
    jstring jSeedDb, jstring jTmpDir) {
    /* A DSiWare (TWL) CIA reports the info of the SRL inside it, like
     * a cart dump of the same title would: stage the CIA, extract the
     * title (ctrtool --contents) and sniff the SRL. The seeddb/tmp
     * params are only touched on this branch. */
    SniffedMetadata meta;
    if (sniff_metadata_from_fd((int)inFd, meta) && meta.valid && meta.is_twl_cia) {
        std::lock_guard<std::mutex> lock(g_process_mutex);
        std::string seeddb_path;
        std::string tmp_dir;
        if (!jstring_to_string(env, jSeedDb, seeddb_path) ||
            !jstring_to_string(env, jTmpDir, tmp_dir)) {
            return nullptr;
        }
        std::string work = tmp_dir + "/nds-info-work";
        rmtree(work);
        WorkGuard work_guard{work};
        if (!make_dir_p(tmp_dir) || !make_dir_p(work)) {
            return nullptr;
        }
        /* The info sniff is not a cancellable job: pass no cancel
         * callback. Jobs clear g_cancel at start, so a stale flag
         * left by an earlier cancel cannot fail the sniff either. */
        std::string srl_path;
        int rc = extract_twl_srl((int)inFd, seeddb_path, work, meta,
                                 std::function<void(const std::string &)>(),
                                 std::function<void(int)>(),
                                 std::function<bool()>(), srl_path);
        if (rc != 0) return nullptr;
        NdsInfo info;
        int sniff_rc = nds_sniff_path(srl_path.c_str(), info);
        if (sniff_rc == 20 || info.family.empty()) {
            return nullptr;
        }
        /* Decode the banner icon now, while the extracted SRL is at
         * hand, and return it with the info: one extraction serves
         * both, so no second icon call or cache is needed. */
        uint32_t pixels[32 * 32];
        bool has_icon = nds_banner_icon_path(srl_path.c_str(), pixels);
        std::string text = nds_format_info(info) + "\ncontainer=twl-cia";
        return make_nds_info_result(env, text, pixels, has_icon);
    }
    NdsInfo info;
    int sniff_rc = nds_sniff_fd((int)inFd, info);
    /* A truncated ROM with a valid header still reports what was found
     * (sniff filled the family); only a non-ROM / unreadable file
     * gets null. */
    if (sniff_rc == 20 || info.family.empty()) {
        return nullptr;
    }
    uint32_t pixels[32 * 32];
    bool has_icon = nds_banner_icon_fd((int)inFd, pixels);
    return make_nds_info_result(env, nds_format_info(info), pixels, has_icon);
}

extern "C" JNIEXPORT jint JNICALL
Java_io_github_cia3ds_jni_Cia3ds_nativeIsTwlCia(
    JNIEnv *env, jobject /*thiz*/, jbyteArray jPrefix) {
    /* TWL test on a CIA prefix (see sniff_cia_twl_prefix): lets the UI
     * tell a DSiWare entry from a plain 3DS one without extracting the
     * whole entry first. */
    if (!jPrefix) return -1;
    jsize len = env->GetArrayLength(jPrefix);
    if (len <= 0) return -1;
    jbyte *bytes = env->GetByteArrayElements(jPrefix, nullptr);
    if (!bytes) return -1;
    int rc = sniff_cia_twl_prefix((const uint8_t *)bytes, (size_t)len);
    env->ReleaseByteArrayElements(jPrefix, bytes, JNI_ABORT);
    return rc;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_io_github_cia3ds_jni_Cia3ds_nativeIsNdsRomPrefix(
    JNIEnv *env, jobject /*thiz*/, jbyteArray jPrefix) {
    /* Header-only ROM test on a file prefix (nds_looks_like_rom_header):
     * lets the UI pick a save-as name template without sniffing the
     * whole file -- or, for a zip entry, extracting it first. */
    if (!jPrefix) return JNI_FALSE;
    jsize len = env->GetArrayLength(jPrefix);
    if (len <= 0) return JNI_FALSE;
    jbyte *bytes = env->GetByteArrayElements(jPrefix, nullptr);
    if (!bytes) return JNI_FALSE;
    bool ok = nds_looks_like_rom_header((const uint8_t *)bytes, (size_t)len);
    env->ReleaseByteArrayElements(jPrefix, bytes, JNI_ABORT);
    return ok ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT jint JNICALL
Java_io_github_cia3ds_jni_Cia3ds_nativeProcessNds(
    JNIEnv *env, jobject /*thiz*/,
    jint inFd, jint outFd,
    jstring jTmpDir, jstring jSeedDb, jstring jOriginalName, jint ops,
    jobject progressCallback, jobject logCallback) {

    std::lock_guard<std::mutex> lock(g_process_mutex);

    std::string tmp_dir;
    std::string seeddb_path;
    std::string orig_name;
    if (!jstring_to_string(env, jTmpDir, tmp_dir) ||
        !jstring_to_string(env, jSeedDb, seeddb_path) ||
        !jstring_to_string(env, jOriginalName, orig_name)) {
        return 22;
    }

    ProgressReporter progress = progress_reporter(env, progressCallback);
    LogSink sink = log_sink(env, logCallback);

    LocalFrameGuard _frame{env, 64};

    sink.emitf("== cia3ds: process NDS %s (ops=%d) ==",
               orig_name.c_str(), (int)ops);

    /* The one cancel rule, same as nativeDecryptCia: clear the flag
     * at job start. A cancel pressed while no job was running, or
     * left set by a cancelled job of either kind, is dropped here
     * instead of poisoning this job. */
    g_cancel.store(false, std::memory_order_relaxed);
    auto cancelled = []() -> bool {
        return g_cancel.load(std::memory_order_relaxed);
    };

    progress.post(2, "Reading metadata");
    /* A DSiWare (TWL) CIA is handled like the cart dump of the title
     * inside it: the SRL is extracted first (below), then the usual
     * NDS transforms run on it. Detection is the TMD title id's
     * TWL flag, before any ctrtool NCCH step. */
    SniffedMetadata meta;
    bool is_twl = sniff_metadata_from_fd((int)inFd, meta) && meta.valid && meta.is_twl_cia;
    NdsInfo info;
    if (!is_twl) {
        int sniff_rc = nds_sniff_fd((int)inFd, info);
        if (sniff_rc == 20) {
            sink.emit("ERR: not an NDS/DSi ROM");
            return 20;
        }
        if (sniff_rc != 0) {
            sink.emit("ERR: cannot read the input (short file?)");
            return 22;
        }
        sink.emitf("nds: family=%s title=%s gamecode=%s secure=%s modcrypt=%s "
                   "used=%llu file=%llu",
                   info.family.c_str(), info.title.c_str(), info.gamecode.c_str(),
                   info.secure.c_str(), info.modcrypt.c_str(),
                   (unsigned long long)info.used_size,
                   (unsigned long long)info.file_size);
    } else {
        sink.emitf("twl: DSiWare CIA title=%s version=%s",
                   meta.title_id.c_str(),
                   meta.title_version.empty() ? "0" : meta.title_version.c_str());
    }

    if (!make_dir_p(tmp_dir)) {
        sink.emitf("ERR: cannot create tmp dir %s", tmp_dir.c_str());
        return 22;
    }
    std::string work = tmp_dir + "/nds-work";
    rmtree(work);
    WorkGuard work_guard{work};
    if (!make_dir_p(work)) {
        sink.emitf("ERR: cannot create work dir %s", work.c_str());
        return 22;
    }
    std::string staged;
    if (is_twl) {
        progress.post(5, "Extracting DSiWare title");
        auto extract_progress = [&](int pct) {
            progress.post(5 + pct * 35 / 100, "Extracting DSiWare title");
        };
        int erc = extract_twl_srl((int)inFd, seeddb_path, work, meta,
                                  [&](const std::string &line) { sink.emit(line); },
                                  extract_progress, cancelled, staged);
        if (erc == 13) {
            sink.emit("Cancelled by user.");
            return 13;
        }
        if (erc != 0) {
            return erc;
        }
        int sniff_rc = nds_sniff_path(staged.c_str(), info);
        if (sniff_rc == 20 || info.family.empty()) {
            sink.emit("ERR: the title inside this CIA is not a DS/DSi ROM");
            return 20;
        }
        sink.emitf("META: title_id=%s", meta.title_id.c_str());
        sink.emitf("META: kind=TWL");
        sink.emitf("META: version=%s",
                   meta.title_version.empty() ? "0" : meta.title_version.c_str());
        sink.emitf("nds: family=%s title=%s gamecode=%s secure=%s modcrypt=%s "
                   "used=%llu file=%llu",
                   info.family.c_str(), info.title.c_str(), info.gamecode.c_str(),
                   info.secure.c_str(), info.modcrypt.c_str(),
                   (unsigned long long)info.used_size,
                   (unsigned long long)info.file_size);
    } else {
        staged = work + "/input.nds";
        progress.post(5, "Staging input");
        auto staging_progress = [&](int pct) {
            progress.post(5 + pct * 35 / 100, "Staging input");
        };
        CopyOutcome stage_out;
        CopyOptions stage_opts;
        stage_opts.progress = staging_progress;
        stage_opts.cancelled = cancelled;
        if (!copy_fd_to_path((int)inFd, staged, stage_out, stage_opts)) {
            if (stage_out.cancelled) {
                sink.emit("Cancelled by user.");
                return 13;
            }
            emit_copy_error(sink, "staging input to the working file",
                            stage_out, false);
            return 22;
        }
    }

    auto core_log = [&](const std::string &line) { sink.emit(line); };
    auto core_progress = [&](int pct) {
        progress.post(40 + pct * 45 / 100, "Processing");
    };
    int rc = nds_process_staged(staged.c_str(), (int)ops,
                                core_log, core_progress, cancelled, nullptr);
    if (rc == 13) {
        sink.emit("Cancelled by user.");
        return 13;
    }
    if (rc != 0) {
        return rc;
    }

    sink.emitf("META: family=%s", info.family.c_str());
    if (((int)ops & NDS_OP_TRIM) && !info.trim_available) {
        sink.emit("META: trim_actual=untrimmed");
    }

    progress.post(85, "Saving output");
    auto saving_progress = [&](int pct) {
        progress.post(85 + pct * 15 / 100, "Saving output");
    };
    CopyOutcome save_out;
    CopyOptions save_opts;
    save_opts.flush = true;
    save_opts.progress = saving_progress;
    save_opts.cancelled = cancelled;
    if (!copy_path_to_fd(staged, (int)outFd, save_out, save_opts)) {
        if (save_out.cancelled) {
            sink.emit("Cancelled by user.");
            return 13;
        }
        emit_copy_error(sink, "writing the output", save_out, true);
        return 22;
    }

    progress.post(100, "Done");
    return 0;
}
