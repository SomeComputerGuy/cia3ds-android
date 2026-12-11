#ifndef CIA3DS_NDS_MODCRYPT_H
#define CIA3DS_NDS_MODCRYPT_H

#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

/* One modcrypt region from the DSi header descriptors at 0x220..0x22F. */
struct NdsModcryptArea {
    uint32_t offset;
    uint32_t size;
};

/* Reports whether modcrypt is enabled in this header (flag bit 0x1C.1)
 * and fills areas[] with the regions that have a nonzero size.
 * areas[] is zeroed first, so it is defined on every return path
 * (both slots zero when modcrypt is disabled). header must point to
 * at least 0x360 bytes. Returns the number of areas (0, 1 or 2). */
int nds_modcrypt_areas(const uint8_t *header, struct NdsModcryptArea areas[2]);

/* Reports whether a pair of modcrypt descriptors describes regions
 * that are safe to transform: every area with a nonzero size must lie
 * inside the file, at or after the 0x4000-byte header, and (when
 * secure_present) clear of the secure area at 0x4000..0x8000. The two
 * areas may overlap each other (GBATEK, "Modcrypt (AES-CTR)"); applying
 * both XORs their shared bytes with both keystreams. Size-0 descriptors
 * are unused and skipped. Returns 1 when sane, 0 otherwise. */
int nds_modcrypt_areas_sane(const struct NdsModcryptArea areas[2],
                            uint64_t file_size, int secure_present);

/* XORs every modcrypt region of the file behind fd in place with its
 * AES-CTR keystream (the transform is its own inverse, so this
 * decrypts the areas). fd must be open read/write; its position is
 * left alone. header is the file's 0x4000-byte cartridge header (only
 * the first 0x360 bytes are read) and file_size is used to validate
 * the region descriptors. progress, when non-NULL, is called with a
 * percentage 0..100 across both regions and may return nonzero to
 * abort. Returns 0 on success, EINVAL when fd or header is NULL, when
 * modcrypt is disabled or the descriptors fail
 * nds_modcrypt_areas_sane, EIO on read/write failure, and ECANCELED
 * when progress requested an abort. */
int nds_modcrypt_apply(int fd, const uint8_t *header, uint64_t file_size,
                       int (*progress)(void *ctx, int percent), void *ctx);

/* Modcrypt area state, from the header's SHA1-HMAC digests of the
 * decrypted ARM9i/ARM7i binaries (header 0x350 / 0x364). */
enum NdsModcryptState {
    NDS_MODCRYPT_STATE_NONE = 0,     /* modcrypt disabled or no areas */
    NDS_MODCRYPT_STATE_DECRYPTED,    /* stored bytes match the digests */
    NDS_MODCRYPT_STATE_ENCRYPTED,    /* only modcrypt-decrypted bytes match */
    NDS_MODCRYPT_STATE_UNKNOWN,      /* neither form matches */
};

/* Detects the modcrypt state of the ROM behind fd (read only; the fd
 * position is left alone). header must point to at least 0x4000 bytes.
 * The ARM9i digest is checked over the ARM9i binary (header 0x1C0 /
 * 0x1CC) and the ARM7i digest over the ARM7i binary (0x1D0 / 0x1DC);
 * the decrypted form XORs every byte with the keystream of each
 * modcrypt area overlapping it. A
 * binary with size 0, one lying outside file_size, or one overlapped
 * by no modcrypt area (its stored and decrypted forms are then
 * identical) gives no evidence. Returns 0 with *state_out set (UNKNOWN
 * on any read failure), EINVAL for NULL arguments. */
int nds_modcrypt_detect_state(int fd, const uint8_t *header,
                              uint64_t file_size,
                              enum NdsModcryptState *state_out);

#ifdef __cplusplus
}
#endif

#endif /* CIA3DS_NDS_MODCRYPT_H */
