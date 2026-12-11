package io.github.cia3ds.util

import android.content.Context
import android.net.Uri
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID
import java.util.zip.ZipInputStream

// Leading bytes of a .cia entry kept in the zip index for the DSiWare
// test: the CIA header, cert chain and ticket plus the TMD title id
// (tmd_off + sig size + 0x0C, title id 8 bytes -- native
// sniff_cia_twl_prefix) fit well inside this for ordinary cert
// chains, which are a few KiB; a prefix that does not settle it
// falls back to the full sniff of the extracted entry. Keeping the
// cap here bounds the retained prefixes at 16 KiB per .cia entry.
const val CIA_PREFIX_BYTES = 16 * 1024

// Leading bytes of a plain-ROM (.nds/.dsi/.srl) entry kept for the
// header-only ROM test: the logo CRC and unitcode the sniff checks
// first live inside the first 0x160 bytes (native nds_core.h).
const val NDS_HEADER_PREFIX_BYTES = 0x160

// One non-directory zip entry from a pick-time scan: its name, its
// uncompressed size in bytes (counted while scanning, so entries whose
// local header carries no size still report their true size), and —
// for .cia entries CIA_PREFIX_BYTES of leading bytes, for plain-ROM
// entries NDS_HEADER_PREFIX_BYTES, otherwise null.
class ZipEntryInfo(
    val name: String,
    val size: Long,
    val prefix: ByteArray? = null,
)

// Single pass over a zip stream building the entry index. Every entry is
// read through (ZipInputStream must decompress-skip skipped entries
// anyway) so sizes are counted, not taken from local headers. A corrupt
// entry stops the scan and the entries gathered so far are returned,
// matching the old listing behaviour.
fun scanZipEntries(input: InputStream): List<ZipEntryInfo> {
    val out = mutableListOf<ZipEntryInfo>()
    runCatching {
        ZipInputStream(input).use { zin ->
            val scratch = ByteArray(DEFAULT_BUFFER_SIZE)
            var entry = zin.nextEntry
            while (entry != null) {
                if (!entry.isDirectory) {
                    var size = 0L
                    var prefix: ByteArray? = null
                    val keepBytes = when {
                        entry.name.isCiaName() -> CIA_PREFIX_BYTES
                        entry.name.isNdsRomName() -> NDS_HEADER_PREFIX_BYTES
                        else -> 0
                    }
                    if (keepBytes > 0) {
                        val buf = ByteArrayOutputStream()
                        var remaining = keepBytes
                        while (remaining > 0) {
                            val read = zin.read(scratch, 0, minOf(scratch.size, remaining))
                            if (read <= 0) break
                            buf.write(scratch, 0, read)
                            size += read
                            remaining -= read
                        }
                        prefix = buf.toByteArray()
                    }
                    while (true) {
                        val read = zin.read(scratch)
                        if (read <= 0) break
                        size += read
                    }
                    out.add(ZipEntryInfo(entry.name, size, prefix))
                }
                zin.closeEntry()
                entry = zin.nextEntry
            }
        }
    }
    return out
}

// Copies one entry's uncompressed bytes to out. Returns false when the
// zip has no non-directory entry with that name.
fun extractZipEntry(input: InputStream, entryName: String, out: OutputStream): Boolean {
    ZipInputStream(input).use { zin ->
        var entry = zin.nextEntry
        while (entry != null) {
            if (!entry.isDirectory && entry.name == entryName) {
                zin.copyTo(out)
                zin.closeEntry()
                return true
            }
            zin.closeEntry()
            entry = zin.nextEntry
        }
    }
    return false
}

// scanZipEntries over a SAF-readable zip uri. Returns an empty list when
// the uri cannot be opened.
fun scanZip(ctx: Context, uri: Uri): List<ZipEntryInfo> = runCatching {
    ctx.contentResolver.openInputStream(uri)?.use { scanZipEntries(it) } ?: emptyList()
}.getOrDefault(emptyList())

// Extracts one zip entry to a fresh temp file under tmpRoot (the shared
// cia3ds-zip-tmp cache dir by default). Returns null when the entry is
// missing or the zip cannot be read; no temp file is left behind then.
fun extractZipEntryToTemp(
    ctx: Context,
    zipUri: Uri,
    entryName: String,
    tmpRoot: File = File(ctx.cacheDir, "cia3ds-zip-tmp"),
): File? {
    val safeName = entryName.substringAfterLast('/').ifBlank { "entry.bin" }
    val tmp = File(tmpRoot, UUID.randomUUID().toString() + "_" + safeName)
    val found = runCatching {
        tmpRoot.mkdirs()
        ctx.contentResolver.openInputStream(zipUri)?.use { input ->
            tmp.outputStream().use { os -> extractZipEntry(input, entryName, os) }
        } ?: false
    }.getOrElse {
        runCatching { tmp.delete() }
        false
    }
    if (!found) {
        runCatching { tmp.delete() }
        return null
    }
    return tmp
}
