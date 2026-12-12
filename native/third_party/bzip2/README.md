# bzip2
Decompressor side of bzip2, for the .bz2 filter. `compress.c` and
`blocksort.c` are vendored only because `bzlib.c` references their
entry points at link time; nothing in the app compresses.

Source: https://sourceware.org/pub/bzip2/bzip2-1.0.8.tar.gz
sha256 ab5a03176ee106d3f0fa90e381da478ddae405918153cca248e682cd0c4a2269.
License: the bzip2 licence (see LICENSE).

## Files used

Built as the `bzip2_static` CMake target:
- `blocksort.c`
- `bzlib.c`
- `bzlib.h`
- `bzlib_private.h`
- `compress.c`
- `crctable.c`
- `decompress.c`
- `huffman.c`
- `randtable.c`

There are no local changes.
