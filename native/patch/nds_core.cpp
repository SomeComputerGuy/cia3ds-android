/* Shared NDS/DSi core: header sniffing plus the in-place secure-area,
 * modcrypt and trim transforms on a staged ROM copy. The secure-area
 * Blowfish work is the vendored devkitPro ndstool code
 * (native/third_party/ndstool); the header helpers below
 * (CalcHeaderCRC, CalcLogoCRC, DetectRomType, CalcSecureAreaCRC)
 * follow its header.cpp, and the `header`/`fNDS` globals it uses are
 * defined here and reset on every call.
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
 * ndstool.h). EnDecryptSecureArea fills `header` from the file itself
 * and opens `fNDS`; we zero both before every call. */
Header header;
FILE *fNDS = nullptr;

/* The four header helpers encryption.cpp needs, following devkitPro
 * ndstool's header.cpp (CalcHeaderCRC :26, CalcLogoCRC :34,
 * DetectRomType :42, CalcSecureAreaCRC :59). */

unsigned short CalcHeaderCRC(Header &h) {
    return CalcCrc16((unsigned char *)&h, 0x15E);
}

unsigned short CalcLogoCRC(Header &h) {
    return CalcCrc16((unsigned char *)&h + 0xC0, 156);
}

int DetectRomType() {
    /* -1 on a failed read/seek: EnDecryptSecureArea treats anything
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

unsigned short CalcSecureAreaCRC(bool encrypt) {
    if (fseek(fNDS, 0x4000, SEEK_SET) != 0) return 0;
    unsigned char data[0x4000];
    /* On a short read the CRC is meaningless; return 0 and leave the
     * stream error indicator set so the caller (EnDecryptSecureArea)
     * reports the IO error instead of writing the bogus CRC. */
    if (fread(data, 1, 0x4000, fNDS) != 0x4000) return 0;
    if (encrypt) encrypt_arm9(*(u32 *)header.gamecode, data);
    return CalcCrc16(data, 0x4000);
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

std::string banner_first_line(int fd, uint64_t banner_off, uint64_t file_size) {
    /* Banner: version(2) crc(2) reserved(28) tiles(0x200) palette(0x20),
     * then 6 languages x 128 UTF-16LE code units in the order
     * Japanese, English, French, German, Italian, Spanish (ndstool
     * banner.cpp). The English title is slot 1; its first line ends at
     * a 0x000A code unit. Titles must not contain '\n' in the info
     * string, so stop at the line break. */
    const uint64_t title_off = banner_off + 0x240 + 0x100;
    if (banner_off == 0 || title_off + 0x100 > file_size) return "";
    uint8_t buf[0x100];
    if (!pread_full(fd, buf, sizeof(buf), title_off)) return "";
    std::string out;
    for (size_t i = 0; i + 1 < sizeof(buf); i += 2) {
        uint16_t cu = rd_u16_le(buf + i);
        if (cu == 0x0000 || cu == 0x000A || cu == 0x000D) break;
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
 * (`header`/`fNDS` above, `card_hash`/`arg2`/`global3_*` in
 * encryption.cpp) and reseeds libc rand, so concurrent secure ops
 * would interleave on that state and corrupt each other's output.
 * Serialize run_secure_op and verify_encrypted_secure (the only
 * entries into the vendored code); the app runs one job at a time
 * anyway. */
std::mutex secure_area_mutex;

int run_secure_op(const char *path, char opt) {
    std::lock_guard<std::mutex> lock(secure_area_mutex);
    memset(&header, 0, sizeof(header));
    fNDS = nullptr;
    std::string p = path;
    int rc = EnDecryptSecureArea(p.data(), opt);
    fNDS = nullptr;
    return rc;
}

/* Whether the secure area at 0x4000 really is an encrypted secure
 * area for this ROM's gamecode: decrypt a memory copy of its first
 * 0x800 bytes with the vendored decrypt_arm9, whose "encryObj"
 * magic check (encryption.cpp) fails on corrupt data. The staged
 * file is not touched. Returns 0 when verified, 1 on verification
 * failure, -1 on IO error. */
int verify_encrypted_secure(const char *path) {
    int fd = open(path, O_RDONLY);
    if (fd < 0) return -1;
    uint8_t gamecode[4];
    unsigned char data[0x800];
    bool ok = pread_full(fd, gamecode, sizeof(gamecode), 0x0C) &&
              pread_full(fd, data, sizeof(data), 0x4000);
    close(fd);
    if (!ok) return -1;
    uint32_t gc;
    memcpy(&gc, gamecode, sizeof(gc));
    { /* decrypt_arm9 reseeds the vendored card_hash/arg2 globals;
         hold the same mutex as run_secure_op so a concurrent secure
         op cannot interleave init2 state into this verification. */
        std::lock_guard<std::mutex> lock(secure_area_mutex);
        return decrypt_arm9(gc, data);
    }
}

/* Recomputes the stored header CRC (0x15E) from the file's current
 * header bytes when it does not check out; a no-op when it already
 * matches (e.g. after the encrypt path recomputed it). */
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
     * header CRC as INVALID but still decrypts/encrypts the ROM (its
     * ShowHeaderInfo only prints the verdict, and
     * EnDecryptSecureArea never compares it), so dumps with a bad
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
            out.secure = "none";   // multiboot stub, nothing to encrypt
        } else {
            out.secure = "encrypted";
        }
    }

    out.banner_title = banner_first_line(fd, rd_u32_le(hdr + 0x68), out.file_size);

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
    out.trim_size = used;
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
     * caller can tell a programming error from a truncated dump. */
    if ((ops & ~(NDS_OP_SECURE_DECRYPT | NDS_OP_SECURE_ENCRYPT |
                 NDS_OP_MODCRYPT_DECRYPT | NDS_OP_MODCRYPT_ENCRYPT |
                 NDS_OP_TRIM)) != 0 ||
        ((ops & NDS_OP_SECURE_DECRYPT) && (ops & NDS_OP_SECURE_ENCRYPT)) ||
        ((ops & NDS_OP_MODCRYPT_DECRYPT) && (ops & NDS_OP_MODCRYPT_ENCRYPT))) {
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
    if ((ops & (NDS_OP_SECURE_DECRYPT | NDS_OP_SECURE_ENCRYPT)) &&
        info.secure == "none") {
        emit("ERR: this ROM has no secure area to encrypt or decrypt");
        return 21;
    }
    if ((ops & (NDS_OP_SECURE_DECRYPT | NDS_OP_SECURE_ENCRYPT)) &&
        info.file_size < 0x8000) {
        emit("ERR: file is truncated inside the secure area");
        return 22;
    }
    if ((ops & (NDS_OP_MODCRYPT_DECRYPT | NDS_OP_MODCRYPT_ENCRYPT)) &&
        !info.modcrypt_present) {
        emit("ERR: this ROM has no modcrypt areas");
        return 21;
    }
    /* An unusable trim size (trim_available false without the file
     * being shorter than the header claims) is not an error: the trim
     * below is skipped and the file is left untrimmed, so Trimmed
     * output formats still produce a copy. */

    uint8_t hdr[0x4000];
    if (ops & (NDS_OP_MODCRYPT_DECRYPT | NDS_OP_MODCRYPT_ENCRYPT)) {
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

    /* Secure area, via the vendored ndstool code. Encrypting also
     * writes the card encryption tables and recomputes the secure-area
     * and header CRCs; decrypting zeroes the static area. Both exactly
     * as ndstool -se/-sd do, except on DSi titles: ndstool zeroes
     * 0x200..0x1000 (encrypt) resp. 0x200..0x4000 (decrypt) as part of
     * the NDS static area, which on a DSi ROM holds the DSi header
     * extension (modcrypt descriptors, HMACs, RSA signature). Those
     * bytes are saved before the op and restored after it, so a DSi
     * title keeps its extension; see the extended-header layout in
     * ndstool's header.h. Modcrypt below reads the preserved fields. */
    std::vector<uint8_t> dsi_ext;
    if ((info.unitcode & 2) &&
        (ops & (NDS_OP_SECURE_DECRYPT | NDS_OP_SECURE_ENCRYPT)) &&
        !((ops & NDS_OP_SECURE_DECRYPT) && info.secure == "decrypted") &&
        !((ops & NDS_OP_SECURE_ENCRYPT) && info.secure == "encrypted")) {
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
            int src = run_secure_op(path, 'd');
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
    if (ops & NDS_OP_SECURE_ENCRYPT) {
        if (info.secure == "encrypted") {
            /* "Encrypted" here is by elimination (anything but the
             * decrypted marker pair or a zero multiboot stub), so
             * corrupt and half-marker areas land here too. Only
             * no-op when the area really decrypts; otherwise fail
             * verification like the decrypt op does. */
            int vrc = verify_encrypted_secure(path);
            if (vrc == 1) {
                emit("ERR: secure-area encryption failed verification "
                     "(bad or corrupt secure area)");
                return 23;
            }
            if (vrc != 0) {
                emit("ERR: secure-area encryption failed (IO error)");
                return 22;
            }
            emit("secure area already encrypted; nothing to do");
        } else {
            emit("encrypting secure area");
            if (cancelled_now()) return 13;
            if (progress) progress(10);
            int src = run_secure_op(path, 'e');
            if (src == 1) {
                emit("ERR: secure-area encryption failed verification");
                return 23;
            }
            if (src != 0) {
                emit("ERR: secure-area encryption failed (IO error)");
                return 22;
            }
            if (!restore_dsi_ext()) {
                emit("ERR: restoring the DSi header extension failed");
                return 22;
            }
            if (progress) progress(20);
            emit("secure area encrypted");
        }
        if (outcome) outcome->secure = "encrypted";
    }

    if (cancelled_now()) return 13;

    /* Header CRC: a bad stored value never refuses the ROM (ndstool
     * decrypts/encrypts regardless and preserves it on decrypt,
     * leaving the output's header CRC wrong). Recompute it here
     * whenever the sniff found it bad, so a successful process
     * writes a header CRC that checks out; the encrypt path already
     * recomputed it, in which case this finds nothing to do. */
    if (!info.header_crc_ok) {
        emit("WARNING: header CRC mismatch; the ROM will still be "
             "processed and the header CRC recomputed in the output");
        if (!fix_header_crc(path)) {
            emit("ERR: fixing the header CRC failed");
            return 22;
        }
        emit("header CRC fixed");
    }

    /* Modcrypt: AES-CTR, so decrypt and encrypt are the same XOR pass.
     * The state detected from the header digests (see nds_sniff_fd)
     * makes an already-satisfied request a logged no-op; when the
     * digests match neither form (unknown, e.g. homebrew with zeroed
     * digests) the transform always toggles, with a warning. The
     * header fields it reads (0x300, 0x314, 0x350) sit in the
     * preserved DSi extension. */
    if (ops & (NDS_OP_MODCRYPT_DECRYPT | NDS_OP_MODCRYPT_ENCRYPT)) {
        bool want_decrypt = (ops & NDS_OP_MODCRYPT_DECRYPT) != 0;
        if (want_decrypt && info.modcrypt == "decrypted") {
            emit("modcrypt areas already decrypted; nothing to do");
        } else if (!want_decrypt && info.modcrypt == "encrypted") {
            emit("modcrypt areas already encrypted; nothing to do");
        } else {
            if (info.modcrypt == "unknown") {
                emit("WARNING: modcrypt state unknown (header digests do "
                     "not verify); the requested transform will toggle "
                     "the modcrypt areas");
            }
            emit(want_decrypt ? "decrypting modcrypt areas"
                              : "encrypting modcrypt areas");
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
                outcome->modcrypt = want_decrypt ? "decrypted" : "encrypted";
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
