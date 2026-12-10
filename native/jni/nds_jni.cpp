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
#include <android/log.h>

#include <atomic>
#include <cerrno>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <cstdarg>
#include <dirent.h>
#include <mutex>
#include <sys/stat.h>
#include <unistd.h>
#include <string>
#include <vector>

#include "cancel_flag.h"
#include "copy_file.h"
#include "metadata_sniff.h"
#include "nds_core.h"
#include "twl_cia.h"

#define LOG_TAG "cia3ds-jni"
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace {

/* One conversion at a time: the shared g_cancel flag and the fixed
 * "nds-work" staging dir under tmpDir are not safe to share between
 * concurrent calls (the app runs one job at a time anyway). The
 * secure-area globals are serialized in the core on top of this. */
std::mutex process_mutex;

/* The banner icon decoded from the SRL by the last TWL nativeNdsInfo
 * extraction, keyed by the TMD content-0 SHA-256 hex. nativeNdsIcon
 * answers a TWL CIA from this cache instead of extracting the SRL a
 * second time just for the icon; the key is the extracted content's
 * own hash, so a different CIA can never be served this icon (at
 * worst the cache has moved on and the card stays text-only). One
 * entry only: the icon is 4 KiB and ndsInfo() asks info-then-icon
 * back to back on the same fd. */
std::mutex icon_cache_mutex;
std::string icon_cache_key;
bool icon_cache_has_icon = false;
uint32_t icon_cache_pixels[32 * 32];

void cache_twl_icon(const std::string &key, const uint32_t *pixels, bool has_icon) {
    if (key.empty()) return;
    std::lock_guard<std::mutex> lock(icon_cache_mutex);
    icon_cache_key = key;
    icon_cache_has_icon = has_icon;
    if (has_icon) memcpy(icon_cache_pixels, pixels, sizeof(icon_cache_pixels));
}

bool cached_twl_icon(const std::string &key, uint32_t *pixels) {
    if (key.empty()) return false;
    std::lock_guard<std::mutex> lock(icon_cache_mutex);
    if (icon_cache_key != key || !icon_cache_has_icon) return false;
    memcpy(pixels, icon_cache_pixels, sizeof(icon_cache_pixels));
    return true;
}

struct ProgressReporter {
    JNIEnv *env;
    jobject callback;
    jmethodID onProgress;

    void post(int percent, const std::string &msg) const {
        if (!callback || !onProgress) return;
        jstring jmsg = env->NewStringUTF(msg.c_str());
        if (!jmsg) {
            if (env->ExceptionCheck()) env->ExceptionClear();
            return;
        }
        env->CallVoidMethod(callback, onProgress, (jint)percent, jmsg);
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
        }
        env->DeleteLocalRef(jmsg);
    }
};

struct LogSink {
    JNIEnv *env;
    jobject callback;
    jmethodID onLine;

    void emit(const std::string &line) const {
        __android_log_print(ANDROID_LOG_INFO, LOG_TAG, "%s", line.c_str());
        if (!callback || !onLine) return;
        jstring jline = env->NewStringUTF(line.c_str());
        if (!jline) {
            if (env->ExceptionCheck()) env->ExceptionClear();
            return;
        }
        env->CallVoidMethod(callback, onLine, jline);
        if (env->ExceptionCheck()) env->ExceptionClear();
        env->DeleteLocalRef(jline);
    }

    void emitf(const char *fmt, ...) const __attribute__((format(printf, 2, 3))) {
        char buf[1024];
        va_list ap;
        va_start(ap, fmt);
        vsnprintf(buf, sizeof(buf), fmt, ap);
        va_end(ap);
        emit(buf);
    }
};

bool make_dir_p(const std::string &path) {
    if (path.empty()) return true;
    if (mkdir(path.c_str(), 0700) == 0) return true;
    if (errno == EEXIST) return true;
    LOGE("mkdir %s failed: %s", path.c_str(), strerror(errno));
    return false;
}

bool rmtree(const std::string &path) {
    struct stat st;
    if (lstat(path.c_str(), &st) != 0) return errno == ENOENT;
    /* Never follow a symlink at the top: unlink it itself instead of
     * deleting the target's contents. */
    if (!S_ISDIR(st.st_mode)) return unlink(path.c_str()) == 0;
    DIR *d = opendir(path.c_str());
    if (!d) return errno == ENOENT;
    bool ok = true;
    struct dirent *e;
    while ((e = readdir(d)) != nullptr) {
        std::string name = e->d_name;
        if (name == "." || name == "..") continue;
        std::string sub = path + "/" + name;
        struct stat st;
        if (lstat(sub.c_str(), &st) == 0 && S_ISDIR(st.st_mode)) {
            ok = rmtree(sub) && ok;
        } else {
            if (unlink(sub.c_str()) != 0) ok = false;
        }
    }
    closedir(d);
    if (rmdir(path.c_str()) != 0) ok = false;
    return ok;
}

bool jstring_to_string(JNIEnv *env, jstring value, std::string &out) {
    if (!value) {
        out = "";
        return true;
    }
    const char *c = env->GetStringUTFChars(value, nullptr);
    if (!c) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        return false;
    }
    out = c;
    env->ReleaseStringUTFChars(value, c);
    return true;
}

jstring new_string_or_empty(JNIEnv *env, const char *text) {
    jstring result = env->NewStringUTF(text);
    if (!result && env->ExceptionCheck()) {
        env->ExceptionClear();
        result = env->NewStringUTF("");
    }
    return result;
}

ProgressReporter progress_reporter(JNIEnv *env, jobject callback) {
    ProgressReporter progress{env, callback, nullptr};
    if (callback) {
        jclass cls = env->GetObjectClass(callback);
        if (!cls) {
            if (env->ExceptionCheck()) env->ExceptionClear();
            LOGE("GetObjectClass for onProgress failed");
            return progress;
        }
        progress.onProgress = env->GetMethodID(cls, "onProgress",
                                               "(ILjava/lang/String;)V");
        if (!progress.onProgress && env->ExceptionCheck()) {
            env->ExceptionClear();
            LOGE("GetMethodID onProgress failed");
        }
        env->DeleteLocalRef(cls);
    }
    return progress;
}

LogSink log_sink(JNIEnv *env, jobject callback) {
    LogSink sink{env, callback, nullptr};
    if (callback) {
        jclass cls = env->GetObjectClass(callback);
        if (!cls) {
            if (env->ExceptionCheck()) env->ExceptionClear();
            LOGE("GetObjectClass for onLine failed");
            return sink;
        }
        sink.onLine = env->GetMethodID(cls, "onLine", "(Ljava/lang/String;)V");
        if (!sink.onLine && env->ExceptionCheck()) {
            env->ExceptionClear();
            LOGE("GetMethodID onLine failed");
        }
        env->DeleteLocalRef(cls);
    }
    return sink;
}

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

} // namespace

extern "C" JNIEXPORT jstring JNICALL
Java_io_github_cia3ds_jni_Cia3ds_nativeNdsInfo(
    JNIEnv *env, jobject /*thiz*/, jint inFd,
    jstring jSeedDb, jstring jTmpDir) {
    /* A DSiWare (TWL) CIA reports the info of the SRL inside it, like
     * a cart dump of the same title would: stage the CIA, extract the
     * title (ctrtool --contents) and sniff the SRL. The seeddb/tmp
     * params are only touched on this branch. */
    SniffedMetadata meta;
    if (sniff_metadata_from_fd((int)inFd, meta) && meta.valid && meta.is_twl_cia) {
        std::lock_guard<std::mutex> lock(process_mutex);
        std::string seeddb_path;
        std::string tmp_dir;
        if (!jstring_to_string(env, jSeedDb, seeddb_path) ||
            !jstring_to_string(env, jTmpDir, tmp_dir)) {
            return new_string_or_empty(env, "");
        }
        std::string work = tmp_dir + "/nds-info-work";
        rmtree(work);
        struct WorkGuard {
            std::string p;
            ~WorkGuard() { if (!p.empty()) rmtree(p); }
        } work_guard{work};
        if (!make_dir_p(tmp_dir) || !make_dir_p(work)) {
            return new_string_or_empty(env, "");
        }
        /* The info sniff is not a cancellable job: pass no cancel
         * callback, so a stale g_cancel cannot make the sniff fail.
         * The flag stays set for the next nativeProcessNds, which
         * honours (and consumes) it. A job cancelled mid-run clears
         * the flag on return, so only a cancel pressed while no NDS
         * job was running reaches here. */
        std::string srl_path;
        int rc = extract_twl_srl((int)inFd, seeddb_path, work, meta,
                                 std::function<void(const std::string &)>(),
                                 std::function<void(int)>(),
                                 std::function<bool()>(), srl_path);
        if (rc != 0) return new_string_or_empty(env, "");
        NdsInfo info;
        int sniff_rc = nds_sniff_path(srl_path.c_str(), info);
        if (sniff_rc == 20 || info.family.empty()) {
            return new_string_or_empty(env, "");
        }
        /* Decode the banner icon now, while the extracted SRL is at
         * hand: nativeNdsIcon serves a TWL CIA from this cache
         * instead of extracting the title again. */
        uint32_t pixels[32 * 32];
        bool has_icon = nds_banner_icon_path(srl_path.c_str(), pixels);
        cache_twl_icon(meta.content0_sha256, pixels, has_icon);
        std::string text = nds_format_info(info) + "\ncontainer=twl-cia";
        return new_string_or_empty(env, text.c_str());
    }
    NdsInfo info;
    int sniff_rc = nds_sniff_fd((int)inFd, info);
    /* A truncated ROM with a valid header still reports what was found
     * (sniff filled the family); only a non-ROM / unreadable file gets "". */
    if (sniff_rc == 20 || info.family.empty()) {
        return new_string_or_empty(env, "");
    }
    return new_string_or_empty(env, nds_format_info(info).c_str());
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

extern "C" JNIEXPORT jint JNICALL
Java_io_github_cia3ds_jni_Cia3ds_nativeProcessNds(
    JNIEnv *env, jobject /*thiz*/,
    jint inFd, jint outFd,
    jstring jTmpDir, jstring jSeedDb, jstring jOriginalName, jint ops,
    jobject progressCallback, jobject logCallback) {

    std::lock_guard<std::mutex> lock(process_mutex);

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

    struct LocalFrameGuard {
        JNIEnv *e;
        LocalFrameGuard(JNIEnv *e, jint cap) : e(e) { e->PushLocalFrame(cap); }
        ~LocalFrameGuard() { e->PopLocalFrame(nullptr); }
    } _frame{env, 64};

    sink.emitf("== cia3ds: process NDS %s (ops=%d) ==",
               orig_name.c_str(), (int)ops);

    /* A cancel pressed just before this job started belongs to this
     * job: honour it (and consume the flag) instead of dropping it. */
    if (g_cancel.exchange(false, std::memory_order_relaxed)) {
        sink.emit("Cancelled by user.");
        return 13;
    }
    /* A cancel of this job is consumed here: clear the flag on every
     * return below, so a cancelled job cannot poison the next one
     * (which would otherwise honour the stale flag at the exchange
     * above and stop at once). */
    struct CancelClearGuard {
        ~CancelClearGuard() { g_cancel.store(false, std::memory_order_relaxed); }
    } cancel_clear_guard;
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
    struct WorkGuard {
        std::string p;
        ~WorkGuard() { if (!p.empty()) rmtree(p); }
    } work_guard{work};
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
    NdsOutcome outcome;
    int rc = nds_process_staged(staged.c_str(), (int)ops,
                                core_log, core_progress, cancelled, &outcome);
    if (rc == 13) {
        sink.emit("Cancelled by user.");
        return 13;
    }
    if (rc != 0) {
        return rc;
    }

    sink.emitf("META: family=%s", info.family.c_str());
    sink.emitf("META: secure=%s", outcome.secure.c_str());
    sink.emitf("META: modcrypt=%s", outcome.modcrypt.c_str());
    sink.emitf("META: trimmed=%d", outcome.trimmed ? 1 : 0);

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

/* The 32x32 banner icon as ARGB8888 ints, row-major, or null when the
 * ROM has none in bounds. The fd is read from offset 0 (pread) and
 * left alone, like nativeNdsInfo. A DSiWare (TWL) CIA has no banner
 * at its own fd offset, so its icon comes from the cache the
 * preceding nativeNdsInfo extraction filled (keyed by the TMD
 * content-0 hash); a cache miss yields null rather than extracting
 * the SRL again. ndsInfo() always asks for the info first, on the
 * same fd, so the normal flow hits. */
extern "C" JNIEXPORT jintArray JNICALL
Java_io_github_cia3ds_jni_Cia3ds_nativeNdsIcon(
    JNIEnv *env, jobject /*thiz*/, jint inFd) {
    uint32_t pixels[32 * 32];
    SniffedMetadata meta;
    bool ok;
    if (sniff_metadata_from_fd((int)inFd, meta) && meta.valid && meta.is_twl_cia) {
        ok = cached_twl_icon(meta.content0_sha256, pixels);
    } else {
        ok = nds_banner_icon_fd((int)inFd, pixels);
    }
    if (!ok) return nullptr;
    jintArray out = env->NewIntArray(32 * 32);
    if (!out) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        return nullptr;
    }
    env->SetIntArrayRegion(out, 0, 32 * 32, (jint *)pixels);
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        env->DeleteLocalRef(out);
        return nullptr;
    }
    return out;
}
