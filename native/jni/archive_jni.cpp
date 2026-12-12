// SPDX-License-Identifier: GPL-3.0-only
#include <jni.h>

#include <string>
#include <vector>

#include "archive_core.h"
#include "jni_util.h"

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
        bool failed = false;
        if (!name.empty()) {
            env->SetByteArrayRegion(arr, 0, (jsize)name.size(), (const jbyte *)name.data());
            failed = env->ExceptionCheck() == JNI_TRUE;
        }
        if (failed) {
            env->DeleteLocalRef(arr);
            env->ExceptionClear();
            prefixFailed = true;
            return 0;
        }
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
    if (cls == nullptr) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        return false;
    }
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
    return new_string_or_empty(env, ascii_only(message).c_str());
}

jobject make_scan_result(JNIEnv *env, const ArchiveScanOutcome &outcome) {
    jclass cls = env->FindClass("io/github/cia3ds/jni/ArchiveScanResult");
    if (cls == nullptr) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        return nullptr;
    }
    jmethodID ctor = env->GetMethodID(cls, "<init>", "()V");
    jfieldID fStatus = env->GetFieldID(cls, "status", "I");
    jfieldID fMessage = env->GetFieldID(cls, "message", "Ljava/lang/String;");
    jfieldID fNeeded = env->GetFieldID(cls, "neededBytes", "J");
    jfieldID fLimit = env->GetFieldID(cls, "limitBytes", "J");
    jfieldID fNames = env->GetFieldID(cls, "names", "[[B");
    jfieldID fPrefixes = env->GetFieldID(cls, "prefixes", "[[B");
    jfieldID fSizes = env->GetFieldID(cls, "sizes", "[J");
    if (ctor == nullptr || fStatus == nullptr || fMessage == nullptr ||
        fNeeded == nullptr || fLimit == nullptr || fNames == nullptr ||
        fPrefixes == nullptr || fSizes == nullptr) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        env->DeleteLocalRef(cls);
        return nullptr;
    }
    jobject result = env->NewObject(cls, ctor);
    if (result == nullptr) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        env->DeleteLocalRef(cls);
        return nullptr;
    }
    auto set_int = [&](jfieldID field, jint value) {
        env->SetIntField(result, field, value);
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
            return false;
        }
        return true;
    };
    auto set_long = [&](jfieldID field, jlong value) {
        env->SetLongField(result, field, value);
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
            return false;
        }
        return true;
    };
    auto set_string = [&](jfieldID field, const std::string &value) {
        jstring js = message_string(env, value);
        if (js == nullptr) {
            if (!env->ExceptionCheck()) return true;
            env->ExceptionClear();
            return false;
        }
        env->SetObjectField(result, field, js);
        bool failed = env->ExceptionCheck() == JNI_TRUE;
        env->DeleteLocalRef(js);
        if (failed) env->ExceptionClear();
        return !failed;
    };
    if (!set_int(fStatus, (jint)outcome.status) ||
        !set_string(fMessage, outcome.message) ||
        !set_long(fNeeded, (jlong)outcome.neededBytes) ||
        !set_long(fLimit, (jlong)outcome.limitBytes)) {
        env->DeleteLocalRef(result);
        env->DeleteLocalRef(cls);
        return nullptr;
    }

    if (outcome.status == ArchiveStatus::OK) {
        jclass byteArrayCls = env->FindClass("[B");
        jsize count = (jsize)outcome.entries.size();
        jobjectArray names = nullptr;
        jobjectArray prefixes = nullptr;
        jlongArray sizes = nullptr;
        if (byteArrayCls != nullptr) {
            names = env->NewObjectArray(count, byteArrayCls, nullptr);
            prefixes = env->NewObjectArray(count, byteArrayCls, nullptr);
            sizes = env->NewLongArray(count);
        }
        if (byteArrayCls == nullptr || names == nullptr ||
            prefixes == nullptr || sizes == nullptr) {
            if (env->ExceptionCheck()) env->ExceptionClear();
            if (names != nullptr) env->DeleteLocalRef(names);
            if (prefixes != nullptr) env->DeleteLocalRef(prefixes);
            if (sizes != nullptr) env->DeleteLocalRef(sizes);
            if (byteArrayCls != nullptr) env->DeleteLocalRef(byteArrayCls);
            env->DeleteLocalRef(result);
            env->DeleteLocalRef(cls);
            return nullptr;
        }
        std::vector<jlong> sizeValues;
        sizeValues.reserve(outcome.entries.size());
        /* All-or-nothing, like the array bailout above: any
         * per-element allocation or Set* failure deletes the
         * arrays and the result instead of leaving a null hole
         * (or a pending exception) in an OK result. */
        bool filled = true;
        for (size_t i = 0; i < outcome.entries.size() && filled; i++) {
            const ArchiveEntryInfo &entry = outcome.entries[i];
            auto put_bytes = [&](jobjectArray arr, const std::string &bytes) {
                jbyteArray item = env->NewByteArray((jsize)bytes.size());
                if (item == nullptr) {
                    if (env->ExceptionCheck()) env->ExceptionClear();
                    return false;
                }
                bool failed = false;
                if (!bytes.empty()) {
                    env->SetByteArrayRegion(item, 0, (jsize)bytes.size(),
                                            (const jbyte *)bytes.data());
                    failed = env->ExceptionCheck() == JNI_TRUE;
                }
                if (!failed) {
                    env->SetObjectArrayElement(arr, (jsize)i, item);
                    failed = env->ExceptionCheck() == JNI_TRUE;
                }
                env->DeleteLocalRef(item);
                if (failed) env->ExceptionClear();
                return !failed;
            };
            filled = put_bytes(names, entry.name);
            if (filled && entry.hasPrefix) {
                filled = put_bytes(prefixes,
                                   entry.prefix.empty()
                                       ? std::string()
                                       : std::string((const char *)entry.prefix.data(),
                                                     entry.prefix.size()));
            }
            if (filled) sizeValues.push_back((jlong)entry.size);
        }
        if (filled && count > 0) {
            env->SetLongArrayRegion(sizes, 0, count, sizeValues.data());
            if (env->ExceptionCheck()) {
                env->ExceptionClear();
                filled = false;
            }
        }
        if (!filled) {
            env->DeleteLocalRef(names);
            env->DeleteLocalRef(prefixes);
            env->DeleteLocalRef(sizes);
            env->DeleteLocalRef(byteArrayCls);
            env->DeleteLocalRef(result);
            env->DeleteLocalRef(cls);
            return nullptr;
        }
        env->SetObjectField(result, fNames, names);
        env->SetObjectField(result, fPrefixes, prefixes);
        env->SetObjectField(result, fSizes, sizes);
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
            env->DeleteLocalRef(names);
            env->DeleteLocalRef(prefixes);
            env->DeleteLocalRef(sizes);
            env->DeleteLocalRef(byteArrayCls);
            env->DeleteLocalRef(result);
            env->DeleteLocalRef(cls);
            return nullptr;
        }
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
    if (cls == nullptr) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        return nullptr;
    }
    jmethodID ctor = env->GetMethodID(cls, "<init>", "()V");
    jfieldID fStatus = env->GetFieldID(cls, "status", "I");
    jfieldID fMessage = env->GetFieldID(cls, "message", "Ljava/lang/String;");
    jfieldID fNeeded = env->GetFieldID(cls, "neededBytes", "J");
    jfieldID fLimit = env->GetFieldID(cls, "limitBytes", "J");
    if (ctor == nullptr || fStatus == nullptr || fMessage == nullptr ||
        fNeeded == nullptr || fLimit == nullptr) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        env->DeleteLocalRef(cls);
        return nullptr;
    }
    jobject result = env->NewObject(cls, ctor);
    if (result == nullptr) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        env->DeleteLocalRef(cls);
        return nullptr;
    }
    auto set_int = [&](jfieldID field, jint value) {
        env->SetIntField(result, field, value);
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
            return false;
        }
        return true;
    };
    auto set_long = [&](jfieldID field, jlong value) {
        env->SetLongField(result, field, value);
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
            return false;
        }
        return true;
    };
    auto set_string = [&](jfieldID field, const std::string &value) {
        jstring js = message_string(env, value);
        if (js == nullptr) {
            if (!env->ExceptionCheck()) return true;
            env->ExceptionClear();
            return false;
        }
        env->SetObjectField(result, field, js);
        bool failed = env->ExceptionCheck() == JNI_TRUE;
        env->DeleteLocalRef(js);
        if (failed) env->ExceptionClear();
        return !failed;
    };
    if (!set_int(fStatus, (jint)outcome.status) ||
        !set_string(fMessage, outcome.message) ||
        !set_long(fNeeded, (jlong)outcome.neededBytes) ||
        !set_long(fLimit, (jlong)outcome.limitBytes)) {
        env->DeleteLocalRef(result);
        env->DeleteLocalRef(cls);
        return nullptr;
    }
    env->DeleteLocalRef(cls);
    return result;
}

}  // namespace

/* @JvmStatic in object ArchiveNative: the second argument is the
 * class, not an instance. */
extern "C" JNIEXPORT jobject JNICALL
Java_io_github_cia3ds_jni_ArchiveNative_nativeScan(JNIEnv *env, jclass,
                                                  jint fd, jobject callback,
                                                  jlong maxRetainedPrefixBytes) {
    JniCallbacks jniCb;
    NullCallbacks nullCb;
    ArchiveCallbacks *cb = &nullCb;
    bool callbackFailed = false;
    if (callback != nullptr) {
        if (setup_callbacks(env, callback, jniCb)) {
            cb = &jniCb;
        } else {
            callbackFailed = true;
            if (env->ExceptionCheck()) env->ExceptionClear();
        }
    }
    ArchiveLimits limits;
    limits.maxRetainedPrefixBytes =
        maxRetainedPrefixBytes > 0 ? (uint64_t)maxRetainedPrefixBytes : 0;
    ArchiveScanOutcome outcome;
    if (!callbackFailed) {
        outcome = archive_scan_fd((int)fd, std::string(), *cb, limits);
    } else {
        outcome.status = ArchiveStatus::IO_ERROR;
    }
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
    bool callbackFailed = false;
    if (callback != nullptr) {
        if (setup_callbacks(env, callback, jniCb)) {
            cb = &jniCb;
        } else {
            callbackFailed = true;
            if (env->ExceptionCheck()) env->ExceptionClear();
        }
    }
    ArchiveLimits limits;
    ArchiveExtractOutcome outcome;
    if (!callbackFailed) {
        outcome = archive_extract_fd(
            (int)fd, (int)entryIndex, (int64_t)expectedSize, (int)outFd, *cb,
            limits);
    } else {
        outcome.status = ArchiveStatus::IO_ERROR;
    }
    if (jniCb.keepFailed) {
        outcome.status = ArchiveStatus::CANCELLED;
        outcome.message.clear();
    } else if (jniCb.prefixFailed) {
        outcome.status = ArchiveStatus::IO_ERROR;
        outcome.message.clear();
    }
    return make_extract_result(env, outcome);
}
