#pragma once

#include <cerrno>
#include <cstdio>
#include <cstring>
#include <dirent.h>
#include <functional>
#include <sstream>
#include <string>
#include <unistd.h>

#include <mbedtls/sha256.h>

#include "argv.h"
#include "stdout_capture.h"

int ctrtool_main(int argc, char *argv[], char *envp[]);

namespace twl_cia_detail {
/* Lowercase hex SHA-256 of the file at path; false when it cannot be
 * read or hashed. Implemented in twl_cia.cpp so the template below
 * does not drag the hashing loop into every includer. */
bool sha256_file_hex(const std::string &path, std::string &out_hex);
}

/* Extracts the SRL (content 0) from a DSiWare (TWL) CIA at cia_path by
 * running the vendored ctrtool in-process (--contents; it titlekey-
 * decrypts the content while extracting). The extracted file is
 * verified against expected_sha256_hex (the TMD content-0 hash from
 * metadata_sniff, selected by its index field) and left at
 * work_dir + "/content.srl", whose path is returned in out_srl_path.
 * An empty expected hash is an extraction failure, not a skipped
 * check: this re-hash is the only hard content gate (ctrtool runs
 * without --verify), so an unverifiable extraction is refused.
 * work_dir must exist. cancelled may be null. `sink` needs
 * emit(const std::string &) -- the jni_util.h LogSink qualifies for
 * JNI callers, the same idiom emit_copy_error (copy_file.h) uses.
 * Returns 0 on success, 13 when cancelled, 22 on IO error and 24 when
 * the extraction or the hash verification failed. */
template <typename Sink>
int twl_cia_extract_srl(const std::string &cia_path,
                        const std::string &seeddb_path,
                        const std::string &work_dir,
                        const std::string &expected_sha256_hex,
                        const Sink &sink,
                        const std::function<bool()> &cancelled,
                        std::string &out_srl_path) {
    auto cancelled_now = [&]() -> bool { return cancelled && cancelled(); };
    if (cancelled_now()) return 13;
    if (expected_sha256_hex.empty()) {
        sink.emit("ERR: no TMD content hash for this DSiWare CIA, so "
                  "the extracted title cannot be verified.");
        return 24;
    }

    std::string prefix = work_dir + "/c";
    std::string contents_arg = "--contents=" + prefix;
    std::string seeddb_arg = "--seeddb=" + seeddb_path;
    sink.emit("twl: $ ctrtool " + seeddb_arg + " " + contents_arg + " " + cia_path);
    int rc;
    std::string captured;
    {
        StdoutCapture cap(work_dir + "/tool.log");
        Argv argv({"ctrtool", seeddb_arg, contents_arg, cia_path});
        char *empty_envp[] = {nullptr};
        rc = ctrtool_main(argv.size(), argv.data(), empty_envp);
        captured = cap.read();
    }
    {
        std::string line;
        std::istringstream lines(captured);
        while (std::getline(lines, line)) {
            if (!line.empty()) sink.emit(line);
        }
    }
    sink.emit("twl: [ctrtool --contents exit=" + std::to_string(rc) + "]");
    if (rc != 0) {
        sink.emit("ERR: ctrtool could not extract the title from this DSiWare CIA.");
        return 24;
    }
    if (cancelled_now()) return 13;

    /* ctrtool writes "<prefix>.<index:04x>.<content id:08x>" files next
     * to the prefix. A TWL CIA carries one content (the SRL at index
     * 0), so require exactly that file: anything else extracted (or
     * nothing) is an extraction failure, not a guess. */
    std::string found;
    int matches = 0;
    DIR *d = opendir(work_dir.c_str());
    if (!d) {
        int e = errno;
        sink.emit("ERR: cannot read the extracted contents in " + work_dir +
             ": " + strerror(e) + " (errno " + std::to_string(e) + ").");
        return 22;
    }
    struct dirent *e;
    while ((e = readdir(d)) != nullptr) {
        std::string name = e->d_name;
        if (name.rfind("c.0000.", 0) == 0) {
            found = name;
            ++matches;
        }
    }
    closedir(d);
    if (matches == 0) {
        sink.emit("ERR: no title content was extracted from this DSiWare CIA.");
        return 24;
    }
    if (matches != 1) {
        sink.emit("ERR: multiple title contents were extracted from this "
             "DSiWare CIA (expected exactly one).");
        return 24;
    }

    std::string extracted = work_dir + "/" + found;
    {
        std::string actual;
        if (!twl_cia_detail::sha256_file_hex(extracted, actual)) {
            sink.emit("ERR: cannot read the extracted title content to verify "
                 "its hash.");
            return 22;
        }
        if (actual != expected_sha256_hex) {
            sink.emit("ERR: extracted title does not match the CIA's TMD hash "
                 "(file may be corrupt, truncated, or missing keys/seed).");
            return 24;
        }
        sink.emit("twl: extracted content matches the TMD hash");
    }

    out_srl_path = work_dir + "/content.srl";
    if (rename(extracted.c_str(), out_srl_path.c_str()) != 0) {
        int e = errno;
        sink.emit("ERR: cannot move the extracted title content into place: " +
             std::string(strerror(e)) + " (errno " + std::to_string(e) + ").");
        return 22;
    }
    return 0;
}
