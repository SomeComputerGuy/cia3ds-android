#include <jni.h>

#include <string>
#include <vector>

#include "archive_core.h"

/* JNI glue for ArchiveNative (RESEARCH section 7): all archive work
 * is in archive_core; this marshals results and the callback. Names
 * and prefixes cross as byte arrays (never NewStringUTF on archive
 * bytes); error text is made plain ASCII for the log. Exceptions
 * from callback methods become CANCELLED/IO_ERROR and are cleared,
 * so the call site sees a result, never a stray throw. */

namespace {

struct NullCallbacks : ArchiveCallbacks {
    int prefixBytesFor(const std::string &) override { return 0; }
    bool keepGoing(int64_t) override { return true; }
};

struct JniCallbacks : ArchiveCallbacks {
    JNIEnv *env = nullptr;
    jobject callback = nullptr;
    jmethodID prefixMid = nullptr;
    jmethodID keepMid = nullptr;
    bool prefixFailed = false;
    bool keepFailed = false;

    int prefixBytesFor(const std::string &name) override {
        jbyteArray arr = env->NewByteArray((jsize)name.size());
        if (arr == nullptr) {
            prefixFailed = true;
            if (env->ExceptionCheck()) env->ExceptionClear();
            return 0;
        }
        if (!name.empty())
            env->SetByteArrayRegion(arr, 0, (jsize)name.size(), (const jbyte *)name.data());
        jint want = env->CallIntMethod(callback, prefixMid, arr);
        env->DeleteLocalRef(arr);
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
            prefixFailed = true;
            return 0;
        }
        return (int)want;
    }

    bool keepGoing(int64_t bytesDone) override {
        jboolean ok = env->CallBooleanMethod(
            callback, keepMid, (jlong)bytesDone);
        if (env->ExceptionCheck()) { env->ExceptionClear(); keepFailed = true; return false; }
        return ok == JNI_TRUE;
    }
};

/* libarchive messages are ASCII except for any file name embedded
 * in them; pass only printable ASCII to NewStringUTF. */
std::string ascii_only(const std::string &text) {
    std::string out = text;
    for (char &c : out) {
        unsigned char u = (unsigned char)c;
        if (u < 0x20 || u >= 0x7f) c = '?';
    }
    return out;
}

bool setup_callbacks(JNIEnv *env, jobject callback, JniCallbacks &out) {
    jclass cls = env->GetObjectClass(callback);
    if (cls == nullptr) return false;
    out.prefixMid = env->GetMethodID(cls, "prefixBytesFor", "([B)I");
    out.keepMid = env->GetMethodID(cls, "keepGoing", "(J)Z");
    env->DeleteLocalRef(cls);
    if (out.prefixMid == nullptr || out.keepMid == nullptr) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        return false;
    }
    out.env = env;
    out.callback = callback;
    return true;
}

jstring message_string(JNIEnv *env, const std::string &message) {
    if (message.empty()) return nullptr;
    return env->NewStringUTF(ascii_only(message).c_str());
}

jobject make_scan_result(JNIEnv *env, const ArchiveScanOutcome &outcome) {
    jclass cls = env->FindClass("io/github/cia3ds/jni/ArchiveScanResult");
    if (cls == nullptr) return nullptr;
    jobject result = env->NewObject(cls, env->GetMethodID(cls, "<init>", "()V"));
    if (result == nullptr) {
        env->DeleteLocalRef(cls);
        return nullptr;
    }
    auto set_long = [&](const char *field, jlong value) {
        env->SetLongField(result, env->GetFieldID(cls, field, "J"), value);
    };
    auto set_string = [&](const char *field, const std::string &value) {
        jstring js = message_string(env, value);
        if (js != nullptr) {
            env->SetObjectField(result,
                                env->GetFieldID(cls, field, "Ljava/lang/String;"),
                                js);
            env->DeleteLocalRef(js);
        }
    };
    env->SetIntField(result, env->GetFieldID(cls, "status", "I"),
                     (jint)outcome.status);
    set_string("message", outcome.message);
    set_string("format", outcome.format);
    set_long("neededBytes", (jlong)outcome.neededBytes);
    set_long("limitBytes", (jlong)outcome.limitBytes);

    if (outcome.status == ArchiveStatus::OK) {
        jclass byteArrayCls = env->FindClass("[B");
        jsize count = (jsize)outcome.entries.size();
        jobjectArray names = env->NewObjectArray(count, byteArrayCls, nullptr);
        jobjectArray prefixes =
            env->NewObjectArray(count, byteArrayCls, nullptr);
        jlongArray sizes = env->NewLongArray(count);
        std::vector<jlong> sizeValues;
        sizeValues.reserve(outcome.entries.size());
        for (size_t i = 0; i < outcome.entries.size(); i++) {
            const ArchiveEntryInfo &entry = outcome.entries[i];
            auto put_bytes = [&](jobjectArray arr, const std::string &bytes) {
                jbyteArray item = env->NewByteArray((jsize)bytes.size());
                if (item != nullptr) {
                    if (!bytes.empty())
                        env->SetByteArrayRegion(item, 0, (jsize)bytes.size(),
                                                (const jbyte *)bytes.data());
                    env->SetObjectArrayElement(arr, (jsize)i, item);
                    env->DeleteLocalRef(item);
                }
            };
            put_bytes(names, entry.name);
            if (entry.hasPrefix) {
                put_bytes(prefixes,
                          entry.prefix.empty()
                              ? std::string()
                              : std::string((const char *)entry.prefix.data(),
                                            entry.prefix.size()));
            }
            sizeValues.push_back((jlong)entry.size);
        }
        if (count > 0) {
            env->SetLongArrayRegion(sizes, 0, count, sizeValues.data());
        }
        env->SetObjectField(result, env->GetFieldID(cls, "names", "[[B"), names);
        env->SetObjectField(result, env->GetFieldID(cls, "prefixes", "[[B"),
                            prefixes);
        env->SetObjectField(result, env->GetFieldID(cls, "sizes", "[J"), sizes);
        env->DeleteLocalRef(names);
        env->DeleteLocalRef(prefixes);
        env->DeleteLocalRef(sizes);
        env->DeleteLocalRef(byteArrayCls);
    }
    env->DeleteLocalRef(cls);
    return result;
}

jobject make_extract_result(JNIEnv *env,
                            const ArchiveExtractOutcome &outcome) {
    jclass cls = env->FindClass("io/github/cia3ds/jni/ArchiveExtractResult");
    if (cls == nullptr) return nullptr;
    jobject result = env->NewObject(cls, env->GetMethodID(cls, "<init>", "()V"));
    if (result == nullptr) {
        env->DeleteLocalRef(cls);
        return nullptr;
    }
    auto set_long = [&](const char *field, jlong value) {
        env->SetLongField(result, env->GetFieldID(cls, field, "J"), value);
    };
    auto set_string = [&](const char *field, const std::string &value) {
        jstring js = message_string(env, value);
        if (js != nullptr) {
            env->SetObjectField(result,
                                env->GetFieldID(cls, field, "Ljava/lang/String;"),
                                js);
            env->DeleteLocalRef(js);
        }
    };
    env->SetIntField(result, env->GetFieldID(cls, "status", "I"),
                     (jint)outcome.status);
    set_string("message", outcome.message);
    set_long("neededBytes", (jlong)outcome.neededBytes);
    set_long("limitBytes", (jlong)outcome.limitBytes);
    set_long("bytes", (jlong)outcome.bytes);
    env->DeleteLocalRef(cls);
    return result;
}

}  // namespace

/* @JvmStatic in object ArchiveNative: the second argument is the
 * class, not an instance. */
extern "C" JNIEXPORT jobject JNICALL
Java_io_github_cia3ds_jni_ArchiveNative_nativeScan(JNIEnv *env, jclass,
                                                  jint fd, jobject callback) {
    JniCallbacks jniCb;
    NullCallbacks nullCb;
    ArchiveCallbacks *cb = &nullCb;
    if (callback != nullptr && setup_callbacks(env, callback, jniCb)) {
        cb = &jniCb;
    }
    ArchiveLimits limits;
    ArchiveScanOutcome outcome =
        archive_scan_fd((int)fd, std::string(), *cb, limits);
    if (jniCb.keepFailed) {
        outcome.status = ArchiveStatus::CANCELLED;
        outcome.entries.clear();
        outcome.message.clear();
    } else if (jniCb.prefixFailed) {
        outcome.status = ArchiveStatus::IO_ERROR;
        outcome.entries.clear();
        outcome.message.clear();
    }
    return make_scan_result(env, outcome);
}

extern "C" JNIEXPORT jobject JNICALL
Java_io_github_cia3ds_jni_ArchiveNative_nativeExtract(
    JNIEnv *env, jclass, jint fd, jint entryIndex, jlong expectedSize,
    jint outFd, jobject callback) {
    JniCallbacks jniCb;
    NullCallbacks nullCb;
    ArchiveCallbacks *cb = &nullCb;
    if (callback != nullptr && setup_callbacks(env, callback, jniCb)) {
        cb = &jniCb;
    }
    ArchiveLimits limits;
    ArchiveExtractOutcome outcome = archive_extract_fd(
        (int)fd, (int)entryIndex, (int64_t)expectedSize, (int)outFd, *cb,
        limits);
    if (jniCb.keepFailed) {
        outcome.status = ArchiveStatus::CANCELLED;
        outcome.message.clear();
    } else if (jniCb.prefixFailed) {
        outcome.status = ArchiveStatus::IO_ERROR;
        outcome.message.clear();
    }
    return make_extract_result(env, outcome);
}
