cmake_minimum_required(VERSION 3.22)
project(cia3ds C CXX)

set(CMAKE_C_STANDARD 11)
set(CMAKE_C_STANDARD_REQUIRED ON)
set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)

if(NOT ANDROID)
    message(FATAL_ERROR "This CMakeLists is only intended for Android NDK builds.")
endif()

# Silence warnings in vendored third-party code so build logs stay readable.
# Applied PRIVATE to the vendored targets below only; our own targets
# (cia3ds, cia3ds_hw_aes_static) build with the compiler's normal warnings.
set(CIA3DS_VENDORED_WARNINGS
    -Wno-deprecated-declarations
    -Wno-format
    -Wno-unused-parameter
    -Wno-unused-variable
    -Wno-unused-function
    -Wno-sign-compare
    -Wno-implicit-function-declaration
    -Wno-incompatible-pointer-types
    -Wno-int-conversion
    -Wno-pointer-sign
    -Wno-shift-op-parentheses
    -Wno-empty-body
    -Wno-pointer-bool-conversion
    -Wno-tautological-constant-out-of-range-compare
)

add_compile_options(
    $<$<CONFIG:Release>:-O3>
    $<$<CONFIG:Release>:-fvisibility=hidden>
    $<$<CONFIG:Release>:-fvisibility-inlines-hidden>
    $<$<CONFIG:Release>:-ffunction-sections>
    $<$<CONFIG:Release>:-fdata-sections>
)
if(ANDROID_ABI STREQUAL "arm64-v8a")
    add_compile_options($<$<CONFIG:Release>:-march=armv8-a+crypto+aes>)
elseif(ANDROID_ABI STREQUAL "armeabi-v7a")
    add_compile_options($<$<CONFIG:Release>:-mfpu=neon>)
endif()
set(CMAKE_INTERPROCEDURAL_OPTIMIZATION_RELEASE TRUE)

# Android bionic does not ship libiconv. Define a tiny shim that passes UTF-8 through
# unchanged, which is sufficient for makerom's only use of iconv (filename conversion).
add_compile_definitions(CIA3DS_BUILD=1)
add_compile_definitions(CIA3DS_HW_AES=1)
# 64-bit off_t on armeabi-v7a too: without this bionic's off_t is 32-bit and
# every explicit file offset past 2 GiB truncates (lseek/pread/fseeko in our
# code and in the vendored ctrtool/makerom). Inert on 64-bit ABIs, and the
# *64 symbols it selects were introduced in API 24, our minSdk.
add_compile_definitions(_FILE_OFFSET_BITS=64)

add_library(cia3ds_hw_aes_static STATIC ${CMAKE_CURRENT_SOURCE_DIR}/aes_armv8.c)
target_include_directories(cia3ds_hw_aes_static PUBLIC ${CMAKE_CURRENT_SOURCE_DIR})

set(CTR_ROOT ${CMAKE_CURRENT_SOURCE_DIR}/third_party/Project_CTR)
set(CTRTOOL_ROOT ${CTR_ROOT}/ctrtool)
set(MAKEROM_ROOT ${CTR_ROOT}/makerom)

#-----------------------------------------------------------------------------
# Vendored mbedTLS 2.x (the 3DSGuy fork shipped under ctrtool/deps/libmbedtls).
# Used by libtoolchain (ctrtool side). makerom ships its own copy of crypto
# code under makerom/src/crypto.c, so we only need this single mbedtls.
#-----------------------------------------------------------------------------
set(MBEDTLS_ROOT ${CTRTOOL_ROOT}/deps/libmbedtls)
file(GLOB MBEDTLS_SOURCES "${MBEDTLS_ROOT}/src/*.c")
add_library(mbedtls_static STATIC ${MBEDTLS_SOURCES})
target_compile_options(mbedtls_static PRIVATE ${CIA3DS_VENDORED_WARNINGS})
target_include_directories(mbedtls_static PUBLIC ${MBEDTLS_ROOT}/include)
target_include_directories(mbedtls_static PRIVATE ${CMAKE_CURRENT_SOURCE_DIR})
target_link_libraries(mbedtls_static PUBLIC cia3ds_hw_aes_static)

#-----------------------------------------------------------------------------
# libfmt (header + 2 .cc).
#-----------------------------------------------------------------------------
set(FMT_ROOT ${CTRTOOL_ROOT}/deps/libfmt)
add_library(fmt_static STATIC
    ${FMT_ROOT}/src/format.cc
    ${FMT_ROOT}/src/os.cc
)
target_include_directories(fmt_static PUBLIC ${FMT_ROOT}/include)
target_compile_options(fmt_static PRIVATE ${CIA3DS_VENDORED_WARNINGS})

#-----------------------------------------------------------------------------
# libtoolchain (ByteData, file streams, crypto wrappers, OptionParser, etc.).
#-----------------------------------------------------------------------------
set(TC_ROOT ${CTRTOOL_ROOT}/deps/libtoolchain)
file(GLOB_RECURSE TC_SOURCES "${TC_ROOT}/src/*.cpp")
add_library(toolchain_static STATIC ${TC_SOURCES})
target_compile_options(toolchain_static PRIVATE ${CIA3DS_VENDORED_WARNINGS})
target_include_directories(toolchain_static PUBLIC
    ${TC_ROOT}/include
    ${FMT_ROOT}/include
    ${MBEDTLS_ROOT}/include
)
target_link_libraries(toolchain_static PUBLIC fmt_static mbedtls_static)
target_compile_definitions(toolchain_static PUBLIC
    FMT_HEADER_ONLY=0
)

#-----------------------------------------------------------------------------
# libbroadon-es (placeholder Dummy.cpp; needed to satisfy ctrtool's include).
#-----------------------------------------------------------------------------
set(BES_ROOT ${CTRTOOL_ROOT}/deps/libbroadon-es)
add_library(broadon_es_static STATIC ${BES_ROOT}/src/Dummy.cpp)
target_compile_options(broadon_es_static PRIVATE ${CIA3DS_VENDORED_WARNINGS})
target_include_directories(broadon_es_static PUBLIC ${BES_ROOT}/include)
target_link_libraries(broadon_es_static PUBLIC toolchain_static)

#-----------------------------------------------------------------------------
# libnintendo-n3ds (CIA/NCCH/RomFs snapshot generators consumed by ctrtool).
#-----------------------------------------------------------------------------
set(N3DS_ROOT ${CTRTOOL_ROOT}/deps/libnintendo-n3ds)
file(GLOB_RECURSE N3DS_SOURCES "${N3DS_ROOT}/src/*.cpp")
add_library(nintendo_n3ds_static STATIC ${N3DS_SOURCES})
target_compile_options(nintendo_n3ds_static PRIVATE ${CIA3DS_VENDORED_WARNINGS})
target_include_directories(nintendo_n3ds_static PUBLIC
    ${N3DS_ROOT}/include
    ${TC_ROOT}/include
    ${BES_ROOT}/include
)
target_link_libraries(nintendo_n3ds_static PUBLIC toolchain_static broadon_es_static)

#-----------------------------------------------------------------------------
# ctrtool itself, built as a static lib. We rename main() so the binary is
# callable as a function from the JNI layer.
#-----------------------------------------------------------------------------
file(GLOB CTRTOOL_SOURCES
    "${CTRTOOL_ROOT}/src/*.cpp"
    "${CTRTOOL_ROOT}/src/*.c"
)
list(REMOVE_ITEM CTRTOOL_SOURCES "${CTRTOOL_ROOT}/src/main.cpp")
add_library(ctrtool_static STATIC
    ${CTRTOOL_SOURCES}
    ${CTRTOOL_ROOT}/src/main.cpp
)
target_include_directories(ctrtool_static PUBLIC
    ${CTRTOOL_ROOT}/src
    ${TC_ROOT}/include
    ${N3DS_ROOT}/include
    ${BES_ROOT}/include
    ${FMT_ROOT}/include
)
target_link_libraries(ctrtool_static PUBLIC
    nintendo_n3ds_static
    broadon_es_static
    toolchain_static
)
# Rename main() -> ctrtool_main() at compile time so we can call it in-process.
target_compile_definitions(ctrtool_static PRIVATE main=ctrtool_main)
target_compile_options(ctrtool_static PRIVATE ${CIA3DS_VENDORED_WARNINGS})

#-----------------------------------------------------------------------------
# makerom: vendored mbedtls (separate copy under makerom/deps/libmbedtls),
# libblz, libyaml, plus its src/. Built into a static lib with renamed main().
#-----------------------------------------------------------------------------
set(MAKEROM_MBEDTLS_ROOT ${MAKEROM_ROOT}/deps/libmbedtls)
file(GLOB MAKEROM_MBEDTLS_SOURCES "${MAKEROM_MBEDTLS_ROOT}/library/*.c")
if(NOT MAKEROM_MBEDTLS_SOURCES)
    file(GLOB MAKEROM_MBEDTLS_SOURCES "${MAKEROM_MBEDTLS_ROOT}/src/*.c")
endif()
add_library(makerom_mbedtls_static STATIC ${MAKEROM_MBEDTLS_SOURCES})
target_compile_options(makerom_mbedtls_static PRIVATE ${CIA3DS_VENDORED_WARNINGS})
target_include_directories(makerom_mbedtls_static PUBLIC
    ${MAKEROM_MBEDTLS_ROOT}/include
)
target_include_directories(makerom_mbedtls_static PRIVATE ${CMAKE_CURRENT_SOURCE_DIR})
target_link_libraries(makerom_mbedtls_static PUBLIC cia3ds_hw_aes_static)

set(BLZ_ROOT ${MAKEROM_ROOT}/deps/libblz)
file(GLOB BLZ_SOURCES "${BLZ_ROOT}/src/*.c")
add_library(blz_static STATIC ${BLZ_SOURCES})
target_compile_options(blz_static PRIVATE ${CIA3DS_VENDORED_WARNINGS})
target_include_directories(blz_static PUBLIC ${BLZ_ROOT}/include)

set(YAML_ROOT ${MAKEROM_ROOT}/deps/libyaml)
file(GLOB YAML_SOURCES "${YAML_ROOT}/src/*.c")
add_library(yaml_static STATIC ${YAML_SOURCES})
target_compile_options(yaml_static PRIVATE ${CIA3DS_VENDORED_WARNINGS})
target_include_directories(yaml_static PUBLIC ${YAML_ROOT}/include)
target_compile_definitions(yaml_static PRIVATE
    HAVE_CONFIG_H=0
    YAML_VERSION_MAJOR=0
    YAML_VERSION_MINOR=2
    YAML_VERSION_PATCH=5
    YAML_VERSION_STRING="0.2.5"
)

# Build makerom proper. oschar.c uses iconv(); patch it via a wrapper header
# defined in patch/iconv_shim.h that supplies a UTF-8-passthrough no-op.
file(GLOB MAKEROM_SOURCES "${MAKEROM_ROOT}/src/*.c")
list(REMOVE_ITEM MAKEROM_SOURCES "${MAKEROM_ROOT}/src/makerom.c")
add_library(makerom_static STATIC
    ${MAKEROM_SOURCES}
    ${MAKEROM_ROOT}/src/makerom.c
)
target_include_directories(makerom_static PUBLIC
    ${MAKEROM_ROOT}/src
    ${MAKEROM_MBEDTLS_ROOT}/include
    ${BLZ_ROOT}/include
    ${YAML_ROOT}/include
    ${CMAKE_CURRENT_SOURCE_DIR}/patch
)
target_link_libraries(makerom_static PUBLIC
    makerom_mbedtls_static
    blz_static
    yaml_static
)
target_compile_definitions(makerom_static PRIVATE
    main=makerom_main
    NO_ICONV=1
)
target_compile_options(makerom_static PRIVATE ${CIA3DS_VENDORED_WARNINGS})

#-----------------------------------------------------------------------------
# ndstool: vendored devkitPro sources reduced to the secure-area Blowfish
# decryption and CRC-16 (see third_party/ndstool/README.md). Built as a
# static lib like the other vendored components; DecryptSecureArea keeps
# its file/header/Blowfish state in per-call locals, so it needs no glue
# globals from the app side.
#-----------------------------------------------------------------------------
set(NDSTOOL_ROOT ${CMAKE_CURRENT_SOURCE_DIR}/third_party/ndstool)
add_library(ndstool_static STATIC
    ${NDSTOOL_ROOT}/source/encryption.cpp
    ${NDSTOOL_ROOT}/source/crc.cpp
)
target_include_directories(ndstool_static PUBLIC ${NDSTOOL_ROOT}/source)
target_compile_options(ndstool_static PRIVATE ${CIA3DS_VENDORED_WARNINGS})

#-----------------------------------------------------------------------------
# Archive reading: vendored libarchive (read side only: 7zip/rar/rar5/tar/raw
# formats and gzip/bzip2/xz/lzma/zstd filters, registered explicitly in
# archive_core.cpp) plus decoder-only liblzma, zstd and bzip2. See the
# README.md in each third_party directory for sources and licences.
#-----------------------------------------------------------------------------
set(LIBLZMA_ROOT ${CMAKE_CURRENT_SOURCE_DIR}/third_party/liblzma)
add_library(lzma_static STATIC
    ${LIBLZMA_ROOT}/common/common.c
    ${LIBLZMA_ROOT}/common/block_util.c
    ${LIBLZMA_ROOT}/common/easy_preset.c
    ${LIBLZMA_ROOT}/common/filter_common.c
    ${LIBLZMA_ROOT}/common/hardware_physmem.c
    ${LIBLZMA_ROOT}/common/index.c
    ${LIBLZMA_ROOT}/common/stream_flags_common.c
    ${LIBLZMA_ROOT}/common/string_conversion.c
    ${LIBLZMA_ROOT}/common/vli_size.c
    ${LIBLZMA_ROOT}/common/alone_decoder.c
    ${LIBLZMA_ROOT}/common/auto_decoder.c
    ${LIBLZMA_ROOT}/common/block_buffer_decoder.c
    ${LIBLZMA_ROOT}/common/block_decoder.c
    ${LIBLZMA_ROOT}/common/block_header_decoder.c
    ${LIBLZMA_ROOT}/common/easy_decoder_memusage.c
    ${LIBLZMA_ROOT}/common/file_info.c
    ${LIBLZMA_ROOT}/common/filter_buffer_decoder.c
    ${LIBLZMA_ROOT}/common/filter_decoder.c
    ${LIBLZMA_ROOT}/common/filter_flags_decoder.c
    ${LIBLZMA_ROOT}/common/index_decoder.c
    ${LIBLZMA_ROOT}/common/index_hash.c
    ${LIBLZMA_ROOT}/common/stream_buffer_decoder.c
    ${LIBLZMA_ROOT}/common/stream_decoder.c
    ${LIBLZMA_ROOT}/common/stream_flags_decoder.c
    ${LIBLZMA_ROOT}/common/vli_decoder.c
    ${LIBLZMA_ROOT}/common/lzip_decoder.c
    ${LIBLZMA_ROOT}/check/check.c
    ${LIBLZMA_ROOT}/check/crc32_fast.c
    ${LIBLZMA_ROOT}/check/crc64_fast.c
    ${LIBLZMA_ROOT}/check/sha256.c
    ${LIBLZMA_ROOT}/lz/lz_decoder.c
    ${LIBLZMA_ROOT}/lzma/lzma_decoder.c
    ${LIBLZMA_ROOT}/lzma/lzma2_decoder.c
    ${LIBLZMA_ROOT}/lzma/lzma_encoder_presets.c
    ${LIBLZMA_ROOT}/delta/delta_common.c
    ${LIBLZMA_ROOT}/delta/delta_decoder.c
    ${LIBLZMA_ROOT}/simple/simple_coder.c
    ${LIBLZMA_ROOT}/simple/simple_decoder.c
    ${LIBLZMA_ROOT}/simple/x86.c
    ${LIBLZMA_ROOT}/simple/powerpc.c
    ${LIBLZMA_ROOT}/simple/ia64.c
    ${LIBLZMA_ROOT}/simple/arm.c
    ${LIBLZMA_ROOT}/simple/armthumb.c
    ${LIBLZMA_ROOT}/simple/arm64.c
    ${LIBLZMA_ROOT}/simple/sparc.c
    ${LIBLZMA_ROOT}/simple/riscv.c
    ${LIBLZMA_ROOT}/tuklib/tuklib_physmem.c
    ${LIBLZMA_ROOT}/tuklib/tuklib_cgroup.c
)
target_include_directories(lzma_static PUBLIC
    ${LIBLZMA_ROOT}/api
    ${LIBLZMA_ROOT}/common
    ${LIBLZMA_ROOT}/check
    ${LIBLZMA_ROOT}/lz
    ${LIBLZMA_ROOT}/lzma
    ${LIBLZMA_ROOT}/rangecoder
    ${LIBLZMA_ROOT}/delta
    ${LIBLZMA_ROOT}/simple
    ${LIBLZMA_ROOT}/tuklib
)
target_compile_definitions(lzma_static PRIVATE
    HAVE_CHECK_CRC32=1
    HAVE_CHECK_CRC64=1
    HAVE_CHECK_SHA256=1
    HAVE_STDINT_H=1
    HAVE_STDBOOL_H=1
    HAVE_INTTYPES_H=1
    HAVE_DECODER_LZMA1=1
    HAVE_DECODER_LZMA2=1
    HAVE_DECODER_X86=1
    HAVE_DECODER_POWERPC=1
    HAVE_DECODER_IA64=1
    HAVE_DECODER_ARM=1
    HAVE_DECODER_ARMTHUMB=1
    HAVE_DECODER_ARM64=1
    HAVE_DECODER_SPARC=1
    HAVE_DECODER_RISCV=1
    HAVE_DECODER_DELTA=1
    TUKLIB_SYMBOL_PREFIX=lzma_
)
target_compile_options(lzma_static PRIVATE ${CIA3DS_VENDORED_WARNINGS})

set(ZSTD_ROOT ${CMAKE_CURRENT_SOURCE_DIR}/third_party/zstd)
add_library(zstd_static STATIC
    ${ZSTD_ROOT}/lib/common/debug.c
    ${ZSTD_ROOT}/lib/common/entropy_common.c
    ${ZSTD_ROOT}/lib/common/error_private.c
    ${ZSTD_ROOT}/lib/common/fse_decompress.c
    ${ZSTD_ROOT}/lib/common/xxhash.c
    ${ZSTD_ROOT}/lib/common/zstd_common.c
    ${ZSTD_ROOT}/lib/decompress/huf_decompress.c
    ${ZSTD_ROOT}/lib/decompress/zstd_ddict.c
    ${ZSTD_ROOT}/lib/decompress/zstd_decompress_block.c
    ${ZSTD_ROOT}/lib/decompress/zstd_decompress.c
)
target_include_directories(zstd_static PUBLIC
    ${ZSTD_ROOT}/lib
    ${ZSTD_ROOT}/lib/common
    ${ZSTD_ROOT}/lib/decompress
)
target_compile_definitions(zstd_static PRIVATE
    ZSTD_DISABLE_ASM=1
    ZSTD_LEGACY_SUPPORT=0
)
target_compile_options(zstd_static PRIVATE ${CIA3DS_VENDORED_WARNINGS})

set(BZIP2_ROOT ${CMAKE_CURRENT_SOURCE_DIR}/third_party/bzip2)
add_library(bzip2_static STATIC
    ${BZIP2_ROOT}/bzlib.c
    ${BZIP2_ROOT}/decompress.c
    ${BZIP2_ROOT}/huffman.c
    ${BZIP2_ROOT}/crctable.c
    ${BZIP2_ROOT}/randtable.c
    ${BZIP2_ROOT}/compress.c
    ${BZIP2_ROOT}/blocksort.c
)
target_include_directories(bzip2_static PUBLIC ${BZIP2_ROOT})
target_compile_options(bzip2_static PRIVATE ${CIA3DS_VENDORED_WARNINGS})

set(LIBARCHIVE_ROOT ${CMAKE_CURRENT_SOURCE_DIR}/third_party/libarchive)
add_library(libarchive_static STATIC
    ${LIBARCHIVE_ROOT}/archive_acl.c
    ${LIBARCHIVE_ROOT}/archive_blake2s_ref.c
    ${LIBARCHIVE_ROOT}/archive_blake2sp_ref.c
    ${LIBARCHIVE_ROOT}/archive_check_magic.c
    ${LIBARCHIVE_ROOT}/archive_cmdline.c
    ${LIBARCHIVE_ROOT}/archive_crc32.c
    ${LIBARCHIVE_ROOT}/archive_cryptor.c
    ${LIBARCHIVE_ROOT}/archive_digest.c
    ${LIBARCHIVE_ROOT}/archive_entry.c
    ${LIBARCHIVE_ROOT}/archive_entry_copy_stat.c
    ${LIBARCHIVE_ROOT}/archive_entry_link_resolver.c
    ${LIBARCHIVE_ROOT}/archive_entry_sparse.c
    ${LIBARCHIVE_ROOT}/archive_entry_stat.c
    ${LIBARCHIVE_ROOT}/archive_entry_strmode.c
    ${LIBARCHIVE_ROOT}/archive_entry_xattr.c
    ${LIBARCHIVE_ROOT}/archive_hmac.c
    ${LIBARCHIVE_ROOT}/archive_options.c
    ${LIBARCHIVE_ROOT}/archive_pack_dev.c
    ${LIBARCHIVE_ROOT}/archive_parse_date.c
    ${LIBARCHIVE_ROOT}/archive_pathmatch.c
    ${LIBARCHIVE_ROOT}/archive_ppmd7.c
    ${LIBARCHIVE_ROOT}/archive_ppmd8.c
    ${LIBARCHIVE_ROOT}/archive_random.c
    ${LIBARCHIVE_ROOT}/archive_rb.c
    ${LIBARCHIVE_ROOT}/archive_read.c
    ${LIBARCHIVE_ROOT}/archive_read_add_passphrase.c
    ${LIBARCHIVE_ROOT}/archive_read_open_fd.c
    ${LIBARCHIVE_ROOT}/archive_read_set_options.c
    ${LIBARCHIVE_ROOT}/archive_read_support_filter_bzip2.c
    ${LIBARCHIVE_ROOT}/archive_read_support_filter_gzip.c
    ${LIBARCHIVE_ROOT}/archive_read_support_filter_none.c
    ${LIBARCHIVE_ROOT}/archive_read_support_filter_xz.c
    ${LIBARCHIVE_ROOT}/archive_read_support_filter_zstd.c
    ${LIBARCHIVE_ROOT}/archive_read_support_format_7zip.c
    ${LIBARCHIVE_ROOT}/archive_read_support_format_rar.c
    ${LIBARCHIVE_ROOT}/archive_read_support_format_rar5.c
    ${LIBARCHIVE_ROOT}/archive_read_support_format_raw.c
    ${LIBARCHIVE_ROOT}/archive_read_support_format_tar.c
    ${LIBARCHIVE_ROOT}/archive_string.c
    ${LIBARCHIVE_ROOT}/archive_string_sprintf.c
    ${LIBARCHIVE_ROOT}/archive_time.c
    ${LIBARCHIVE_ROOT}/archive_umask.c
    ${LIBARCHIVE_ROOT}/archive_util.c
    ${LIBARCHIVE_ROOT}/archive_version_details.c
    ${LIBARCHIVE_ROOT}/archive_virtual.c
    ${LIBARCHIVE_ROOT}/xxhash.c
)
target_include_directories(libarchive_static PUBLIC ${LIBARCHIVE_ROOT})
target_compile_definitions(libarchive_static PRIVATE
    PLATFORM_CONFIG_H="archive_config.h"
)
target_compile_options(libarchive_static PRIVATE ${CIA3DS_VENDORED_WARNINGS})
target_link_libraries(libarchive_static PUBLIC
    lzma_static
    zstd_static
    bzip2_static
    z
)

#-----------------------------------------------------------------------------
# Our code: NCCH-flags patcher, NDS core (secure-area via the vendored
# ndstool_static above, DSi modcrypt in patch/nds_modcrypt.c) and the
# JNI surface.
#-----------------------------------------------------------------------------
add_library(cia3ds SHARED
    jni/cia3ds_jni.cpp
    jni/nds_jni.cpp
    jni/metadata_sniff.cpp
    jni/twl_cia.cpp
    jni/archive_core.cpp
    jni/archive_jni.cpp
    patch/ncch_flags.c
    patch/nds_core.cpp
    patch/nds_modcrypt.c
    patch/iconv_shim.c
)
target_include_directories(cia3ds PRIVATE
    ${CMAKE_CURRENT_SOURCE_DIR}/patch
    ${CTRTOOL_ROOT}/src
    ${MAKEROM_ROOT}/src
)
target_link_libraries(cia3ds PRIVATE
    ctrtool_static
    makerom_static
    mbedtls_static
    ndstool_static
    libarchive_static
    cia3ds_hw_aes_static
    log
    android
)

# Strip release builds.
set_target_properties(cia3ds PROPERTIES
    LINK_FLAGS_RELEASE "-Wl,--gc-sections -Wl,--strip-all"
)
