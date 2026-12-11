#pragma once

#include <functional>
#include <string>

#include "log.h"

/* Extracts the SRL (content 0) from a DSiWare (TWL) CIA at cia_path by
 * running the vendored ctrtool in-process (--contents; it titlekey-
 * decrypts the content while extracting). The extracted file is
 * verified against expected_sha256_hex (the TMD content-0 hash from
 * metadata_sniff, selected by its index field) and left at
 * work_dir + "/content.srl", whose path is returned in out_srl_path.
 * An empty expected hash is an extraction failure, not a skipped
 * check: this re-hash is the only hard content gate (ctrtool runs
 * without --verify), so an unverifiable extraction is refused.
 * work_dir must exist. cancelled may be null. Returns 0 on success,
 * 13 when cancelled, 22 on IO error and 24 when the extraction or
 * the hash verification failed. */
int twl_cia_extract_srl(const std::string &cia_path,
                        const std::string &seeddb_path,
                        const std::string &work_dir,
                        const std::string &expected_sha256_hex,
                        const Log &sink,
                        const std::function<bool()> &cancelled,
                        std::string &out_srl_path);
