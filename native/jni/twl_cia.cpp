#include "twl_cia.h"

namespace twl_cia_detail {

bool sha256_file_hex(const std::string &path, std::string &out_hex) {
    FILE *f = fopen(path.c_str(), "rb");
    if (!f) return false;
    mbedtls_sha256_context ctx;
    mbedtls_sha256_init(&ctx);
    bool ok = mbedtls_sha256_starts_ret(&ctx, 0) == 0;
    uint8_t buf[65536];
    while (ok) {
        size_t n = fread(buf, 1, sizeof(buf), f);
        if (n > 0 && mbedtls_sha256_update_ret(&ctx, buf, n) != 0) ok = false;
        if (n < sizeof(buf)) break;
    }
    if (ferror(f)) ok = false;
    fclose(f);
    uint8_t digest[32];
    if (ok && mbedtls_sha256_finish_ret(&ctx, digest) != 0) ok = false;
    mbedtls_sha256_free(&ctx);
    if (!ok) return false;
    char hex[65];
    for (int i = 0; i < 32; ++i) snprintf(hex + i * 2, 3, "%02x", digest[i]);
    hex[64] = '\0';
    out_hex = hex;
    return true;
}

} // namespace twl_cia_detail
