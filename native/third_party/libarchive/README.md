# libarchive
Read-side archive library for the archive formats beyond zip (7z,
RAR4, RAR5, tar and the compressed-single-file forms). The app
registers only the formats and filters it uses, explicitly, in
native/jni/archive_core.cpp.

Source: https://github.com/libarchive/libarchive release 3.8.11
(2026-10-30); release archive libarchive-3.8.11.tar.xz sha256
a3dc0872b1b39da34dc18ef1b944f0f11ffd37425d70ae04be679279f1cf43d2.
License: BSD-2-Clause (see COPYING).

## Files used

Only the read path is built, as the `libarchive_static` CMake
target: the core read machinery, the 7zip/rar/rar5/tar/raw format
readers, the gzip/bzip2/xz/zstd filters, the PPMd7/PPMd8 models
(7z and RAR4), the BLAKE2 reference code (RAR5 checksums) and
xxhash. No write side, no other format readers and no
*_all registration files are vendored.

Built sources (46):
- `archive_acl.c`
- `archive_blake2s_ref.c`
- `archive_blake2sp_ref.c`
- `archive_check_magic.c`
- `archive_cmdline.c`
- `archive_crc32.c`
- `archive_cryptor.c`
- `archive_digest.c`
- `archive_entry.c`
- `archive_entry_copy_stat.c`
- `archive_entry_link_resolver.c`
- `archive_entry_sparse.c`
- `archive_entry_stat.c`
- `archive_entry_strmode.c`
- `archive_entry_xattr.c`
- `archive_hmac.c`
- `archive_options.c`
- `archive_pack_dev.c`
- `archive_parse_date.c`
- `archive_pathmatch.c`
- `archive_ppmd7.c`
- `archive_ppmd8.c`
- `archive_random.c`
- `archive_rb.c`
- `archive_read.c`
- `archive_read_add_passphrase.c`
- `archive_read_open_fd.c`
- `archive_read_set_options.c`
- `archive_read_support_filter_bzip2.c`
- `archive_read_support_filter_gzip.c`
- `archive_read_support_filter_none.c`
- `archive_read_support_filter_xz.c`
- `archive_read_support_filter_zstd.c`
- `archive_read_support_format_7zip.c`
- `archive_read_support_format_rar.c`
- `archive_read_support_format_rar5.c`
- `archive_read_support_format_raw.c`
- `archive_read_support_format_tar.c`
- `archive_string.c`
- `archive_string_sprintf.c`
- `archive_time.c`
- `archive_umask.c`
- `archive_util.c`
- `archive_version_details.c`
- `archive_virtual.c`
- `xxhash.c`

Headers (35): the `archive_*.h` headers those sources
include, plus `archive_config.h`, this app's platform config
(based on upstream's contrib/android/config/android.h, trimmed:
no iconv/OpenSSL/xattr/ACL, with the decoder libraries linked,
and the declaration of the app's memory-limit function).

`android_lf.h` is this app's empty stand-in for upstream's
contrib/android large-file redirect header: the project defines
_FILE_OFFSET_BITS=64 globally (API 24+), so bionic already
provides the 64-bit file interfaces libarchive needs.

Local changes: see LOCAL-PATCHES.md.
