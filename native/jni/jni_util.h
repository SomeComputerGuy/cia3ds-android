#pragma once

#include <jni.h>
#include <android/log.h>

#include <cerrno>
#include <cstdarg>
#include <cstdio>
#include <cstring>
#include <dirent.h>
#include <fcntl.h>
#include <string>
#include <sys/stat.h>
#include <unistd.h>

#include "log.h"

/* JNI plumbing shared by cia3ds_jni.cpp and nds_jni.cpp: the progress
 * and log callbacks, jstring conversion, and the staging-dir helpers.
 * Kept here so a fix to any of it lands once, in both entry points. */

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

inline ProgressReporter progress_reporter(JNIEnv *env, jobject callback) {
    ProgressReporter progress{env, callback, nullptr};
    if (callback) {
        jclass cls = env->GetObjectClass(callback);
        if (!cls) {
            if (env->ExceptionCheck()) env->ExceptionClear();
            __android_log_print(ANDROID_LOG_ERROR, "cia3ds-jni",
                                "GetObjectClass for onProgress failed");
            return progress;
        }
        progress.onProgress = env->GetMethodID(cls, "onProgress",
                                               "(ILjava/lang/String;)V");
        if (!progress.onProgress && env->ExceptionCheck()) {
            env->ExceptionClear();
            __android_log_print(ANDROID_LOG_ERROR, "cia3ds-jni",
                                "GetMethodID onProgress failed");
        }
        env->DeleteLocalRef(cls);
    }
    return progress;
}

struct LogSink : Log {
    JNIEnv *env;
    jobject callback;
    jmethodID onLine;

    void emit(const std::string &line) const override {
        __android_log_print(ANDROID_LOG_INFO, "cia3ds-jni", "%s", line.c_str());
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
};

inline LogSink log_sink(JNIEnv *env, jobject callback) {
    LogSink sink;
    sink.env = env;
    sink.callback = callback;
    sink.onLine = nullptr;
    if (callback) {
        jclass cls = env->GetObjectClass(callback);
        if (!cls) {
            if (env->ExceptionCheck()) env->ExceptionClear();
            __android_log_print(ANDROID_LOG_ERROR, "cia3ds-jni",
                                "GetObjectClass for onLine failed");
            return sink;
        }
        sink.onLine = env->GetMethodID(cls, "onLine", "(Ljava/lang/String;)V");
        if (!sink.onLine && env->ExceptionCheck()) {
            env->ExceptionClear();
            __android_log_print(ANDROID_LOG_ERROR, "cia3ds-jni",
                                "GetMethodID onLine failed");
        }
        env->DeleteLocalRef(cls);
    }
    return sink;
}

struct SeedFetcher {
    JNIEnv *env;
    jobject callback;
    jmethodID onFetch;

    std::string fetch(const std::string &tid_hex) const {
        std::string out;
        if (!callback || !onFetch) return out;
        jstring jtid = env->NewStringUTF(tid_hex.c_str());
        if (!jtid) {
            if (env->ExceptionCheck()) env->ExceptionClear();
            return out;
        }
        jbyteArray jbytes = (jbyteArray)env->CallObjectMethod(callback, onFetch, jtid);
        env->DeleteLocalRef(jtid);
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
            if (jbytes) env->DeleteLocalRef(jbytes);
            return out;
        }
        if (!jbytes) return out;
        jsize n = env->GetArrayLength(jbytes);
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
            env->DeleteLocalRef(jbytes);
            return out;
        }
        if (n > 0) {
            out.resize((size_t)n);
            env->GetByteArrayRegion(jbytes, 0, n, (jbyte *)out.data());
            if (env->ExceptionCheck()) {
                env->ExceptionClear();
                out.clear();
            }
        }
        env->DeleteLocalRef(jbytes);
        return out;
    }
};

/* Per-call sniff cancel token: the Kotlin side owns an atomic flag
 * set from invokeOnCompletion of a bare child job of the sniff
 * caller, and this poller asks it between chunks. Distinct from
 * g_cancel (the job
 * flag in cancel_flag.h): cancelling a sniff must not poison a job
 * queued behind it on g_process_mutex, so the sniff wrapper never
 * sets g_cancel -- the native side polls both. */
struct CancelPoller {
    JNIEnv *env;
    jobject callback;
    jmethodID isCancelled;

    bool cancelled() const {
        if (!callback || !isCancelled) return false;
        jboolean r = env->CallBooleanMethod(callback, isCancelled);
        if (env->ExceptionCheck()) env->ExceptionClear();
        return r == JNI_TRUE;
    }
};

inline CancelPoller cancel_poller(JNIEnv *env, jobject callback) {
    CancelPoller poller{env, callback, nullptr};
    if (callback) {
        jclass cls = env->GetObjectClass(callback);
        if (!cls) {
            if (env->ExceptionCheck()) env->ExceptionClear();
            __android_log_print(ANDROID_LOG_ERROR, "cia3ds-jni",
                                "GetObjectClass for isCancelled failed");
            return poller;
        }
        poller.isCancelled = env->GetMethodID(cls, "isCancelled", "()Z");
        if (!poller.isCancelled && env->ExceptionCheck()) {
            env->ExceptionClear();
            __android_log_print(ANDROID_LOG_ERROR, "cia3ds-jni",
                                "GetMethodID on isCancelled failed");
        }
        env->DeleteLocalRef(cls);
    }
    return poller;
}

inline SeedFetcher seed_fetcher(JNIEnv *env, jobject callback) {
    SeedFetcher fetcher{env, callback, nullptr};
    if (callback) {
        jclass cls = env->GetObjectClass(callback);
        if (!cls) {
            if (env->ExceptionCheck()) env->ExceptionClear();
            __android_log_print(ANDROID_LOG_ERROR, "cia3ds-jni",
                                "GetObjectClass for onFetch failed");
            return fetcher;
        }
        fetcher.onFetch = env->GetMethodID(cls, "onFetch", "(Ljava/lang/String;)[B");
        if (!fetcher.onFetch && env->ExceptionCheck()) {
            env->ExceptionClear();
            __android_log_print(ANDROID_LOG_ERROR, "cia3ds-jni",
                                "GetMethodID onFetch failed");
        }
        env->DeleteLocalRef(cls);
    }
    return fetcher;
}

inline bool make_dir_p(const std::string &path) {
    if (path.empty()) return true;
    if (mkdir(path.c_str(), 0700) == 0) return true;
    if (errno == EEXIST) return true;
    __android_log_print(ANDROID_LOG_ERROR, "cia3ds-jni", "mkdir %s failed: %s",
                        path.c_str(), strerror(errno));
    return false;
}

inline bool rmtree(const std::string &path) {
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

inline bool jstring_to_string(JNIEnv *env, jstring value, std::string &out) {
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

inline jstring new_string_or_empty(JNIEnv *env, const char *text) {
    jstring result = env->NewStringUTF(text);
    if (!result && env->ExceptionCheck()) {
        env->ExceptionClear();
        result = env->NewStringUTF("");
    }
    return result;
}

/* Removes the staging dir on scope exit. */
struct WorkGuard {
    std::string p;
    ~WorkGuard() { if (!p.empty()) rmtree(p); }
};

/* Prepares a staging work dir under tmp_dir for one job: clears any
 * stale work dir, then creates tmp_dir and work. A failed rmtree is
 * an error, not a silent reuse of the stale dir, and the result is
 * verified to be a directory. Declare the WorkGuard before calling
 * so a partial cleanup is still removed on failure. */
inline bool prepare_work_dir(const std::string &tmp_dir, const std::string &work) {
    if (!rmtree(work)) return false;
    if (!make_dir_p(tmp_dir) || !make_dir_p(work)) return false;
    struct stat st;
    return stat(work.c_str(), &st) == 0 && S_ISDIR(st.st_mode);
}

/* Closes an fd the caller opened itself on scope exit. */
struct FdGuard {
    int fd = -1;
    ~FdGuard() { if (fd >= 0) ::close(fd); }
};

/* Hands a tool a /proc/self/fd/<dup> path to inFd instead of a
 * staged copy, when inFd is a seekable regular file whose fd path
 * opens cleanly: the returned path works only while the dup (out
 * param) stays open -- park it in an FdGuard for the tool call.
 * Returns "" (out = -1) for pipes and anything non-seekable, where
 * the caller stages a copy instead. Opening the path is a fresh
 * open of the regular file at offset 0 (a new open file
 * description, sharing neither inFd's offset nor its advise
 * state), so a tool opening it reads from the start whatever
 * inFd's offset is -- and inFd's offset is left alone: the
 * seekability probe below only asks, it does not seek. */
inline std::string try_fd_path(int inFd, int &out_dup_fd) {
    out_dup_fd = -1;
    if (inFd < 0) return "";
    struct stat st;
    if (fstat(inFd, &st) != 0) return "";
    if (!S_ISREG(st.st_mode)) return "";
    if (lseek(inFd, 0, SEEK_CUR) == (off_t)-1) return "";
    int dup_fd = dup(inFd);
    char buf[64];
    snprintf(buf, sizeof(buf), "/proc/self/fd/%d", dup_fd);
    int probe = open(buf, O_RDONLY);
    if (probe < 0) {
        close(dup_fd);
        return "";
    }
    close(probe);
    out_dup_fd = dup_fd;
    return buf;
}

/* Borrowed elements of a jbyteArray prefix, released with JNI_ABORT on
 * scope exit. ok() is false for a null or empty array and when the
 * elements cannot be borrowed; len is the array length when ok(). */
struct ByteArrayGuard {
    JNIEnv *env = nullptr;
    jbyteArray arr = nullptr;
    jbyte *bytes = nullptr;
    jsize len = 0;
    bool ok() const { return bytes != nullptr; }
    ByteArrayGuard(JNIEnv *env_, jbyteArray arr_) : env(env_), arr(arr_) {
        if (!arr) return;
        len = env->GetArrayLength(arr);
        if (len <= 0) return;
        bytes = env->GetByteArrayElements(arr, nullptr);
    }
    ByteArrayGuard(const ByteArrayGuard &) = delete;
    ByteArrayGuard &operator=(const ByteArrayGuard &) = delete;
    ~ByteArrayGuard() {
        if (bytes) env->ReleaseByteArrayElements(arr, bytes, JNI_ABORT);
    }
};
