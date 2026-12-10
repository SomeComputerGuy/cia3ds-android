#pragma once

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
    uint64_t content0_size = 0;   // TMD content 0's unencrypted size
};

bool sniff_metadata_from_fd(int fd, SniffedMetadata &out);
