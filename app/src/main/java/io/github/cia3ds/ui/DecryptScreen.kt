package io.github.cia3ds.ui

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.HelpOutline
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.documentfile.provider.DocumentFile
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import io.github.cia3ds.R
import io.github.cia3ds.jni.ActualFormat
import io.github.cia3ds.jni.Cia3ds
import io.github.cia3ds.jni.DecryptMetadata
import io.github.cia3ds.jni.DecryptResult
import io.github.cia3ds.jni.GamePreview
import io.github.cia3ds.jni.NdsInfo
import io.github.cia3ds.jni.NdsOutputFormat
import io.github.cia3ds.jni.NdsSniffResult
import io.github.cia3ds.jni.NdsVerdict
import io.github.cia3ds.jni.OutputFormat
import io.github.cia3ds.jni.TitleKind
import io.github.cia3ds.prefs.applyTemplate
import io.github.cia3ds.service.BatchItem
import io.github.cia3ds.service.BatchSource
import io.github.cia3ds.service.BatchState
import io.github.cia3ds.service.DecryptionService
import io.github.cia3ds.service.MultiPickEntryInfo
import io.github.cia3ds.service.buildBatchItemsForDirect
import io.github.cia3ds.service.buildBatchItemsForZip
import io.github.cia3ds.service.deleteBatchOutputs
import io.github.cia3ds.util.LogStream
import io.github.cia3ds.util.PickFileKind
import io.github.cia3ds.util.SessionInfo
import io.github.cia3ds.util.SpaceCheckResult
import io.github.cia3ds.util.ZipEntryInfo
import io.github.cia3ds.util.classifyPickedName
import io.github.cia3ds.util.formatBytes
import io.github.cia3ds.util.isCiaName
import io.github.cia3ds.util.isNdsRomName
import io.github.cia3ds.util.isThreeDsRomName
import io.github.cia3ds.util.multiPickSplit
import io.github.cia3ds.util.resolveSpaceVolumes
import io.github.cia3ds.util.scanSettledZip
import io.github.cia3ds.util.settleZipEntryVerdict
import io.github.cia3ds.util.spaceFlagsForVerdict
import io.github.cia3ds.util.spaceChargeBytes
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

enum class InputMode { None, SingleFile, Zip, MultiPick }

// One file a multi-pick did not take as a batch item, listed as
// skipped in the tile's file list: a .zip (never expanded inside a
// multi-pick) or an unsupported name.
data class MultiPickSkippedInfo(
    val name: String,
    val isZip: Boolean,
)

// The current input's sniff verdict is held on DecryptUiState as
// the shared jni NdsVerdict: Unknown until a sniff has settled it,
// then Nds (with the info payload) or NotNds. Negative results are
// cached too -- a 3DS file must not be re-sniffed at every tap. A
// failed sniff never lands there (see storeNdsSniff), so the next
// tap re-sniffs instead of acting on a cached failure.

// Held in a ViewModel so the state survives activity recreation:
// the screen then re-attaches to a running service job (its
// StateFlow replays the current state on rebind) instead of
// starting from an empty screen.
class DecryptUiState : ViewModel() {
    var inputMode by mutableStateOf(InputMode.None)
    var singleFileUri by mutableStateOf<Uri?>(null)
    var singleFileName by mutableStateOf<String?>(null)
    var pickedZipUri by mutableStateOf<Uri?>(null)
    var pickedZipName by mutableStateOf<String?>(null)
    var zipEntries by mutableStateOf<List<ZipEntryInfo>>(emptyList())
    var zipScanning by mutableStateOf(false)
    var multiPickEntries by mutableStateOf<List<MultiPickEntryInfo>>(emptyList())
    var multiPickSkipped by mutableStateOf<List<MultiPickSkippedInfo>>(emptyList())
    var multiPickScanning by mutableStateOf(false)
    // Per-file 3DS preview cache for the multi-pick tiles: a Uri
    // present here (even with a null value) has been fetched once
    // for this selection and is never re-fetched. NDS tiles need
    // no entry: their info rides on the entry verdict.
    val multiPickPreviews = mutableStateMapOf<Uri, GamePreview?>()
    val multiPickPreviewLoading = mutableStateMapOf<Uri, Boolean>()
    private val multiPickPreviewSemaphore = Semaphore(3)
    var output by mutableStateOf<Uri?>(null)
    var format by mutableStateOf(OutputFormat.Cia)
    var ndsFormat by mutableStateOf(NdsOutputFormat.Nds)
    // The 3DS format the current/last job was launched with:
    // completion rendering (the format-fallback warning) reads
    // this, never the live chip above. The launched NDS format
    // needs no mirror here: completion rendering reads it
    // straight off the service's BatchState.Done, and nothing
    // reads it while a job runs.
    var requestedFormat by mutableStateOf(OutputFormat.Cia)
    var ndsVerdict by mutableStateOf<NdsVerdict>(NdsVerdict.Unknown)
    // Bumped to re-run the single-file sniff after a failure.
    var sniffRetry by mutableStateOf(0)
    var zipGrouped by mutableStateOf(false)
    var isRunning by mutableStateOf(false)
    var runningJob by mutableStateOf<Job?>(null)
    // True while this state's single-file fields should mirror a
    // job running in the foreground service (set at launch or when
    // a running job is adopted after relaunch, cleared by
    // resetRuntime): a finished job the service still holds must
    // not resurrect onto a newly picked input.
    var singleJob by mutableStateOf(false)
    var percent by mutableStateOf(0)
    var status by mutableStateOf("")
    var lastResult by mutableStateOf<DecryptResult?>(null)
    var metadata by mutableStateOf(DecryptMetadata())
    var gamePreview by mutableStateOf<GamePreview?>(null)
    var previewLoading by mutableStateOf(false)
    // Bumped on every new input; async work snapshots it at click and
    // drops its result when the input has since changed.
    var inputGeneration by mutableStateOf(0)
    var preparingBatch by mutableStateOf(false)
    var pendingLowSpace by mutableStateOf<PendingSpaceWarning?>(null)
    var singleFileError by mutableStateOf<String?>(null)
    val logLines = mutableStateListOf<String>().apply { addAll(SessionInfo.header()) }
    // The service log lines currently mirrored below the header
    // in logLines: the panel invariant is header lines, then
    // exactly these. Tracking them lets a publish that did not
    // change the log skip the panel rebuild (and its header
    // restamp) entirely.
    var mirroredLog: List<String> = emptyList()

    // Every cleared log starts again from the session header.
    fun resetLog() {
        logLines.clear()
        logLines.addAll(SessionInfo.header())
        mirroredLog = emptyList()
    }

    // Replace the mirrored log body under the existing header.
    // The header is stamped once per job (at launch by
    // startSingleAfterOutputPicked's resetLog, or by the initial
    // header above when a running job is adopted after relaunch),
    // so it does not churn its Started/RAM/storage lines on every
    // progress publish.
    fun replaceLogBody(lines: List<String>) {
        if (lines == mirroredLog) return
        val headerSize = logLines.size - mirroredLog.size
        while (logLines.size > headerSize) logLines.removeAt(logLines.lastIndex)
        logLines.addAll(lines)
        mirroredLog = lines
    }

    fun resetRuntime() {
        isRunning = false
        singleJob = false
        requestedFormat = OutputFormat.Cia
        preparingBatch = false
        runningJob?.cancel()
        runningJob = null
        percent = 0
        status = ""
        lastResult = null
        metadata = DecryptMetadata()
        resetLog()
        output = null
    }

    fun resetForNewInput() {
        inputGeneration++
        singleFileUri = null
        singleFileName = null
        pickedZipUri = null
        pickedZipName = null
        zipEntries = emptyList()
        zipScanning = false
        multiPickEntries = emptyList()
        multiPickSkipped = emptyList()
        multiPickScanning = false
        multiPickPreviews.clear()
        multiPickPreviewLoading.clear()
        gamePreview = null
        ndsVerdict = NdsVerdict.Unknown
        previewLoading = false
        // The pending warning names this input's output Uri and
        // its available/needed numbers; a new input must not
        // inherit either (the incoming-intent path can accept a
        // file while the dialog is up).
        pendingLowSpace = null
        resetRuntime()
    }

    // The single writer for sniff verdicts: a settled result lands
    // exactly once per input, whichever async path ran the sniff,
    // and only while its generation is still current. A Failed
    // result is never cached and never overwrites a settled
    // verdict; while the verdict is still Unknown its reason is
    // logged (it is diagnostic detail, not shown to the user), and
    // the next tap (the retry) re-sniffs.
    fun storeNdsSniff(generation: Int, result: NdsSniffResult) {
        if (generation != inputGeneration) return
        ndsVerdict = when (result) {
            is NdsSniffResult.Nds -> NdsVerdict.Nds(result.info)
            NdsSniffResult.NotNds -> NdsVerdict.NotNds
            is NdsSniffResult.Failed -> ndsVerdict
        }
        if (result is NdsSniffResult.Failed && ndsVerdict == NdsVerdict.Unknown) {
            Log.e(TAG, "ERR: NDS sniff failed: ${result.reason}")
        }
    }

    // No name fallback: a single file's sniff runs at pick time (the
    // preview effect), and dispatch re-sniffs authoritatively.
    // The verdict rows, naming and the pick-time space check all
    // read for this input: the settled sniff when one has run
    // (reset with every new input, so it always belongs to the
    // current one), otherwise -- for a single-entry zip -- the
    // verdict the pick-time index scan stamped on that entry. A
    // single file still settling (or whose sniff failed) stays
    // Unknown here; canStart blocks on it (and on previewLoading)
    // and the UI shows detecting/failed with a retry, so no output
    // is ever named under a guessed family. The pick-time space
    // check still charges Unknown worst-case (spaceFlagsForVerdict)
    // while the service's authoritative sniff decides dispatch.
    fun effectiveNdsVerdict(): NdsVerdict = when (val v = ndsVerdict) {
        NdsVerdict.Unknown -> zipEntries.singleOrNull()?.verdict ?: NdsVerdict.Unknown
        else -> v
    }

    fun isNds(): Boolean = effectiveNdsVerdict() is NdsVerdict.Nds

    // A single decrypt is a one-item job handed to the foreground
    // service, like a batch: the service owns the extraction (for
    // a single zip entry), the sniff, the space check and the
    // engine run, so the job keeps running -- and keeps reporting
    // progress through its notification -- while the app is in
    // the background. The fields above only mirror the service's
    // StateFlow back into the single-file display (see the mirror
    // effect in DecryptScreen); there is no second engine path.
    fun startSingleAfterOutputPicked(
        ctx: Context,
        service: DecryptionService?,
        outUri: Uri,
        inputBytes: Long,
    ) {
        // As in startBatch: the bound service is checked before
        // anything is handed to it. The start button is disabled
        // until bound (canStart); this also covers the low-space
        // Continue path, which can land here after a disconnect.
        val boundService = service ?: run {
            Log.e(TAG, "ERR: decrypt service unavailable")
            val msg = ctx.getString(R.string.error_service_unavailable)
            lastResult = DecryptResult.Failure(msg)
            status = ctx.getString(R.string.error_generic, msg)
            return
        }
        val item = when (inputMode) {
            InputMode.SingleFile -> {
                val inUri = singleFileUri ?: return
                val name = singleFileName ?: "input"
                BatchItem(
                    source = BatchSource.Direct(inUri),
                    output = outUri,
                    displayName = name,
                    // The size the output-pick space check already
                    // queried for this uri in the same tap: reuse it
                    // instead of querying the provider a second time.
                    inputSizeBytes = inputBytes,
                    verdict = ndsVerdict,
                    isCia = name.isCiaName(),
                    isThreeDsRom = name.isThreeDsRomName(),
                )
            }
            InputMode.Zip -> {
                val zipUri = pickedZipUri ?: return
                val entry = zipEntries.firstOrNull() ?: return
                val entryBase = entry.name.substringAfterLast('/').ifBlank { "entry.bin" }
                BatchItem(
                    source = BatchSource.ZipEntry(zipUri, entry.name, entry.index),
                    output = outUri,
                    displayName = "${pickedZipName ?: "zip"} / $entryBase",
                    inputSizeBytes = entry.size,
                    // The hint the service sniffs from: the entry's
                    // pick-time verdict. The service extracts the
                    // entry and sniffs it authoritatively; this only
                    // tells it whether a sniff is needed at all.
                    verdict = entry.verdict,
                    isCia = entry.name.isCiaName(),
                    isThreeDsRom = entry.name.isThreeDsRomName(),
                )
            }
            InputMode.MultiPick -> return
            InputMode.None -> return
        }
        if (!DecryptionService.launch(ctx)) {
            val msg = ctx.getString(R.string.error_service_start_failed)
            lastResult = DecryptResult.Failure(msg)
            status = ctx.getString(R.string.error_generic, msg)
            return
        }
        output = outUri
        singleJob = true
        isRunning = true
        percent = 0
        status = if (inputMode == InputMode.Zip) ctx.getString(R.string.status_extracting_zip) else ""
        lastResult = null
        metadata = DecryptMetadata()
        resetLog()
        requestedFormat = format
        boundService.startBatch(listOf(item), format, ndsFormat)
    }

    // The pick-time zip settle scan. Runs in viewModelScope, so it
    // survives activity recreation with the rest of this state; the
    // finally always clears zipScanning for its own generation, so a
    // cancelled scan cannot leave the spinner (and canStart's gate)
    // stuck on.
    fun startZipScan(ctx: Context, uri: Uri) {
        val scanGeneration = inputGeneration
        zipScanning = true
        viewModelScope.launch {
            try {
                val entries = withContext(Dispatchers.IO) { scanSettledZip(ctx, uri) }
                if (inputGeneration == scanGeneration) {
                    zipEntries = entries
                }
            } catch (t: CancellationException) {
                throw t
            } catch (t: Throwable) {
                Log.e(TAG, "zip scan failed", t)
            } finally {
                if (inputGeneration == scanGeneration) {
                    zipScanning = false
                }
            }
        }
    }

    // The pick-time multi-pick settle scan: the direct-file twin of
    // startZipScan. Name and size are gathered here, on IO, alongside
    // the sniff of each supported file -- the picker callback must
    // not block the main thread on a provider query per picked file.
    // The pick is split by those names, entries and skipped land
    // together, and a failed sniff leaves the entry Unknown for
    // batch prep's retry.
    fun startMultiPickScan(ctx: Context, uris: List<Uri>) {
        val scanGeneration = inputGeneration
        multiPickScanning = true
        viewModelScope.launch {
            try {
                val (entries, skipped) = withContext(Dispatchers.IO) {
                    val picked = uris.map { uri ->
                        val doc = runCatchingCancellable {
                            DocumentFile.fromSingleUri(ctx, uri)
                        }.getOrNull()
                        Triple(
                            uri,
                            doc?.name ?: uri.lastPathSegment ?: "",
                            doc?.length()?.takeIf { it > 0 } ?: 0L,
                        )
                    }
                    val split = multiPickSplit(picked.map { it.second })
                    val supported = split.supportedIndices.map { index ->
                        val (uri, name, size) = picked[index]
                        val verdict = when (val sniff = sniffDirectNds(ctx, uri)) {
                            is NdsSniffResult.Nds -> NdsVerdict.Nds(sniff.info)
                            NdsSniffResult.NotNds -> NdsVerdict.NotNds
                            is NdsSniffResult.Failed -> NdsVerdict.Unknown
                        }
                        MultiPickEntryInfo(uri, name, size, verdict)
                    }
                    val skippedList = picked.indices
                        .filter { it !in split.supportedIndices.toSet() }
                        .map { index ->
                            MultiPickSkippedInfo(
                                picked[index].second,
                                isZip = index in split.skippedZipIndices.toSet(),
                            )
                        }
                    supported to skippedList
                }
                if (inputGeneration == scanGeneration) {
                    multiPickEntries = entries
                    multiPickSkipped = skipped
                }
            } catch (t: CancellationException) {
                throw t
            } catch (t: Throwable) {
                Log.e(TAG, "multi-pick settle scan failed", t)
            } finally {
                if (inputGeneration == scanGeneration) {
                    multiPickScanning = false
                }
            }
        }
    }

    // Fetch the 3DS previews the multi-pick tiles show, through the
    // same Cia3ds.preview the single-file effect uses, at most
    // three at a time. Each settled 3DS entry is fetched once per
    // selection (see multiPickPreviews); a null result is cached
    // too, so a file with no preview is not re-read on every
    // recomposition. A fetch landing after its entry was removed
    // or the input changed is dropped, never cached.
    fun loadMultiPickPreviews(ctx: Context) {
        if (inputMode != InputMode.MultiPick) return
        val loadGeneration = inputGeneration
        val appCtx = ctx.applicationContext
        val pending = multiPickEntries.filter { entry ->
            entry.verdict == NdsVerdict.NotNds &&
                entry.uri !in multiPickPreviews &&
                multiPickPreviewLoading[entry.uri] != true
        }
        pending.forEach { entry ->
            multiPickPreviewLoading[entry.uri] = true
            viewModelScope.launch {
                try {
                    val preview = multiPickPreviewSemaphore.withPermit {
                        runCatchingCancellable { Cia3ds.get(appCtx).preview(entry.uri) }
                            .getOrNull()
                    }
                    if (inputGeneration == loadGeneration &&
                        entry.uri !in multiPickPreviews &&
                        multiPickEntries.any { it.uri == entry.uri }
                    ) {
                        multiPickPreviews[entry.uri] = preview
                    }
                } catch (t: CancellationException) {
                    throw t
                } catch (t: Throwable) {
                    Log.e(TAG, "multi-pick preview failed", t)
                } finally {
                    if (inputGeneration == loadGeneration) {
                        multiPickPreviewLoading.remove(entry.uri)
                    }
                }
            }
        }
    }

    // Remove one file from the multi-pick selection (its tile's X).
    // Removing down to a single entry with nothing skipped turns
    // the selection into the normal single-file input, through
    // the same install acceptSingle performs; removing the last
    // file returns to "Choose a file".
    fun removeMultiPickEntry(entry: MultiPickEntryInfo) {
        if (inputMode != InputMode.MultiPick) return
        val index = multiPickEntries.indexOf(entry)
        if (index < 0) return
        multiPickEntries = multiPickEntries.filterIndexed { i, _ -> i != index }
        if (multiPickEntries.none { it.uri == entry.uri }) {
            multiPickPreviews.remove(entry.uri)
            multiPickPreviewLoading.remove(entry.uri)
        }
        afterMultiPickRemoval()
    }

    fun removeMultiPickSkipped(skipped: MultiPickSkippedInfo) {
        if (inputMode != InputMode.MultiPick) return
        val index = multiPickSkipped.indexOf(skipped)
        if (index < 0) return
        multiPickSkipped = multiPickSkipped.filterIndexed { i, _ -> i != index }
        afterMultiPickRemoval()
    }

    private fun afterMultiPickRemoval() {
        when {
            multiPickEntries.isEmpty() && multiPickSkipped.isEmpty() -> {
                resetForNewInput()
                inputMode = InputMode.None
            }
            multiPickEntries.size == 1 && multiPickSkipped.isEmpty() -> {
                val entry = multiPickEntries.single()
                resetForNewInput()
                inputMode = InputMode.SingleFile
                singleFileUri = entry.uri
                singleFileName = entry.name
                previewLoading = true
            }
            else -> {}
        }
    }

    // Retry for a single-entry zip whose settle sniff failed (see
    // retrySniff in the composable): re-settle its one entry the
    // same way batch prep retries an unsettled entry, and land a
    // settled verdict the same way storeNdsSniff does for a sniff
    // result. A still-failed re-settle keeps the entry (and the
    // verdict) Unknown, with the generic unsettled message.
    fun retrySingleZipSniff(ctx: Context) {
        val entry = zipEntries.singleOrNull() ?: return
        val zipUri = pickedZipUri ?: return
        val retryGeneration = inputGeneration
        zipScanning = true
        viewModelScope.launch {
            try {
                val verdict = withContext(Dispatchers.IO) {
                    settleZipEntryVerdict(ctx, zipUri, entry)
                }
                if (inputGeneration != retryGeneration) return@launch
                zipEntries = listOf(
                    ZipEntryInfo(
                        entry.name,
                        entry.size,
                        entry.index,
                        prefix = if (verdict == NdsVerdict.Unknown) entry.prefix else null,
                        verdict = verdict,
                    )
                )
                if (verdict != NdsVerdict.Unknown) {
                    ndsVerdict = verdict
                }
            } catch (t: CancellationException) {
                throw t
            } catch (t: Throwable) {
                Log.e(TAG, "zip entry re-settle failed", t)
            } finally {
                if (inputGeneration == retryGeneration) {
                    zipScanning = false
                }
            }
        }
    }

    fun startBatch(
        ctx: Context,
        service: DecryptionService?,
        template: String,
        treeUri: Uri,
    ) {
        // One batch entry point for both batch inputs: a zip (its
        // entries) and a multi-pick (its direct files). Each prep
        // settles unsettled verdicts and names its outputs the same
        // way; only the item source differs.
        val zipName = pickedZipName ?: "archive.zip"
        val zipSnapshot = if (inputMode == InputMode.Zip) {
            val zipUri = pickedZipUri ?: return
            zipUri to zipEntries.toList()
        } else {
            null
        }
        val multiSnapshot = if (inputMode == InputMode.MultiPick) {
            multiPickEntries.toList()
        } else {
            null
        }
        if (zipSnapshot == null && multiSnapshot == null) return
        val capturedFormat = format
        val capturedNdsFormat = ndsFormat
        val capturedGrouped = zipGrouped
        // Check the service before preparation: prep deletes/creates
        // output files, so it must not run when there is no service
        // to hand the work to. The start button is disabled until
        // bound (canStart); this also covers the low-space Continue
        // path, which can land here after a disconnect.
        val boundService = service ?: run {
            val err = "ERR: decrypt service unavailable"
            Log.e(TAG, err)
            status = ctx.getString(
                R.string.error_generic,
                ctx.getString(R.string.error_service_unavailable),
            )
            return
        }
        if (preparingBatch) return
        val prepareGeneration = inputGeneration
        preparingBatch = true
        status = ""
        runningJob = viewModelScope.launch {
            try {
                val items = withContext(Dispatchers.IO) {
                    val outDir = DocumentFile.fromTreeUri(ctx, treeUri) ?: return@withContext null
                    if (zipSnapshot != null) {
                        buildBatchItemsForZip(
                            ctx = ctx,
                            zipUri = zipSnapshot.first,
                            zipName = zipName,
                            entries = zipSnapshot.second,
                            outDir = outDir,
                            format = capturedFormat,
                            ndsFormat = capturedNdsFormat,
                            zipGrouped = capturedGrouped,
                            template = template,
                        )
                    } else {
                        buildBatchItemsForDirect(
                            ctx = ctx,
                            entries = multiSnapshot ?: emptyList(),
                            outDir = outDir,
                            format = capturedFormat,
                            ndsFormat = capturedNdsFormat,
                            template = template,
                        )
                    }
                } ?: emptyList()
                // Prep created the (empty) outputs; if it returns into
                // an already-cancelled job, or the input has since
                // changed, nothing will dispatch these items, so take
                // the files back instead of leaving them in the folder.
                try {
                    currentCoroutineContext().ensureActive()
                    if (inputGeneration != prepareGeneration) {
                        withContext(NonCancellable + Dispatchers.IO) { deleteBatchOutputs(ctx, items) }
                        return@launch
                    }
                } catch (t: CancellationException) {
                    withContext(NonCancellable + Dispatchers.IO) { deleteBatchOutputs(ctx, items) }
                    throw t
                }
                if (items.isEmpty()) {
                    val err = "ERR: no files could be prepared for batch output"
                    Log.e(TAG, err)
                    // The batch log panel shows the service log, which
                    // has not started yet; the status line is the
                    // visible channel for a preparation failure.
                    status = ctx.getString(
                        R.string.error_generic,
                        ctx.getString(R.string.error_batch_no_files_prepared),
                    )
                    return@launch
                }
                if (!DecryptionService.launch(ctx)) {
                    withContext(NonCancellable + Dispatchers.IO) { deleteBatchOutputs(ctx, items) }
                    status = ctx.getString(
                        R.string.error_generic,
                        ctx.getString(R.string.error_service_start_failed),
                    )
                    return@launch
                }
                requestedFormat = capturedFormat
                boundService.startBatch(items, capturedFormat, capturedNdsFormat)
            } catch (t: CancellationException) {
                if (inputGeneration == prepareGeneration) {
                    status = ctx.getString(R.string.single_cancelled)
                }
                throw t
            } catch (t: Throwable) {
                if (inputGeneration == prepareGeneration) {
                    val err = "ERR: batch preparation failed: ${t.message}"
                    Log.e(TAG, err, t)
                    status = ctx.getString(
                        R.string.error_generic,
                        ctx.getString(R.string.error_batch_prepare_failed),
                    )
                }
            } finally {
                if (inputGeneration == prepareGeneration) {
                    preparingBatch = false
                    runningJob = null
                }
            }
        }
    }
}

@Composable
fun DecryptScreen(state: DecryptUiState) {
    val ctx = LocalContext.current
    val service = rememberBoundService(ctx)
    val outputTemplateState = LocalOutputTemplate.current
    val incomingUriState = LocalIncomingUri.current

    var inputMode by state::inputMode
    var singleFileUri by state::singleFileUri
    var singleFileName by state::singleFileName
    var pickedZipUri by state::pickedZipUri
    var pickedZipName by state::pickedZipName
    var zipEntries by state::zipEntries
    var zipScanning by state::zipScanning
    var multiPickEntries by state::multiPickEntries
    var multiPickSkipped by state::multiPickSkipped
    var multiPickScanning by state::multiPickScanning
    val zipEntryCount = zipEntries.size
    var output by state::output

    var format by state::format
    var ndsFormat by state::ndsFormat
    var requestedFormat by state::requestedFormat
    var zipGrouped by state::zipGrouped

    var isRunning by state::isRunning
    var runningJob by state::runningJob
    var percent by state::percent
    var status by state::status
    var lastResult by state::lastResult
    var metadata by state::metadata
    var gamePreview by state::gamePreview
    var previewLoading by state::previewLoading
    var sniffRetry by state::sniffRetry
    var preparingBatch by state::preparingBatch
    val logLines = state.logLines

    val batchState = service?.state?.collectAsState()

    // While a job runs (single, batch or batch prep) the input cannot
    // change: the pickers are disabled on this predicate, and an
    // incoming VIEW intent waits pending on it (see the effect at
    // the bottom of this composable).
    val inputSwitchDisabled = isRunning ||
        batchState?.value is BatchState.Running || preparingBatch

    var pendingLowSpace by state::pendingLowSpace

    val isBatch = when (inputMode) {
        InputMode.Zip -> zipEntryCount > 1
        InputMode.MultiPick -> true
        else -> false
    }

    fun resetForNewInput() = state.resetForNewInput()

    // Mirror a single-file service job into the single fields
    // above. Keyed on the service state (a StateFlow, so a fresh
    // bind replays its current value and re-attaches here). A
    // Running job is always adopted: inputSwitchDisabled blocks
    // any new input while it runs, so it cannot be stale. A held
    // Done/Cancelled is mirrored only for a job this state
    // launched or adopted (state.singleJob), or adopted outright
    // when no input is loaded (relaunch after the job ended);
    // after resetForNewInput clears singleJob and loads a new
    // input, a held Done must not resurrect onto it.
    LaunchedEffect(batchState?.value) {
        val bs = batchState?.value ?: return@LaunchedEffect
        if (isBatch) return@LaunchedEffect
        when (bs) {
            is BatchState.Running -> {
                if (bs.total != 1) return@LaunchedEffect
                state.singleJob = true
                isRunning = true
                // Adopt the launched format too: a job adopted
                // after relaunch never went through a launch
                // here, so without this the fallback warning
                // below would read the Cia default until Done.
                requestedFormat = bs.requestedFormat
                percent = bs.currentPercent
                if (bs.statusMessage.isNotEmpty()) status = bs.statusMessage
                metadata = bs.currentMetadata
                state.replaceLogBody(bs.currentLog)
            }
            is BatchState.Done -> {
                if (!state.singleJob && inputMode != InputMode.None) return@LaunchedEffect
                val r = bs.results.singleOrNull() ?: return@LaunchedEffect
                requestedFormat = bs.requestedFormat
                isRunning = false
                lastResult = r.result
                metadata = r.metadata
                state.replaceLogBody(r.log)
                status = when (val result = r.result) {
                    is DecryptResult.Success -> {
                        // The input was already decrypted and this
                        // run only converted it (the service logged
                        // the same line per item): mirror it as the
                        // status, with the format actually written --
                        // from the result metadata for a 3DS title,
                        // the requested NDS format otherwise.
                        val converted = when {
                            !r.metadata.alreadyDecrypted -> null
                            r.metadata.ndsFamily != null -> bs.requestedNdsFormat.extension
                            r.metadata.actualFormat == ActualFormat.Cia -> "cia"
                            else -> bs.requestedFormat.extension
                        }
                        if (converted != null) {
                            ctx.getString(R.string.already_decrypted_converted, converted)
                        } else {
                            ctx.getString(
                                if (bs.requestedNdsFormat.trimmed && !r.metadata.trimFallback &&
                                    r.metadata.ndsFamily != null
                                ) {
                                    R.string.single_done_trimmed
                                } else {
                                    R.string.single_done
                                }
                            )
                        }
                    }
                    is DecryptResult.AlreadyDecrypted ->
                        ctx.getString(R.string.error_already_decrypted)
                    is DecryptResult.Cancelled ->
                        ctx.getString(R.string.single_cancelled)
                    is DecryptResult.Failure ->
                        ctx.getString(R.string.error_generic, result.message)
                }
            }
            BatchState.Cancelled -> {
                if (!state.singleJob) return@LaunchedEffect
                isRunning = false
                lastResult = DecryptResult.Cancelled
                status = ctx.getString(R.string.single_cancelled)
                val cancelledLine = ctx.getString(R.string.log_cancelled_by_user)
                if (logLines.lastOrNull() != cancelledLine) {
                    logLines += cancelledLine
                    state.mirroredLog = state.mirroredLog + cancelledLine
                }
            }
            BatchState.Idle -> {}
        }
    }

    var singleFileError by state::singleFileError

    // The one way a picked or incoming file becomes the current
    // input: take read permission, reset, then install. The picker
    // callbacks and the incoming-intent effect both go through
    // these, so acceptance cannot drift between entry points; only
    // the rejection wording differs, at the call sites.
    fun acceptSingle(uri: Uri, name: String?) {
        runCatching {
            ctx.contentResolver.takePersistableUriPermission(
                uri, Intent.FLAG_GRANT_READ_URI_PERMISSION,
            )
        }
        resetForNewInput()
        singleFileError = null
        inputMode = InputMode.SingleFile
        singleFileUri = uri
        singleFileName = name
        // Until the sniff effect below runs, the verdict is
        // Unknown; mark it detecting now so the unsettled state
        // never flashes as a failure for a just-picked file.
        previewLoading = true
    }

    fun acceptZip(uri: Uri, name: String?) {
        runCatching {
            ctx.contentResolver.takePersistableUriPermission(
                uri, Intent.FLAG_GRANT_READ_URI_PERMISSION,
            )
        }
        resetForNewInput()
        singleFileError = null
        inputMode = InputMode.Zip
        pickedZipUri = uri
        pickedZipName = name
        state.startZipScan(ctx, uri)
    }

    // Re-settle a single input whose sniff failed: a single file
    // re-runs its sniff effect (keyed on sniffRetry below); a
    // single-entry zip re-sniffs its entry, the same retry batch
    // prep does per entry, and restamps the entry's verdict.
    fun retrySniff() {
        when (inputMode) {
            InputMode.SingleFile -> sniffRetry++
            InputMode.Zip -> state.retrySingleZipSniff(ctx)
            InputMode.MultiPick, InputMode.None -> {}
        }
    }

    // Two or more picked files: a batch of direct files, worked
    // like a batch zip (see startBatch). The name+size gather, the
    // supported/skipped split and the settle sniff all run in the
    // IO scan (startMultiPickScan): supported names become entries,
    // a .zip inside the pick is never expanded -- it is listed as
    // skipped, as is any unsupported name. A failed sniff leaves
    // the entry Unknown for batch prep's retry.
    fun acceptMultiPick(uris: List<Uri>) {
        uris.forEach { uri ->
            runCatching {
                ctx.contentResolver.takePersistableUriPermission(
                    uri, Intent.FLAG_GRANT_READ_URI_PERMISSION,
                )
            }
        }
        resetForNewInput()
        singleFileError = null
        inputMode = InputMode.MultiPick
        state.startMultiPickScan(ctx, uris)
    }

    // OpenMultipleDocuments: one file lands in exactly the old
    // single-file flow, two or more become a multi-pick batch.
    val pickFile = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        when {
            uris.isEmpty() -> {}
            uris.size == 1 -> {
                val uri = uris.single()
                val name = DocumentFile.fromSingleUri(ctx, uri)?.name
                when (classifyPickedName(name)) {
                    PickFileKind.Zip -> acceptZip(uri, name)
                    PickFileKind.Supported -> acceptSingle(uri, name)
                    PickFileKind.Unsupported -> {
                        singleFileError = ctx.getString(R.string.single_pick_rejected_other)
                    }
                }
            }
            else -> acceptMultiPick(uris)
        }
    }

    // The job notification is the only progress display while the
    // app is in the background, so ask for notification permission
    // (Android 13+) at the moment a job is about to start. The
    // result only affects whether the notification is shown; the
    // job itself runs either way.
    val notifPermLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { }
    fun requestNotificationsIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(
                ctx, Manifest.permission.POST_NOTIFICATIONS,
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    fun startSingleAfterOutputPicked(outUri: Uri, inputBytes: Long) {
        requestNotificationsIfNeeded()
        state.startSingleAfterOutputPicked(ctx, service, outUri, inputBytes)
    }

    val pickOutputFile = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/octet-stream")
    ) { uri ->
        if (uri != null) {
            runCatching {
                ctx.contentResolver.takePersistableUriPermission(
                    uri, Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
                )
            }
            output = uri
            val inputBytes = singleInputSizeBytes(
                ctx,
                inputMode,
                singleFileUri,
                zipEntries.firstOrNull()?.size ?: 0L,
            )
            val spaceName = singleFileName ?: zipEntries.firstOrNull()?.name ?: "input"
            // The one display verdict (see effectiveNdsVerdict). The
            // service re-checks space on its authoritative sniff.
            val (spaceIsNds, spaceIsTwlCia) = spaceFlagsForVerdict(
                state.effectiveNdsVerdict(),
                spaceName.isCiaName(),
            )
            val (spaceCacheBytes, spaceDestBytes) = spaceChargeBytes(inputBytes,
                isNds = spaceIsNds,
                isTwlCia = spaceIsTwlCia,
                fromZip = inputMode == InputMode.Zip,
                threeDsRomName = spaceName.isThreeDsRomName(),
                useNcsdRebuild = format.useNcsdRebuild,
            )
            val check = resolveSpaceVolumes(ctx, uri).checkFreeSpace(spaceCacheBytes, spaceDestBytes)
            if (check is SpaceCheckResult.Low) {
                Log.e(TAG, lowSpaceLogLine(inputBytes, check.needed, check.available))
                pendingLowSpace =
                    PendingSpaceWarning.Single(uri, inputBytes, check.available, check.needed)
            } else {
                startSingleAfterOutputPicked(uri, inputBytes)
            }
        }
    }

    fun startBatchAfterTreePicked(uri: Uri) {
        requestNotificationsIfNeeded()
        state.startBatch(ctx, service, outputTemplateState.value, uri)
    }

    val pickOutputTree = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (uri != null) {
            runCatching {
                ctx.contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or
                        Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
                )
            }
            // One candidate list for both batch inputs: a zip's
            // entries and a multi-pick's direct files contribute
            // (name, size, settled verdict) the same way; only the
            // zip charges carry the extracted-temp peak (fromZip).
            val spaceCandidates: List<Triple<String, Long, NdsVerdict>> = when (inputMode) {
                InputMode.Zip -> zipEntries.map { Triple(it.name, it.size, it.verdict) }
                InputMode.MultiPick -> multiPickEntries.map { Triple(it.name, it.size, it.verdict) }
                else -> emptyList()
            }
            val totalBytes = spaceCandidates.sumOf { it.second }
            // Items run one at a time, so the upfront need is the
            // largest per-item peak on each volume (zip temp + base
            // peak in cache, one output at the destination, on the
            // same scanned verdicts the service re-sniffs per item;
            // an unsettled .cia is charged as DSiWare, its worst
            // case), not a multiplier of the summed sizes.
            var peakCacheBytes = 0L
            var peakDestBytes = 0L
            for ((candName, candSize, candVerdict) in spaceCandidates) {
                val (entryIsNds, entryIsTwlCia) = spaceFlagsForVerdict(
                    candVerdict,
                    candName.isCiaName(),
                )
                val (entryCacheBytes, entryDestBytes) = spaceChargeBytes(candSize,
                    isNds = entryIsNds,
                    isTwlCia = entryIsTwlCia,
                    fromZip = inputMode == InputMode.Zip,
                    threeDsRomName = candName.isThreeDsRomName(),
                    useNcsdRebuild = format.useNcsdRebuild,
                )
                peakCacheBytes = maxOf(peakCacheBytes, entryCacheBytes)
                peakDestBytes = maxOf(peakDestBytes, entryDestBytes)
            }
            val check = resolveSpaceVolumes(ctx, uri).checkFreeSpace(peakCacheBytes, peakDestBytes)
            if (check is SpaceCheckResult.Low) {
                Log.e(TAG, lowSpaceLogLine(totalBytes, check.needed, check.available))
                pendingLowSpace = PendingSpaceWarning.Batch(uri, check.available, check.needed)
            } else {
                startBatchAfterTreePicked(uri)
            }
        }
    }

    // Narrow windows (phone portrait) stack the controls above the
    // status and log so they keep their full width; wide windows
    // keep the side-by-side layout. 600dp is the compact-width
    // breakpoint: below it the two columns would squeeze each
    // other, above it they have room.
    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val singleColumn = maxWidth < 600.dp
        val launchPicker: () -> Unit = { pickFile.launch(arrayOf("application/octet-stream", "application/x-nintendo-ds-rom", "application/zip", "*/*")) }
        val entryVerdicts = when (inputMode) {
            InputMode.Zip -> zipEntries.map { it.verdict }
            InputMode.MultiPick -> multiPickEntries.map { it.verdict }
            else -> emptyList()
        }
        val batchHasNds = entryVerdicts.any { it is NdsVerdict.Nds }
        val batchHas3ds = entryVerdicts.any { it == NdsVerdict.NotNds }
        val batchHasUnknown = entryVerdicts.any { it == NdsVerdict.Unknown }
        // An empty entry list is not "nothing settled": a multi-pick
        // where every file was skipped by name has no entry whose
        // verdict could settle, and the no-convertible message
        // already covers it.
        val batchNoSettled =
            isBatch && entryVerdicts.isNotEmpty() && !batchHasNds && !batchHas3ds
        // A non-batch input whose verdict is still Unknown: its
        // sniff is still running (detecting) or failed. Neither
        // format row may be shown for it --
        // Unknown must not collapse into the 3DS row -- and start
        // stays disabled until a retry settles it.
        val singleUnsettled = !isBatch && when (inputMode) {
            InputMode.SingleFile -> singleFileUri != null
            InputMode.Zip -> zipEntryCount == 1
            InputMode.MultiPick -> false
            InputMode.None -> false
        } && state.effectiveNdsVerdict() == NdsVerdict.Unknown
        val singleDetecting = singleUnsettled && (previewLoading || zipScanning)
        val showNdsRow = if (isBatch) batchHasNds else state.isNds()
        val showThreeDsRow = if (isBatch) batchHas3ds else !showNdsRow && !singleUnsettled
        val bothRows = showThreeDsRow && showNdsRow
        val useNdsForAction = !isBatch && showNdsRow
        // Every job needs the bound service; single jobs
        // run through it too. previewLoading gates the
        // single-file sniff: until it settles, the verdict
        // (and with it the rows, the suggested name and the
        // pick-time charge) is not yet made. A settled-but-
        // failed sniff (singleUnsettled) blocks the same way
        // until its retry settles. A batch whose
        // entries all failed to settle cannot start either.
        // Single-entry zips have no separate preview flight:
        // their entries settled in the pick-time scan, which
        // zipScanning above already gates.
        val canStart = !isRunning &&
            !previewLoading &&
            !singleUnsettled &&
            !preparingBatch &&
            service != null &&
            (batchState?.value !is BatchState.Running) &&
            !zipScanning &&
            !multiPickScanning &&
            !batchNoSettled &&
            when (inputMode) {
                InputMode.SingleFile -> singleFileUri != null
                InputMode.Zip -> pickedZipUri != null && zipEntryCount > 0
                InputMode.MultiPick -> multiPickEntries.isNotEmpty()
                else -> false
            }
        val startAction: () -> Unit = {
                if (isBatch) {
                    pickOutputTree.launch(null)
                } else {
                    val baseName = when (inputMode) {
                        InputMode.SingleFile -> singleFileName?.substringBeforeLast('.')
                        InputMode.Zip -> zipEntries.firstOrNull()?.name?.substringAfterLast('/')?.substringBeforeLast('.')
                        else -> null
                    } ?: "decrypted"
                    val suggestedName = if (state.isNds()) {
                        applyTemplate(outputTemplateState.value, baseName, ndsFormat)
                    } else {
                        applyTemplate(outputTemplateState.value, baseName, format)
                    }
                    pickOutputFile.launch(suggestedName)
                }
        }
        val actionLabel = when {
            isBatch && batchHas3ds && batchHasNds && ndsFormat.trimmed -> stringResource(R.string.batch_process_all)
            isBatch && !batchHas3ds && batchHasNds && ndsFormat.trimmed -> stringResource(R.string.batch_trim_all)
            isBatch -> stringResource(R.string.batch_decrypt_all)
            useNdsForAction && ndsFormat.trimmed -> stringResource(R.string.single_trim_save_as)
            else -> stringResource(R.string.single_save_as)
        }

        val controlsContent: @Composable () -> Unit = {
            val clearInput = { resetForNewInput(); inputMode = InputMode.None }
            if (inputMode == InputMode.None) {
                Button(
                    enabled = !inputSwitchDisabled,
                    onClick = launchPicker,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(stringResource(R.string.single_pick))
                }
                Text(
                    stringResource(R.string.single_pick_help),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            singleFileError?.let { msg ->
                Text(
                    msg,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            if (inputMode == InputMode.Zip) {
                if (zipScanning) {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
                if (!zipScanning && zipEntries.isEmpty()) {
                    Text(
                        stringResource(R.string.batch_zip_no_files),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
            if (inputMode == InputMode.MultiPick) {
                if (multiPickScanning) {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
                if (!multiPickScanning && multiPickEntries.isEmpty()) {
                    Text(
                        stringResource(R.string.multi_pick_no_convertible),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }

            // A single-entry zip whose scan-time settle sniffed the
            // entry already carries its info on the entry verdict;
            // a prefix-settled entry carries none, and no banner is
            // fetched for it -- copying the whole entry just for the
            // card would duplicate the extraction the service does
            // (and the one full sniff it runs) for the job itself.
            val info = (state.ndsVerdict as? NdsVerdict.Nds)?.info
                ?: (zipEntries.singleOrNull()?.verdict as? NdsVerdict.Nds)?.info
            // The loaded input's tile takes the pick button's place;
            // its X unloads the input and brings the button back.
            val clear = ClearAction(onClick = clearInput, enabled = !inputSwitchDisabled)
            if (inputMode == InputMode.SingleFile) {
                if (info != null) {
                    NdsPreviewCard(info, clear)
                } else {
                    GamePreviewCard(gamePreview, previewLoading, singleFileName ?: "?", clear)
                }
            } else if (inputMode == InputMode.Zip && !isBatch && info != null) {
                // A single-entry zip sniffed as an NDS title gets
                // the card (banner icon included) instead.
                NdsPreviewCard(info, clear)
            } else if (inputMode == InputMode.Zip) {
                PreviewCard(
                    title = pickedZipName ?: "?",
                    subtitle = if (zipScanning) {
                        stringResource(R.string.zip_scanning)
                    } else {
                        pluralStringResource(R.plurals.zip_entries_inside, zipEntryCount, zipEntryCount)
                    },
                    icon = null,
                    reserveIconSlot = false,
                    clear = clear,
                )
                MetadataLine(metadata)
            } else if (inputMode == InputMode.MultiPick) {
                // Every picked file gets its own tile, grouped by
                // family like the single-file screen: the 3DS
                // games first, then the one 3DS output row, then
                // the NDS/DSi games, then the one NDS output row.
                // Files whose sniff has not settled (still
                // scanning, or the sniff failed) belong to
                // neither family yet and sit after the NDS row;
                // skipped files (a .zip, or an unsupported name)
                // close the list. Each group's row appears only
                // with its group, and each tile's X removes just
                // that file. Removal is held while the settle
                // scan runs: it publishes the whole entry list
                // at once and would resurrect a removed file.
                val tileClearEnabled = !inputSwitchDisabled && !multiPickScanning
                val threeDsEntries = multiPickEntries.filter {
                    it.verdict == NdsVerdict.NotNds
                }
                val ndsEntries = multiPickEntries.filter {
                    it.verdict is NdsVerdict.Nds
                }
                val unknownEntries = multiPickEntries.filter {
                    it.verdict == NdsVerdict.Unknown
                }
                threeDsEntries.forEach { entry ->
                    GamePreviewCard(
                        preview = state.multiPickPreviews[entry.uri],
                        loading = state.multiPickPreviewLoading[entry.uri] == true,
                        fileName = entry.name,
                        clear = ClearAction(
                            onClick = { state.removeMultiPickEntry(entry) },
                            enabled = tileClearEnabled,
                        ),
                    )
                }
                if (threeDsEntries.isNotEmpty()) {
                    ThreeDsFormatRow(
                        label = stringResource(R.string.format_label_3ds),
                        format = format,
                        onFormatChange = { format = it },
                        enabled = !inputSwitchDisabled,
                    )
                    if (format != OutputFormat.Cia) {
                        Text(
                            stringResource(R.string.batch_format_fallback_warning),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                ndsEntries.forEach { entry ->
                    val entryClear = ClearAction(
                        onClick = { state.removeMultiPickEntry(entry) },
                        enabled = tileClearEnabled,
                    )
                    val entryInfo = (entry.verdict as? NdsVerdict.Nds)?.info
                    if (entryInfo != null) {
                        NdsPreviewCard(entryInfo, entryClear)
                    } else {
                        PreviewCard(
                            title = entry.name,
                            subtitle = stringResource(R.string.multi_pick_verdict_nds),
                            icon = null,
                            reserveIconSlot = false,
                            clear = entryClear,
                        )
                    }
                }
                if (ndsEntries.isNotEmpty()) {
                    NdsFormatRow(
                        label = stringResource(R.string.format_label_nds),
                        ndsFormat = ndsFormat,
                        onFormatChange = { ndsFormat = it },
                        enabled = !inputSwitchDisabled,
                    )
                }
                unknownEntries.forEach { entry ->
                    PreviewCard(
                        title = entry.name,
                        subtitle = stringResource(R.string.multi_pick_verdict_unsettled),
                        icon = null,
                        loading = multiPickScanning,
                        clear = ClearAction(
                            onClick = { state.removeMultiPickEntry(entry) },
                            enabled = tileClearEnabled,
                        ),
                    )
                }
                multiPickSkipped.forEach { skipped ->
                    PreviewCard(
                        title = skipped.name,
                        subtitle = stringResource(
                            if (skipped.isZip) {
                                R.string.multi_pick_skipped_zip_reason
                            } else {
                                R.string.multi_pick_skipped_unsupported_reason
                            }
                        ),
                        icon = null,
                        reserveIconSlot = false,
                        clear = ClearAction(
                            onClick = { state.removeMultiPickSkipped(skipped) },
                            enabled = tileClearEnabled,
                        ),
                    )
                }
                MetadataLine(metadata)
            } else {
                MetadataLine(metadata)
            }

            if (inputMode != InputMode.None) {
                // One verdict drives the rows. A single input follows
                // isNds(): a DSiWare .cia shows the NDS row though its
                // name looks 3DS, a sniffed-not-NDS file the 3DS row.
                // A batch follows its entries' settled verdicts
                // (zip entries scanned, multi-pick files sniffed, at
                // pick time): a settled NDS entry counts
                // toward the NDS row, a settled non-NDS entry toward
                // the 3DS row. An entry whose settling sniff failed
                // stays Unknown and counts toward neither row: when
                // some entries settled it is announced below and
                // settled again (or skipped) at batch prep, before
                // its output is named, never announced as both
                // families; when none settled there is no row to
                // pick from, the failure takes the label's place and
                // start stays disabled. A single input whose sniff
                // failed is the same case (singleUnsettled below).
                if (batchNoSettled) {
                    if (!zipScanning && !multiPickScanning) {
                        Text(
                            stringResource(
                                if (inputMode == InputMode.MultiPick) {
                                    R.string.multi_pick_unsettled_all
                                } else {
                                    R.string.batch_format_unsettled_all
                                }
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                }
                if (singleUnsettled) {
                    if (singleDetecting) {
                        Text(
                            stringResource(R.string.nds_format_detecting),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    } else {
                        Text(
                            stringResource(R.string.nds_format_unsettled),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                        TextButton(
                            onClick = { retrySniff() },
                            enabled = !inputSwitchDisabled,
                        ) { Text(stringResource(R.string.nds_format_retry)) }
                    }
                }
                // A multi-pick renders its two rows between its
                // tile groups above; every other input renders
                // them here, after its tile.
                if (showThreeDsRow && inputMode != InputMode.MultiPick) {
                    ThreeDsFormatRow(
                        label = stringResource(if (bothRows) R.string.format_label_3ds else R.string.format_label),
                        format = format,
                        onFormatChange = { format = it },
                        enabled = !inputSwitchDisabled,
                    )
                }
                if (showNdsRow && inputMode != InputMode.MultiPick) {
                    NdsFormatRow(
                        label = stringResource(if (bothRows) R.string.format_label_nds else R.string.format_label),
                        ndsFormat = ndsFormat,
                        onFormatChange = { ndsFormat = it },
                        enabled = !inputSwitchDisabled,
                    )
                }

                if (isBatch && batchHasUnknown && (batchHasNds || batchHas3ds)) {
                    Text(
                        stringResource(R.string.batch_format_unsettled_some),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                if (isBatch && inputMode != InputMode.MultiPick && batchHas3ds && format != OutputFormat.Cia) {
                    Text(
                        stringResource(R.string.batch_format_fallback_warning),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                if (isBatch && inputMode == InputMode.Zip) {
                    Text(stringResource(R.string.batch_zip_output_label))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(
                            selected = !zipGrouped,
                            onClick = { zipGrouped = false },
                            enabled = !inputSwitchDisabled,
                            label = { Text(stringResource(R.string.batch_zip_flat)) },
                        )
                        FilterChip(
                            selected = zipGrouped,
                            onClick = { zipGrouped = true },
                            enabled = !inputSwitchDisabled,
                            label = { Text(stringResource(R.string.batch_zip_grouped)) },
                        )
                    }
                    Text(
                        text = if (zipGrouped)
                            stringResource(R.string.batch_zip_grouped_help)
                        else stringResource(R.string.batch_zip_flat_help),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                if (!singleUnsettled) {
                    FormatFallbackWarning(requested = requestedFormat, metadata = metadata)
                }

            }

            Box(modifier = Modifier.fillMaxWidth())
        }
        val statusLogContent: @Composable ColumnScope.() -> Unit = {
            // A multi-item service job renders the batch view even
            // when this state has no zip loaded (relaunched while a
            // batch runs or after it ended).
            val bs = batchState?.value
            val batchJobView = isBatch ||
                (bs is BatchState.Running && bs.total > 1) ||
                (bs is BatchState.Done && bs.results.size > 1)
            if (batchJobView) {
                if (batchState?.value !is BatchState.Running && status.isNotEmpty()) {
                    Text(
                        text = status,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                LogPanel(
                    lines = (batchState?.value as? BatchState.Running)?.currentLog ?: logLines,
                    modifier = Modifier.weight(1f),
                )
                BatchStateBlock(state = batchState?.value)
            } else {
                // The single-mode status line, as in the batch
                // branch above: while running the pill carries it,
                // and once finished it is the only place the outcome
                // wording (incl. launch failures no log line covers)
                // reaches the screen.
                if (!isRunning && status.isNotEmpty()) {
                    Text(
                        text = status,
                        style = MaterialTheme.typography.bodySmall,
                        color = when (lastResult) {
                            is DecryptResult.Failure -> MaterialTheme.colorScheme.error
                            is DecryptResult.AlreadyDecrypted -> MaterialTheme.colorScheme.tertiary
                            else -> MaterialTheme.colorScheme.onSurfaceVariant
                        },
                    )
                }
                LogPanel(
                    lines = logLines,
                    modifier = Modifier.weight(1f),
                )
            }
        }
        // The bar along the bottom is the start button and the
        // progress in one: tap it to start, it fills while the job
        // runs and says how the job ended. The icon at its right
        // cancels a running job and shares a finished single output.
        val actionBar: @Composable () -> Unit = {
            val bs = batchState?.value
            val scheme = MaterialTheme.colorScheme
            val pill: ProgressPillState = when {
                bs is BatchState.Running -> ProgressPillState(
                    fill = ((bs.index + bs.currentPercent.coerceIn(0, 100) / 100f) / bs.total.coerceAtLeast(1)),
                    fillColor = scheme.primary,
                    label = stringResource(
                        R.string.batch_running,
                        bs.index + 1, bs.total, bs.currentPercent, bs.currentName,
                    ),
                )
                preparingBatch -> ProgressPillState(0f, scheme.primary, stringResource(R.string.batch_preparing))
                isRunning -> ProgressPillState(
                    fill = percent.coerceIn(0, 100) / 100f,
                    fillColor = scheme.primary,
                    label = if (status.isNotEmpty()) {
                        stringResource(R.string.progress_percent_status, percent, status)
                    } else {
                        stringResource(R.string.progress_percent, percent)
                    },
                )
                isBatch && bs is BatchState.Done -> {
                    val ok = bs.results.count { it.result is DecryptResult.Success }
                    val skipped = bs.results.count { it.result is DecryptResult.AlreadyDecrypted }
                    val failed = bs.results.count { it.result is DecryptResult.Failure }
                    ProgressPillState(
                        fill = 1f,
                        fillColor = if (failed > 0) scheme.error else scheme.primary,
                        label = stringResource(R.string.batch_done_summary, ok, skipped, failed),
                    )
                }
                !isBatch && lastResult is DecryptResult.Success ->
                    ProgressPillState(1f, scheme.primary, stringResource(R.string.progress_done))
                !isBatch && lastResult is DecryptResult.AlreadyDecrypted ->
                    ProgressPillState(1f, scheme.tertiary, stringResource(R.string.already_decrypted))
                !isBatch && lastResult is DecryptResult.Cancelled ->
                    ProgressPillState(1f, scheme.onSurfaceVariant, stringResource(R.string.progress_cancelled))
                !isBatch && lastResult is DecryptResult.Failure ->
                    ProgressPillState(1f, scheme.error, stringResource(R.string.progress_failed))
                inputMode == InputMode.None -> ProgressPillState(
                    fill = 0f,
                    fillColor = scheme.primary,
                    label = stringResource(R.string.progress_pick_file),
                    onClick = launchPicker.takeIf { !inputSwitchDisabled },
                    isButton = true,
                )
                else -> ProgressPillState(
                    fill = 0f,
                    fillColor = scheme.primary,
                    label = when {
                        singleDetecting -> stringResource(R.string.nds_format_detecting)
                        singleUnsettled -> stringResource(R.string.nds_format_unsettled)
                        else -> actionLabel
                    },
                    onClick = startAction.takeIf { canStart },
                    isButton = true,
                )
            }
            val cancellable = bs is BatchState.Running || preparingBatch || isRunning
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                ProgressPill(pill, modifier = Modifier.weight(1f))
                // One icon, one job at a time: pause while nothing is
                // loaded, play to start a loaded job, stop while it
                // runs, share once a single file is decrypted (play
                // again after a job that left nothing to share).
                val shareUri = output.takeIf { !isBatch && lastResult is DecryptResult.Success }
                val shareTitle = stringResource(R.string.single_share_decrypted)
                when {
                    cancellable -> IconButton(onClick = {
                        if (preparingBatch) runningJob?.cancel() else service?.cancel()
                    }) {
                        Icon(Icons.Filled.Stop, contentDescription = stringResource(R.string.single_cancel))
                    }
                    shareUri != null -> IconButton(onClick = {
                        val send = Intent(Intent.ACTION_SEND).apply {
                            type = "application/octet-stream"
                            putExtra(Intent.EXTRA_STREAM, shareUri)
                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        }
                        ctx.startActivity(Intent.createChooser(send, shareTitle))
                    }) {
                        Icon(Icons.Filled.Share, contentDescription = stringResource(R.string.single_share))
                    }
                    inputMode == InputMode.None -> IconButton(onClick = {}, enabled = false) {
                        Icon(Icons.Filled.Pause, contentDescription = stringResource(R.string.action_pause))
                    }
                    else -> IconButton(onClick = startAction, enabled = canStart) {
                        Icon(Icons.Filled.PlayArrow, contentDescription = actionLabel)
                    }
                }
            }
        }
        val controlsCard: @Composable (Modifier) -> Unit = { modifier ->
            Card(
                modifier = modifier,
                elevation = CardDefaults.cardElevation(defaultElevation = 2.dp),
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(8.dp)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    controlsContent()
                }
            }
        }
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(start = 12.dp, end = 12.dp, top = 8.dp, bottom = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
        if (singleColumn) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                // A batch zip stacks both format rows and the zip
                // output row in the controls, taller than a single
                // file's controls; give the card the larger share
                // of the stacked height so its action button fits.
                controlsCard(
                    Modifier
                        .fillMaxWidth()
                        .weight(if (isBatch) 1.35f else 1f),
                )
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    statusLogContent()
                }
            }
        } else {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                controlsCard(
                    Modifier
                        .weight(1f)
                        .fillMaxHeight(),
                )
                Column(
                    modifier = Modifier
                        .weight(1.4f)
                        .fillMaxHeight(),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    statusLogContent()
                }
            }
        }
        actionBar()
        }
    }

    pendingLowSpace?.let { warn ->
        AlertDialog(
            onDismissRequest = { pendingLowSpace = null },
            title = { Text(stringResource(R.string.space_low_title)) },
            text = {
                Text(
                    stringResource(
                        R.string.space_low_message,
                        formatBytes(warn.available),
                        formatBytes(warn.needed),
                    )
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    val w = pendingLowSpace
                    pendingLowSpace = null
                    when (w) {
                        is PendingSpaceWarning.Single ->
                            startSingleAfterOutputPicked(w.output, w.inputBytes)
                        is PendingSpaceWarning.Batch -> startBatchAfterTreePicked(w.tree)
                        null -> {}
                    }
                }) { Text(stringResource(R.string.space_low_continue)) }
            },
            dismissButton = {
                TextButton(onClick = { pendingLowSpace = null }) {
                    Text(stringResource(R.string.space_low_cancel))
                }
            },
        )
    }

    // Keyed on the generation too: re-picking the file already
    // current reinstalls the same Uri after resetForNewInput
    // cleared the verdict, and a Uri-only key would never re-run.
    // sniffRetry is the failed-sniff retry's key: bumping it
    // re-runs this effect for the same input and generation.
    LaunchedEffect(singleFileUri, state.inputGeneration, sniffRetry) {
        val uri = singleFileUri
        if (uri == null || inputMode != InputMode.SingleFile) {
            gamePreview = null
            previewLoading = false
            return@LaunchedEffect
        }
        val effectGeneration = state.inputGeneration
        gamePreview = null
        previewLoading = true
        val sniff = sniffDirectNds(ctx, uri)
        if (state.inputGeneration != effectGeneration) return@LaunchedEffect
        // Cache settled verdicts either way: not-NDS is a result
        // too, and rows, naming, space and dispatch all read the
        // one verdict from state instead of sniffing this file
        // again. A failed sniff caches no verdict (see
        // storeNdsSniff); the 3DS preview below is attempted just
        // the same.
        state.storeNdsSniff(effectGeneration, sniff)
        if (sniff !is NdsSniffResult.Nds) {
            gamePreview = runCatchingCancellable { Cia3ds.get(ctx).preview(uri) }.getOrNull()
            if (state.inputGeneration != effectGeneration) return@LaunchedEffect
        }
        previewLoading = false
    }

    // The multi-pick tiles' 3DS previews, fetched off the main
    // thread a few at a time and cached per file in state (see
    // loadMultiPickPreviews); keyed on the entry list so a
    // settled scan or a removal starts exactly the missing
    // fetches, and recomposition alone starts none.
    LaunchedEffect(multiPickEntries, state.inputGeneration) {
        if (inputMode == InputMode.MultiPick) {
            state.loadMultiPickPreviews(ctx)
        }
    }

    LaunchedEffect(incomingUriState.value, inputSwitchDisabled) {
        val uri = incomingUriState.value ?: return@LaunchedEffect
        // Same gate as the pickers: while a job runs, an incoming
        // file must not reset the UI (that would orphan the job,
        // which resetRuntime cannot cancel). Leave it pending --
        // this effect re-runs when the job ends and consumes it
        // then; clearing it here would drop the open silently.
        if (inputSwitchDisabled) return@LaunchedEffect
        try {
            val name = DocumentFile.fromSingleUri(ctx, uri)?.name
            when (classifyPickedName(name)) {
                PickFileKind.Zip -> acceptZip(uri, name)
                PickFileKind.Supported -> acceptSingle(uri, name)
                PickFileKind.Unsupported -> {
                    singleFileError = ctx.getString(R.string.incoming_unsupported)
                }
            }
        } finally {
            incomingUriState.value = null
        }
    }
}

@Composable
private fun MetadataLine(metadata: DecryptMetadata) {
    val subtitle = metadata.subtitleText(stringResource(R.string.already_decrypted))
    if (subtitle.isEmpty()) return
    Text(
        text = subtitle,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
private fun PreviewCard(
    title: String,
    subtitle: String,
    icon: Bitmap?,
    badge: String? = null,
    loading: Boolean = false,
    reserveIconSlot: Boolean = true,
    filterQuality: FilterQuality = FilterQuality.Low,
    clear: ClearAction? = null,
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant,
        ),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // The 3DS card always reserves the 48dp slot (spinner
            // while reading, empty when there is no icon); the NDS
            // card is text-only without a banner icon.
            if (icon != null || reserveIconSlot) {
                Box(
                    modifier = Modifier
                        .size(48.dp)
                        .clip(RoundedCornerShape(8.dp)),
                    contentAlignment = Alignment.Center,
                ) {
                    if (icon != null) {
                        // Low is the bitmap Image default (the 3DS
                        // card); the NDS card passes None for sharp
                        // 32x32 banner pixels.
                        Image(
                            bitmap = icon.asImageBitmap(),
                            contentDescription = null,
                            contentScale = ContentScale.Fit,
                            filterQuality = filterQuality,
                            modifier = Modifier.fillMaxSize(),
                        )
                    } else if (loading) {
                        CircularProgressIndicator(modifier = Modifier.size(24.dp), strokeWidth = 2.dp)
                    }
                }
                Spacer(Modifier.width(12.dp))
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                if (subtitle.isNotEmpty()) {
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (badge != null) {
                    Text(
                        text = badge,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.tertiary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            if (clear != null) {
                IconButton(onClick = clear.onClick, enabled = clear.enabled) {
                    Icon(
                        imageVector = Icons.Filled.Close,
                        contentDescription = stringResource(R.string.action_clear),
                    )
                }
            }
        }
    }
}

@Composable
private fun GamePreviewCard(
    preview: GamePreview?,
    loading: Boolean,
    fileName: String,
    clear: ClearAction,
) {
    PreviewCard(
        title = preview?.name
            ?: preview?.titleId?.takeIf { it.isNotBlank() }
            ?: fileName,
        subtitle = titleSubtitleParts(preview?.kind, preview?.version, preview?.titleId)
            .joinToString("  ·  "),
        icon = preview?.icon,
        badge = if (preview?.alreadyDecrypted == true) {
            stringResource(R.string.already_decrypted)
        } else {
            null
        },
        loading = loading,
        clear = clear,
    )
}

@Composable
private fun NdsPreviewCard(info: NdsInfo, clear: ClearAction) {
    // FilterQuality.None keeps the 32x32 banner pixels sharp
    // (nearest-neighbour) at 48dp.
    PreviewCard(
        title = info.bannerTitle.takeIf { it.isNotBlank() }
            ?: info.title.takeIf { it.isNotBlank() }
            ?: info.gamecode.takeIf { it.isNotBlank() }
            ?: stringResource(R.string.nds_preview_unknown_title),
        subtitle = buildList {
            info.gamecode.takeIf { it.isNotBlank() }?.let { add(it) }
            info.maker.takeIf { it.isNotBlank() }?.let { add(it) }
        }.joinToString("  ·  "),
        icon = info.icon,
        badge = buildList {
            add(info.family.display)
            if (info.alreadyDecrypted) add(stringResource(R.string.already_decrypted))
        }.joinToString("  ·  "),
        reserveIconSlot = false,
        filterQuality = FilterQuality.None,
        clear = clear,
    )
}

// The X on a loaded input's tile.
private class ClearAction(val onClick: () -> Unit, val enabled: Boolean)

@Composable
private fun FormatFallbackWarning(requested: OutputFormat, metadata: DecryptMetadata) {
    val actual = metadata.actualFormat
    val mismatch = actual != null && requested.useNcsdRebuild && actual == ActualFormat.Cia
    if (mismatch) {
        Text(
            text = stringResource(R.string.single_format_fallback, requested.extension),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.tertiary,
        )
    }
    if (metadata.trimFallback) {
        Text(
            text = stringResource(R.string.single_trim_fallback),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.tertiary,
        )
    }
}

@Composable
private fun BatchStateBlock(state: BatchState?) {
    val ctx = LocalContext.current
    when (state) {
        null, BatchState.Idle -> {}
        BatchState.Cancelled -> {
            Text(stringResource(R.string.single_cancelled))
        }
        is BatchState.Running -> {}
        is BatchState.Done -> {
            val ok = state.results.count { it.result is DecryptResult.Success }
            val skipped = state.results.count { it.result is DecryptResult.AlreadyDecrypted }
            val failed = state.results.count { it.result is DecryptResult.Failure }
            state.results.forEach { r ->
                val color = when (r.result) {
                    is DecryptResult.Success -> MaterialTheme.colorScheme.onSurface
                    is DecryptResult.AlreadyDecrypted -> MaterialTheme.colorScheme.tertiary
                    is DecryptResult.Cancelled -> MaterialTheme.colorScheme.onSurfaceVariant
                    is DecryptResult.Failure -> MaterialTheme.colorScheme.error
                }
                val tag = when (val rr = r.result) {
                    is DecryptResult.Success -> stringResource(R.string.batch_result_ok)
                    is DecryptResult.AlreadyDecrypted -> stringResource(R.string.batch_result_already_decrypted)
                    is DecryptResult.Cancelled -> stringResource(R.string.batch_result_cancelled)
                    is DecryptResult.Failure -> rr.message
                }
                Text(
                    "• ${r.name}: $tag",
                    color = color,
                    style = MaterialTheme.typography.bodySmall,
                )
                val meta = r.metadata
                val subtitle = meta.subtitleText(stringResource(R.string.already_decrypted))
                if (subtitle.isNotEmpty()) {
                    Text(
                        "    $subtitle",
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                val mismatch = state.requestedFormat.useNcsdRebuild &&
                    meta.actualFormat == ActualFormat.Cia &&
                    r.result is DecryptResult.Success
                if (mismatch) {
                    Text(
                        "    " + stringResource(
                            R.string.single_format_fallback,
                            state.requestedFormat.extension,
                        ),
                        color = MaterialTheme.colorScheme.tertiary,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                if (meta.trimFallback && r.result is DecryptResult.Success) {
                    Text(
                        "    " + stringResource(R.string.single_trim_fallback),
                        color = MaterialTheme.colorScheme.tertiary,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
        }
    }
}

@Composable
private fun rememberBoundService(ctx: Context): DecryptionService? {
    var service by remember { mutableStateOf<DecryptionService?>(null) }
    DisposableEffect(ctx) {
        val conn = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
                service = (binder as? DecryptionService.LocalBinder)?.service
            }
            override fun onServiceDisconnected(name: ComponentName?) { service = null }
        }
        ctx.bindService(
            Intent(ctx, DecryptionService::class.java),
            conn, Context.BIND_AUTO_CREATE,
        )
        onDispose { runCatching { ctx.unbindService(conn) } }
    }
    return service
}

private fun titleSubtitleParts(
    kind: TitleKind?,
    version: String?,
    titleId: String?,
): List<String> = buildList {
    kind?.takeIf { it != TitleKind.Unknown }?.let { add(it.display) }
    version?.takeIf { it.isNotBlank() && it != "0" }?.let { add("v$it") }
    titleId?.takeIf { it.isNotBlank() }?.let { add(it) }
}

private fun DecryptMetadata.subtitleText(alreadyDecryptedLabel: String): String =
    buildList {
        if (alreadyDecrypted) add(alreadyDecryptedLabel)
        ndsFamily?.let { add(it.display) }
        addAll(titleSubtitleParts(kind, version, titleId))
    }.joinToString("  ·  ")

// runCatching for async callers: a CancellationException from the block
// propagates instead of being swallowed, so a superseded launch/effect
// stops instead of writing its stale result into state.
private inline fun <T> runCatchingCancellable(block: () -> T): Result<T> =
    try {
        Result.success(block())
    } catch (t: CancellationException) {
        throw t
    } catch (t: Throwable) {
        Result.failure(t)
    }

// The sniff of one direct file (a single pick or a multi-pick
// settle): the file is already on disk behind its uri, so no temp
// copy is needed the way a zip entry's is. Batch prep's retry of an
// unsettled multi-pick entry sniffs the same way in BatchPrep.
private suspend fun sniffDirectNds(ctx: Context, uri: Uri): NdsSniffResult =
    runCatchingCancellable { Cia3ds.get(ctx).ndsInfo(uri) }
        .getOrElse { NdsSniffResult.Failed(it.message ?: "NDS sniff failed") }

sealed interface PendingSpaceWarning {
    val available: Long
    val needed: Long

    // inputBytes is the size the space check already queried for
    // the input: Continue hands it to the launch instead of
    // querying the provider again.
    data class Single(
        val output: Uri,
        val inputBytes: Long,
        override val available: Long,
        override val needed: Long,
    ) : PendingSpaceWarning
    data class Batch(val tree: Uri, override val available: Long, override val needed: Long) : PendingSpaceWarning
}

private fun singleInputSizeBytes(
    ctx: Context,
    inputMode: InputMode,
    singleFileUri: Uri?,
    firstZipEntrySize: Long,
): Long {
    return when (inputMode) {
        InputMode.SingleFile -> {
            val u = singleFileUri ?: return 0L
            DocumentFile.fromSingleUri(ctx, u)?.length()?.takeIf { it > 0 } ?: 0L
        }
        InputMode.Zip -> firstZipEntrySize
        else -> 0L
    }
}

private fun lowSpaceLogLine(inputBytes: Long, neededBytes: Long, availableBytes: Long): String =
    "space preflight failed: inputBytes=$inputBytes neededBytes=$neededBytes availableBytes=$availableBytes"

private const val TAG = "cia3ds-ui"

// An output-format heading with a help button at its right edge: the
// per-format explanations live in a dialog instead of under the chips.
@Composable
private fun FormatHeader(label: String, help: List<String>) {
    var showHelp by remember { mutableStateOf(false) }
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            label,
            style = MaterialTheme.typography.labelLarge,
            modifier = Modifier.weight(1f),
        )
        IconButton(onClick = { showHelp = true }, modifier = Modifier.size(32.dp)) {
            Icon(
                imageVector = Icons.AutoMirrored.Outlined.HelpOutline,
                contentDescription = stringResource(R.string.format_help),
                modifier = Modifier.size(20.dp),
            )
        }
    }
    if (showHelp) {
        AlertDialog(
            onDismissRequest = { showHelp = false },
            confirmButton = {
                TextButton(onClick = { showHelp = false }) { Text(stringResource(android.R.string.ok)) }
            },
            title = { Text(label) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    help.forEach { Text(it, style = MaterialTheme.typography.bodyMedium) }
                }
            },
        )
    }
}

// The one 3DS output selector: its heading (with help) over the
// centred format chips. Shared by the single-file and multi-pick
// layouts so the row reads and behaves identically in both.
@Composable
private fun ThreeDsFormatRow(
    label: String,
    format: OutputFormat,
    onFormatChange: (OutputFormat) -> Unit,
    enabled: Boolean,
) {
    FormatHeader(
        label = label,
        help = listOf(
            stringResource(R.string.format_desc_cia),
            stringResource(R.string.format_desc_cci),
            stringResource(R.string.format_desc_3ds),
        ),
    )
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
    ) {
        OutputFormat.entries.forEach { f ->
            FilterChip(
                selected = format == f,
                onClick = { onFormatChange(f) },
                enabled = enabled,
                label = { Text(".${f.extension}") },
            )
        }
    }
}

// The one NDS output selector, the NDS twin of ThreeDsFormatRow.
@Composable
private fun NdsFormatRow(
    label: String,
    ndsFormat: NdsOutputFormat,
    onFormatChange: (NdsOutputFormat) -> Unit,
    enabled: Boolean,
) {
    FormatHeader(
        label = label,
        help = listOf(
            stringResource(R.string.format_desc_nds_decrypted, "nds"),
            stringResource(R.string.format_desc_nds_decrypted, "dsi"),
            stringResource(R.string.format_desc_nds_trimmed_help),
        ),
    )
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
    ) {
        NdsOutputFormat.entries.filter { !it.trimmed }.forEach { f ->
            FilterChip(
                selected = ndsFormat.extension == f.extension,
                onClick = { onFormatChange(ndsFormat.withExtension(f.extension)) },
                enabled = enabled,
                label = { Text(".${f.extension}") },
            )
        }
        FilterChip(
            selected = ndsFormat.trimmed,
            onClick = { onFormatChange(ndsFormat.withTrimmed(!ndsFormat.trimmed)) },
            enabled = enabled,
            label = { Text(stringResource(R.string.nds_trimmed)) },
        )
    }
}

