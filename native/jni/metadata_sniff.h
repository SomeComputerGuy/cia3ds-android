#pragma once

#include <cstddef>
#include <cstdint>
#include <string>

struct SniffedMetadata {
    std::string title_id;
    std::string title_version;
    bool already_decrypted = false;
    bool is_3ds = false;
    bool valid = false;
    // DSiWare (TWL) CIA: the TMD title id has bit 47 set (the same test
    // ctrtool's CiaProcess::isTwlTitle uses). Its single content is an
    // SRL, not an NCCH, so callers handle it through the NDS path.
    bool is_twl_cia = false;
    std::string content0_sha256;  // lowercase hex of TMD content 0's hash
};

bool sniff_metadata_from_fd(int fd, SniffedMetadata &out);

/* TWL test on the leading bytes of a CIA (header, cert chain, ticket,
 * TMD): 1 = DSiWare (TWL) CIA, 0 = CIA but not TWL, -1 = the bytes do
 * not settle it (too short, or not a CIA). Only the header sizes and
 * the TMD title id (bit 47, as in sniff_cia) are read, so `len` may be
 * far smaller than the whole CIA. */
int sniff_cia_twl_prefix(const uint8_t *data, size_t len);
