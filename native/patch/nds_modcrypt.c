/* DSi modcrypt (GBATEK, "DSi Cartridge Header" / "Modcrypt (AES-CTR)").
 *
 * The regions described at header 0x220..0x22F are XORed with an AES-CTR
 * keystream; the transform is its own inverse, so applying it decrypts
 * the areas. The key
 * is derived from the header itself: for retail titles
 *   Key = ROL42((Key_X XOR Key_Y) + FFFEFB4E295902582A680F5F1A4F3E79)
 * with Key_X = "Nintendo" || gamecode || reversed(gamecode) and
 * Key_Y = header[0x350..0x35F]; debug titles (0x1C bit2 set, or 0x1BF
 * bit7 set) use header[0x00..0x0F] directly. No key material is built
 * in here. Area 1's IV is header[0x300..0x30F], area 2's is
 * header[0x314..0x323]; the DSi AES engine works on byte-reversed
 * keys and counters, incremented big-endian over the reversed bytes
 * (equivalently little-endian over the header bytes).
 */
#include "nds_modcrypt.h"

#include <errno.h>
#include <string.h>
#include <unistd.h>

#include "mbedtls/aes.h"
#include "mbedtls/sha1.h"

#define MODCRYPT_FLAG_OFFSET 0x1Cu
#define MODCRYPT_FLAG_ENABLED 0x02u
#define MODCRYPT_FLAG_DEBUG_KEY 0x04u
#define MODCRYPT_DEBUG_FLAG_OFFSET 0x1BFu
#define MODCRYPT_DEBUG_FLAG 0x80u

#define MODCRYPT_AREA1_OFFSET 0x220u
#define MODCRYPT_AREA2_OFFSET 0x228u
#define MODCRYPT_AREA1_IV 0x300u
#define MODCRYPT_AREA2_IV 0x314u
#define MODCRYPT_KEY_Y 0x350u

#define MODCRYPT_CHUNK 0x8000u

#define HEADER_ARM9_OFFSET 0x20u
#define SECURE_AREA_OFFSET 0x4000u
#define SECURE_AREA_SIZE 0x4000u

static uint32_t rd_u32_le(const uint8_t *p) {
    return (uint32_t)p[0] | ((uint32_t)p[1] << 8)
         | ((uint32_t)p[2] << 16) | ((uint32_t)p[3] << 24);
}

/* 128-bit addition over little-endian bytes (byte 0 is least
 * significant), as in GBATEK's "Key = ((Key_X XOR Key_Y) + const)". */
static void add128_le(uint8_t v[16], const uint8_t c[16]) {
    unsigned int carry = 0;
    for (int i = 0; i < 16; i++) {
        unsigned int s = (unsigned int)v[i] + c[i] + carry;
        v[i] = (uint8_t)s;
        carry = s >> 8;
    }
}

/* Rotate a little-endian 128-bit value left by 42 bits. */
static void rol42_le(uint8_t v[16]) {
    uint8_t out[16];
    const int byte_shift = 42 / 8;   /* 5 */
    const int bit_shift = 42 % 8;    /* 2 */
    for (int i = 0; i < 16; i++) {
        uint8_t lo = v[(i - byte_shift + 16) % 16];
        uint8_t hi = v[(i - byte_shift - 1 + 16) % 16];
        out[i] = (uint8_t)((lo << bit_shift) | (hi >> (8 - bit_shift)));
    }
    memcpy(v, out, 16);
}

static void derive_key(const uint8_t *header, uint8_t key[16]) {
    if ((header[MODCRYPT_FLAG_OFFSET] & MODCRYPT_FLAG_DEBUG_KEY) ||
        (header[MODCRYPT_DEBUG_FLAG_OFFSET] & MODCRYPT_DEBUG_FLAG)) {
        memcpy(key, header, 16);
        return;
    }

    /* FFFEFB4E295902582A680F5F1A4F3E79h, little-endian bytes. */
    static const uint8_t kConstant[16] = {
        0x79, 0x3E, 0x4F, 0x1A, 0x5F, 0x0F, 0x68, 0x2A,
        0x58, 0x02, 0x59, 0x29, 0x4E, 0xFB, 0xFE, 0xFF,
    };
    uint8_t key_x[16];
    memcpy(key_x, "Nintendo", 8);
    memcpy(key_x + 8, header + 0x0C, 4);          /* gamecode, forwards  */
    key_x[12] = header[0x0F];                     /* gamecode, backwards */
    key_x[13] = header[0x0E];
    key_x[14] = header[0x0D];
    key_x[15] = header[0x0C];

    for (int i = 0; i < 16; i++) {
        key[i] = (uint8_t)(key_x[i] ^ header[MODCRYPT_KEY_Y + i]);
    }
    add128_le(key, kConstant);
    rol42_le(key);
}

int nds_modcrypt_areas(const uint8_t *header, struct NdsModcryptArea areas[2]) {
    if (!(header[MODCRYPT_FLAG_OFFSET] & MODCRYPT_FLAG_ENABLED)) {
        return 0;
    }
    int count = 0;
    for (int i = 0; i < 2; i++) {
        uint32_t off = MODCRYPT_AREA1_OFFSET + (uint32_t)i * 8;
        areas[i].offset = rd_u32_le(header + off);
        areas[i].size = rd_u32_le(header + off + 4);
        if (areas[i].size != 0) {
            count++;
        }
    }
    return count;
}

int nds_modcrypt_areas_sane(const struct NdsModcryptArea areas[2],
                            uint64_t file_size, int secure_present) {
    /* The header (0x0000..0x4000) and, when present, the secure area
     * (0x4000..0x8000) are never rewritten by a modcrypt pass, and two
     * overlapping areas would XOR their shared bytes twice. */
    const uint64_t secure_begin = SECURE_AREA_OFFSET;
    const uint64_t secure_end = secure_begin + SECURE_AREA_SIZE;
    for (int i = 0; i < 2; i++) {
        if (areas[i].size == 0) continue;
        const uint64_t begin = areas[i].offset;
        const uint64_t end = begin + areas[i].size;
        if (begin < SECURE_AREA_OFFSET || end > file_size) return 0;
        if (secure_present && begin < secure_end && secure_begin < end) {
            return 0;
        }
        for (int j = i + 1; j < 2; j++) {
            if (areas[j].size == 0) continue;
            const uint64_t other_begin = areas[j].offset;
            const uint64_t other_end = other_begin + areas[j].size;
            if (begin < other_end && other_begin < end) return 0;
        }
    }
    return 1;
}

/* The DSi AES engine takes the key and counter byte-reversed, and the
 * counter increments big-endian over those reversed bytes (i.e.
 * little-endian over the header IV bytes). */
static void reverse16(const uint8_t in[16], uint8_t out[16]) {
    for (int i = 0; i < 16; i++) {
        out[i] = in[15 - i];
    }
}

static void increment_be128(uint8_t ctr[16]) {
    for (int i = 15; i >= 0; i--) {
        if (++ctr[i] != 0) {
            break;
        }
    }
}

int nds_modcrypt_apply(FILE *f, const uint8_t *header, uint64_t file_size,
                       int (*progress)(void *ctx, int percent), void *ctx) {
    struct NdsModcryptArea areas[2];
    if (nds_modcrypt_areas(header, areas) == 0) {
        return EINVAL;
    }
    if (!nds_modcrypt_areas_sane(areas, file_size,
                                 rd_u32_le(header + HEADER_ARM9_OFFSET) >=
                                     SECURE_AREA_OFFSET)) {
        return EINVAL;
    }

    uint8_t key[16];
    derive_key(header, key);
    uint8_t key_rev[16];
    reverse16(key, key_rev);

    mbedtls_aes_context aes;
    mbedtls_aes_init(&aes);
    int rc = mbedtls_aes_setkey_enc(&aes, key_rev, 128);
    if (rc != 0) {
        mbedtls_aes_free(&aes);
        return EIO;
    }

    uint64_t total = 0;
    for (int i = 0; i < 2; i++) {
        total += areas[i].size;
    }

    uint8_t buf[MODCRYPT_CHUNK];
    uint64_t done = 0;
    for (int a = 0; a < 2 && rc == 0; a++) {
        if (areas[a].size == 0) {
            continue;
        }
        uint8_t ctr[16];
        reverse16(header + MODCRYPT_AREA1_IV + (a ? 0x14 : 0), ctr);

        uint32_t remaining = areas[a].size;
        uint64_t pos = areas[a].offset;
        while (remaining > 0) {
            if (progress != NULL && total > 0 &&
                progress(ctx, (int)(done * 100 / total)) != 0) {
                rc = ECANCELED;
                break;
            }
            size_t want = remaining < MODCRYPT_CHUNK ? remaining : MODCRYPT_CHUNK;
            if (fseek(f, (long)pos, SEEK_SET) != 0 ||
                fread(buf, 1, want, f) != want) {
                rc = EIO;
                break;
            }
            for (size_t off = 0; off < want; off += 16) {
                uint8_t stream[16];
                mbedtls_aes_crypt_ecb(&aes, MBEDTLS_AES_ENCRYPT, ctr, stream);
                size_t block = want - off < 16 ? want - off : 16;
                for (size_t j = 0; j < block; j++) {
                    buf[off + j] ^= stream[15 - j];
                }
                increment_be128(ctr);
            }
            if (fseek(f, (long)pos, SEEK_SET) != 0 ||
                fwrite(buf, 1, want, f) != want || fflush(f) != 0) {
                rc = EIO;
                break;
            }
            pos += want;
            done += want;
            remaining -= (uint32_t)want;
        }
    }
    if (rc == 0 && progress != NULL && progress(ctx, 100) != 0) {
        rc = ECANCELED;
    }
    mbedtls_aes_free(&aes);
    return rc;
}

/* ------------------------------------------------------------------ */
/* Modcrypt state detection.
 *
 * The DSi header stores SHA1-HMAC digests of the decrypted ARM9i
 * (0x350) and ARM7i (0x364) binaries (digests cover the binaries at
 * 0x1C0/0x1CC and 0x1D0/0x1DC). The key and the HMAC construction are
 * devkitPro ndstool's (source/ndscreate.cpp:43-75, GPL-3.0, the same
 * project the secure-area code is vendored from; also used at
 * ndscreate.cpp:783-784). Comparing the digests against the stored
 * bytes and against the modcrypt-decrypted bytes tells which state
 * the areas are in; homebrew with zeroed or garbage digests matches
 * neither form and reports UNKNOWN. Both forms are streamed in one
 * pass over each binary (ARM9i can be megabytes), so nothing here
 * loads a whole region. */

#define HEADER_ARM9I_OFFSET 0x1C0u
#define HEADER_ARM9I_SIZE 0x1CCu
#define HEADER_ARM7I_OFFSET 0x1D0u
#define HEADER_ARM7I_SIZE 0x1DCu
#define HEADER_HMAC_ARM9I 0x350u
#define HEADER_HMAC_ARM7I 0x364u

#define HMAC_CHUNK 8192u

/* hmac_sha1_key from devkitPro ndstool source/ndscreate.cpp:43-50. */
static const uint8_t kHmacSha1Key[64] = {
    0x21, 0x06, 0xC0, 0xDE, 0xBA, 0x98, 0xCE, 0x3F,
    0xA6, 0x92, 0xE3, 0x9D, 0x46, 0xF2, 0xED, 0x01,
    0x76, 0xE3, 0xCC, 0x08, 0x56, 0x23, 0x63, 0xFA,
    0xCA, 0xD4, 0xEC, 0xDF, 0x9A, 0x62, 0x78, 0x34,
    0x8F, 0x6D, 0x63, 0x3C, 0xFE, 0x22, 0xCA, 0x92,
    0x20, 0x88, 0x97, 0x23, 0xD2, 0xCF, 0xAE, 0xC2,
    0x32, 0x67, 0x8D, 0xFE, 0xCA, 0x83, 0x64, 0x98,
    0xAC, 0xFD, 0x3E, 0x37, 0x87, 0x46, 0x58, 0x24,
};

static int pread_full(int fd, void *buf, size_t n, uint64_t off) {
    uint8_t *p = (uint8_t *)buf;
    size_t got = 0;
    while (got < n) {
        ssize_t r = pread(fd, p + got, n - got, (off_t)(off + got));
        if (r < 0 && errno == EINTR) continue;
        if (r <= 0) return -1;
        got += (size_t)r;
    }
    return 0;
}

/* Streaming HMAC-SHA1 over the 64-byte key above (key == block size,
 * so the pads are the key XORed with 0x36 / 0x5C, as in ndstool). */
struct HmacSha1 {
    mbedtls_sha1_context inner;
    uint8_t opad[64];
};

static int hmac_sha1_begin(struct HmacSha1 *h) {
    uint8_t pad[64];
    for (int i = 0; i < 64; i++) {
        pad[i] = (uint8_t)(kHmacSha1Key[i] ^ 0x36);
        h->opad[i] = (uint8_t)(kHmacSha1Key[i] ^ 0x5C);
    }
    mbedtls_sha1_init(&h->inner);
    if (mbedtls_sha1_starts_ret(&h->inner) != 0 ||
        mbedtls_sha1_update_ret(&h->inner, pad, 64) != 0) {
        mbedtls_sha1_free(&h->inner);
        return -1;
    }
    return 0;
}

static int hmac_sha1_finish(struct HmacSha1 *h, uint8_t out[20]) {
    uint8_t inner_digest[20];
    mbedtls_sha1_context outer;
    int rc = mbedtls_sha1_finish_ret(&h->inner, inner_digest);
    mbedtls_sha1_free(&h->inner);
    if (rc != 0) return -1;
    mbedtls_sha1_init(&outer);
    rc = mbedtls_sha1_starts_ret(&outer);
    if (rc == 0) rc = mbedtls_sha1_update_ret(&outer, h->opad, 64);
    if (rc == 0) rc = mbedtls_sha1_update_ret(&outer, inner_digest, 20);
    if (rc == 0) rc = mbedtls_sha1_finish_ret(&outer, out);
    mbedtls_sha1_free(&outer);
    return rc != 0 ? -1 : 0;
}

/* Add a small block count to a byte-reversed (big-endian) counter. */
static void add_be128_u64(uint8_t ctr[16], uint64_t v) {
    unsigned int carry = 0;
    for (int i = 15; i >= 0; i--) {
        unsigned int s = (unsigned int)ctr[i] + (unsigned int)(v & 0xFFu) + carry;
        ctr[i] = (uint8_t)s;
        carry = s >> 8;
        v >>= 8;
    }
}

/* Streams the binary at [region_off, region_off+region_size) once,
 * feeding the stored form to one HMAC and the decrypted form (the
 * overlap with `area` XORed with its keystream, mirroring
 * nds_modcrypt_apply) to another. Sets *stored_match / *decrypted_match
 * when a form's digest equals the 20 bytes at header+digest_off.
 * Returns 0, or -1 on a read/crypto failure (caller treats the binary
 * as no evidence). */
static int binary_digest_matches(int fd, const uint8_t *header,
                                 uint32_t region_off, uint32_t region_size,
                                 const struct NdsModcryptArea *area,
                                 uint32_t iv_off, uint32_t digest_off,
                                 mbedtls_aes_context *aes,
                                 int *stored_match, int *decrypted_match) {
    struct HmacSha1 stored;
    struct HmacSha1 decrypted;
    uint8_t buf[HMAC_CHUNK];
    uint8_t dec[HMAC_CHUNK];
    uint8_t out[20];
    uint64_t area_begin = area->offset;
    uint64_t area_end = area_begin + area->size;
    int rc = 0;

    *stored_match = 0;
    *decrypted_match = 0;
    if (hmac_sha1_begin(&stored) != 0) return -1;
    if (hmac_sha1_begin(&decrypted) != 0) {
        mbedtls_sha1_free(&stored.inner);
        return -1;
    }

    uint64_t pos = region_off;
    uint32_t remaining = region_size;
    while (remaining > 0 && rc == 0) {
        size_t want = remaining < HMAC_CHUNK ? remaining : HMAC_CHUNK;
        if (pread_full(fd, buf, want, pos) != 0) {
            rc = -1;
            break;
        }
        memcpy(dec, buf, want);
        if (area->size != 0) {
            uint64_t seg = pos > area_begin ? pos : area_begin;
            uint64_t seg_end = pos + want < area_end ? pos + want : area_end;
            if (seg < seg_end) {
                size_t chunk_off = (size_t)(seg - pos);
                size_t seg_len = (size_t)(seg_end - seg);
                uint64_t rel = seg - area_begin;
                uint8_t ctr[16];
                reverse16(header + iv_off, ctr);
                add_be128_u64(ctr, rel / 16);
                size_t intra = (size_t)(rel % 16);
                size_t done = 0;
                while (done < seg_len) {
                    uint8_t stream[16];
                    mbedtls_aes_crypt_ecb(aes, MBEDTLS_AES_ENCRYPT, ctr, stream);
                    size_t avail = 16 - intra;
                    size_t take = seg_len - done < avail ? seg_len - done : avail;
                    for (size_t j = 0; j < take; j++) {
                        dec[chunk_off + done + j] ^= stream[15 - (intra + j)];
                    }
                    increment_be128(ctr);
                    done += take;
                    intra = 0;
                }
            }
        }
        if (mbedtls_sha1_update_ret(&stored.inner, buf, want) != 0 ||
            mbedtls_sha1_update_ret(&decrypted.inner, dec, want) != 0) {
            rc = -1;
            break;
        }
        pos += want;
        remaining -= (uint32_t)want;
    }
    if (rc != 0) {
        mbedtls_sha1_free(&stored.inner);
        mbedtls_sha1_free(&decrypted.inner);
        return -1;
    }
    if (hmac_sha1_finish(&stored, out) != 0) return -1;
    if (memcmp(out, header + digest_off, 20) == 0) *stored_match = 1;
    if (hmac_sha1_finish(&decrypted, out) != 0) return -1;
    if (memcmp(out, header + digest_off, 20) == 0) *decrypted_match = 1;
    return 0;
}

int nds_modcrypt_detect_state(int fd, const uint8_t *header,
                              uint64_t file_size,
                              enum NdsModcryptState *state_out) {
    struct NdsModcryptArea areas[2];
    if (fd < 0 || header == NULL || state_out == NULL) return EINVAL;
    *state_out = NDS_MODCRYPT_STATE_UNKNOWN;
    if (nds_modcrypt_areas(header, areas) == 0) {
        *state_out = NDS_MODCRYPT_STATE_NONE;
        return 0;
    }

    uint8_t key[16];
    derive_key(header, key);
    uint8_t key_rev[16];
    reverse16(key, key_rev);
    mbedtls_aes_context aes;
    mbedtls_aes_init(&aes);
    if (mbedtls_aes_setkey_enc(&aes, key_rev, 128) != 0) {
        mbedtls_aes_free(&aes);
        return 0;   /* state stays UNKNOWN */
    }

    static const struct {
        uint32_t offset_field;
        uint32_t size_field;
        uint32_t digest_off;
        uint32_t iv_off;
    } binaries[2] = {
        {HEADER_ARM9I_OFFSET, HEADER_ARM9I_SIZE, HEADER_HMAC_ARM9I,
         MODCRYPT_AREA1_IV},
        {HEADER_ARM7I_OFFSET, HEADER_ARM7I_SIZE, HEADER_HMAC_ARM7I,
         MODCRYPT_AREA2_IV},
    };
    int decrypted_evidence = 0;
    int encrypted_evidence = 0;
    for (int i = 0; i < 2; i++) {
        uint32_t region_off = rd_u32_le(header + binaries[i].offset_field);
        uint32_t region_size = rd_u32_le(header + binaries[i].size_field);
        if (region_size == 0 ||
            (uint64_t)region_off + region_size > file_size) {
            continue;   /* no evidence from this binary */
        }
        /* A binary overlapped by no modcrypt area has identical stored
         * and decrypted forms, so its digest match (e.g. a plain ARM7i
         * when only part of ARM9i is modcrypted) says nothing about the
         * areas' state. Any overlap, even partial, still counts. */
        int overlaps = 0;
        for (int a = 0; a < 2 && !overlaps; a++) {
            if (areas[a].size == 0) continue;
            uint64_t area_begin = areas[a].offset;
            uint64_t area_end = area_begin + areas[a].size;
            overlaps = area_begin < (uint64_t)region_off + region_size &&
                       (uint64_t)region_off < area_end;
        }
        if (!overlaps) {
            continue;   /* no evidence from this binary */
        }
        int stored_match = 0;
        int decrypted_match = 0;
        if (binary_digest_matches(fd, header, region_off, region_size,
                                  &areas[i], binaries[i].iv_off,
                                  binaries[i].digest_off, &aes,
                                  &stored_match, &decrypted_match) != 0) {
            continue;   /* read failure: no evidence */
        }
        if (stored_match) {
            decrypted_evidence = 1;
        } else if (decrypted_match) {
            encrypted_evidence = 1;
        }
    }
    mbedtls_aes_free(&aes);

    if (decrypted_evidence && !encrypted_evidence) {
        *state_out = NDS_MODCRYPT_STATE_DECRYPTED;
    } else if (encrypted_evidence && !decrypted_evidence) {
        *state_out = NDS_MODCRYPT_STATE_ENCRYPTED;
    }
    return 0;
}
