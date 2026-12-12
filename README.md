# cia3dsnds-android (CIA/NDS Decryptor)

This is a fork of [Hinoaaaaaf212/cia3ds-android](https://github.com/Hinoaaaaaf212/cia3ds-android)
that adds Nintendo DS/DSi support. Its releases are signed with a different key and use the package ID
`io.github.somecomputerguy.cia3dsnds`, so they install alongside the original app, not over it.

[<img src="https://img.shields.io/badge/Obtainium-Add%20to%20Obtainium-blueviolet?style=for-the-badge&logo=android" alt="Add to Obtainium" height="32">](https://apps.obtainium.imranr.dev/redirect?r=obtainium://add/https://github.com/SomeComputerGuy/cia3dsnds-android)
[<img src="https://img.shields.io/github/v/release/SomeComputerGuy/cia3dsnds-android?style=for-the-badge&label=Latest%20APK" alt="Latest release" height="32">](https://github.com/SomeComputerGuy/cia3dsnds-android/releases/latest)
[<img src="https://img.shields.io/github/downloads/SomeComputerGuy/cia3dsnds-android/total?style=for-the-badge&label=Downloads" alt="Total downloads" height="32">](https://github.com/SomeComputerGuy/cia3dsnds-android/releases)

On-device decryption of Nintendo 3DS `.cia`, `.3ds`, and `.cci` files and Nintendo
DS/DSi `.nds`, `.dsi`, and `.srl` files. Inspired by the
Windows-only [Batch CIA 3DS Decryptor Redux][inspiration], but a separate
implementation: cia3ds-android wraps the same upstream `ctrtool` and `makerom`
([3DSGuy/Project_CTR][ctr]) in a native Android library, with its own Kotlin
UI and an open-source replacement for the closed `decrypt.exe` the Windows
tool depended on. NDS/DSi secure-area crypto uses the vendored `ndstool`
sources (see License); DSi modcrypt is this app's own code.

Targets phones, tablets, Android TV, and ARM-handheld devices like the
Retroid Pocket and Odin. Output is a fully-decrypted `.cia` (or `.cci`/`.3ds` for
games) that installs in any 3DS emulator that accepts plaintext content
(Citra, Lime3DS, [Azahar][azahar]). For NDS/DSi files the output is decrypted,
saved as `.nds` or `.dsi` (your choice in the app, `.nds` by default),
for emulators (melonDS, DeSmuME, NooDS), flashcarts, and TWiLight
Menu++. Decrypted DSi images keep the original RSA signature, so they
are emulator/editing images, not for signature-checking hardware paths.

## Screenshots

| Start | 3DS game |
| :---: | :---: |
| ![Decrypt screen, nothing picked](docs/screenshots/idle-v1.0.18.png) | ![3DS CIA with .cia/.cci/.3ds output options](docs/screenshots/3ds-v1.0.17.png) |
| **DS/DSi game** | **Done** |
| ![DSi-enhanced cart with .nds/.dsi/Trimmed output options](docs/screenshots/nds-v1.0.17.png) | ![DSi-enhanced cart decrypted, share button ready](docs/screenshots/done-v1.0.17.png) |

## Status

Stable and feature-complete. The full pipeline (ctrtool extract, NCCH-flags
patch, makerom rebuild) works for `.cia`, `.3ds`, and `.cci` input across game, DLC,
update, and system titles. DSiWare `.cia` files and `.nds`/`.dsi`/`.srl` input
go through the DS/DSi path and come out as decrypted `.nds` or `.dsi`. New features land occasionally; see the
[releases](https://github.com/SomeComputerGuy/cia3dsnds-android/releases) for what's
changed.

## Build

Requirements:

- Android Studio Ladybug Feature Drop (2024.2.2) or newer with NDK `28.2.13676358` and
  CMake `4.1.2` installed via the SDK manager
- JDK 17

```sh
git clone -b release https://github.com/SomeComputerGuy/cia3dsnds-android.git
cd cia3dsnds-android
./gradlew :app:assembleDebug
```

The first build pulls and compiles `ctrtool`, `makerom`, mbedTLS, libfmt,
libyaml, libblz, libtoolchain, libnintendo-n3ds, and libbroadon-es from
vendored sources under `native/third_party/Project_CTR/`, plus ndstool from
`native/third_party/ndstool/` and the archive decoders libarchive, liblzma,
zstd, and bzip2 from `native/third_party/`. Expect 5–10
minutes on first build per ABI; subsequent builds are incremental.

The output APK is at `app/build/outputs/apk/debug/app-debug.apk`. Sideload
with `adb install` or transfer to the device manually.

## Usage

The **Decrypt** screen handles one file or many. **Settings** and **About**
open from the icons at the top right (on a narrow screen, from the ⋮ menu
there).

### Single file

1. Tap *Choose a file* and pick the file (or an archive, see below).
2. Pick the output format. For 3DS files: `.cia`, `.cci`, or `.3ds` (the
   latter two only apply to game titles; DLC, updates, and system titles
   fall back to `.cia` automatically with a warning). For NDS/DSi files:
   pick `.nds` or `.dsi` (the extension is your choice, `.nds` by
   default) and optionally trim; the output is always decrypted.
3. Tap *Decrypt and save* (*Trim and save* for a trimmed NDS/DSi
   output) in the bar at the bottom of the screen, choose a
   destination filename, and watch that bar fill while the job runs.
   While it runs the bar says *Tap to stop*; tapping it asks you to
   confirm before the job is stopped.

### Multiple files

#### Several loose files

1. Tap *Choose a file* and pick several
   `.cia`/`.3ds`/`.cci`/`.nds`/`.dsi`/`.srl` files at once, or pick
   one file and add more afterwards (below). Picking one file
   first uses the single-file flow above.
   - After the first pick, the *Add files* button at the bottom of
     the left panel adds more files to the list; used after a
     single-file pick it grows that pick into several loose files.
     A file already in the list is not added again (the log says
     *Already in the list: ...*). The button is not offered for an
     archive input, and an archive picked through it (a `.zip`,
     `.7z`, `.rar`, a `.tar` or compressed tar, or a single
     compressed file) is listed as skipped, not expanded.
   - After a run where at least one file succeeded, the button
     becomes *Clear all* instead; it empties the list, succeeded
     and failed files alike. This includes a run that was stopped
     after some files succeeded.
   - An archive picked among several is skipped and listed, not
     expanded; pick an archive on its own to convert the files inside
     it. Files that are not one of the types above are likewise
     listed as skipped.
   - A pick can mix 3DS and NDS/DSi files: each file is handled with
     its own family's selected output format, and both selectors are
     shown when the pick holds both.
2. Pick the output format, as for a single file.
3. Tap *Decrypt all* (*Trim all*, or *Process all* for a mixed pick,
   when NDS/DSi trimming is on) in the bar at the bottom of the
   screen and pick an output folder. Outputs go directly into the
   folder you pick; there is no *No folder*/*Grouped* choice for
   loose files (that choice is for an archive, below). If two files would
   get the same output name, later ones get ` (2)`, ` (3)`, ...

#### An archive file

1. Tap *Choose a file* and pick an archive containing one or more
   `.cia`/`.3ds`/`.cci`/`.nds`/`.dsi`/`.srl` files. Supported archives
   are `.zip`, `.7z`, `.rar`, a `.tar` (also compressed, like `.tar.gz`
   or `.tgz`), and a single compressed file (`.gz`, `.bz2`, `.xz`,
   `.zst`, or `.lzma`, e.g. a compressed ROM). Encrypted
   (password-protected) and multi-part archives are not supported;
   extract or join them first.
   - If the archive has one entry inside, it acts like a single file (save-as).
   - If it has multiple entries, the app switches to batch mode.
   - An archive can mix 3DS and NDS/DSi entries: each entry is handled with its
     own family's selected output format, and both selectors are shown when
     an archive holds both.
2. Pick the output format and the output structure:
   - *No folder*: outputs go directly into the folder you pick.
   - *Grouped*: outputs go into a new subfolder named after the archive.
3. Tap *Decrypt all* (*Trim all*, or *Process all* for a mixed archive,
   when NDS/DSi trimming is on) in the bar at the bottom of the
   screen and pick an output folder. If two entries would get the
   same output name, later ones get ` (2)`, ` (3)`, ...

Batch jobs run in a foreground service so they survive backgrounding. Archive
entries are extracted lazily, one at a time, so cache pressure stays low
even for large archives — with one exception: an archive picked from a
place that can only hand it over as a stream (for example a cloud
provider) can be read as a stream but cannot be seeked, so a `.7z` is
first copied whole into the cache and kept there for the pick, and needs
room for the whole archive on top of the entry being extracted. A `.7z`
that does not fit is refused; a zip, tar or single compressed file is
copied only when there is plenty of room (twice its size), and is
otherwise read as a stream.

### Picking from Downloads

Android 11+ will not let an app write to the root of Downloads, so when a
batch asks for an output folder, pick (or create) a subfolder of Downloads.

### Android TV / handhelds

Shows up on the Android TV home screen and works with a D-pad. The file
pickers are the standard Android ones, so a connected mouse or gamepad makes
them easier to navigate with a TV remote.

## Legal

This project is not affiliated with, endorsed by, or sponsored by Nintendo.
Nintendo 3DS, Nintendo DS, Nintendo DSi and related names are trademarks of
Nintendo, used here only to describe the file formats the app reads.

CIA/NDS Decryptor is meant for decrypting dumps you made yourself from games
and consoles you own, so you can play your own backups in an emulator or keep
a personal archive. The app and this repository do not include, download, or
link to any games, BIOS, or firmware. Only use it with files you have the
right to use.

Requests for games, ROMs, or download links will be closed without a reply.

## License

The combined app is distributed under GPL-3.0, see [COPYING](COPYING):
the vendored ndstool code is GPL-3.0 and the vendored libblz code is
GPL-3.0-or-later. Upstream cia3ds-android's original code remains under
the MIT License, see [LICENSE](LICENSE). This fork's additions (the
NDS/DSi code, the archive reading code and any other code new in this
fork) are under GPL-3.0. Archive reading uses the vendored libarchive,
liblzma (xz), zstd and bzip2 libraries (BSD-2-Clause, 0BSD, BSD-3-Clause
and the bzip2 licence respectively). The archive tile icons are
file-icon-vectors' vivid set (MIT). Third-party attributions in
[NOTICE](NOTICE).

[inspiration]: https://github.com/xxmichibxx/Batch-CIA-3DS-Decryptor-Redux
[ctr]: https://github.com/3DSGuy/Project_CTR
[azahar]: https://github.com/azahar-emu/azahar
