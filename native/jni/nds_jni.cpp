/* JNI surface for NDS/DSi ROMs. The actual transforms live in
 * patch/nds_core.cpp (shared with the host test driver); this file is
 * the staging/progress/log plumbing around them, mirroring
 * cia3ds_jni.cpp. Return codes (0 ok, 13 cancelled,
 * 20 not an NDS/DSi ROM, 21 op not applicable, 22 IO error,
 * 23 secure-area verification failed). */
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
#include "nds_core.h"

#define LOG_TAG "cia3ds-jni"
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace {

/* One conversion at a time: the shared g_cancel flag and the fixed
 * "nds-work" staging dir under tmpDir are not safe to share between
 * concurrent calls (the app runs one job at a time anyway). The
 * secure-area globals are serialized in the core on top of this. */
std::mutex process_mutex;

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

} // namespace

extern "C" JNIEXPORT jstring JNICALL
Java_io_github_cia3ds_jni_Cia3ds_nativeNdsInfo(
    JNIEnv *env, jobject /*thiz*/, jint inFd) {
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
Java_io_github_cia3ds_jni_Cia3ds_nativeProcessNds(
    JNIEnv *env, jobject /*thiz*/,
    jint inFd, jint outFd,
    jstring jTmpDir, jstring jOriginalName, jint ops,
    jobject progressCallback, jobject logCallback) {

    std::lock_guard<std::mutex> lock(process_mutex);

    std::string tmp_dir;
    std::string orig_name;
    if (!jstring_to_string(env, jTmpDir, tmp_dir) ||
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
    auto cancelled = []() -> bool {
        return g_cancel.load(std::memory_order_relaxed);
    };

    progress.post(2, "Reading metadata");
    NdsInfo info;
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
    std::string staged = work + "/input.nds";

    progress.post(5, "Staging input");
    auto staging_progress = [&](int pct) {
        progress.post(5 + pct * 35 / 100, "Staging input");
    };
    if (!nds_copy_fd_to_path((int)inFd, staged.c_str(),
                             staging_progress, cancelled)) {
        if (cancelled()) {
            sink.emit("Cancelled by user.");
            return 13;
        }
        sink.emit("ERR: failed to stage input (out of storage?)");
        return 22;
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
    if (!nds_copy_path_to_fd(staged.c_str(), (int)outFd, 0,
                             saving_progress, cancelled)) {
        if (cancelled()) {
            sink.emit("Cancelled by user.");
            return 13;
        }
        sink.emit("ERR: writing the output failed (out of storage?)");
        return 22;
    }

    progress.post(100, "Done");
    return 0;
}
