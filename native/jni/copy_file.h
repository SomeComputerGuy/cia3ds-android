#pragma once

#include <cerrno>
#include <cstdint>
#include <cstring>
#include <fcntl.h>
#include <memory>
#include <string>
#include <sys/stat.h>
#include <sys/types.h>
#include <unistd.h>

#ifndef O_LARGEFILE
#define O_LARGEFILE 0
#endif
#ifndef O_CLOEXEC
#define O_CLOEXEC 0
#endif

/* Result of a file copy: on failure `error` is the errno that stopped the
 * copy and `copied`/`total` say how far it got (total is the source size
 * when the source is a regular file, else 0). Callers turn this into the
 * log line and user message; the copy helpers themselves stay quiet. */
struct CopyOutcome {
    bool ok = false;
    int error = 0;
    uint64_t copied = 0;
    uint64_t total = 0;
};

namespace copy_file_detail {

inline bool write_all(int fd, const char *buf, size_t size, uint64_t &done) {
    size_t written = 0;
    while (written < size) {
        ssize_t n = write(fd, buf + written, size - written);
        if (n < 0 && errno == EINTR) continue;
        if (n == 0) { errno = EIO; return false; }
        if (n < 0) return false;
        written += (size_t)n;
        done += (uint64_t)n;
    }
    return true;
}

inline bool fsync_retry(int fd) {
    while (fsync(fd) != 0) {
        if (errno != EINTR) return false;
    }
    return true;
}

/* Regular destination fds get an fsync so delayed writeback errors from
 * FUSE/SAF providers (out of space, filesystem file-size limits) surface
 * here instead of at the caller's close. Pipes and other non-regular fds
 * have nothing to flush. */
inline bool flush_dest(int fd) {
    struct stat st;
    if (fstat(fd, &st) != 0) return true;
    if (!S_ISREG(st.st_mode)) return true;
    if (fsync_retry(fd)) return true;
    /* A provider that cannot fsync a regular file has nothing to flush;
     * real delayed errors (ENOSPC, EFBIG, EIO) still fail the copy. */
    return errno == EINVAL || errno == EOPNOTSUPP || errno == ENOSYS;
}

inline bool copy_loop(int in_fd, int out_fd, CopyOutcome &out) {
    constexpr size_t kBuf = 256 * 1024;
    std::unique_ptr<char[]> buf(new char[kBuf]);
    for (;;) {
        ssize_t n = read(in_fd, buf.get(), kBuf);
        if (n < 0 && errno == EINTR) continue;
        if (n < 0) { out.error = errno; return false; }
        if (n == 0) break;
        if (!write_all(out_fd, buf.get(), (size_t)n, out.copied)) {
            out.error = errno;
            return false;
        }
    }
    if (out.total > 0 && out.copied != out.total) {
        out.error = EIO;
        return false;
    }
    if (!flush_dest(out_fd)) {
        out.error = errno;
        return false;
    }
    out.ok = true;
    return true;
}

inline uint64_t regular_size(int fd) {
    struct stat st;
    if (fstat(fd, &st) != 0 || !S_ISREG(st.st_mode)) return 0;
    return (uint64_t)st.st_size;
}

} // namespace copy_file_detail

inline bool copy_fd_to_path(int fd, const std::string &path, CopyOutcome &out) {
    out = CopyOutcome{};
    if (fd < 0) { out.error = EBADF; return false; }
    lseek(fd, 0, SEEK_SET);
    out.total = copy_file_detail::regular_size(fd);
    int dest = open(path.c_str(),
                    O_WRONLY | O_CREAT | O_TRUNC | O_LARGEFILE | O_CLOEXEC, 0600);
    if (dest < 0) { out.error = errno; return false; }
    bool ok = copy_file_detail::copy_loop(fd, dest, out);
    int saved = errno;
    if (close(dest) != 0 && ok) {
        out.ok = false;
        out.error = errno;
        errno = saved;
        return false;
    }
    errno = saved;
    return ok;
}

inline bool copy_fd_to_fd(int in_fd, int out_fd, CopyOutcome &out) {
    out = CopyOutcome{};
    if (in_fd < 0 || out_fd < 0) { out.error = EBADF; return false; }
    lseek(in_fd, 0, SEEK_SET);
    out.total = copy_file_detail::regular_size(in_fd);
    return copy_file_detail::copy_loop(in_fd, out_fd, out);
}

/* Sequential copy: the caller's fd is written from its current offset and
 * is never seeked or truncated here, so pipe-backed SAF providers work as
 * well as regular files. The caller opens the output truncated ("rwt"). */
inline bool copy_path_to_fd(const std::string &path, int fd, CopyOutcome &out) {
    out = CopyOutcome{};
    if (fd < 0) { out.error = EBADF; return false; }
    int in = open(path.c_str(), O_RDONLY | O_LARGEFILE | O_CLOEXEC);
    if (in < 0) { out.error = errno; return false; }
    out.total = copy_file_detail::regular_size(in);
    bool ok = copy_file_detail::copy_loop(in, fd, out);
    int saved = errno;
    close(in);
    errno = saved;
    return ok;
}
