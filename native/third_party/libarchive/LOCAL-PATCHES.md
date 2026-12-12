# Local patches to the vendored libarchive tree

This tree is vendored from the libarchive 3.8.11 release archive
(see README.md), reduced to the read path. The app builds it in
place for Android, so a re-vendor must re-apply every hunk below
or the app loses the memory limit those hunks enforce. Each hunk
is marked with a `/* cia3ds: ... */` comment in the source.

The limit itself is one process-wide value in
native/jni/archive_core.cpp (`cia3ds_archive_memlimit_bytes()`,
declared in archive_config.h): RAM/4, capped at 512 MiB on
32-bit ABIs, set once before the first archive is opened.

## 7z: dictionary clamp and refusal (archive_read_support_format_7zip.c)

Upstream starts the LZMA/LZMA2 raw decoder with no memory limit
at all, and 7-Zip allows dictionaries up to 1536 MiB, so a small
hostile .7z could force a multi-gigabyte allocation. Two hunks in
`init_decompression()`:

- After `lzma_properties_decode()`, the decoded `dict_size` is
  clamped to the folder's unpacked size (`zip->
  folder_outbytes_remaining`, already set by both callers before
  `init_decompression()` runs; a decoder never looks back further
  than the output it produced), with a 4096-byte floor. If the
  clamped size still exceeds the app limit, decoding is refused
  with the error text `cia3ds-dict-too-large:<bytes>`, which
  archive_core.cpp maps to the DICT_TOO_LARGE status.
- In the PPMd branch, the declared model size (`msize`) is
  refused with the same error text when it exceeds the limit,
  before `Ppmd7_Alloc()` allocates it.

## xz/lzma filter: memlimit (archive_read_support_filter_xz.c)

Upstream defines `LZMA_MEMLIMIT` as UINT64_MAX ("effectively
disable the limiter") for liblzma >= 5. The definition now
expands to the app's limit, so .xz/.lzma streams (and tar.xz)
report LZMA_MEMLIMIT_ERROR past it instead of allocating the
declared dictionary.
