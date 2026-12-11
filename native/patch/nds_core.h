#pragma once

#include <cstdint>
#include <functional>
#include <string>

#include "nds_modcrypt.h"

/* Shared NDS/DSi core: header sniffing and in-place transforms on a
 * staged copy of the ROM. Used by the JNI layer (nds_jni.cpp);
 * contains no JNI. Operation bits and return
 * codes (0 ok, 13 cancelled, 20 not an NDS/DSi ROM,
 * 21 op not applicable, 22 IO error, 23 secure-area verification
 * failed or truncated ROM). */

/* Secure-area state, from the first two words at 0x4000. */
enum NdsSecureState {
    NDS_SECURE_NONE = 0,     /* no secure area (homebrew/multiboot) */
    NDS_SECURE_ENCRYPTED,
    NDS_SECURE_DECRYPTED,
};

struct NdsInfo {
    std::string family;        // "nds" | "dsi-enhanced" | "dsi-only"
    std::string title;         // header 0x00, trimmed ASCII
    std::string gamecode;      // header 0x0C
    std::string maker;         // header 0x10
    std::string banner_title;  // English banner title, lines but the last
    /* Decoded banner icon (32x32 ARGB8888, row-major) when the sniff
     * found one wholly inside the file; the sniff decodes it from the
     * same single banner read as banner_title (see nds_core.cpp). */
    uint32_t banner_icon[32 * 32] = {};
    bool has_banner_icon = false;
    enum NdsSecureState secure = NDS_SECURE_NONE;
    /* UNKNOWN is the provisional value (header HMAC digests match
     * neither the stored nor the decrypted ARM9i/ARM7i bytes); NONE
     * means modcrypt is disabled or has no areas, so the two states
     * are told apart by this field alone. */
    enum NdsModcryptState modcrypt = NDS_MODCRYPT_STATE_NONE;
    uint64_t used_size = 0;    // header used size (0x210 or 0x80 rule;
                               // file_size only when the header used
                               // size is below 0x4000 -- the raw header
                               // value is kept otherwise, even past
                               // the end of a truncated dump)
    uint64_t file_size = 0;
    uint32_t unitcode = 0;
    uint32_t arm9_rom_offset = 0;
    uint64_t trim_size = 0;    // where trim cuts: the used size, plus
                               // the 0x88 Download Play signature block
                               // when one follows it
    bool trim_available = false;
    /* True when the sniff stopped before judging the secure/modcrypt
     * areas because the file is shorter than they need (the 0x4000
     * header, or the secure words at 0x4000 when the ARM9 offset is
     * at or past 0x4000): their fields above still hold the
     * provisional NONE defaults and are no finding (the info text
     * reports truncated=1 so callers map them to unknown instead).
     * A failed read of a big-enough file leaves this false: that is
     * an IO error, not a truncation. */
    bool truncated = false;
    bool header_crc_ok = true;   // stored header CRC (0x15E) matches the
                                 // computed one; process warns and
                                 // recomputes it in the output when an
                                 // op was requested and it does not
                                 // (info never rejects on it)
};

/* Sniffs an open fd (read from offset 0 via pread; the fd position is
 * left alone). Returns 0 and fills out when the fd is an NDS/DSi ROM,
 * 20 when it is not (logo CRC / unitcode sanity fails), 22 on IO error
 * or a truncated ROM with a valid header (out then holds the fields
 * readable from the first 0x160 bytes). want_modcrypt gates the
 * modcrypt detect pass: pass true when the caller will read
 * out.modcrypt (the info previews); a process entry handing its
 * info on to nds_process_staged passes the modcrypt ops bit, so a
 * job that will not toggle the areas pays no AES+SHA1 pass and
 * out.modcrypt stays at its NONE default (not a finding). */
int nds_sniff_fd(int fd, NdsInfo &out, bool want_modcrypt);

/* The header-only half of the sniff's ROM test, for callers holding
 * just a file prefix (the UI's save-as naming check): true when the
 * first 0x160 bytes pass the logo-CRC and unitcode sanity checks
 * nds_sniff_fd applies before it fills the family. Needs at least
 * 0x160 bytes; shorter input is false. */
bool nds_looks_like_rom_header(const uint8_t *hdr, size_t len);

/* The "key=value" lines nativeNdsInfo returns, '\n'-separated. */
std::string nds_format_info(const NdsInfo &info);

/* The text forms of the two area states ("none"/"encrypted"/
 * "decrypted", plus "unknown" for modcrypt), for the JNI text
 * protocol; the core itself compares the enums. */
const char *nds_secure_state_name(enum NdsSecureState state);
const char *nds_modcrypt_state_name(enum NdsModcryptState state);

/* Applies ops to the file at path in place (secure-area decrypt
 * via the vendored ndstool code, modcrypt via patch/nds_modcrypt.c,
 * trim by truncation). log/progress/cancelled may be null (progress is
 * reported 0..100 over this call). Calls on different files
 * may run concurrently: each works on its own staged file, and the
 * secure-area decrypt keeps its state in per-call locals.
 * info is the caller's validated sniff of this same file (from
 * nds_sniff_fd on the input fd or its staged copy): the core trusts
 * its secure/modcrypt/trim fields and reads only the 0x4000-byte
 * header snapshot from the staged file, so a modcrypt job detects
 * the state once, in that sniff. The caller rejects a truncated
 * info first (23); the core refuses one too, and refuses a staged
 * file whose size differs from info.file_size (22) -- one fstat, so
 * a short staging copy can never be trusted against the sniff. */
int nds_process_staged(const char *path, int ops, const NdsInfo &info,
                       const std::function<void(const std::string &)> &log,
                       const std::function<void(int)> &progress,
                       const std::function<bool()> &cancelled);

/* Operation bits (same values as the Kotlin constants). Bits 2 and 8
 * are invalid: there is no re-encryption. */
enum {
    NDS_OP_SECURE_DECRYPT = 1,
    NDS_OP_MODCRYPT_DECRYPT = 4,
    NDS_OP_TRIM = 16,
};
