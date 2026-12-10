#pragma once

#include <cstdint>
#include <functional>
#include <string>

/* Shared NDS/DSi core: header sniffing and in-place transforms on a
 * staged copy of the ROM. Used by the JNI layer (nds_jni.cpp) and by
 * the host test driver; contains no JNI. Operation bits and return
 * codes (0 ok, 13 cancelled, 20 not an NDS/DSi ROM,
 * 21 op not applicable, 22 IO error, 23 secure-area verification
 * failed). */

struct NdsInfo {
    std::string family;        // "nds" | "dsi-enhanced" | "dsi-only"
    std::string title;         // header 0x00, trimmed ASCII
    std::string gamecode;      // header 0x0C
    std::string maker;         // header 0x10
    std::string banner_title;  // English banner title, lines but the last
    std::string secure;        // "encrypted" | "decrypted" | "none"
    std::string modcrypt;      // "encrypted" | "decrypted" | "unknown" |
                               // "none" (unknown = header HMAC digests
                               // match neither the stored nor the
                               // decrypted ARM9i/ARM7i bytes)
    uint64_t used_size = 0;    // header used size (0x210 or 0x80 rule;
                               // file_size when trim is unavailable)
    uint64_t file_size = 0;
    uint32_t unitcode = 0;
    uint32_t arm9_rom_offset = 0;
    uint64_t trim_size = 0;    // where trim cuts: the used size, plus
                               // the 0x88 Download Play signature block
                               // when one follows it
    bool trim_available = false;
    bool modcrypt_present = false;
    bool header_crc_ok = true;   // stored header CRC (0x15E) matches the
                                 // computed one; process warns and
                                 // recomputes it in the output when it
                                 // does not (info never rejects on it)
};

struct NdsOutcome {
    std::string secure;
    std::string modcrypt;
    bool trimmed = false;
};

/* Sniffs an open fd (read from offset 0 via pread; the fd position is
 * left alone). Returns 0 and fills out when the fd is an NDS/DSi ROM,
 * 20 when it is not (logo CRC / unitcode sanity fails), 22 on IO error
 * or a truncated ROM with a valid header (out then holds the fields
 * readable from the first 0x160 bytes). */
int nds_sniff_fd(int fd, NdsInfo &out);
int nds_sniff_path(const char *path, NdsInfo &out);

/* The "key=value" lines nativeNdsInfo returns, '\n'-separated. */
std::string nds_format_info(const NdsInfo &info);

/* Banner icon (GBATEK "DS Cartridge Icons/Title"): the bitmap at
 * banner+0x20 (0x200 bytes, 32x32 4bpp in 8x8 tiles) with the palette
 * at banner+0x220 (16 x BGR555; colour 0 transparent), banner itself
 * at the header offset 0x68. On success out_argb holds 32*32
 * ARGB8888 pixels, row-major, and the return is true; false when
 * there is no banner icon wholly inside the file. */
bool nds_banner_icon_fd(int fd, uint32_t *out_argb);
bool nds_banner_icon_path(const char *path, uint32_t *out_argb);

/* Applies ops to the file at path in place (secure-area decrypt
 * via the vendored ndstool code, modcrypt via patch/nds_modcrypt.c,
 * trim by truncation). log/progress/cancelled may be null (progress is
 * reported 0..100 over this call). On success, outcome (when given)
 * holds the resulting secure/modcrypt states. Calls on different files
 * may run concurrently: each works on its own staged file, and the
 * secure-area section (the only part using the vendored ndstool
 * globals) is serialized internally. */
int nds_process_staged(const char *path, int ops,
                       const std::function<void(const std::string &)> &log,
                       const std::function<void(int)> &progress,
                       const std::function<bool()> &cancelled,
                       NdsOutcome *outcome);

/* Streaming copies used for staging and for writing the result out.
 * Both need seekable fds and fail (false) on ones that are not:
 * fd_to_path reads fd from offset 0 and leaves its position where
 * it was; path_to_fd truncates fd and rewrites it from 0.
 * progress, when set, receives 0..100 of the bytes copied; cancelled,
 * when set, aborts the copy (the partial file is left behind for the
 * caller to remove). path_to_fd stops after max_len bytes when
 * max_len != 0. */
bool nds_copy_fd_to_path(int fd, const char *path,
                         const std::function<void(int)> &progress,
                         const std::function<bool()> &cancelled);
bool nds_copy_path_to_fd(const char *path, int fd, uint64_t max_len,
                         const std::function<void(int)> &progress,
                         const std::function<bool()> &cancelled);

/* Operation bits (same values as the Kotlin constants). Bits 2 and 8
 * are invalid: there is no re-encryption. */
enum {
    NDS_OP_SECURE_DECRYPT = 1,
    NDS_OP_MODCRYPT_DECRYPT = 4,
    NDS_OP_TRIM = 16,
};
