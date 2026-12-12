package io.github.cia3ds.util

import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.util.Log
import io.github.cia3ds.jni.ArchiveCallback
import io.github.cia3ds.jni.ArchiveNative
import io.github.cia3ds.jni.ArchiveStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.File
import java.util.UUID

// The libarchive reader behind Archives: the 7z/RAR/tar/compressed
// formats through ArchiveNative, over the picked file's own
// descriptor. A reader that needs seek on a pipe-backed source
// (7z) answers NEEDS_SEEK; the copy is then staged to a cache file
// (stageArchiveToCache, after its space check), the same call
// retried on the staged file, and the stage deleted in finally --
// no staged file outlives the one scan or extract. Cancellation is
// the calling coroutine's own job (keepGoing), never the engine's
// global cancel: a pick-time scan must neither stop nor be stopped
// by a decrypt job beside it.

// Entry names cross JNI as UTF-8 bytes and are decoded here with
// replacement (never NewStringUTF on archive bytes, where invalid
// or 4-byte UTF-8 aborts the VM); the raw single-file format
// reports one empty name, derived from the archive name instead.
private fun decodeNativeEntryName(nameBytes: ByteArray, archiveName: String?): String {
    if (nameBytes.isEmpty()) return rawArchiveEntryName(archiveName ?: "archive")
    return String(nameBytes, Charsets.UTF_8)
}

private fun sanitizedNativeEntryName(nameBytes: ByteArray, archiveName: String?): String =
    sanitizeArchiveEntryName(
        decodeNativeEntryName(nameBytes, archiveName),
        archiveGroupedBaseName(archiveName ?: "archive"),
    )

// The scan callback: prefixBytesFor is asked once per entry with
// its raw name bytes, and answers from the same name policy the
// zip scan uses (a raw entry derives its name first); keepGoing
// polls the calling coroutine's job, about every MiB.
private class NativeScanCallback(
    private val job: Job?,
    private val archiveName: String?,
) : ArchiveCallback {
    override fun prefixBytesFor(name: ByteArray): Int =
        keepBytesFor(decodeNativeEntryName(name, archiveName))

    override fun keepGoing(bytesDone: Long): Boolean = job?.isActive ?: true
}

// The extract callback: no prefixes are read while extracting, so
// prefixBytesFor answers 0; keepGoing is the calling job, as on a
// scan.
private class NativeExtractCallback(private val job: Job?) : ArchiveCallback {
    override fun prefixBytesFor(name: ByteArray): Int = 0
    override fun keepGoing(bytesDone: Long): Boolean = job?.isActive ?: true
}

// One entry's extraction temp identity, as the zip reader's: a
// UUID plus the entry's sanitised extension (see
// extractZipEntryToTemp for why the raw name never becomes the
// path). Null-to-empty extension means the bare UUID.
private fun nativeEntryTempFile(tmpRoot: File, entryName: String): File {
    val extension = sanitizeArchiveEntryName(entryName, "archive")
        .substringAfterLast('/').substringAfterLast('.', "")
        .filter { it.isLetterOrDigit() }.take(10)
    return File(
        tmpRoot,
        UUID.randomUUID().toString() + if (extension.isEmpty()) "" else ".$extension",
    )
}

// The native scan over a SAF-readable archive uri. The descriptor
// is read from its current position and stays the caller's; the
// same call runs again on a staged file when the first answers
// NEEDS_SEEK, and the stage is deleted before this returns (its
// length rides back as stagedArchiveBytes for the space charges).
// A CANCELLED answer re-throws the caller's cancellation; every
// other non-OK status refuses whole.
internal suspend fun scanNativeArchive(ctx: Context, uri: Uri, archiveName: String?): ArchiveScan {
    val job = currentCoroutineContext()[Job]
    val callback = NativeScanCallback(job, archiveName)
    val pfd = try {
        ctx.contentResolver.openFileDescriptor(uri, "r")
    } catch (e: CancellationException) {
        throw e
    } catch (_: Throwable) {
        null
    } ?: return ArchiveScan.Refused(ArchiveRefusal.Unreadable)
    var stagedArchiveBytes = 0L
    val result = pfd.use { descriptor ->
        var scan = ArchiveNative.nativeScan(descriptor.fd, callback)
        if (scan.status == ArchiveStatus.NEEDS_SEEK) {
            val stage = stageArchiveToCache(ctx, uri) ?: return@use null
            try {
                stagedArchiveBytes = stage.length()
                val stagedPfd = ctx.contentResolver.openFileDescriptor(Uri.fromFile(stage), "r")
                    ?: return@use null
                scan = stagedPfd.use { ArchiveNative.nativeScan(it.fd, callback) }
            } finally {
                runCatching { stage.delete() }
            }
        }
        scan
    } ?: return ArchiveScan.Refused(ArchiveRefusal.Unreadable)
    if (result.status == ArchiveStatus.CANCELLED) {
        currentCoroutineContext().ensureActive()
        return ArchiveScan.Refused(ArchiveRefusal.Unreadable)
    }
    refusalForArchiveStatus(result.status)?.let { refusal ->
        if (result.message != null) {
            Log.w(TAG, "native archive scan refused ($refusal): ${result.message}")
        }
        return ArchiveScan.Refused(refusal, result.neededBytes, result.limitBytes)
    }
    if (result.status != ArchiveStatus.OK) {
        return ArchiveScan.Refused(ArchiveRefusal.Unreadable)
    }
    val entries = result.names.mapIndexed { index, nameBytes ->
        ArchiveEntryInfo(
            name = sanitizedNativeEntryName(nameBytes, archiveName),
            size = result.sizes.getOrElse(index) { -1L },
            index = index,
            prefix = result.prefixes.getOrNull(index),
        )
    }
    return ArchiveScan.Entries(entries, stagedArchiveBytes = stagedArchiveBytes)
}

// Extracts one native entry to a fresh temp under tmpRoot, the
// twin of the zip reader's extract: same UUID temp naming, same
// null-on-failure with no temp left behind, the NEEDS_SEEK staging
// retry while the one entry is decoded once into the temp.
// expectedSize is the scanned size (-1 when unknown); the native
// reader stops CORRUPT on data longer or shorter than a known
// expectation. Cancelling the caller aborts through keepGoing,
// deletes the partial temp and propagates.
internal suspend fun extractNativeEntryToTemp(
    ctx: Context,
    archiveUri: Uri,
    archiveName: String?,
    entryIndex: Int,
    entryName: String,
    expectedSize: Long,
    tmpRoot: File,
): File? {
    val job = currentCoroutineContext()[Job]
    val callback = NativeExtractCallback(job)
    val tmp = nativeEntryTempFile(tmpRoot, entryName)
    val inPfd = try {
        ctx.contentResolver.openFileDescriptor(archiveUri, "r")
    } catch (e: CancellationException) {
        throw e
    } catch (_: Throwable) {
        null
    } ?: return null
    tmpRoot.mkdirs()
    var result = try {
        inPfd.use { descriptor ->
            ParcelFileDescriptor.open(tmp, ParcelFileDescriptor.MODE_WRITE_ONLY).use { outPfd ->
                var extract = ArchiveNative.nativeExtract(
                    descriptor.fd, entryIndex, expectedSize, outPfd.fd, callback,
                )
                if (extract.status == ArchiveStatus.NEEDS_SEEK) {
                    val stage = stageArchiveToCache(ctx, archiveUri) ?: return@use null
                    try {
                        val stagedPfd = ctx.contentResolver.openFileDescriptor(Uri.fromFile(stage), "r")
                            ?: return@use null
                        extract = stagedPfd.use { staged ->
                            ArchiveNative.nativeExtract(
                                staged.fd, entryIndex, expectedSize, outPfd.fd, callback,
                            )
                        }
                    } finally {
                        runCatching { stage.delete() }
                    }
                }
                extract
            }
        }
    } catch (t: CancellationException) {
        runCatching { tmp.delete() }
        throw t
    }
    if (result == null) {
        runCatching { tmp.delete() }
        return null
    }
    if (result.status == ArchiveStatus.CANCELLED) {
        runCatching { tmp.delete() }
        currentCoroutineContext().ensureActive()
        return null
    }
    if (result.status != ArchiveStatus.OK) {
        if (result.message != null) {
            Log.w(TAG, "native archive extract refused: ${result.message}")
        }
        runCatching { tmp.delete() }
        return null
    }
    return tmp
}

private const val TAG = "cia3ds-archive"
