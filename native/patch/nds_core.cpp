/* Shared NDS/DSi core: header sniffing plus the in-place secure-area
 * decrypt, modcrypt and trim transforms on a staged ROM copy. The
 * secure-area Blowfish work is the vendored devkitPro ndstool code
 * (native/third_party/ndstool); the header helper below
 * (DetectRomType) follows its header.cpp,
 * and the `header`/`fNDS` globals it uses are defined here and reset
 * on every call.
 */
#include "nds_core.h"

#include "nds_modcrypt.h"

#include <fcntl.h>
#include <sys/stat.h>
#include <unistd.h>

#include <cerrno>
#include <cstdio>
#include <cstring>
#include <memory>
#include <mutex>
#include <vector>

#include "ndstool.h"
#include "crc.h"
#include "encryption.h"

/* Globals shared with the vendored ndstool sources (declared in
 * ndstool.h). DecryptSecureArea fills `header` from the file itself
 * and opens `fNDS`; we zero both before every call. */
Header header;
FILE *fNDS = nullptr;

/* The header helper encryption.cpp needs, following devkitPro
 * ndstool's header.cpp (DetectRomType :42). */

int DetectRomType() {
    /* -1 on a failed read/seek: DecryptSecureArea treats anything
     * below ROMTYPE_ENCRSECURE as "no secure area" and returns -1,
     * which the caller maps to an IO error. */
    if (fseek(fNDS, 0x4000, SEEK_SET) != 0) return -1;
    unsigned int data[3] = {0, 0, 0};
    if (fread(data, 1, sizeof(data), fNDS) != sizeof(data)) return -1;
    if (header.arm9_rom_offset < 0x4000) return ROMTYPE_HOMEBREW;
    if (data[0] == 0x00000000 && data[1] == 0x00000000) return ROMTYPE_MULTIBOOT;
    if (data[0] == 0xE7FFDEFF && data[1] == 0xE7FFDEFF) return ROMTYPE_NDSDUMPED;
    if (fseek(fNDS, 0x200, SEEK_SET) != 0) return -1;
    for (int i = 0x200; i < 0x4000; i++) {
        int c = fgetc(fNDS);
        if (c == EOF) return ferror(fNDS) ? -1 : ROMTYPE_ENCRSECURE;
        if (c) return ROMTYPE_MASKROM;
    }
    return ROMTYPE_ENCRSECURE;
}

namespace {

bool pread_full(int fd, void *buf, size_t n, uint64_t off) {
    uint8_t *p = (uint8_t *)buf;
    size_t got = 0;
    while (got < n) {
        ssize_t r = pread(fd, p + got, n - got, (off_t)(off + got));
        if (r < 0 && errno == EINTR) continue;
        if (r <= 0) return false;
        got += (size_t)r;
    }
    return true;
}

bool pwrite_full(int fd, const void *buf, size_t n, uint64_t off) {
    const uint8_t *p = (const uint8_t *)buf;
    size_t done = 0;
    while (done < n) {
        ssize_t r = pwrite(fd, p + done, n - done, (off_t)(off + done));
        if (r < 0 && errno == EINTR) continue;
        if (r <= 0) return false;
        done += (size_t)r;
    }
    return true;
}

uint16_t rd_u16_le(const uint8_t *p) {
    return (uint16_t)p[0] | ((uint16_t)p[1] << 8);
}
uint32_t rd_u32_le(const uint8_t *p) {
    return (uint32_t)p[0] | ((uint32_t)p[1] << 8)
         | ((uint32_t)p[2] << 16) | ((uint32_t)p[3] << 24);
}

std::string ascii_field(const uint8_t *p, size_t n, bool stop_at_nul) {
    std::string out;
    for (size_t i = 0; i < n; i++) {
        uint8_t c = p[i];
        if (stop_at_nul && c == 0) break;
        out.push_back(c >= 0x20 && c < 0x7F ? (char)c : '?');
    }
    if (stop_at_nul) {
        while (!out.empty() && out.back() == ' ') out.pop_back();
    }
    return out;
}

void append_utf8(std::string &out, uint32_t cp) {
    if (cp >= 0xD800 && cp <= 0xDFFF) cp = '?';
    if (cp < 0x80) {
        out.push_back((char)cp);
    } else if (cp < 0x800) {
        out.push_back((char)(0xC0 | (cp >> 6)));
        out.push_back((char)(0x80 | (cp & 0x3F)));
    } else if (cp < 0x10000) {
        out.push_back((char)(0xE0 | (cp >> 12)));
        out.push_back((char)(0x80 | ((cp >> 6) & 0x3F)));
        out.push_back((char)(0x80 | (cp & 0x3F)));
    } else {
        out.push_back((char)(0xF0 | (cp >> 18)));
        out.push_back((char)(0x80 | ((cp >> 12) & 0x3F)));
        out.push_back((char)(0x80 | ((cp >> 6) & 0x3F)));
        out.push_back((char)(0x80 | (cp & 0x3F)));
    }
}

std::string banner_title(int fd, uint64_t banner_off, uint64_t file_size) {
    /* Banner: version(2) crc(2) reserved(28) tiles(0x200) palette(0x20),
     * then 6 languages x 128 UTF-16LE code units in the order
     * Japanese, English, French, German, Italian, Spanish (ndstool
     * banner.cpp). The English title is slot 1; its lines are
     * '\n'-separated, last one the publisher; join them below. */
    const uint64_t title_off = banner_off + 0x240 + 0x100;
    if (banner_off == 0 || title_off + 0x100 > file_size) return "";
    uint8_t buf[0x100];
    if (!pread_full(fd, buf, sizeof(buf), title_off)) return "";
    std::string out;
    for (size_t i = 0; i + 1 < sizeof(buf); i += 2) {
        uint16_t cu = rd_u16_le(buf + i);
        if (cu == 0x0000) break;
        if (cu == 0x000A || cu == 0x000D) {
            out.push_back('\n');
            continue;
        }
        uint32_t cp = cu;
        /* Combine a UTF-16 surrogate pair into one code point;
         * unpaired surrogates fall through to '?' in append_utf8. */
        if (cu >= 0xD800 && cu <= 0xDBFF && i + 3 < sizeof(buf)) {
            uint16_t lo = rd_u16_le(buf + i + 2);
            if (lo >= 0xDC00 && lo <= 0xDFFF) {
                cp = 0x10000u + ((uint32_t)(cu - 0xD800) << 10) +
                     (uint32_t)(lo - 0xDC00);
                i += 2;
            }
        }
        append_utf8(out, cp);
    }
    /* Keep every non-blank line but the last (the publisher),
     * spaces trimmed, joined with one space; blank lines (e.g. a
     * trailing break) carry no title text. */
    std::vector<std::string> lines;
    for (size_t pos = 0; pos <= out.size();) {
        size_t nl = out.find('\n', pos);
        size_t end = nl == std::string::npos ? out.size() : nl;
        size_t b = out.find_first_not_of(' ', pos);
        if (b != std::string::npos && b < end) {
            size_t e = out.find_last_not_of(' ', end - 1);
            lines.push_back(out.substr(b, e - b + 1));
        }
        if (nl == std::string::npos) break;
        pos = nl + 1;
    }
    out.clear();
    size_t count = lines.size() > 1 ? lines.size() - 1 : lines.size();
    for (size_t i = 0; i < count; i++) {
        if (!out.empty()) out += ' ';
        out += lines[i];
    }
    return out;
}

struct ModcryptProgress {
    const std::function<void(int)> *progress;
    const std::function<bool()> *cancelled;
};

int modcrypt_progress(void *ctx, int percent) {
    auto *m = (ModcryptProgress *)ctx;
    if (m->cancelled && *m->cancelled && (*m->cancelled)()) return 1;
    if (m->progress && *m->progress) (*m->progress)(30 + percent * 4 / 10);
    return 0;
}

/* The vendored ndstool code keeps its state in process-wide globals
 * (`header`/`fNDS` above, `card_hash`/`arg2` in encryption.cpp), so
 * concurrent secure decrypts would interleave on that state and
 * corrupt each other's output. Serialize
 * run_secure_decrypt (the only entry into the vendored code); the
 * app runs one job at a time anyway. */
std::mutex secure_area_mutex;

int run_secure_decrypt(const char *path) {
    std::lock_guard<std::mutex> lock(secure_area_mutex);
    memset(&header, 0, sizeof(header));
    fNDS = nullptr;
    std::string p = path;
    int rc = DecryptSecureArea(p.data());
    fNDS = nullptr;
    return rc;
}

/* Recomputes the stored header CRC (0x15E) from the file's current
 * header bytes when it does not check out; a no-op when it already
 * matches. */
bool fix_header_crc(const char *path) {
    int fd = open(path, O_RDWR);
    if (fd < 0) return false;
    uint8_t hdr[0x160];
    bool ok = pread_full(fd, hdr, sizeof(hdr), 0);
    if (ok) {
        uint16_t crc = CalcCrc16(hdr, 0x15E);
        if (crc != rd_u16_le(hdr + 0x15E)) {
            uint8_t le[2] = {(uint8_t)crc, (uint8_t)(crc >> 8)};
            ok = pwrite_full(fd, le, sizeof(le), 0x15E);
        }
    }
    close(fd);
    return ok;
}

} // namespace

int nds_sniff_fd(int fd, NdsInfo &out) {
    out = NdsInfo{};
    if (fd < 0) return 22;
    struct stat st;
    if (fstat(fd, &st) != 0 || st.st_size < 0) return 22;
    /* Only a regular file has a size to sniff by; a pipe/socket
     * reports 0 here and would be mislabelled "not a ROM" (20)
     * instead of the IO error it is. */
    if (!S_ISREG(st.st_mode)) return 22;
    out.file_size = (uint64_t)st.st_size;
    if (st.st_size < 0x160) return 20;

    /* Logo CRC sanity: a ROM whose logo does not check out is not an
     * NDS/DSi ROM (GBATEK: the stored value is always 0xCF56). */
    uint8_t hdr[0x4000];
    if (!pread_full(fd, hdr, 0x160, 0)) return 22;
    if (CalcCrc16(hdr + 0xC0, 156) != rd_u16_le(hdr + 0x15C)) return 20;

    uint32_t unitcode = hdr[0x12];
    if (unitcode != 0 && unitcode != 2 && unitcode != 3) return 20;

    /* Fill everything that lives in the first 0x160 bytes before the
     * truncation check, so a truncated ROM with a valid header still
     * reports what was found; the secure/modcrypt states below stay at
     * their provisional "none" for such files. */
    /* Header CRC (0x15E, over 0x000..0x15D): recorded for process,
     * which warns and recomputes it in the output. Unlike the logo
     * CRC it is not a rejection sanity check: ndstool reports a bad
     * header CRC as INVALID but still decrypts the ROM (its
     * ShowHeaderInfo only prints the verdict, and
     * DecryptSecureArea never compares it), so dumps with a bad
     * stored CRC must stay processable. */
    out.header_crc_ok =
        CalcCrc16(hdr, 0x15E) == rd_u16_le(hdr + 0x15E);

    out.unitcode = unitcode;
    out.family = unitcode == 0 ? "nds" : unitcode == 2 ? "dsi-enhanced" : "dsi-only";
    out.title = ascii_field(hdr + 0x00, 12, true);
    out.gamecode = ascii_field(hdr + 0x0C, 4, false);
    out.maker = ascii_field(hdr + 0x10, 2, false);
    out.arm9_rom_offset = rd_u32_le(hdr + 0x20);
    out.secure = "none";
    out.modcrypt = "none";
    out.used_size = out.file_size;   // trim size unknown until 0x4000 is read

    if (st.st_size < 0x4000) return 22;   // valid header, truncated ROM
    if (!pread_full(fd, hdr, 0x4000, 0)) return 22;

    if (out.arm9_rom_offset < 0x4000) {
        out.secure = "none";   // homebrew layout: no secure area
    } else {
        uint8_t words[8];
        if (!pread_full(fd, words, sizeof(words), 0x4000)) return 22;
        uint32_t w0 = rd_u32_le(words);
        uint32_t w1 = rd_u32_le(words + 4);
        if (w0 == 0xE7FFDEFF && w1 == 0xE7FFDEFF) {
            out.secure = "decrypted";
        } else if (w0 == 0 && w1 == 0) {
            out.secure = "none";   // multiboot stub, no secure area
        } else {
            out.secure = "encrypted";
        }
    }

    out.banner_title = banner_title(fd, rd_u32_le(hdr + 0x68), out.file_size);

    struct NdsModcryptArea areas[2];
    out.modcrypt_present =
        (unitcode & 2) != 0 && nds_modcrypt_areas(hdr, areas) > 0;
    out.modcrypt = "none";
    if (out.modcrypt_present) {
        /* The header's SHA1-HMAC digests of the decrypted ARM9i/ARM7i
         * binaries say which state the areas are in; digests matching
         * neither form (homebrew) report unknown. */
        enum NdsModcryptState state = NDS_MODCRYPT_STATE_UNKNOWN;
        int detect_rc = nds_modcrypt_detect_state(fd, hdr, out.file_size,
                                                  &state);
        if (detect_rc == 0 && state == NDS_MODCRYPT_STATE_DECRYPTED) {
            out.modcrypt = "decrypted";
        } else if (detect_rc == 0 && state == NDS_MODCRYPT_STATE_ENCRYPTED) {
            out.modcrypt = "encrypted";
        } else {
            out.modcrypt = "unknown";
        }
    }

    uint32_t used = rd_u32_le(hdr + 0x80);
    if ((unitcode & 2) && rd_u32_le(hdr + 0x210) != 0) {
        used = rd_u32_le(hdr + 0x210);
    }
    /* A retail dump carries the 0x88-byte Download Play RSA signature
     * ("ac" + 0x0001) right past the used size; trimming to the used
     * size alone would drop it, and single-card Download Play needs
     * it. Keep the block when it is there in full; used_size below
     * still reports the header value. */
    uint64_t trim_size = used;
    if (used >= 0x4000 && (uint64_t)used + 0x88 <= out.file_size) {
        uint8_t sig[4];
        if (!pread_full(fd, sig, sizeof(sig), used)) return 22;
        if (sig[0] == 0x61 && sig[1] == 0x63 && sig[2] == 0x01 &&
            sig[3] == 0x00) {
            trim_size += 0x88;
        }
    }
    out.trim_size = trim_size;
    /* The header is 0x4000 bytes, so a used size below that would trim
     * the ROM to a non-ROM; like a zero used size it means trim is
     * unavailable, and used_size then reports the file size (a used
     * size past the end of the file is kept raw for the truncated-dump
     * check in nds_process_staged). */
    out.trim_available = used >= 0x4000 && used <= out.file_size;
    out.used_size = used >= 0x4000 ? used : out.file_size;
    return 0;
}

int nds_sniff_path(const char *path, NdsInfo &out) {
    int fd = open(path, O_RDONLY);
    if (fd < 0) return 22;
    int rc = nds_sniff_fd(fd, out);
    close(fd);
    return rc;
}

bool nds_banner_icon_fd(int fd, uint32_t *out_argb) {
    if (fd < 0 || !out_argb) return false;
    struct stat st;
    if (fstat(fd, &st) != 0 || !S_ISREG(st.st_mode)) return false;
    uint64_t file_size = (uint64_t)st.st_size;
    if (file_size < 0x160) return false;
    uint8_t at68[4];
    if (!pread_full(fd, at68, sizeof(at68), 0x68)) return false;
    /* The bitmap (0x200 bytes at banner+0x20) and the palette (0x20
     * at banner+0x220) must lie inside the file; offset 0 means the
     * ROM carries no banner. */
    uint64_t banner_off = rd_u32_le(at68);
    if (banner_off == 0 || banner_off + 0x240 > file_size) return false;
    uint8_t banner[0x240];
    if (!pread_full(fd, banner, sizeof(banner), banner_off)) return false;

    auto expand5 = [](uint16_t c) -> uint32_t {
        uint32_t v = c & 0x1F;
        return (v << 3) | (v >> 2);
    };
    uint32_t palette[16];
    palette[0] = 0;   // colour 0 is transparent, whatever its value
    for (int i = 1; i < 16; i++) {
        uint16_t c = rd_u16_le(banner + 0x220 + i * 2);
        palette[i] = 0xFF000000u | (expand5(c) << 16) |
                     (expand5(c >> 5) << 8) | expand5(c >> 10);
    }
    /* 4x4 tiles of 8x8 4bpp pixels, row-major; each tile byte holds
     * two pixels, the left one in the low nibble (ndstool banner.cpp
     * writes (right << 4) | left). */
    for (int ty = 0; ty < 4; ty++) {
        for (int tx = 0; tx < 4; tx++) {
            const uint8_t *tile = banner + 0x20 + (ty * 4 + tx) * 32;
            for (int y = 0; y < 8; y++) {
                uint32_t *row = out_argb + (ty * 8 + y) * 32 + tx * 8;
                for (int x = 0; x < 8; x += 2) {
                    uint8_t byte = tile[y * 4 + x / 2];
                    row[x] = palette[byte & 0x0F];
                    row[x + 1] = palette[byte >> 4];
                }
            }
        }
    }
    return true;
}

bool nds_banner_icon_path(const char *path, uint32_t *out_argb) {
    int fd = open(path, O_RDONLY);
    if (fd < 0) return false;
    bool ok = nds_banner_icon_fd(fd, out_argb);
    close(fd);
    return ok;
}

std::string nds_format_info(const NdsInfo &info) {
    char sizebuf[64];
    std::string out;
    out += "family=" + info.family;
    out += "\ntitle=" + info.title;
    out += "\ngamecode=" + info.gamecode;
    out += "\nmaker=" + info.maker;
    out += "\nbanner_title=" + info.banner_title;
    out += "\nsecure=" + info.secure;
    out += "\nmodcrypt=" + info.modcrypt;
    snprintf(sizebuf, sizeof(sizebuf), "\nused_size=%llu",
             (unsigned long long)info.used_size);
    out += sizebuf;
    snprintf(sizebuf, sizeof(sizebuf), "\nfile_size=%llu",
             (unsigned long long)info.file_size);
    out += sizebuf;
    return out;
}

int nds_process_staged(const char *path, int ops,
                       const std::function<void(const std::string &)> &log,
                       const std::function<void(int)> &progress,
                       const std::function<bool()> &cancelled,
                       NdsOutcome *outcome) {
    auto emit = [&](const std::string &s) { if (log) log(s); };
    auto cancelled_now = [&]() -> bool { return cancelled && cancelled(); };

    NdsInfo info;
    int rc = nds_sniff_path(path, info);
    if (rc == 20) {
        emit("ERR: not an NDS/DSi ROM");
        return 20;
    }
    if (rc != 0) {
        emit("ERR: cannot read the file (short file?)");
        return 22;
    }
    if (outcome) {
        outcome->secure = info.secure;
        outcome->modcrypt = info.modcrypt;
        outcome->trimmed = false;
    }

    /* Validate the flag combination before anything file-dependent:
     * an invalid combination is 21 even on a short file, so the
     * caller can tell a programming error from a truncated dump.
     * Bits 2 and 8 are invalid: there is no re-encryption. */
    if ((ops & ~(NDS_OP_SECURE_DECRYPT | NDS_OP_MODCRYPT_DECRYPT |
                 NDS_OP_TRIM)) != 0) {
        emit("ERR: invalid operation combination");
        return 21;
    }

    /* A file shorter than the used size its own header claims is a
     * truncated dump, for every remaining op set -- including a
     * plain copy (ops 0), which must not succeed silently on a file
     * its own header says is incomplete. */
    if (info.trim_size > info.file_size) {
        emit("ERR: file is shorter than the used size in its header "
             "(truncated dump?)");
        return 22;
    }

    /* Validate the rest before mutating anything. */
    if ((ops & NDS_OP_SECURE_DECRYPT) && info.secure == "none") {
        emit("ERR: this ROM has no secure area to decrypt");
        return 21;
    }
    if ((ops & NDS_OP_SECURE_DECRYPT) && info.file_size < 0x8000) {
        emit("ERR: file is truncated inside the secure area");
        return 22;
    }
    if ((ops & NDS_OP_MODCRYPT_DECRYPT) && !info.modcrypt_present) {
        emit("ERR: this ROM has no modcrypt areas");
        return 21;
    }
    /* An unusable trim size (trim_available false without the file
     * being shorter than the header claims) is not an error: the trim
     * below is skipped and the file is left untrimmed, so Trimmed
     * output formats still produce a copy. */

    uint8_t hdr[0x4000];
    if (ops & NDS_OP_MODCRYPT_DECRYPT) {
        int fd = open(path, O_RDONLY);
        if (fd < 0 || !pread_full(fd, hdr, sizeof(hdr), 0)) {
            if (fd >= 0) close(fd);
            emit("ERR: cannot read the ROM header");
            return 22;
        }
        close(fd);
        struct NdsModcryptArea areas[2];
        nds_modcrypt_areas(hdr, areas);
        if (!nds_modcrypt_areas_sane(areas, info.file_size,
                                     info.arm9_rom_offset >= 0x4000)) {
            emit("ERR: a modcrypt area overlaps the header, the secure "
                 "area or the other modcrypt area, or lies outside "
                 "the file");
            return 22;
        }
    }

    if (cancelled_now()) return 13;

    /* Secure area, via the vendored ndstool code. Decrypting zeroes
     * the static area, exactly as ndstool -sd does, except on DSi
     * titles: ndstool zeroes 0x200..0x4000 as part of the NDS static
     * area, which on a DSi ROM holds the DSi header extension
     * (modcrypt descriptors, HMACs, RSA signature). Those bytes are
     * saved before the op and restored after it, so a DSi title keeps
     * its extension; see the extended-header layout in ndstool's
     * header.h. Modcrypt below reads the preserved fields. */
    std::vector<uint8_t> dsi_ext;
    if ((info.unitcode & 2) && (ops & NDS_OP_SECURE_DECRYPT) &&
        info.secure != "decrypted") {
        int fd = open(path, O_RDONLY);
        dsi_ext.resize(0xE00);
        if (fd < 0 || !pread_full(fd, dsi_ext.data(), dsi_ext.size(), 0x200)) {
            if (fd >= 0) close(fd);
            emit("ERR: cannot read the DSi header extension");
            return 22;
        }
        close(fd);
    }
    auto restore_dsi_ext = [&]() -> bool {
        if (dsi_ext.empty()) return true;
        int fd = open(path, O_WRONLY);
        if (fd < 0) return false;
        bool ok = pwrite_full(fd, dsi_ext.data(), dsi_ext.size(), 0x200);
        close(fd);
        return ok;
    };
    if (ops & NDS_OP_SECURE_DECRYPT) {
        if (info.secure == "decrypted") {
            emit("secure area already decrypted; nothing to do");
        } else {
            emit("decrypting secure area");
            if (cancelled_now()) return 13;
            if (progress) progress(10);
            int src = run_secure_decrypt(path);
            if (src == 1) {
                emit("ERR: secure-area decryption failed verification "
                     "(bad or corrupt secure area)");
                return 23;
            }
            if (src != 0) {
                emit("ERR: secure-area decryption failed (IO error)");
                return 22;
            }
            if (!restore_dsi_ext()) {
                emit("ERR: restoring the DSi header extension failed");
                return 22;
            }
            if (progress) progress(20);
            emit("secure area decrypted");
        }
        if (outcome) outcome->secure = "decrypted";
    }
    if (cancelled_now()) return 13;

    /* Header CRC: a bad stored value never refuses the ROM (ndstool
     * decrypts regardless and preserves it on decrypt, leaving the
     * output's header CRC wrong). Recompute it here whenever the
     * sniff found it bad, so a successful process writes a header
     * CRC that checks out. */
    if (!info.header_crc_ok) {
        emit("WARNING: header CRC mismatch; the ROM will still be "
             "processed and the header CRC recomputed in the output");
        if (!fix_header_crc(path)) {
            emit("ERR: fixing the header CRC failed");
            return 22;
        }
        emit("header CRC fixed");
    }

    /* Modcrypt: AES-CTR, so the transform is its own inverse. The
     * state detected from the header digests (see nds_sniff_fd) makes
     * an already-decrypted request a logged no-op; when the digests
     * match neither form (unknown, e.g. homebrew with zeroed digests)
     * the transform is applied anyway, with a warning. The header
     * fields it reads (0x300, 0x314, 0x350) sit in the preserved DSi
     * extension. */
    if (ops & NDS_OP_MODCRYPT_DECRYPT) {
        if (info.modcrypt == "decrypted") {
            emit("modcrypt areas already decrypted; nothing to do");
        } else {
            if (info.modcrypt == "unknown") {
                emit("WARNING: modcrypt state unknown (header digests do "
                     "not verify); the decrypt transform will toggle "
                     "the modcrypt areas");
            }
            emit("decrypting modcrypt areas");
            FILE *f = fopen(path, "r+b");
            if (!f) {
                emit("ERR: cannot open the staged file for modcrypt");
                return 22;
            }
            ModcryptProgress mp{&progress, &cancelled};
            int mrc = nds_modcrypt_apply(f, hdr, info.file_size,
                                         modcrypt_progress, &mp);
            fclose(f);
            if (mrc == ECANCELED) return 13;
            if (mrc != 0) {
                emit("ERR: modcrypt pass failed (IO error)");
                return 22;
            }
            emit("modcrypt areas done");
            if (outcome && info.modcrypt != "unknown") {
                outcome->modcrypt = "decrypted";
            }
        }
    }

    if (cancelled_now()) return 13;

    if (ops & NDS_OP_TRIM) {
        if (!info.trim_available) {
            emit("trim size in header not usable; leaving file untrimmed");
        } else {
            emit("trimming to the used size");
            if (progress) progress(80);
            if (truncate(path, (off_t)info.trim_size) != 0) {
                emit("ERR: trimming the staged file failed");
                return 22;
            }
            if (outcome) outcome->trimmed = info.trim_size < info.file_size;
        }
    }

    if (progress) progress(100);
    return 0;
}

bool nds_copy_fd_to_path(int fd, const char *path,
                         const std::function<void(int)> &progress,
                         const std::function<bool()> &cancelled) {
    if (fd < 0 || !path) return false;
    struct stat st;
    uint64_t total = 0;
    if (fstat(fd, &st) == 0 && S_ISREG(st.st_mode)) total = (uint64_t)st.st_size;
    /* Read from offset 0, but leave the fd where it was, like the
     * pread-based sniff does. A non-seekable fd (pipe/socket) cannot
     * be read from 0 this way and fails here. */
    off_t saved = lseek(fd, 0, SEEK_CUR);
    if (saved == (off_t)-1) return false;
    if (lseek(fd, 0, SEEK_SET) == (off_t)-1) return false;
    int out = open(path, O_WRONLY | O_CREAT | O_TRUNC, 0600);
    if (out < 0) {
        (void)lseek(fd, saved, SEEK_SET);
        return false;
    }
    constexpr size_t kBuf = 256 * 1024;
    std::unique_ptr<char[]> buf(new char[kBuf]);
    uint64_t done = 0;
    bool ok = true;
    for (;;) {
        if (cancelled && cancelled()) { ok = false; break; }
        ssize_t n = read(fd, buf.get(), kBuf);
        if (n < 0 && errno == EINTR) continue;
        if (n < 0) { ok = false; break; }
        if (n == 0) break;
        ssize_t w = 0;
        while (w < n) {
            ssize_t k = write(out, buf.get() + w, (size_t)(n - w));
            if (k < 0 && errno == EINTR) continue;
            if (k <= 0) { ok = false; break; }
            w += k;
        }
        if (!ok) break;
        done += (uint64_t)n;
        if (progress && total > 0) {
            progress((int)(done * 100 / total));
        }
    }
    close(out);
    (void)lseek(fd, saved, SEEK_SET);
    return ok;
}

bool nds_copy_path_to_fd(const char *path, int fd, uint64_t max_len,
                         const std::function<void(int)> &progress,
                         const std::function<bool()> &cancelled) {
    int in = open(path, O_RDONLY);
    if (in < 0 || fd < 0) {
        if (in >= 0) close(in);
        return false;
    }
    struct stat st;
    uint64_t total = 0;
    if (fstat(in, &st) == 0 && S_ISREG(st.st_mode)) total = (uint64_t)st.st_size;
    if (max_len != 0 && max_len < total) total = max_len;
    /* Truncate/rewrite from 0 is the contract for outFd, so a fd
     * that cannot be truncated or rewound (e.g. a pipe) fails here
     * instead of silently appending at its current offset. */
    struct stat ost;
    if (fstat(fd, &ost) == 0 && S_ISREG(ost.st_mode)) {
        if (ftruncate(fd, 0) != 0) {
            close(in);
            return false;
        }
    }
    if (lseek(fd, 0, SEEK_SET) == (off_t)-1) {
        close(in);
        return false;
    }
    constexpr size_t kBuf = 256 * 1024;
    std::unique_ptr<char[]> buf(new char[kBuf]);
    uint64_t done = 0;
    bool ok = true;
    for (;;) {
        if (cancelled && cancelled()) { ok = false; break; }
        size_t want = kBuf;
        if (max_len != 0 && done + want > max_len) {
            want = (size_t)(max_len - done);
            if (want == 0) break;
        }
        ssize_t n = read(in, buf.get(), want);
        if (n < 0 && errno == EINTR) continue;
        if (n < 0) { ok = false; break; }
        if (n == 0) break;
        ssize_t w = 0;
        while (w < n) {
            ssize_t k = write(fd, buf.get() + w, (size_t)(n - w));
            if (k < 0 && errno == EINTR) continue;
            if (k <= 0) { ok = false; break; }
            w += k;
        }
        if (!ok) break;
        done += (uint64_t)n;
        if (progress && total > 0) {
            progress((int)(done * 100 / total));
        }
    }
    if (ok && max_len == 0 && total > 0 && done != total) ok = false;
    close(in);
    return ok;
}
