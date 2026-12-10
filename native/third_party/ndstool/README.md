# ndstool
Sources for manipulating Nintendo DS ROMs, for the NDS/DSi secure-area
decryption and the CRC-16 tables. Maintained by devkitPro; the original
author is Rafael Vuijk (DarkFader).

Source: https://github.com/devkitPro/ndstool at commit
76e8b681bb225d945a48852821e03114e6c7ce1c ("release 2.3.1", 2024-01-08).
License: GPL-3.0 (see COPYING).

## Files used

Only the secure-area decryption and CRC code is built; the CLI, ROM
creation/extraction and banner code are not used, and neither is the
secure-area encryption direction. The header helper
`encryption.cpp` calls (`DetectRomType`) lives in upstream's
`header.cpp`, which is not vendored: ours is implemented in
`native/patch/nds_core.cpp`, following `header.cpp` there. The
`header` and `fNDS` globals it shares are also defined
there and reset on every call.

- `source/encryption.cpp`, `source/encryption.h` - secure-area
  Blowfish decryption (with the built-in `encr_data` card hash table)
  and `DecryptSecureArea`.
- `source/crc.cpp`, `source/crc.h` - CRC-16 tables and `CalcCrc16`.
- `source/header.h` - the packed 0x4000-byte cartridge header struct.
- `source/ndstool.h`, `source/types.h`, `source/little.h` - declarations
  the above include.

## Local changes

`encryption.h` and `encryption.cpp` carry small patches, each marked
with a `cia3ds patch` comment:

- The upstream encrypt direction is dropped: `encrypt_arm9`, `init0`
  and the encrypt branch of `EnDecryptSecureArea` (the static-area
  tables, test patterns and CRC recomputation it wrote) are removed,
  leaving `DecryptSecureArea`, the decrypt branch of upstream's
  function. `DecryptSecureArea` and `decrypt_arm9` return an `int`
  (0 = ok / already decrypted, 1 = verification failed, -1 = IO error
  or no secure area) instead of calling `exit(1)`.
  `DecryptSecureArea` checks the result of every
  `fread`/`fseek`/`fputc`/`fwrite` on the staged file, plus
  `fflush`/`ferror` before reporting success, so a failed write
  (e.g. ENOSPC) returns -1 instead of silently corrupting the ROM.
- The `printf`/`fprintf` status messages are removed; the caller logs
  through its own callback instead.
- `little.h` includes `<endian.h>` when `BYTE_ORDER` is not defined yet
  (Android bionic's `<sys/param.h>` does not define it).
- `crc.h`: the `Calc*`/`FCalc*`/`Fix*` macros name the table element
  types directly instead of GNU `typeof` (strict C++ compilers).
- `encryption.cpp`: the file-scope state (`card_hash`, `arg2`) is
  `static` (only this file uses it).
- `ndstool.h`: the unused upstream CLI/banner/overlay `extern`
  declarations are dropped; only `header` and `fNDS` remain declared.
- `header.h`: the `CalcHeaderCRC`/`CalcLogoCRC`/`CalcSecureAreaCRC`
  declarations are dropped with the encrypt direction (their only
  callers were the encrypt branch).
