package io.github.cia3ds.service

import android.content.Context
import android.net.Uri
import android.util.Log
import androidx.documentfile.provider.DocumentFile
import io.github.cia3ds.jni.NdsOutputFormat
import io.github.cia3ds.jni.NdsVerdict
import io.github.cia3ds.jni.OutputFormat
import io.github.cia3ds.prefs.applyTemplate
import io.github.cia3ds.util.ZipEntryInfo
import io.github.cia3ds.util.isCiaName
import io.github.cia3ds.util.isThreeDsRomName
import io.github.cia3ds.util.settleZipEntryVerdict
import java.util.Locale
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

// Batch prep for a picked zip: creates the (still empty) output file
// per entry in the chosen folder, named from the entry's settled
// verdict, and hands the service one BatchItem per created file. The
// service later extracts each entry (extractZipEntryToTemp, the same
// extraction the settling sniff uses) and sniffs its own temp
// authoritatively before dispatching.
//
// Created outputs are tracked and deleted again when prep stops
// early (cancel at the loop's ensureActive, losing the scope, or any
// failure): an empty file under a finished-sounding name must not be
// left in the user's folder looking like a real decrypt. A grouped
// subdirectory created here is deleted too once empty.
suspend fun buildBatchItemsForZip(
    ctx: Context,
    zipUri: Uri,
    zipName: String,
    entries: List<ZipEntryInfo>,
    outDir: DocumentFile,
    format: OutputFormat,
    ndsFormat: NdsOutputFormat,
    zipGrouped: Boolean,
    template: String,
): List<BatchItem> {
    val zipBaseName = zipName.substringBeforeLast('.').ifBlank { "archive" }
    val createdFiles = mutableListOf<DocumentFile>()
    var createdDir: DocumentFile? = null
    try {
        val targetDir: DocumentFile = if (zipGrouped) {
            outDir.findFile(zipBaseName)?.takeIf { it.isDirectory }
                ?: outDir.createDirectory(zipBaseName)?.also { createdDir = it }
                ?: return emptyList()
        } else {
            outDir
        }
        val out = mutableListOf<BatchItem>()
        // Names assigned in this batch (lowercased): a later entry must not
        // reuse one, or findFile below would delete the earlier output file.
        val usedOutNames = mutableSetOf<String>()
        for (entry in entries) {
            currentCoroutineContext().ensureActive()
            val entryName = entry.name
            val entryFileName = entryName.substringAfterLast('/')
            val baseName = entryFileName.substringBeforeLast('.')
            // Prep names the output from the settled verdict only. A
            // settled entry is never extracted at prep (the service
            // extracts it once and sniffs its own temp before
            // dispatching, so a batch of large ROMs pays one extraction,
            // not two); an entry still Unknown after the scan-time
            // settle is retried here by sniffing its extracted entry
            // first, so the created file's extension always matches the
            // family the service will dispatch. An entry whose settling
            // sniff fails is skipped: no output is created under a
            // guessed name.
            var verdict = entry.verdict
            if (verdict == NdsVerdict.Unknown) {
                verdict = settleZipEntryVerdict(ctx, zipUri, entry)
                if (verdict == NdsVerdict.Unknown) {
                    Log.e("cia3ds-batch", "batch prep: could not settle ${entry.name}, skipping it")
                    continue
                }
            }
            var outName = if (verdict is NdsVerdict.Nds) {
                applyTemplate(template, baseName, ndsFormat)
            } else {
                applyTemplate(template, baseName, format)
            }
            if (outName.lowercase(Locale.ROOT) in usedOutNames) {
                val stem = outName.substringBeforeLast('.', outName)
                val ext = outName.substringAfterLast('.', "")
                var n = 2
                while (true) {
                    val candidate = if (ext.isEmpty()) "$stem ($n)" else "$stem ($n).$ext"
                    if (candidate.lowercase(Locale.ROOT) !in usedOutNames) {
                        outName = candidate
                        break
                    }
                    n += 1
                }
            }
            usedOutNames.add(outName.lowercase(Locale.ROOT))
            val outFile = targetDir.findFile(outName)?.also { it.delete() }
                .let { targetDir.createFile("application/octet-stream", outName) }
                ?: continue
            createdFiles += outFile
            out.add(
                BatchItem(
                    source = BatchSource.ZipEntry(zipUri, entryName, entry.index),
                    output = outFile.uri,
                    displayName = "$zipName / $entryFileName",
                    inputSizeBytes = entry.size,
                    ndsFormat = if (verdict is NdsVerdict.Nds) ndsFormat else null,
                    verdict = verdict,
                    isCia = entryName.isCiaName(),
                    isThreeDsRom = entryName.isThreeDsRomName(),
                )
            )
        }
        return out
    } catch (t: Throwable) {
        createdFiles.forEach { runCatching { it.delete() } }
        createdDir?.let { runCatching { it.delete() } }
        throw t
    }
}

// Deletes the outputs prep created for items that will not be
// dispatched (prep superseded by a newer input, or the foreground
// service refusing to start). Runs on the caller; DocumentFile
// deletes are binder calls, so callers dispatch it on IO.
fun deleteBatchOutputs(ctx: Context, items: List<BatchItem>) {
    items.forEach { item ->
        runCatching { DocumentFile.fromSingleUri(ctx, item.output)?.delete() }
    }
}
