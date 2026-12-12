#include "archive_core.h"

#include <algorithm>
#include <atomic>
#include <cerrno>
#include <cstring>
#include <memory>

#include <fcntl.h>
#include <sys/stat.h>
#include <unistd.h>

#include "archive.h"
#include "archive_entry.h"
#include "copy_file.h"

/* The decoder memory limit reaches vendored libarchive through this
 * one process-wide value (see LOCAL-PATCHES.md), set once before the
 * first archive is opened; per-call limits after the first are
 * ignored by design (the app always uses the default). */
namespace {
std::atomic<uint64_t> g_memLimitBytes{0};
}  // namespace

extern "C" uint64_t cia3ds_archive_memlimit_bytes(void) {
    uint64_t v = g_memLimitBytes.load(std::memory_order_relaxed);
    return v != 0 ? v : UINT64_MAX;
}

uint64_t archive_default_mem_limit() {
    long pages = sysconf(_SC_PHYS_PAGES);
    long pageSize = sysconf(_SC_PAGE_SIZE);
    if (pages <= 0 || pageSize <= 0) return uint64_t(128) * 1024 * 1024;
    uint64_t bytes = (uint64_t)pages * (uint64_t)pageSize / 4;
    if (sizeof(void *) == 4) {
        const uint64_t cap = uint64_t(512) * 1024 * 1024;
        if (bytes > cap) bytes = cap;
    }
    return bytes;
}

namespace {

void set_mem_limit_once(uint64_t bytes) {
    uint64_t expected = 0;
    g_memLimitBytes.compare_exchange_strong(expected, bytes,
                                            std::memory_order_relaxed);
}

bool contains(const std::string &text, const char *needle) {
    return text.find(needle) != std::string::npos;
}

std::string lowered(const std::string &text) {
    std::string out = text;
    for (char &c : out) {
        if (c >= 'A' && c <= 'Z') c = char(c - 'A' + 'a');
    }
    return out;
}

/* fd byte source for libarchive: peeked pushback first, then read(2)
 * into a 1 MiB buffer. Seek/skip only on regular files; a
 * non-seekable source is read through. Input page-cache drops
 * behind every 64 MiB are best-effort, like copy_file.h. */
struct FdSource {
    int fd = -1;
    bool seekable = false;
    std::vector<uint8_t> pushback;
    size_t pushbackPos = 0;
    std::unique_ptr<char[]> buffer;
    int64_t fdOffset = 0;     /* absolute offset of the next fd byte */
    int64_t advisedOffset = 0;
    bool ioError = false;
    int ioErrno = 0;

    void advise_behind() {
        if (!seekable) return;
        const int64_t stride = int64_t(64) * 1024 * 1024;
        if (fdOffset - advisedOffset >= stride) {
            int64_t len = fdOffset - advisedOffset;
            posix_fadvise(fd, (off_t)advisedOffset, (off_t)len,
                          POSIX_FADV_DONTNEED);
            advisedOffset = fdOffset;
        }
    }
};

la_ssize_t source_read(struct archive *a, void *clientData,
                       const void **outBuffer) {
    FdSource *src = (FdSource *)clientData;
    if (src->pushbackPos < src->pushback.size()) {
        size_t remain = src->pushback.size() - src->pushbackPos;
        *outBuffer = src->pushback.data() + src->pushbackPos;
        src->pushbackPos = src->pushback.size();
        return (la_ssize_t)remain;
    }
    ssize_t n;
    do {
        n = read(src->fd, src->buffer.get(), 1024 * 1024);
    } while (n < 0 && errno == EINTR);
    if (n < 0) {
        src->ioError = true;
        src->ioErrno = errno;
        archive_set_error(a, errno, "read failed");
        return -1;
    }
    src->fdOffset += n;
    src->advise_behind();
    *outBuffer = src->buffer.get();
    return (la_ssize_t)n;
}

off_t do_lseek(FdSource *src, la_int64_t offset, int whence) {
    off_t pos;
    do {
        pos = lseek(src->fd, (off_t)offset, whence);
    } while (pos < 0 && errno == EINTR);
    if (pos >= 0) src->fdOffset = (int64_t)pos;
    return pos;
}

la_int64_t source_seek(struct archive *, void *clientData, la_int64_t offset,
                       int whence) {
    off_t pos = do_lseek((FdSource *)clientData, offset, whence);
    return pos < 0 ? (la_int64_t)ARCHIVE_FAILED : (la_int64_t)pos;
}

la_int64_t source_skip(struct archive *, void *clientData,
                       la_int64_t request) {
    FdSource *src = (FdSource *)clientData;
    if (!src->seekable) return 0;  /* libarchive reads through */
    return do_lseek(src, request, SEEK_CUR) < 0 ? 0 : request;
}

int source_close(struct archive *, void *) { return ARCHIVE_OK; }

/* Peek at the first kilobyte (7z signature + RAR volume flags live
 * there) without moving a seekable fd: pread, else reads+pushback. */
struct Peek {
    std::vector<uint8_t> bytes;
    bool seekable = false;
    int64_t startOffset = 0;
    bool ioError = false;
    int ioErrno = 0;
};

bool is7zSignature(const uint8_t *p) {
    static const uint8_t sig[6] = {0x37, 0x7A, 0xBC, 0xAF, 0x27, 0x1C};
    return std::memcmp(p, sig, 6) == 0;
}

bool isRarSignature(const uint8_t *p, size_t n, bool rar5) {
    static const uint8_t sig4[7] = {0x52, 0x61, 0x72, 0x21, 0x1A, 0x07, 0x00};
    static const uint8_t sig5[8] = {0x52, 0x61, 0x72, 0x21, 0x1A, 0x07, 0x01, 0x00};
    if (rar5) return n >= 8 && std::memcmp(p, sig5, 8) == 0;
    return n >= 7 && std::memcmp(p, sig4, 7) == 0;
}

/* Appends to out until it holds want bytes or the source ends. */
bool append_read(int fd, std::vector<uint8_t> &out, size_t want,
                 bool usePread, int64_t at) {
    char buf[1024];
    while (out.size() < want) {
        size_t req = std::min(want - out.size(), sizeof(buf));
        ssize_t n;
        if (usePread) {
            n = pread(fd, buf, req, (off_t)(at + (int64_t)out.size()));
        } else {
            n = read(fd, buf, req);
        }
        if (n < 0 && errno == EINTR) continue;
        if (n < 0) return false;
        if (n == 0) break;
        out.insert(out.end(), (const uint8_t *)buf,
                   (const uint8_t *)buf + n);
    }
    return true;
}

Peek peek_fd(int fd, bool seekable) {
    Peek peek;
    peek.seekable = seekable;
    if (seekable) {
        off_t cur;
        do {
            cur = lseek(fd, 0, SEEK_CUR);
        } while (cur < 0 && errno == EINTR);
        if (cur >= 0) {
            peek.startOffset = (int64_t)cur;
            if (!append_read(fd, peek.bytes, 1024, true,
                             peek.startOffset)) {
                peek.ioError = true;
                peek.ioErrno = errno;
            }
            return peek;
        }
        peek.seekable = false;  /* raced into non-seekable */
    }
    /* Non-seekable: read 6 bytes first so a 7z pipe is refused
     * (NEEDS_SEEK) before consuming more of the stream. */
    if (!append_read(fd, peek.bytes, 6, false, 0)) {
        peek.ioError = true;
        peek.ioErrno = errno;
        peek.bytes.clear();
        return peek;
    }
    if (peek.bytes.size() == 6 && is7zSignature(peek.bytes.data())) {
        return peek;  /* caller returns NEEDS_SEEK; rest stays unread */
    }
    if (!append_read(fd, peek.bytes, 1024, false, 0)) {
        peek.ioError = true;
        peek.ioErrno = errno;
        peek.bytes.clear();
    }
    return peek;
}

bool rar_varint(const uint8_t *p, size_t n, size_t &pos, uint64_t &value) {
    value = 0;
    unsigned shift = 0;
    for (int i = 0; i < 10; i++) {
        if (pos >= n) return false;
        uint8_t b = p[pos++];
        if (shift < 64) value |= uint64_t(b & 0x7F) << shift;
        if ((b & 0x80) == 0) return true;
        shift += 7;
    }
    return false;
}

/* Multi-volume from the first RAR main header (RAR4: HEAD_FLAGS
 * 0x0001 in main block type 0x73; RAR5: archive-flags 0x0001 in
 * main header type 1). Unparsable peek is not evidence. */
bool rarIsMultiVolume(const uint8_t *p, size_t n) {
    if (isRarSignature(p, n, false)) {
        if (n < 14) return false;
        if (p[9] != 0x73) return false;
        unsigned flags = (unsigned)p[10] | ((unsigned)p[11] << 8);
        return (flags & 0x0001) != 0;
    }
    if (isRarSignature(p, n, true)) {
        size_t pos = 8 + 4;  /* signature + header CRC32 */
        uint64_t headerSize = 0, type = 0, headerFlags = 0, archiveFlags = 0;
        if (!rar_varint(p, n, pos, headerSize)) return false;
        if (!rar_varint(p, n, pos, type)) return false;
        if (!rar_varint(p, n, pos, headerFlags)) return false;
        uint64_t extraSize = 0;
        if ((headerFlags & 0x0001) != 0 &&
            !rar_varint(p, n, pos, extraSize)) {
            return false;
        }
        if (type != 1) return false;
        if (!rar_varint(p, n, pos, archiveFlags)) return false;
        return (archiveFlags & 0x0001) != 0;
    }
    return false;
}

bool ends2(const std::string &s, const char *suffix) {
    size_t len = std::strlen(suffix);
    return s.size() >= len && s.compare(s.size() - len, len, suffix) == 0;
}

bool nameIsMultiVolume(const std::string &name) {
    std::string s = lowered(name);
    auto digitsAt = [&](size_t from, size_t count) {
        if (s.size() < from + count) return false;
        for (size_t i = from; i < from + count; i++)
            if (s[i] < '0' || s[i] > '9') return false;
        return true;
    };
    if (ends2(s, ".rar")) {  /* .partN.rar */
        size_t dot = s.rfind(".part");
        if (dot != std::string::npos && dot + 5 < s.size() - 4 &&
            digitsAt(dot + 5, s.size() - 4 - (dot + 5))) {
            return true;
        }
    }
    /* .r00 / .z01 style. */
    if (s.size() >= 4 && s[s.size() - 4] == '.' &&
        (s[s.size() - 3] == 'r' || s[s.size() - 3] == 'z') &&
        digitsAt(s.size() - 2, 2)) {
        return true;
    }
    /* .(7z|zip|tar|rar).001 style. */
    if (s.size() >= 4 && digitsAt(s.size() - 3, 3) && s[s.size() - 4] == '.') {
        std::string base = s.substr(0, s.size() - 4);
        return ends2(base, ".7z") || ends2(base, ".zip") ||
               ends2(base, ".tar") || ends2(base, ".rar");
    }
    return false;
}

/* libarchive message -> status. Matching the pinned vendored
 * version's texts is deliberate: local patch prefix, liblzma
 * memlimit text, zstd frame-too-large, rar5 dictionary refusal. */
ArchiveStatus map_libarchive_error(const std::string &message, int err,
                                   uint64_t &neededBytes) {
    neededBytes = 0;
    const std::string prefix = "cia3ds-dict-too-large:";
    size_t at = message.find(prefix);
    if (at != std::string::npos) {
        neededBytes = std::strtoull(message.c_str() + at + prefix.size(),
                                    nullptr, 10);
        return ArchiveStatus::DICT_TOO_LARGE;
    }
    if (contains(message, "Lzma library error: Out of memory") ||
        contains(message, "Frame requires too much memory") ||
        contains(message, "Declared dictionary size is not supported")) {
        return ArchiveStatus::DICT_TOO_LARGE;
    }
    std::string low = lowered(message);
    if (contains(low, "encrypt")) return ArchiveStatus::ENCRYPTED;
    if (err == ENOMEM) return ArchiveStatus::DICT_TOO_LARGE;
    if (contains(low, "not supported") || contains(low, "unsupported")) {
        return ArchiveStatus::UNSUPPORTED;
    }
    return ArchiveStatus::CORRUPT;
}

std::string error_text(struct archive *a) {
    const char *s = archive_error_string(a);
    return s != nullptr ? std::string(s) : std::string();
}

struct OpenedArchive {
    struct archive *a = nullptr;
    FdSource source;
};

bool open_archive(OpenedArchive &opened, const Peek &peek) {
    opened.source.buffer.reset(new char[1024 * 1024]);
    /* Pushback only when the peek consumed fd bytes (non-seekable);
     * a seekable peek used pread and left the offset alone. */
    if (!peek.seekable && !peek.ioError) opened.source.pushback = peek.bytes;
    if (peek.seekable) {
        opened.source.advisedOffset = peek.startOffset;
        opened.source.fdOffset = peek.startOffset;
    }
    opened.a = archive_read_new();
    if (opened.a == nullptr) return false;
    archive_read_support_filter_gzip(opened.a);
    archive_read_support_filter_bzip2(opened.a);
    archive_read_support_filter_xz(opened.a);
    archive_read_support_filter_lzma(opened.a);
    archive_read_support_filter_zstd(opened.a);
    archive_read_support_format_7zip(opened.a);
    archive_read_support_format_rar(opened.a);
    archive_read_support_format_rar5(opened.a);
    archive_read_support_format_tar(opened.a);
    archive_read_support_format_raw(opened.a);
    archive_read_set_read_callback(opened.a, source_read);
    archive_read_set_close_callback(opened.a, source_close);
    if (opened.source.seekable) {
        archive_read_set_seek_callback(opened.a, source_seek);
    }
    archive_read_set_skip_callback(opened.a, source_skip);
    archive_read_set_callback_data(opened.a, &opened.source);
    return archive_read_open1(opened.a) == ARCHIVE_OK;
}

void close_archive(OpenedArchive &opened) {
    if (opened.a != nullptr) {
        archive_read_close(opened.a);
        archive_read_free(opened.a);
        opened.a = nullptr;
    }
}

bool entry_is_counted(struct archive_entry *entry) {
    if (archive_entry_filetype(entry) != AE_IFREG) return false;
    const char *hardlink = archive_entry_hardlink(entry);
    return hardlink == nullptr || hardlink[0] == '\0';
}

bool entry_is_encrypted(struct archive_entry *entry) {
    return archive_entry_is_encrypted(entry) ||
           archive_entry_is_data_encrypted(entry) ||
           archive_entry_is_metadata_encrypted(entry);
}

std::string entry_name(struct archive_entry *entry, bool rawFormat) {
    if (rawFormat) return std::string();
    /* pathname_utf8 is null (or empty) when libarchive could not
     * convert the name into the process locale; the raw pathname
     * bytes are then the best name there is (tar stores raw bytes). */
    const char *utf8 = archive_entry_pathname_utf8(entry);
    if (utf8 != nullptr && utf8[0] != '\0') return std::string(utf8);
    const char *raw = archive_entry_pathname(entry);
    return raw != nullptr ? std::string(raw) : std::string();
}

struct Poller {
    ArchiveCallbacks &cb;
    int64_t total = 0;
    int64_t sincePoll = 0;
    bool add(int64_t n) {
        total += n;
        sincePoll += n;
        if (sincePoll >= 1024 * 1024) {
            sincePoll = 0;
            if (!cb.keepGoing(total)) return false;
        }
        return true;
    }
};

ArchiveStatus finish_with_error(struct archive *a, const FdSource &source,
                                std::string &message, uint64_t &needed, uint64_t &limit) {
    if (source.ioError) {
        message = "read failed";
        needed = 0;
        limit = 0;
        return ArchiveStatus::IO_ERROR;
    }
    message = error_text(a);
    limit = cia3ds_archive_memlimit_bytes();
    ArchiveStatus status =
        map_libarchive_error(message, archive_errno(a), needed);
    return status;
}

template <typename Outcome>
void finish_into(OpenedArchive &opened, Outcome &out) {
    uint64_t needed = 0, limit = 0;
    out.status = finish_with_error(opened.a, opened.source, out.message,
                                   needed, limit);
    out.neededBytes = needed;
    out.limitBytes = limit;
}

/* Closes the archive on scope exit, so error paths are one return. */
struct ArchiveGuard {
    OpenedArchive &opened;
    explicit ArchiveGuard(OpenedArchive &o) : opened(o) {}
    ~ArchiveGuard() { close_archive(opened); }
};

/* Shared front half of scan and extract: peek, 7z-on-pipe and
 * multi-volume refusals, then open. On failure returns false with
 * out.status (and error fields) set. */
template <typename Outcome>
bool prepare_open(int fd, bool seekable, OpenedArchive &opened, Outcome &out) {
    Peek peek = peek_fd(fd, seekable);
    if (peek.ioError) {
        out.status = ArchiveStatus::IO_ERROR;
        return false;
    }
    if (!peek.bytes.empty() && is7zSignature(peek.bytes.data()) &&
        !seekable) {
        out.status = ArchiveStatus::NEEDS_SEEK;
        return false;
    }
    if (rarIsMultiVolume(peek.bytes.data(), peek.bytes.size())) {
        out.status = ArchiveStatus::MULTI_VOLUME;
        return false;
    }
    if (peek.bytes.empty()) {
        out.status = ArchiveStatus::NOT_ARCHIVE;
        return false;
    }
    opened.source.fd = fd;
    opened.source.seekable = seekable;
    if (!open_archive(opened, peek)) {
        finish_into(opened, out);
        return false;
    }
    return true;
}

/* The format libarchive bid, remembered across headers (it is
 * already known when the first header read reports end-of-archive,
 * which is the empty-archive case). */
void capture_format(OpenedArchive &opened, std::string &format) {
    const char *fmt = archive_format_name(opened.a);
    if (fmt != nullptr) format = fmt;
}

/* The bid both scan and extract accept, checked as soon as a
 * header names the format: raw is a plain file unless a compression
 * filter sits behind it, and the zip reader is never registered
 * here, so a zip bids as raw with no filter and is refused the
 * same way. On refusal returns false with out.status set. */
template <typename Outcome>
bool check_bid(OpenedArchive &opened, const std::string &format,
               Outcome &out) {
    if (format == "raw" && archive_filter_count(opened.a) <= 1) {
        out.status = ArchiveStatus::NOT_ARCHIVE;
        return false;
    }
    return true;
}

bool fd_seekable(int fd) {
    struct stat st;
    return fstat(fd, &st) == 0 && S_ISREG(st.st_mode) != 0;
}

}  // namespace

ArchiveScanOutcome archive_scan_fd(int fd, const std::string &archiveName,
                                   ArchiveCallbacks &cb, const ArchiveLimits &limits) {
    ArchiveScanOutcome out;
    set_mem_limit_once(limits.memLimitBytes != 0 ? limits.memLimitBytes
                                                 : archive_default_mem_limit());
    out.limitBytes = cia3ds_archive_memlimit_bytes();
    if (fd < 0) {
        out.status = ArchiveStatus::IO_ERROR;
        return out;
    }
    if (!archiveName.empty() && nameIsMultiVolume(archiveName)) {
        out.status = ArchiveStatus::MULTI_VOLUME;
        return out;
    }
    OpenedArchive opened;
    ArchiveGuard guard(opened);
    if (!prepare_open(fd, fd_seekable(fd), opened, out)) return out;

    Poller poller{cb};
    std::vector<char> chunk(64 * 1024);
    std::vector<ArchiveEntryInfo> entries;
    for (;;) {
        struct archive_entry *entry = nullptr;
        int r = archive_read_next_header(opened.a, &entry);
        capture_format(opened, out.format);
        if (r == ARCHIVE_EOF) break;
        if (r == ARCHIVE_RETRY) continue;
        if (r < ARCHIVE_WARN) {
            finish_into(opened, out);
            return out;
        }
        if (!check_bid(opened, out.format, out)) return out;
        if (entry == nullptr) continue;
        if (!entry_is_counted(entry)) continue;
        if (entry_is_encrypted(entry)) {
            out.status = ArchiveStatus::ENCRYPTED; out.message = "encrypted entry";
            return out;
        }
        bool rawFormat = out.format == "raw";
        ArchiveEntryInfo info;
        info.name = entry_name(entry, rawFormat);
        if ((int64_t)info.name.size() > 4096) {
            out.status = ArchiveStatus::CORRUPT; out.message = "entry name too long";
            return out;
        }
        if ((int64_t)entries.size() >= limits.maxEntries) {
            out.status = ArchiveStatus::TOO_MANY_ENTRIES;
            return out;
        }
        bool sizeSet = archive_entry_size_is_set(entry) != 0;
        int64_t declared = sizeSet ? (int64_t)archive_entry_size(entry) : -1;
        if (declared >= 0 && (uint64_t)declared > limits.maxEntryBytes) {
            out.status = ArchiveStatus::ENTRY_TOO_LARGE;
            return out;
        }
        int wantPrefix = cb.prefixBytesFor(info.name);
        if (wantPrefix < 0) wantPrefix = 0;
        /* A raw entry has no header size, so it is counted by
         * reading through whether or not a prefix was asked for:
         * the entry-size cap must bind on counted sizes too, not
         * only on names a prefix policy happens to keep. */
        bool counting = !sizeSet;
        if (wantPrefix > 0) info.hasPrefix = true;
        if (wantPrefix > 0 || (counting && rawFormat)) {
            info.prefix.reserve(
                (size_t)std::min<int64_t>(std::max(wantPrefix, 0), 1 << 20));
            uint64_t counted = 0;
            for (;;) {
                la_ssize_t n = archive_read_data(
                    opened.a, chunk.data(), chunk.size());
                if (n < 0) { finish_into(opened, out); return out; }
                if (n == 0) break;
                if (!poller.add(n)) {
                    out.status = ArchiveStatus::CANCELLED; return out;
                }
                counted += (uint64_t)n;
                if (counted > limits.maxEntryBytes) {
                    out.status = ArchiveStatus::ENTRY_TOO_LARGE; return out;
                }
                if (info.prefix.size() < (size_t)wantPrefix) {
                    size_t take = std::min<size_t>((size_t)n,
                        (size_t)wantPrefix - info.prefix.size());
                    const uint8_t *base = (const uint8_t *)chunk.data();
                    info.prefix.insert(info.prefix.end(), base, base + take);
                }
                if (!counting && info.prefix.size() >= (size_t)wantPrefix)
                    break;
            }
            if (counting) declared = (int64_t)counted;
        }
        info.size = declared;
        entries.push_back(std::move(info));
    }

    /* No format ever named (and so no entries): not an archive. An
     * empty archive with a named format legitimately reaches here
     * with 0 entries and scans OK. */
    if (out.format.empty() && entries.empty()) {
        out.status = ArchiveStatus::NOT_ARCHIVE;
        return out;
    }
    if (opened.source.ioError) {
        out.status = ArchiveStatus::IO_ERROR;
        return out;
    }
    out.status = ArchiveStatus::OK;
    out.entries = std::move(entries);
    return out;
}

ArchiveExtractOutcome archive_extract_fd(int fd, int entryIndex, int64_t expectedSize,
                                         int outFd, ArchiveCallbacks &cb,
                                         const ArchiveLimits &limits) {
    ArchiveExtractOutcome out;
    set_mem_limit_once(limits.memLimitBytes != 0 ? limits.memLimitBytes
                                                 : archive_default_mem_limit());
    out.limitBytes = cia3ds_archive_memlimit_bytes();
    if (fd < 0 || outFd < 0 || entryIndex < 0) {
        out.status = ArchiveStatus::IO_ERROR;
        return out;
    }
    OpenedArchive opened;
    ArchiveGuard guard(opened);
    if (!prepare_open(fd, fd_seekable(fd), opened, out)) return out;

    int64_t index = 0;
    bool found = false;
    bool declaredSet = false;
    int64_t declared = -1;
    std::string format;
    for (;;) {
        struct archive_entry *entry = nullptr;
        int r = archive_read_next_header(opened.a, &entry);
        capture_format(opened, format);
        if (r == ARCHIVE_EOF) break;
        if (r == ARCHIVE_RETRY) continue;
        if (r < ARCHIVE_WARN) { finish_into(opened, out); return out; }
        if (!check_bid(opened, format, out)) return out;
        if (entry == nullptr || !entry_is_counted(entry)) continue;
        if (entry_is_encrypted(entry)) {
            out.status = ArchiveStatus::ENCRYPTED; out.message = "encrypted entry";
            return out;
        }
        if (index++ != entryIndex) continue;
        found = true;
        declared = (int64_t)archive_entry_size(entry);
        declaredSet = archive_entry_size_is_set(entry) != 0 && declared >= 0;
        break;
    }
    if (!found) {
        out.status = ArchiveStatus::CORRUPT; out.message = "entry index out of range";
        return out;
    }

    Poller poller{cb};
    CopyOutcome copyOut;
    std::vector<char> chunk(256 * 1024);
    uint64_t dstAnchor = 0;
    {
        struct stat st;
        if (fstat(outFd, &st) == 0 && S_ISREG(st.st_mode)) {
            off_t cur = lseek(outFd, 0, SEEK_CUR);
            if (cur >= 0) dstAnchor = (uint64_t)cur;
        }
    }
    const uint64_t dropStride = uint64_t(64) * 1024 * 1024;
    uint64_t dropped = 0;
    for (;;) {
        la_ssize_t n = archive_read_data(opened.a, chunk.data(), chunk.size());
        if (n < 0) {
            finish_into(opened, out); out.bytes = copyOut.copied; return out;
        }
        if (n == 0) break;
        if (expectedSize >= 0 &&
            copyOut.copied + (uint64_t)n > (uint64_t)expectedSize) {
            out.status = ArchiveStatus::CORRUPT; out.message = "entry larger than expected";
            out.bytes = copyOut.copied; return out;
        }
        /* The header's own size binds even when the caller passes
         * none: a stream cut mid-entry can end without a libarchive
         * error, and short data is corrupt data. */
        if (declaredSet &&
            copyOut.copied + (uint64_t)n > (uint64_t)declared) {
            out.status = ArchiveStatus::CORRUPT; out.message = "entry larger than declared";
            out.bytes = copyOut.copied; return out;
        }
        if (!copy_file_detail::write_all(outFd, chunk.data(), (size_t)n,
                                         copyOut)) {
            out.status = ArchiveStatus::IO_ERROR; out.bytes = copyOut.copied; return out;
        }
        if (!poller.add(n)) {
            out.status = ArchiveStatus::CANCELLED; out.bytes = copyOut.copied; return out;
        }
        if (copyOut.copied - dropped >= dropStride) {
            uint64_t len = copyOut.copied - dropped;
            copy_file_detail::drop_cache_behind(outFd, dstAnchor, len);
            dstAnchor += len;
            dropped = copyOut.copied;
        }
        if (copyOut.copied > limits.maxEntryBytes) {
            out.status = ArchiveStatus::ENTRY_TOO_LARGE; out.bytes = copyOut.copied; return out;
        }
    }
    out.bytes = copyOut.copied;
    if (expectedSize >= 0 && copyOut.copied != (uint64_t)expectedSize) {
        out.status = ArchiveStatus::CORRUPT; out.message = "entry shorter than expected";
        return out;
    }
    if (declaredSet && copyOut.copied != (uint64_t)declared) {
        out.status = ArchiveStatus::CORRUPT; out.message = "entry shorter than declared";
        return out;
    }
    out.status = ArchiveStatus::OK;
    return out;
}
