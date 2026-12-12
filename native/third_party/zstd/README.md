# zstd
Decoder side of zstd, for the .zst filter. Compressors are not
vendored.

Source: https://github.com/facebook/zstd release v1.6.0; release
archive zstd-1.6.0.tar.gz sha256
2ba599ae2a257976278e7e71e998433a387bfd18aa7b78678229fd5d84f5e9b8.
License: BSD-3-Clause (see LICENSE; upstream offers the code
under BSD-3-Clause or GPL-2.0-or-later, this vendoring uses the
BSD text).

## Files used

Built as the `zstd_static` CMake target: `lib/common` and
`lib/decompress` only, with the assembler routines and the legacy
frame formats disabled (ZSTD_DISABLE_ASM / ZSTD_LEGACY_SUPPORT=0).
Built sources (10):
- `lib/common/debug.c`
- `lib/common/entropy_common.c`
- `lib/common/error_private.c`
- `lib/common/fse_decompress.c`
- `lib/common/xxhash.c`
- `lib/common/zstd_common.c`
- `lib/decompress/huf_decompress.c`
- `lib/decompress/zstd_ddict.c`
- `lib/decompress/zstd_decompress.c`
- `lib/decompress/zstd_decompress_block.c`

There are no local changes.
