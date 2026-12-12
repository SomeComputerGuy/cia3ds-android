package io.github.cia3ds.util

import android.content.Context
import android.net.Uri
import android.os.StatFs
import android.util.Log
import io.github.cia3ds.jni.ArchiveStatus
import io.github.cia3ds.jni.Cia3ds
import io.github.cia3ds.jni.NdsSniffResult
import io.github.cia3ds.jni.NdsVerdict
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.File
import java.io.IOException

// The one archive abstraction: every picked archive -- zip today,
// the libarchive formats beside it -- is scanned, settled and
// extracted through here, so the UI, batch prep, the service and
// Pack (an archive holding exactly one ROM) all read the same
// entries and refusals. ZipArchive and NativeArchive are the two
// readers behind it; nothing here knows which one served an entry
// beyond the head-bytes choice in detectArchiveKind.

// Leading bytes of a .cia entry kept during the pick-time scan for
// the DSiWare test: the CIA header, cert chain and ticket plus the
// TMD title id (tmd_off + sig size + 0x0C, title id 8 bytes --
// native sniff_cia_twl_prefix) fit well inside this for ordinary
// cert chains, which are a few KiB; a prefix that does not settle it
// falls back to the full sniff of the extracted entry. The prefix is
// dropped once the entry's verdict settles (see scanSettledArchive);
// only an unsettled entry keeps its bytes for a later re-check.
const val CIA_PREFIX_BYTES = 16 * 1024

// Leading bytes of a plain-ROM (.nds/.dsi/.srl) entry kept for the
// header-only ROM test: the logo CRC and unitcode the sniff checks
// first live inside the first 0x160 bytes (native nds_core.h).
const val NDS_HEADER_PREFIX_BYTES = 0x160

// The most entries one archive scan indexes, whichever reader serves
// it: past this the whole archive refuses TooManyEntries instead of
// materialising an unbounded index from an untrusted file. The
// native core enforces the same cap (maxEntries in archive_core.h);
// the zip reader enforces it here, so both readers refuse hostile
// indexes the same way.
const val MAX_ARCHIVE_ENTRIES = 10000

// Aggregate budget for the prefix bytes one scan retains across all
// entries (each entry's own keeping is keepBytesFor's): once it is
// spent, later entries are kept without a prefix and their verdict
// settles from the extracted entry instead. Without it, 10,000
// .cia-named entries would hold ~160 MiB of prefixes at pick time.
const val MAX_RETAINED_PREFIX_BYTES = 4 * 1024 * 1024

// The cache directory every archive temp lives in: extracted-entry
// temps (one at a time per service item, deleted by their owner)
// and the staged copy a pipe-backed 7z is scanned/extracted from
// (deleted inside the one call that staged it).
const val ARCHIVE_TMP_DIR_NAME = "cia3ds-archive-tmp"

// One non-directory archive entry from a pick-time scan: its name,
// its uncompressed size in bytes (from the reader's header where it
// has one, counted while reading where it has not, so entries
// without a header size still report their true size when counted),
// its index among the archive's non-directory entries in scan
// order -- the identity extraction uses, so entries with duplicate
// names stay distinct and entries the UI filters out keep the index
// extraction counts to -- and, for .cia entries CIA_PREFIX_BYTES of
// leading bytes, for plain-ROM entries NDS_HEADER_PREFIX_BYTES,
// otherwise null. verdict is the classification the pick-time settle
// stamps on the entry (see scanSettledArchive); the raw scan leaves
// it Unknown, as does any prefix that settles nothing. The entry
// keeps the prefix bytes only while the verdict is Unknown, for the
// settling sniff's re-check.
class ArchiveEntryInfo(
    val name: String,
    val size: Long,
    val index: Int,
    val prefix: ByteArray? = null,
    val verdict: NdsVerdict = NdsVerdict.Unknown,
)

// Why a whole archive was refused, one plain user message each (see
// the archive_refused_* strings): the refusal replaces any partial
// entry list, so the tile shows the reason instead of guessing.
enum class ArchiveRefusal {
    Encrypted,
    MultiVolume,
    DictionaryTooLarge,
    Damaged,
    TooManyEntries,
    EntryTooLarge,
    Unsupported,
    Unreadable,
}

// One archive scan's outcome: the entries (with the staged-archive
// bytes a pipe staging copy occupied during this scan, 0 when none
// did -- the cache-side space charge for a batch item built from
// these entries), or the one refusal that stopped the scan.
sealed interface ArchiveScan {
    data class Entries(
        val entries: List<ArchiveEntryInfo>,
        val stagedArchiveBytes: Long = 0L,
    ) : ArchiveScan

    data class Refused(
        val reason: ArchiveRefusal,
        val neededBytes: Long = 0L,
        val limitBytes: Long = 0L,
    ) : ArchiveScan
}

// The reader a picked archive goes to: the platform zip reader, or
// the native libarchive reader for every other supported format.
enum class ArchiveKind { Zip, Native }

// How many leading bytes of one entry a scan retains: the prefix
// its verdict can settle from (see the two constants), 0 for any
// name the verdict does not read.
internal fun keepBytesFor(entryName: String): Int = when {
    entryName.isCiaName() -> CIA_PREFIX_BYTES
    entryName.isNdsRomName() -> NDS_HEADER_PREFIX_BYTES
    else -> 0
}

// The reader for a picked file, from its first bytes and its name:
// magic bytes decide (a ".zip" that is really RAR goes native, a
// ".rar" that is really zip goes to the zip reader), and the name
// only covers what magic cannot -- it first marks the file an
// archive candidate, and alone it selects zip by ".zip" suffix,
// native for everything else (v7 tar and .lzma alone have no
// reliable magic). A ROM name keeps priority over every magic: a
// ".nds" is a ROM. Null when neither bytes nor name say archive.
fun detectArchiveKind(head: ByteArray, name: String?): ArchiveKind? {
    if (name != null && name.isSupportedInputName()) return null
    fun startsWith(vararg bytes: Int, offset: Int = 0): Boolean {
        if (head.size < offset + bytes.size) return false
        return bytes.indices.all { (head[offset + it].toInt() and 0xFF) == bytes[it] }
    }
    // zip: local-file header, or the empty-archive end record alone.
    if (startsWith(0x50, 0x4B, 0x03, 0x04) || startsWith(0x50, 0x4B, 0x05, 0x06)) {
        return ArchiveKind.Zip
    }
    // 7z, RAR (4 and 5 share this prefix), gzip, bzip2, xz, zstd.
    if (startsWith(0x37, 0x7A, 0xBC, 0xAF, 0x27, 0x1C)) return ArchiveKind.Native
    if (startsWith(0x52, 0x61, 0x72, 0x21, 0x1A, 0x07)) return ArchiveKind.Native
    if (startsWith(0x1F, 0x8B)) return ArchiveKind.Native
    if (startsWith(0x42, 0x5A, 0x68)) return ArchiveKind.Native
    if (startsWith(0xFD, 0x37, 0x7A, 0x58, 0x5A, 0x00)) return ArchiveKind.Native
    if (startsWith(0x28, 0xB5, 0x2F, 0xFD)) return ArchiveKind.Native
    // tar: "ustar" at 257 (ustar/pax/GNU; v7 tar has no magic).
    if (startsWith(0x75, 0x73, 0x74, 0x61, 0x72, offset = 257)) return ArchiveKind.Native
    if (name != null && (name.isArchiveName() || name.isMultiVolumeArchiveName())) {
        return if (name.substringAfterLast('/').substringAfterLast('\\')
                .lowercase(java.util.Locale.ROOT).endsWith(".zip")
        ) {
            ArchiveKind.Zip
        } else {
            ArchiveKind.Native
        }
    }
    return null
}

// The refusal one native status maps to, or null where the status
// is not a refusal the caller reports that way: OK (entries ride
// along), NEEDS_SEEK (the caller stages and retries) and CANCELLED
// (the caller's own cancellation, re-thrown as such) stay with the
// caller. An unknown code reads Unreadable, never a guessed
// success.
internal fun refusalForArchiveStatus(status: Int): ArchiveRefusal? = when (status) {
    ArchiveStatus.OK, ArchiveStatus.NEEDS_SEEK, ArchiveStatus.CANCELLED -> null
    ArchiveStatus.NOT_ARCHIVE, ArchiveStatus.UNSUPPORTED -> ArchiveRefusal.Unsupported
    ArchiveStatus.ENCRYPTED -> ArchiveRefusal.Encrypted
    ArchiveStatus.MULTI_VOLUME -> ArchiveRefusal.MultiVolume
    ArchiveStatus.DICT_TOO_LARGE -> ArchiveRefusal.DictionaryTooLarge
    ArchiveStatus.CORRUPT -> ArchiveRefusal.Damaged
    ArchiveStatus.TOO_MANY_ENTRIES -> ArchiveRefusal.TooManyEntries
    ArchiveStatus.ENTRY_TOO_LARGE -> ArchiveRefusal.EntryTooLarge
    else -> ArchiveRefusal.Unreadable
}

// Whole mebibytes of a byte count, for the dictionary-too-large
// message's needed/limit figures.
internal fun archiveMiB(bytes: Long): Long = bytes / (1024L * 1024L)

// The first bytes of a picked file, for detectArchiveKind: up to
// maxBytes (512 covers tar's "ustar" at 257) from a fresh stream.
// Throws IOException when the uri cannot be opened at all;
// CancellationException propagates.
internal suspend fun readArchiveHeadBytes(ctx: Context, uri: Uri, maxBytes: Int = 512): ByteArray {
    val input = ctx.contentResolver.openInputStream(uri)
        ?: throw IOException("could not open archive: $uri")
    return input.use { stream ->
        val buf = ByteArray(maxBytes)
        var readTotal = 0
        while (readTotal < maxBytes) {
            currentCoroutineContext().ensureActive()
            val read = stream.read(buf, readTotal, maxBytes - readTotal)
            if (read <= 0) break
            readTotal += read
        }
        buf.copyOf(readTotal)
    }
}

// One archive scan: a multi-volume name is refused before anything
// is read (the picker owns one document, and a lone volume can
// never be read whole); otherwise the head bytes pick the reader
// and the scan runs there. A uri that cannot be opened at all
// refuses Unreadable -- a failed scan, not an empty archive.
suspend fun scanArchive(ctx: Context, uri: Uri, archiveName: String?): ArchiveScan {
    if (archiveName?.isMultiVolumeArchiveName() == true) {
        return ArchiveScan.Refused(ArchiveRefusal.MultiVolume)
    }
    val head = try {
        readArchiveHeadBytes(ctx, uri)
    } catch (e: CancellationException) {
        throw e
    } catch (_: Throwable) {
        return ArchiveScan.Refused(ArchiveRefusal.Unreadable)
    }
    return try {
        when (detectArchiveKind(head, archiveName)) {
            ArchiveKind.Zip -> scanZipArchive(ctx, uri, archiveName)
            ArchiveKind.Native -> scanNativeArchive(ctx, uri, archiveName)
            null -> ArchiveScan.Refused(ArchiveRefusal.Unsupported)
        }
    } catch (e: ZipScanRefusal) {
        ArchiveScan.Refused(e.refusal)
    } catch (e: CancellationException) {
        throw e
    } catch (_: Throwable) {
        ArchiveScan.Refused(ArchiveRefusal.Unreadable)
    }
}

// Extracts the entry at entryIndex to a fresh temp file under tmpRoot
// (the shared cia3ds-archive-tmp cache dir by default), through the
// reader detectArchiveKind picks for this archive. Returns null when
// the entry is missing or the archive cannot be read there; no temp
// file is left behind then. entrySize is the scanned size (-1 when
// the scan could not count one): the native reader refuses data
// longer or shorter than it when known. Cancelling the caller
// aborts between chunks (zip copy loop, native keepGoing alike),
// deletes the partial temp and propagates.
suspend fun extractArchiveEntryToTemp(
    ctx: Context,
    archiveUri: Uri,
    archiveName: String?,
    entryIndex: Int,
    entryName: String,
    entrySize: Long = -1L,
    tmpRoot: File = File(ctx.cacheDir, ARCHIVE_TMP_DIR_NAME),
): File? {
    val kind = try {
        detectArchiveKind(readArchiveHeadBytes(ctx, archiveUri), archiveName)
    } catch (e: CancellationException) {
        throw e
    } catch (_: Throwable) {
        null
    } ?: return null
    return when (kind) {
        ArchiveKind.Zip -> extractZipEntryToTemp(ctx, archiveUri, entryIndex, entryName, tmpRoot)
        ArchiveKind.Native -> extractNativeEntryToTemp(
            ctx, archiveUri, archiveName, entryIndex, entryName, entrySize, tmpRoot,
        )
    }
}

// The name/prefix classification for one archive entry: a plain-ROM
// entry whose retained header bytes pass the ROM-header test is Nds
// (with no info -- a prefix test produces none), one whose full
// 0x160 header fails it is NotNds (the full sniff starts with the
// same test, so the verdicts agree), and a plain-ROM entry shorter
// than the header is Unknown; a .cia is decided by the TWL prefix
// test, Unknown when the prefix settles nothing; anything else is
// NotNds. The one prefix classifier: settling, batch prep and
// naming all read verdicts made here (or by the full sniff in
// settleArchiveEntryVerdict).
fun classifyArchiveEntryPrefix(ctx: Context, entry: ArchiveEntryInfo): NdsVerdict = when {
    entry.name.isNdsRomName() -> {
        val prefix = entry.prefix
        if (prefix == null || prefix.size < NDS_HEADER_PREFIX_BYTES) {
            NdsVerdict.Unknown
        } else when (runCatching { Cia3ds.get(ctx).isNdsRomPrefix(prefix) }.getOrNull()) {
            true -> NdsVerdict.Nds()
            false -> NdsVerdict.NotNds
            null -> NdsVerdict.Unknown
        }
    }
    entry.name.isCiaName() -> when (
        entry.prefix?.let { runCatching { Cia3ds.get(ctx).isTwlCia(it) }.getOrNull() }
    ) {
        1 -> NdsVerdict.Nds()
        0 -> NdsVerdict.NotNds
        else -> NdsVerdict.Unknown
    }
    else -> NdsVerdict.NotNds
}

// The settled verdict for one archive entry: the prefix
// classification when it settles, otherwise the full native sniff of
// the extracted entry. A failed sniff stays Unknown. Used for the
// pick-time settle in scanSettledArchive and batch prep's retry of
// any entry still Unknown; the service reuses a carried NdsInfo and
// sniffs its own extracted temp only for a prefix-settled
// (info-less) verdict.
suspend fun settleArchiveEntryVerdict(
    ctx: Context,
    archiveUri: Uri,
    archiveName: String?,
    entry: ArchiveEntryInfo,
): NdsVerdict {
    val verdict = classifyArchiveEntryPrefix(ctx, entry)
    if (verdict != NdsVerdict.Unknown) return verdict
    val tmp = extractArchiveEntryToTemp(ctx, archiveUri, archiveName, entry.index, entry.name, entry.size)
        ?: return NdsVerdict.Unknown
    return try {
        when (val sniff = Cia3ds.get(ctx).ndsInfo(Uri.fromFile(tmp))) {
            is NdsSniffResult.Nds -> NdsVerdict.Nds(sniff.info)
            NdsSniffResult.NotNds -> NdsVerdict.NotNds
            is NdsSniffResult.Failed -> NdsVerdict.Unknown
        }
    } catch (t: Throwable) {
        // ndsInfo already folds its own failures into Failed and lets
        // CancellationException through; this catch is the engine
        // load (Cia3ds.get) failing before the sniff could run.
        if (t is CancellationException) throw t
        NdsVerdict.Unknown
    } finally {
        runCatching { tmp.delete() }
    }
}

// Pick-time archive index: one scan of the archive, kept in UI state
// so batch prep never re-scans the archive per entry. Only supported
// inputs are indexed, matching what the pickers accept. Each
// surviving entry's verdict is settled here, once, and stored on the
// entry: composition, the format rows, naming and batch prep then
// all read the stored verdict instead of paying another
// classification per use. The retained prefix bytes are dropped once
// the verdict settles; only an entry whose settling sniff failed
// (verdict still Unknown) keeps them, for the settling sniff's .cia
// re-check at batch prep.
suspend fun scanSettledArchive(ctx: Context, uri: Uri, archiveName: String?): ArchiveScan {
    return when (val scan = scanArchive(ctx, uri, archiveName)) {
        is ArchiveScan.Refused -> scan
        is ArchiveScan.Entries -> {
            val out = mutableListOf<ArchiveEntryInfo>()
            for (entry in scan.entries.filter { it.name.isSupportedInputName() }) {
                val verdict = settleArchiveEntryVerdict(ctx, uri, archiveName, entry)
                out += ArchiveEntryInfo(
                    entry.name,
                    entry.size,
                    entry.index,
                    prefix = if (verdict == NdsVerdict.Unknown) entry.prefix else null,
                    verdict = verdict,
                )
            }
            ArchiveScan.Entries(out, stagedArchiveBytes = scan.stagedArchiveBytes)
        }
    }
}

// A pipe-backed archive a reader can only serve with seek (7z) is
// staged to one cache file for the duration of the single call that
// asked: copied under ARCHIVE_TMP_DIR_NAME, space-checked against
// the provider's reported size when it has one, and deleted by the
// caller's finally -- no staged file outlives its scan or extract.
// Null when the archive cannot be opened, the copy fails, or the
// reported size does not fit the cache volume; the caller refuses
// the call Unreadable then. CancellationException propagates (and
// the partial stage is deleted first).
internal suspend fun stageArchiveToCache(ctx: Context, uri: Uri): File? {
    val tmpRoot = File(ctx.cacheDir, ARCHIVE_TMP_DIR_NAME)
    tmpRoot.mkdirs()
    val reportedSize = runCatching {
        androidx.documentfile.provider.DocumentFile.fromSingleUri(ctx, uri)?.length()
    }.getOrNull() ?: -1L
    if (reportedSize > 0) {
        val available = runCatching { StatFs(tmpRoot.path).availableBytes }.getOrNull()
        if (available != null && available < reportedSize) {
            Log.w(TAG, "archive staging refused: needs $reportedSize bytes, $available free in cache")
            return null
        }
    }
    val stage = File(tmpRoot, java.util.UUID.randomUUID().toString() + ".stage")
    return try {
        val input = ctx.contentResolver.openInputStream(uri)
            ?: throw IOException("could not open archive: $uri")
        input.use { stream ->
            stage.outputStream().use { out ->
                val buf = ByteArray(DEFAULT_BUFFER_SIZE)
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val read = stream.read(buf)
                    if (read <= 0) break
                    out.write(buf, 0, read)
                }
            }
        }
        stage
    } catch (t: CancellationException) {
        runCatching { stage.delete() }
        throw t
    } catch (t: Throwable) {
        runCatching { stage.delete() }
        Log.w(TAG, "archive staging failed", t)
        null
    }
}

private const val TAG = "cia3ds-archive"
