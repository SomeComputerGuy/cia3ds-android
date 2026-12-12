# liblzma (xz)
Decoder side of liblzma, for the .xz/.lzma filters and the LZMA /
LZMA2 codecs inside 7z archives. Encoders are not vendored.

Source: https://github.com/tukaani-project/xz release v5.8.5;
release archive xz-5.8.5.tar.gz sha256
7393bd41ebac79c9817547f27b599a55db5574978f5902453f5a9e6665fec789
(signed with the xz release key; the signature file is not
vendored, the sha256 above is of the downloaded archive).
License: 0BSD (see COPYING.0BSD).

## Files used

Built as the `lzma_static` CMake target, decoder only: the stream,
block and filter machinery in `common/`, the checks in `check/`
(CRC32/CRC64/SHA-256), the LZMA1/LZMA2 decoders in `lzma/` + `lz/`,
the delta and BCJ (x86/PowerPC/IA-64/ARM/ARMTHUMB/ARM64/SPARC/
RISCV) decoders in `delta/` and `simple/`, and the two tuklib
helpers in `tuklib/` that the physical-memory reporting compiles
to. Built sources (48):
- `check/check.c`
- `check/crc32_fast.c`
- `check/crc64_fast.c`
- `check/sha256.c`
- `common/alone_decoder.c`
- `common/auto_decoder.c`
- `common/block_buffer_decoder.c`
- `common/block_decoder.c`
- `common/block_header_decoder.c`
- `common/block_util.c`
- `common/common.c`
- `common/easy_decoder_memusage.c`
- `common/easy_preset.c`
- `common/file_info.c`
- `common/filter_buffer_decoder.c`
- `common/filter_common.c`
- `common/filter_decoder.c`
- `common/filter_flags_decoder.c`
- `common/hardware_physmem.c`
- `common/index.c`
- `common/index_decoder.c`
- `common/index_hash.c`
- `common/lzip_decoder.c`
- `common/stream_buffer_decoder.c`
- `common/stream_decoder.c`
- `common/stream_flags_common.c`
- `common/stream_flags_decoder.c`
- `common/string_conversion.c`
- `common/vli_decoder.c`
- `common/vli_size.c`
- `delta/delta_common.c`
- `delta/delta_decoder.c`
- `lz/lz_decoder.c`
- `lzma/lzma2_decoder.c`
- `lzma/lzma_decoder.c`
- `lzma/lzma_encoder_presets.c`
- `simple/arm.c`
- `simple/arm64.c`
- `simple/armthumb.c`
- `simple/ia64.c`
- `simple/powerpc.c`
- `simple/riscv.c`
- `simple/simple_coder.c`
- `simple/simple_decoder.c`
- `simple/sparc.c`
- `simple/x86.c`
- `tuklib/tuklib_cgroup.c`
- `tuklib/tuklib_physmem.c`

`api/` is upstream's public headers verbatim. The build enables
exactly the decoders above (HAVE_DECODER_* defines in
native/CMakeLists.txt); there are no local changes.
