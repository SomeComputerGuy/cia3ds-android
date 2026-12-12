package io.github.cia3ds.ui

import android.Manifest
import android.app.Application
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
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.HelpOutline
import androidx.compose.material.icons.filled.Close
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
import androidx.compose.runtime.key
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
import androidx.lifecycle.AndroidViewModel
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
import io.github.cia3ds.service.ArchiveBatchPrep
import io.github.cia3ds.service.BatchItem
import io.github.cia3ds.service.BatchLog
import io.github.cia3ds.service.BatchResult
import io.github.cia3ds.service.BatchStart
import io.github.cia3ds.service.BatchSource
import io.github.cia3ds.service.BatchState
import io.github.cia3ds.service.DecryptionService
import io.github.cia3ds.service.MultiPickEntryInfo
import io.github.cia3ds.service.SkippedArchiveEntry
import io.github.cia3ds.service.skippedArchiveEntryText
import io.github.cia3ds.service.buildBatchItemsForDirect
import io.github.cia3ds.service.buildBatchItemsForArchive
import io.github.cia3ds.service.deleteBatchOutputs
import io.github.cia3ds.util.LogStream
import io.github.cia3ds.util.PickFileKind
import io.github.cia3ds.util.SessionInfo
import io.github.cia3ds.util.SpaceCheckResult
import io.github.cia3ds.util.ArchiveEntryInfo
import io.github.cia3ds.util.ArchiveRefusal
import io.github.cia3ds.util.StagedArchiveSession
import io.github.cia3ds.util.sweepArchiveTmpDir
import io.github.cia3ds.util.ArchiveScan
import io.github.cia3ds.util.archiveRefusalText
import io.github.cia3ds.util.classifyPickedName
import io.github.cia3ds.util.detectArchiveKind
import io.github.cia3ds.util.formatBytes
import io.github.cia3ds.util.isCiaName
import io.github.cia3ds.util.isNdsRomName
import io.github.cia3ds.util.isThreeDsRomName
import io.github.cia3ds.util.multiPickSplit
import io.github.cia3ds.util.readArchiveHeadBytes
import io.github.cia3ds.util.resolveSpaceVolumes
import io.github.cia3ds.util.scanSettledArchive
import io.github.cia3ds.util.settleArchiveEntryVerdictDetailed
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

enum class InputMode { None, SingleFile, Archive, MultiPick }

// One file a multi-pick did not take as a batch item, listed as
// skipped in the tile's file list: an archive (never expanded
// inside a multi-pick) or an unsupported name.
data class MultiPickSkippedInfo(
    val name: String,
    val isArchive: Boolean,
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
// starting from an empty screen. AndroidViewModel, not a plain
// ViewModel: its coroutines (archive/multi scans, batch prep) run for
// up to minutes in viewModelScope, and the only Context they may
// capture is the application one -- an Activity context would
// leak the dead Activity across recreation and serve its stale
// locale.
class DecryptUiState(application: Application) : AndroidViewModel(application) {
    private val appContext: Context
        get() = getApplication<Application>()
    var inputMode by mutableStateOf(InputMode.None)
    var singleFileUri by mutableStateOf<Uri?>(null)
    var singleFileName by mutableStateOf<String?>(null)
    // The single file's size, queried at pick time in the same IO
    // pass that reads its name (an archive entry and a multi-pick entry
    // already carry theirs): the output-pick space check charges
    // it instead of re-querying the provider in the picker callback.
    // -1 when the provider reported no size: unknown must stay
    // distinct from a measured 0, or the space charges read it as
    // a free (empty) input and no check can ever fire.
    var singleFileSize by mutableStateOf(-1L)
    var pickedArchiveUri by mutableStateOf<Uri?>(null)
    var pickedArchiveName by mutableStateOf<String?>(null)
    var archiveEntries by mutableStateOf<List<ArchiveEntryInfo>>(emptyList())
    var archiveScanning by mutableStateOf(false)
    // Why the last archive scan refused the whole archive (see
    // ArchiveScan.Refused): the tile shows that one plain reason
    // instead of the no-files wording a completed empty scan
    // earns. Cleared with every new input (resetForNewInput) and
    // by every scan that completes with entries.
    var archiveScanRefusal by mutableStateOf<ArchiveScan.Refused?>(null)
    // Why the single-entry archive's last settle retry refused its
    // settling extraction (see archiveRefusalText), shown on the
    // archive tile instead of only the generic unsettled wording.
    // Cleared with every new input and every retry that settles.
    var archiveEntryRefusalText by mutableStateOf<String?>(null)
    // Entries the last batch prep skipped with their refusal
    // reasons (see SkippedArchiveEntry), shown on the archive tile
    // so a skipped entry is visible news, not a silent drop.
    // Cleared with every new input and replaced by every prep.
    var archivePrepSkipped by mutableStateOf<List<SkippedArchiveEntry>>(emptyList())
    // The staged-archive copy the scan needed to read this archive
    // (a pipe-backed 7z), 0 when it needed none: the single/batch
    // space charges ride it on the cache side (see SpaceCheck),
    // once per job -- the service charges it when the first
    // archive item actually reaches extraction.
    var archiveStagedBytes by mutableStateOf(0L)
    // The one staged-copy session for this pick, owned here from
    // its scan through batch prep's settle retry and handed into
    // its service job on the archive items: one staged copy per
    // pick, not per phase. Deleted (closed) when the pick is
    // replaced/cleared (resetForNewInput) -- the job that took it
    // closes it at job end, and this later close is a no-op -- or
    // when a new scan supersedes it. Null between picks.
    private var archiveSession: StagedArchiveSession? = null
    // The pick's staged session, created on first use: the scan
    // that starts a pick is its first use.
    private fun archiveSessionOrCreate(): StagedArchiveSession =
        archiveSession ?: StagedArchiveSession().also { archiveSession = it }

    // What the space preflights still owe for this pick's stage:
    // nothing while its session already holds the staged copy
    // (its bytes are already out of the cache volume's free
    // total, and the service charges it the same way), else the
    // scan-time stage size it will have to make again.
    private fun pendingArchiveStageBytes(): Long {
        val uri = pickedArchiveUri ?: return 0L
        return if ((archiveSession?.stagedBytesFor(uri) ?: 0L) > 0L) {
            0L
        } else {
            archiveStagedBytes
        }
    }
    var multiPickEntries by mutableStateOf<List<MultiPickEntryInfo>>(emptyList())
    var multiPickSkipped by mutableStateOf<List<MultiPickSkippedInfo>>(emptyList())
    var multiPickScanning by mutableStateOf(false)
    var multiPickScanFailed by mutableStateOf(false)
    // Per-file 3DS preview cache for the multi-pick tiles: a Uri
    // present here (even with a null value) has been fetched once
    // for this selection and is never re-fetched. NDS tiles need
    // no entry: their info rides on the entry verdict.
    val multiPickPreviews = mutableStateMapOf<Uri, GamePreview?>()
    val multiPickPreviewLoading = mutableStateMapOf<Uri, Boolean>()
    private val multiPickPreviewSemaphore = Semaphore(3)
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
    // The current single file's 3DS preview has been fetched once
    // (its result may be null -- no preview -- and is still the
    // fetched answer): startSingleSniff never re-reads the file
    // for a preview it already has. Cleared with every new input;
    // a multi-pick down to one entry seeds it from that entry's
    // cached preview instead.
    var singlePreviewFetched by mutableStateOf(false)
    private var singleSniffJob: Job? = null
    // The archive scan (and its single-entry retry): held like
    // singleSniffJob so a reset/re-pick cancels the superseded
    // scan instead of letting it stage and settle to completion
    // beside its replacement (the generation guard alone only
    // drops its result, not its work).
    private var archiveScanJob: Job? = null
    var archiveGrouped by mutableStateOf(false)
    var isRunning by mutableStateOf(false)
    var runningJob by mutableStateOf<Job?>(null)
    // True while this state's single-file fields should mirror a
    // job running in the foreground service (set at launch or when
    // a running job is adopted after relaunch, cleared by
    // resetRuntime): a finished job the service still holds must
    // not resurrect onto a newly picked input.
    var singleJob by mutableStateOf(false)
    // True while this state's batch view should show a batch job
    // the service holds (set at batch launch or when a held batch
    // state is adopted after relaunch, cleared by resetRuntime):
    // a finished batch the service still holds must not show on a
    // newly picked input. The batch twin of singleJob.
    var batchJob by mutableStateOf(false)
    // Service-job mirrors written only by the mirror effect in
    // ServiceMirror: while a job runs, the state flow's running
    // value; after a batch finishes, its results (or its cancel),
    // so the finished batch's summary and log survive a trip to
    // Settings/About and the destruction of the finished service
    // alike, exactly like the single-job mirrors below. Cleared
    // with every new input (resetRuntime), which is also what
    // re-arms "Decrypt all" -- for a new input, never the same
    // finished one.
    var jobRunning by mutableStateOf(false)
    var runningBatch by mutableStateOf<BatchState.Running?>(null)
    var finishedBatchResults by mutableStateOf<List<BatchResult>?>(null)
    var batchCancelled by mutableStateOf(false)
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
    // A start the space preflight cleared (or a batch prep that
    // finished) while this coroutine could not call the
    // composition's notification launcher or the bound service
    // itself: those are only valid in the live composition, so
    // the ViewModel hands the start back as this event and the
    // composable consumes it with its current launcher and
    // service (see the pendingStart effect in DecryptScreen).
    // Cleared -- and a created single output taken back -- when
    // a new input supersedes it (resetForNewInput).
    var pendingStart by mutableStateOf<PendingStart?>(null)
    var singleFileError by mutableStateOf<String?>(null)
    val logLines = mutableStateListOf<String>().apply { addAll(SessionInfo.header()) }
    // How many of logLines below the header are mirrored service
    // lines: the panel invariant is header lines, then exactly
    // these. A count, not a copy of the lines -- the mirror
    // appends incrementally by cursor (catchUpSingleLog), so
    // there is no second list to keep in step.
    var mirroredLogSize = 0
    // Cursor state for the incremental mirrors: the BatchLog
    // instance being mirrored and how much of it has landed, per
    // view. A new instance (a new job) resets the cursor; an
    // eviction-count change means flat positions shifted and the
    // mirror resyncs from one snapshot instead.
    var mirroredSingleLog: BatchLog? = null
    var singleLogSeen = 0
    var singleLogSeenEvictions = 0
    // The batch view's mirror of the service's append-only
    // BatchLog, pulled by cursor as its version flow moves and
    // held here so it (with the finished results above) outlives
    // both this screen's composition and the service itself.
    val batchLogLines = mutableStateListOf<String>()
    var mirroredBatchLog: BatchLog? = null
    var batchLogSeen = 0
    var batchLogSeenEvictions = 0
    // The log panel's scroll state, held here rather than in the
    // panel's composition so the reading position survives
    // navigation away and layout switches (see LogPanel).
    val logListState = LazyListState()
    val logPreviousSize = mutableStateOf(0)

    // Every cleared log starts again from the session header.
    fun resetLog() {
        logLines.clear()
        logLines.addAll(SessionInfo.header())
        mirroredLogSize = 0
        mirroredSingleLog = null
        singleLogSeen = 0
        singleLogSeenEvictions = 0
    }

    // Drop the batch mirror (lines and finished outcome) without
    // touching the single-job fields: a new input, or a new batch
    // launch replacing the finished display.
    fun clearBatchMirror() {
        batchLogLines.clear()
        mirroredBatchLog = null
        batchLogSeen = 0
        batchLogSeenEvictions = 0
        finishedBatchResults = null
        batchCancelled = false
    }

    // Replace the mirrored log body under the existing header.
    // The header is stamped once per job (at launch by
    // startSingleAfterOutputPicked's resetLog, or by the initial
    // header above when a running job is adopted after relaunch),
    // so it does not churn its Started/RAM/storage lines on every
    // progress publish.
    fun replaceLogBody(lines: List<String>) {
        val headerSize = logLines.size - mirroredLogSize
        if (logLines.drop(headerSize) == lines) return
        while (logLines.size > headerSize) logLines.removeAt(logLines.lastIndex)
        logLines.addAll(lines)
        mirroredLogSize = lines.size
    }

    // Append whatever the service's BatchLog has gained since the
    // last catch-up: only the new slice is copied, however many
    // ticks were missed while this screen was away. A different
    // BatchLog instance is a new job, replacing the old display.
    fun catchUpBatchLog(log: BatchLog) {
        if (mirroredBatchLog !== log) {
            mirroredBatchLog = log
            batchLogLines.clear()
            batchLogSeen = 0
            batchLogSeenEvictions = log.evictions
            finishedBatchResults = null
            batchCancelled = false
        }
        if (batchLogSeenEvictions != log.evictions) {
            batchLogLines.clear()
            batchLogLines.addAll(log.snapshot())
            batchLogSeen = log.visibleCount
            batchLogSeenEvictions = log.evictions
            return
        }
        val newLines = log.linesFrom(batchLogSeen)
        if (newLines.isNotEmpty()) {
            batchLogLines.addAll(newLines)
            batchLogSeen += newLines.size
        }
    }

    // The single-view twin: append the running item's body lines
    // gained since the last catch-up under the header.
    fun catchUpSingleLog(log: BatchLog) {
        if (mirroredSingleLog !== log) {
            mirroredSingleLog = log
            singleLogSeen = 0
            singleLogSeenEvictions = log.evictions
        }
        if (singleLogSeenEvictions != log.evictions) {
            replaceLogBody(log.itemBodyLines(0))
            singleLogSeen = log.bodySize(0)
            singleLogSeenEvictions = log.evictions
            return
        }
        val newLines = log.bodyLinesFrom(0, singleLogSeen)
        if (newLines.isNotEmpty()) {
            logLines.addAll(newLines)
            mirroredLogSize += newLines.size
            singleLogSeen += newLines.size
        }
    }

    fun resetRuntime() {
        isRunning = false
        singleJob = false
        batchJob = false
        jobRunning = false
        runningBatch = null
        clearBatchMirror()
        logPreviousSize.value = 0
        requestedFormat = OutputFormat.Cia
        preparingBatch = false
        runningJob?.cancel()
        runningJob = null
        percent = 0
        status = ""
        lastResult = null
        metadata = DecryptMetadata()
        resetLog()
    }

    fun resetForNewInput() {
        inputGeneration++
        singleSniffJob?.cancel()
        singleSniffJob = null
        archiveScanJob?.cancel()
        archiveScanJob = null
        // The pick's staged copy ends with the pick: a replaced
        // archive's stage is deleted here, not left for the next
        // scan's sweep (a job that took the session has already
        // closed it; close is idempotent).
        archiveSession?.close()
        archiveSession = null
        singleFileUri = null
        singleFileName = null
        singleFileSize = -1L
        singlePreviewFetched = false
        pickedArchiveUri = null
        pickedArchiveName = null
        archiveEntries = emptyList()
        archiveScanning = false
        archiveScanRefusal = null
        archiveEntryRefusalText = null
        archivePrepSkipped = emptyList()
        archiveStagedBytes = 0L
        multiPickEntries = emptyList()
        multiPickSkipped = emptyList()
        multiPickScanning = false
        multiPickScanFailed = false
        multiPickPreviews.clear()
        multiPickPreviewLoading.clear()
        gamePreview = null
        ndsVerdict = NdsVerdict.Unknown
        previewLoading = false
        // The pending warning names this input's output Uri and
        // its available/needed numbers; a new input must not
        // inherit either (the incoming-intent path can accept a
        // file while the dialog is up). The rejection error over
        // the old tile goes the same way: every path that drops
        // the input (tile X, multi-pick removal) drops its error.
        // Dropping a single warning (or a pending single start)
        // also takes back the output the picker already created
        // for it: no job will ever write that empty file now.
        // A prepared batch's created outputs go the same way.
        (pendingLowSpace as? PendingSpaceWarning.Single)?.let { deleteOutputAsync(it.output) }
        pendingLowSpace = null
        when (val pending = pendingStart) {
            is PendingStart.Single -> deleteOutputAsync(pending.output)
            is PendingStart.PreparedBatch -> deleteOutputsAsync(pending.items)
            is PendingStart.BatchTree, null -> {}
        }
        pendingStart = null
        singleFileError = null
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

    // No name fallback: a single file's sniff runs at pick time
    // (startSingleSniff), and dispatch reuses its info when it has
    // one (sniffing authoritatively only a verdict settled by prefix).
    // The verdict rows, naming and the pick-time space check all
    // read for this input: the settled sniff when one has run
    // (reset with every new input, so it always belongs to the
    // current one), otherwise -- for a single-entry archive -- the
    // verdict the pick-time index scan stamped on that entry. A
    // single file still settling (or whose sniff failed) stays
    // Unknown here; canStart blocks on it (and on previewLoading)
    // and the UI shows detecting/failed with a retry, so no output
    // is ever named under a guessed family. The pick-time space
    // check still charges Unknown worst-case (spaceFlagsForVerdict)
    // while the service decides dispatch (on the carried info, or
    // its authoritative sniff when the verdict carries none).
    fun effectiveNdsVerdict(): NdsVerdict = when (val v = ndsVerdict) {
        NdsVerdict.Unknown -> archiveEntries.singleOrNull()?.verdict ?: NdsVerdict.Unknown
        else -> v
    }

    fun isNds(): Boolean = effectiveNdsVerdict() is NdsVerdict.Nds

    // A single decrypt is a one-item job handed to the foreground
    // service, like a batch: the service owns the extraction (for
    // a single archive entry), any sniff the verdict still needs, the
    // space check and the engine run, so the job keeps running -- and keeps reporting
    // progress through its notification -- while the app is in
    // the background. The fields above only mirror the service's
    // StateFlow back into the single-file display (see the mirror
    // effect in DecryptScreen); there is no second engine path.
    fun startSingleAfterOutputPicked(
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
            val msg = appContext.getString(R.string.error_service_unavailable)
            lastResult = DecryptResult.Failure(msg)
            status = appContext.getString(R.string.error_generic, msg)
            // The picker already created this (still empty) output;
            // no job will ever write it now.
            deleteOutputAsync(outUri)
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
                    // charged for this uri (queried at pick time):
                    // reuse it instead of querying the provider again.
                    inputSizeBytes = inputBytes,
                    verdict = ndsVerdict,
                    isCia = name.isCiaName(),
                    isThreeDsRom = name.isThreeDsRomName(),
                )
            }
            InputMode.Archive -> {
                val archiveUri = pickedArchiveUri ?: return
                val entry = archiveEntries.firstOrNull() ?: return
                val entryBase = entry.name.substringAfterLast('/').ifBlank { "entry.bin" }
                BatchItem(
                    source = BatchSource.ArchiveEntry(
                        archiveUri, pickedArchiveName ?: "archive", entry.name, entry.index,
                        entry.kind, session = archiveSession,
                    ),
                    output = outUri,
                    displayName = "${pickedArchiveName ?: "archive"} / $entryBase",
                    inputSizeBytes = entry.size,
                    // The entry's pick-time verdict: the service
                    // extracts the entry and reuses its info when
                    // the verdict carries one, sniffing its temp
                    // authoritatively only for a prefix-settled one.
                    verdict = entry.verdict,
                    isCia = entry.name.isCiaName(),
                    isThreeDsRom = entry.name.isThreeDsRomName(),
                    stagedArchiveBytes = archiveStagedBytes,
                )
            }
            InputMode.MultiPick -> return
            InputMode.None -> return
        }
        if (!DecryptionService.launch(appContext)) {
            val msg = appContext.getString(R.string.error_service_start_failed)
            lastResult = DecryptResult.Failure(msg)
            status = appContext.getString(R.string.error_generic, msg)
            deleteOutputAsync(outUri)
            return
        }
        // The service refuses while a previous job (or its
        // finishing native call) still owns it. Only a Started
        // result may set the optimistic running mirror: on a
        // refusal no state publish ever arrives to correct it, so
        // the pill would sit in a phantom Running with the
        // pickers disabled and nothing to stop.
        when (val startResult = boundService.startBatch(listOf(item), format, ndsFormat)) {
            BatchStart.Started -> {
                singleJob = true
                isRunning = true
                percent = 0
                status = if (inputMode == InputMode.Archive) appContext.getString(R.string.status_extracting_archive) else ""
                lastResult = null
                metadata = DecryptMetadata()
                resetLog()
                requestedFormat = format
            }
            BatchStart.Busy, BatchStart.StartFailed -> {
                val msg = appContext.getString(
                    if (startResult == BatchStart.Busy) {
                        R.string.error_service_busy
                    } else {
                        R.string.error_service_start_failed
                    }
                )
                lastResult = DecryptResult.Failure(msg)
                status = appContext.getString(R.string.error_generic, msg)
                deleteOutputAsync(item.output)
            }
        }
    }

    // Delete a just-created (still empty) single output the service
    // will never write: a refusal or a missing service above. The
    // delete is a binder call, so it runs on IO, not in the picker
    // callback that reached this path.
    private fun deleteOutputAsync(uri: Uri) {
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                runCatching { DocumentFile.fromSingleUri(appContext, uri)?.delete() }
            }
        }
    }

    // The batch twin of deleteOutputAsync: prep-created outputs a
    // dispatch will never own (a superseded pending start, a
    // service refusal at dispatch) are taken back on IO.
    private fun deleteOutputsAsync(items: List<BatchItem>) {
        viewModelScope.launch {
            withContext(Dispatchers.IO) { deleteBatchOutputs(appContext, items) }
        }
    }

    // Cancel/dismiss of the low-space dialog: the picker already
    // created this warning's single output, and no job will write
    // it now -- take it back like every other refusal path does.
    // A batch warning created nothing yet (prep has not run).
    fun dismissLowSpaceWarning() {
        val warning = pendingLowSpace
        pendingLowSpace = null
        if (warning is PendingSpaceWarning.Single) {
            deleteOutputAsync(warning.output)
        }
    }

    // The one way a picked or incoming delivery becomes the current
    // input: the picker/incoming callbacks only forward the Uris;
    // the name/size lookup and (for a single
    // file) the sniff run here on IO in viewModelScope, so no
    // provider work sits on the main thread, and an Activity
    // context is never captured. A single file's name split decides
    // archive vs single; two or more files become a multi-pick batch
    // (its scan does the same gather per file). Only the rejection
    // wording differs between entry points (unsupportedErrorRes).
    // An unsupported single file sets the error over the still-
    // loaded input, exactly as before; a supported one installs
    // through resetForNewInput, which drops any stale error.
    // Generation-guarded: an input change while the IO gather runs
    // (the previous tile's X) drops the stale delivery. No
    // persistable grant is taken for any pick: nothing reopens
    // these Uris after the process (and with it any job) is gone,
    // so the picker's session grant covers every read here and
    // in the service job, and no finite persisted-grant quota is
    // spent on superseded inputs.
    fun acceptPickedUris(uris: List<Uri>, unsupportedErrorRes: Int) {
        if (uris.isEmpty()) return
        val acceptGeneration = inputGeneration
        if (uris.size > 1) {
            resetForNewInput()
            inputMode = InputMode.MultiPick
            startMultiPickScan(uris)
            return
        }
        val uri = uris.single()
        viewModelScope.launch {
            val (name, size) = withContext(Dispatchers.IO) {
                val doc = runCatchingCancellable {
                    DocumentFile.fromSingleUri(appContext, uri)
                }.getOrNull()
                // Same name fallback as the multi-pick gather: a
                // provider without DISPLAY_NAME still gets a
                // classifiable name from the Uri's last segment.
                val docName = doc?.name ?: uri.lastPathSegment
                val docSize = runCatchingCancellable {
                    doc?.length()?.takeIf { it > 0 } ?: -1L
                }.getOrDefault(-1L)
                docName to docSize
            }
            if (inputGeneration != acceptGeneration) return@launch
            when (classifyPickedName(name)) {
                PickFileKind.Archive -> {
                    resetForNewInput()
                    inputMode = InputMode.Archive
                    pickedArchiveUri = uri
                    pickedArchiveName = name
                    startArchiveScan(uri, name)
                }
                PickFileKind.Supported -> {
                    resetForNewInput()
                    inputMode = InputMode.SingleFile
                    singleFileUri = uri
                    singleFileName = name
                    singleFileSize = size
                    // Until the sniff below settles, the verdict is
                    // Unknown; mark it detecting now so the unsettled
                    // state never flashes as a failure for a
                    // just-picked file.
                    previewLoading = true
                    startSingleSniff()
                }
                PickFileKind.Unsupported -> {
                    // An unsupported name can still be an archive
                    // under the wrong suffix (.cbr, .bin): its first
                    // bytes decide, by the same magic detectArchiveKind
                    // the archive scan uses, before it is rejected.
                    val looksArchive = withContext(Dispatchers.IO) {
                        runCatchingCancellable {
                            detectArchiveKind(readArchiveHeadBytes(appContext, uri), name)
                        }.getOrNull() != null
                    }
                    if (inputGeneration != acceptGeneration) return@launch
                    if (looksArchive) {
                        resetForNewInput()
                        inputMode = InputMode.Archive
                        pickedArchiveUri = uri
                        pickedArchiveName = name
                        startArchiveScan(uri, name)
                    } else {
                        singleFileError = appContext.getString(unsupportedErrorRes)
                    }
                }
            }
        }
    }

    // The single-file sniff + 3DS preview, in viewModelScope like
    // the archive/multi scans: launched once per install (and again on
    // the failed-sniff retry), it survives the screen leaving
    // composition and returning -- the settled verdict and preview
    // in this state are never re-derived on a tab round-trip. A
    // verdict already settled on entry (carried in from a
    // multi-pick removed down to this file) skips the sniff, and
    // a preview already fetched skips its fetch: only the missing
    // piece runs. A failed sniff caches no verdict (see
    // storeNdsSniff), so the retry re-sniffs; its preview, if one
    // was fetched, is kept. Generation-guarded like the scans.
    fun startSingleSniff() {
        val uri = singleFileUri ?: return
        val sniffGeneration = inputGeneration
        val carriedVerdict = ndsVerdict
        if (carriedVerdict is NdsVerdict.Nds) {
            previewLoading = false
            return
        }
        if (carriedVerdict == NdsVerdict.NotNds && singlePreviewFetched) {
            previewLoading = false
            return
        }
        previewLoading = true
        singleSniffJob?.cancel()
        singleSniffJob = viewModelScope.launch {
            if (carriedVerdict == NdsVerdict.Unknown) {
                val sniff = withContext(Dispatchers.IO) {
                    sniffDirectNds(appContext, uri)
                }
                if (inputGeneration != sniffGeneration) return@launch
                storeNdsSniff(sniffGeneration, sniff)
            }
            if (ndsVerdict is NdsVerdict.Nds) {
                gamePreview = null
                previewLoading = false
                return@launch
            }
            if (!singlePreviewFetched) {
                val preview = withContext(Dispatchers.IO) {
                    runCatchingCancellable { Cia3ds.get(appContext).preview(uri) }
                        .getOrNull()
                }
                if (inputGeneration != sniffGeneration) return@launch
                gamePreview = preview
                singlePreviewFetched = true
            }
            previewLoading = false
        }
    }

    // The single-output picker callback, forwarded from the
    // composable: the space preflight
    // (resolveSpaceVolumes -- StatFs, provider queries, an fd
    // open) run on IO in viewModelScope, never on main; the input
    // size is the one stored at pick time. The verdict/name/format
    // snapshot is taken at the tap, the result applied on main,
    // generation-guarded against an input change during the check.
    // A cleared check does not start the job from here: this
    // coroutine resumes after an async gap, where the
    // composition's notification launcher may be unregistered and
    // a tap-time service may be destroyed, so it hands back a
    // PendingStart.Single event for the composable to consume
    // with its current launcher and service. A stale generation
    // takes back the output the picker already created.
    fun onSingleOutputPicked(outUri: Uri) {
        val pickGeneration = inputGeneration
        val inputBytes = if (inputMode == InputMode.SingleFile) {
            singleFileSize
        } else {
            archiveEntries.firstOrNull()?.size ?: -1L
        }
        val spaceName = singleFileName ?: archiveEntries.firstOrNull()?.name ?: "input"
        // The one display verdict (see effectiveNdsVerdict). The
        // service re-checks space on the verdict it dispatches on.
        val (spaceIsNds, spaceIsTwlCia) = spaceFlagsForVerdict(
            effectiveNdsVerdict(),
            spaceName.isCiaName(),
        )
        val fromArchive = inputMode == InputMode.Archive
        val stagedArchiveBytes = if (fromArchive) pendingArchiveStageBytes() else 0L
        val threeDsRomName = spaceName.isThreeDsRomName()
        val useNcsdRebuild = format.useNcsdRebuild
        viewModelScope.launch {
            val check = withContext(Dispatchers.IO) {
                val (spaceCacheBytes, spaceDestBytes) = spaceChargeBytes(
                    inputBytes,
                    isNds = spaceIsNds,
                    isTwlCia = spaceIsTwlCia,
                    fromArchive = fromArchive,
                    threeDsRomName = threeDsRomName,
                    useNcsdRebuild = useNcsdRebuild,
                    stagedArchiveBytes = stagedArchiveBytes,
                )
                resolveSpaceVolumes(appContext, outUri)
                    .checkFreeSpace(spaceCacheBytes, spaceDestBytes)
            }
            if (inputGeneration != pickGeneration) {
                // Superseded while the check ran: the picker
                // already created this output and no job will
                // write it -- take it back.
                deleteOutputAsync(outUri)
                return@launch
            }
            if (check is SpaceCheckResult.Low) {
                Log.e(TAG, lowSpaceLogLine(inputBytes, check.needed, check.available))
                pendingLowSpace =
                    PendingSpaceWarning.Single(outUri, inputBytes, check.available, check.needed)
            } else {
                pendingStart = PendingStart.Single(outUri, inputBytes)
            }
        }
    }

    // The batch-output tree picker callback, the batch twin of
    // onSingleOutputPicked: space preflight on IO, the
    // candidate snapshot at the tap, the verdict applied on main,
    // generation-guarded, and a cleared check handed back as a
    // PendingStart.BatchTree event for the composable (see
    // onSingleOutputPicked). One candidate list for both batch inputs:
    // an archive's entries and a multi-pick's direct files contribute
    // (name, size, settled verdict) the same way; only the archive
    // charges carry the extracted-temp peak (fromArchive).
    fun onBatchOutputPicked(
        template: String,
        treeUri: Uri,
    ) {
        val pickGeneration = inputGeneration
        val spaceCandidates: List<Triple<String, Long, NdsVerdict>> = when (inputMode) {
            InputMode.Archive -> archiveEntries.map { Triple(it.name, it.size, it.verdict) }
            InputMode.MultiPick -> multiPickEntries.map { Triple(it.name, it.size, it.verdict) }
            else -> emptyList()
        }
        val totalBytes = spaceCandidates.sumOf { it.second }
        val fromArchive = inputMode == InputMode.Archive
        val stagedArchiveBytes = if (fromArchive) pendingArchiveStageBytes() else 0L
        val useNcsdRebuild = format.useNcsdRebuild
        viewModelScope.launch {
            val check = withContext(Dispatchers.IO) {
                // Items run one at a time, so the upfront need is
                // the largest per-item peak on each volume (archive
                // temp + base peak in cache, one output at the
                // destination, on the same scanned verdicts the
                // service dispatches on; an unsettled .cia is
                // charged as DSiWare, its worst case), not a
                // multiplier of the summed sizes.
                var peakCacheBytes = 0L
                var peakDestBytes = 0L
                for ((candName, candSize, candVerdict) in spaceCandidates) {
                    val (entryIsNds, entryIsTwlCia) = spaceFlagsForVerdict(
                        candVerdict,
                        candName.isCiaName(),
                    )
                    val (entryCacheBytes, entryDestBytes) = spaceChargeBytes(
                        candSize,
                        isNds = entryIsNds,
                        isTwlCia = entryIsTwlCia,
                        fromArchive = fromArchive,
                        threeDsRomName = candName.isThreeDsRomName(),
                        useNcsdRebuild = useNcsdRebuild,
                        stagedArchiveBytes = stagedArchiveBytes,
                    )
                    peakCacheBytes = maxOf(peakCacheBytes, entryCacheBytes)
                    peakDestBytes = maxOf(peakDestBytes, entryDestBytes)
                }
                resolveSpaceVolumes(appContext, treeUri)
                    .checkFreeSpace(peakCacheBytes, peakDestBytes)
            }
            if (inputGeneration != pickGeneration) return@launch
            if (check is SpaceCheckResult.Low) {
                Log.e(TAG, lowSpaceLogLine(totalBytes, check.needed, check.available))
                pendingLowSpace =
                    PendingSpaceWarning.Batch(treeUri, check.available, check.needed)
            } else {
                pendingStart = PendingStart.BatchTree(template, treeUri)
            }
        }
    }

    // The pick-time archive settle scan. Runs in viewModelScope, so
    // it survives activity recreation with the rest of this state;
    // the finally always clears archiveScanning for its own
    // generation, so a cancelled scan cannot leave the spinner (and
    // canStart's gate) stuck on. A refused scan lands in
    // archiveScanRefusal for the tile to report; a scan that throws
    // instead reports Unreadable the same way.
    fun startArchiveScan(uri: Uri, archiveName: String?) {
        val scanGeneration = inputGeneration
        archiveScanning = true
        // A superseded scan is cancelled, not just generation-
        // dropped: it would otherwise keep staging/settling to
        // completion beside its replacement (two staged copies,
        // a spurious NotEnoughSpace between them). The cancelled
        // scan's own finally is generation-guarded, so it cannot
        // clear this scan's spinner either.
        archiveScanJob?.cancel()
        // This pick's one staged session, fresh for the new pick
        // (resetForNewInput already closed any previous pick's;
        // the close here covers a scan relaunched without a
        // reset). The sweep inside the scan job below then takes
        // whatever a process death left behind.
        archiveSession?.close()
        val session = archiveSessionOrCreate()
        archiveScanJob = viewModelScope.launch {
            try {
                val scan = withContext(Dispatchers.IO) {
                    // Orphaned archive temps from a process death
                    // mid-scan/prep (a staged .stage and its entry
                    // temps nothing else deletes), swept before
                    // this scan stages afresh -- the job-start
                    // sweep alone would leave them eating cache
                    // across picks that never start a job. No job
                    // or prep is live here (the input gates), and
                    // the previous scan was cancelled above.
                    sweepArchiveTmpDir(appContext)
                    scanSettledArchive(appContext, uri, archiveName, session)
                }
                if (inputGeneration == scanGeneration) {
                    when (scan) {
                        is ArchiveScan.Entries -> {
                            archiveEntries = scan.entries
                            archiveStagedBytes = scan.stagedArchiveBytes
                            archiveScanRefusal = null
                        }
                        is ArchiveScan.Refused -> {
                            archiveEntries = emptyList()
                            archiveStagedBytes = 0L
                            archiveScanRefusal = scan
                        }
                    }
                }
            } catch (t: CancellationException) {
                throw t
            } catch (t: Throwable) {
                Log.e(TAG, "archive scan failed", t)
                if (inputGeneration == scanGeneration) {
                    archiveScanRefusal = ArchiveScan.Refused(ArchiveRefusal.Unreadable)
                }
            } finally {
                if (inputGeneration == scanGeneration) {
                    archiveScanning = false
                }
            }
        }
    }

    // The pick-time multi-pick settle scan: the direct-file twin of
    // startArchiveScan. Name and size are gathered on IO alongside the
    // sniff of each supported file -- the picker callback must not
    // block the main thread on a provider query per picked file.
    // The pick is split by those names, entries and skipped land
    // together, and a failed sniff leaves the entry Unknown for
    // batch prep's retry. A size the provider did not report lands
    // as -1 (unknown), never a measured-looking 0.
    fun startMultiPickScan(uris: List<Uri>) {
        val scanGeneration = inputGeneration
        multiPickScanning = true
        viewModelScope.launch {
            try {
                val (entries, skipped) = withContext(Dispatchers.IO) {
                    val picked = uris.map { uri ->
                        val doc = runCatchingCancellable {
                            DocumentFile.fromSingleUri(appContext, uri)
                        }.getOrNull()
                        Triple(
                            uri,
                            doc?.name ?: uri.lastPathSegment ?: "",
                            doc?.length()?.takeIf { it > 0 } ?: -1L,
                        )
                    }
                    val split = multiPickSplit(picked.map { it.second })
                    val supported = split.supportedIndices.map { index ->
                        val (uri, name, size) = picked[index]
                        val verdict = when (val sniff = sniffDirectNds(appContext, uri)) {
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
                                isArchive = index in split.skippedArchiveIndices.toSet(),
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
                if (inputGeneration == scanGeneration) {
                    multiPickScanFailed = true
                }
            } finally {
                if (inputGeneration == scanGeneration) {
                    multiPickScanning = false
                }
            }
        }
    }

    // Fetch the 3DS previews the multi-pick tiles show, through the
    // same Cia3ds.preview the single-file sniff uses, at most
    // three at a time. Each settled 3DS entry is fetched once per
    // selection (see multiPickPreviews); a null result is cached
    // too, so a file with no preview is not re-read on every
    // recomposition. A fetch landing after its entry was removed
    // or the input changed is dropped, never cached.
    fun loadMultiPickPreviews() {
        if (inputMode != InputMode.MultiPick) return
        val loadGeneration = inputGeneration
        val appCtx = appContext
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
    // the selection into the normal single-file input, carrying
    // that entry's settled verdict, size and cached preview across
    // (see afterMultiPickRemoval); removing the last file returns
    // to "Choose a file".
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
                // Snapshot the settled work before the reset clears
                // the verdict and the preview caches: the survivor
                // is already known, so it must not flash back to
                // detecting, be re-sniffed or have its size
                // re-queried. startSingleSniff runs only what is
                // actually missing (nothing for a settled verdict
                // with its preview already fetched, a preview-only
                // fetch for a settled 3DS file not yet fetched, the
                // full sniff for one that never settled).
                val carriedVerdict = entry.verdict
                val previewFetched = multiPickPreviews.containsKey(entry.uri)
                val cachedPreview = multiPickPreviews[entry.uri]
                resetForNewInput()
                inputMode = InputMode.SingleFile
                singleFileUri = entry.uri
                singleFileName = entry.name
                singleFileSize = entry.size
                ndsVerdict = carriedVerdict
                if (previewFetched) {
                    gamePreview = cachedPreview
                    singlePreviewFetched = true
                }
                previewLoading = true
                startSingleSniff()
            }
            else -> {}
        }
    }

    // Retry for a single-entry archive whose settle sniff failed (see
    // retrySniff in the composable): re-settle its one entry the
    // same way batch prep retries an unsettled entry, and land a
    // settled verdict the same way storeNdsSniff does for a sniff
    // result. A still-failed re-settle keeps the entry (and the
    // verdict) Unknown; when the settling extraction itself
    // refused, its plain refusal reason shows on the tile
    // (archiveEntryRefusalText) instead of only the generic
    // unsettled message.
    fun retrySingleArchiveSniff() {
        val entry = archiveEntries.singleOrNull() ?: return
        val archiveUri = pickedArchiveUri ?: return
        val retryGeneration = inputGeneration
        archiveScanning = true
        archiveEntryRefusalText = null
        // Held in archiveScanJob like the scan itself: a reset
        // cancels the retry too, and a relaunch replaces it.
        archiveScanJob?.cancel()
        val session = archiveSessionOrCreate()
        archiveScanJob = viewModelScope.launch {
            try {
                val settled = withContext(Dispatchers.IO) {
                    settleArchiveEntryVerdictDetailed(appContext, archiveUri, pickedArchiveName, entry, session)
                }
                if (inputGeneration != retryGeneration) return@launch
                val verdict = settled.verdict
                archiveEntries = listOf(
                    ArchiveEntryInfo(
                        entry.name,
                        entry.size,
                        entry.index,
                        prefix = if (verdict == NdsVerdict.Unknown) entry.prefix else null,
                        verdict = verdict,
                        kind = entry.kind,
                    )
                )
                archiveEntryRefusalText = settled.refused?.let { refused ->
                    archiveRefusalText(
                        appContext, refused.reason, refused.neededBytes, refused.limitBytes,
                    )
                }
                if (verdict != NdsVerdict.Unknown) {
                    ndsVerdict = verdict
                }
            } catch (t: CancellationException) {
                throw t
            } catch (t: Throwable) {
                Log.e(TAG, "archive entry re-settle failed", t)
            } finally {
                if (inputGeneration == retryGeneration) {
                    archiveScanning = false
                }
            }
        }
    }

    fun startBatch(
        service: DecryptionService?,
        template: String,
        treeUri: Uri,
    ) {
        // One batch entry point for both batch inputs: an archive (its
        // entries) and a multi-pick (its direct files). Each prep
        // settles unsettled verdicts and names its outputs the same
        // way; only the item source differs.
        val archiveName = pickedArchiveName ?: "archive"
        val archiveSnapshot = if (inputMode == InputMode.Archive) {
            val archiveUri = pickedArchiveUri ?: return
            archiveUri to archiveEntries.toList()
        } else {
            null
        }
        val multiSnapshot = if (inputMode == InputMode.MultiPick) {
            multiPickEntries.toList()
        } else {
            null
        }
        if (archiveSnapshot == null && multiSnapshot == null) return
        val capturedFormat = format
        val capturedNdsFormat = ndsFormat
        val capturedGrouped = archiveGrouped
        // The pick's staged session, captured for prep's settle
        // retry (prep does not close a caller session; dispatch
        // hands it to the service job on the items).
        val capturedSession = archiveSession
        // Check the service before preparation: prep creates
        // output files, so it must not run when there is no service
        // to hand the work to. The start button is disabled until
        // bound (canStart); this also covers the low-space Continue
        // path, which can land here after a disconnect. The check
        // is synchronous at entry; the service handed the prepared
        // items at dispatch is the composable's then-current one
        // (dispatchPreparedBatch, via the PendingStart event):
        // prep can run for minutes, across which a tap-time
        // service may be destroyed.
        if (service == null) {
            val err = "ERR: decrypt service unavailable"
            Log.e(TAG, err)
            status = appContext.getString(
                R.string.error_generic,
                appContext.getString(R.string.error_service_unavailable),
            )
            return
        }
        if (preparingBatch) return
        val prepareGeneration = inputGeneration
        preparingBatch = true
        status = ""
        runningJob = viewModelScope.launch {
            try {
                val prep = withContext(Dispatchers.IO) {
                    val outDir = DocumentFile.fromTreeUri(appContext, treeUri) ?: return@withContext null
                    if (archiveSnapshot != null) {
                        buildBatchItemsForArchive(
                            ctx = appContext,
                            archiveUri = archiveSnapshot.first,
                            archiveName = archiveName,
                            entries = archiveSnapshot.second,
                            outDir = outDir,
                            format = capturedFormat,
                            ndsFormat = capturedNdsFormat,
                            archiveGrouped = capturedGrouped,
                            template = template,
                            session = capturedSession,
                        )
                    } else {
                        ArchiveBatchPrep(
                            buildBatchItemsForDirect(
                                ctx = appContext,
                                entries = multiSnapshot ?: emptyList(),
                                outDir = outDir,
                                format = capturedFormat,
                                ndsFormat = capturedNdsFormat,
                                template = template,
                            ),
                            emptyList(),
                        )
                    }
                } ?: ArchiveBatchPrep(emptyList(), emptyList())
                val items = prep.items
                // Prep created the (empty) outputs; if it returns into
                // an already-cancelled job, or the input has since
                // changed, nothing will dispatch these items, so take
                // the files back instead of leaving them in the folder.
                try {
                    currentCoroutineContext().ensureActive()
                    if (inputGeneration != prepareGeneration) {
                        withContext(NonCancellable + Dispatchers.IO) { deleteBatchOutputs(appContext, items) }
                        return@launch
                    }
                } catch (t: CancellationException) {
                    withContext(NonCancellable + Dispatchers.IO) { deleteBatchOutputs(appContext, items) }
                    throw t
                }
                // Entries prep skipped (their settling extraction
                // refused) surface on the archive tile with their
                // plain reasons (archivePrepSkipped), whether or not
                // the rest of the batch dispatches.
                archivePrepSkipped = prep.skipped
                if (prep.skipped.isNotEmpty()) {
                    // One count line plus the first few entries,
                    // not a log line per skipped entry: a hostile
                    // archive can skip entries by the thousand.
                    Log.e(TAG, "ERR: batch prep skipped ${prep.skipped.size} archive entries")
                    prep.skipped.take(ARCHIVE_PREP_SKIPPED_SHOWN_COUNT).forEach { skipped ->
                        Log.e(
                            TAG,
                            "ERR: batch prep skipped ${skipped.entryName}: " +
                                skippedArchiveEntryText(appContext, skipped),
                        )
                    }
                }
                if (items.isEmpty()) {
                    val err = "ERR: no files could be prepared for batch output"
                    Log.e(TAG, err)
                    // The batch log panel shows the service log, which
                    // has not started yet; the status line is the
                    // visible channel for a preparation failure.
                    status = appContext.getString(
                        R.string.error_generic,
                        appContext.getString(R.string.error_batch_no_files_prepared),
                    )
                    return@launch
                }
                // Hand the prepared items back as an event instead
                // of dispatching them here: this coroutine resumes
                // after prep's async gap, where the tap-time bound
                // service may already be destroyed (the screen left
                // composition and unbound it). The composable
                // consumes the event with its current service
                // (dispatchPreparedBatch).
                pendingStart = PendingStart.PreparedBatch(items, capturedFormat, capturedNdsFormat)
            } catch (t: CancellationException) {
                if (inputGeneration == prepareGeneration) {
                    status = appContext.getString(R.string.single_cancelled)
                }
                throw t
            } catch (t: Throwable) {
                if (inputGeneration == prepareGeneration) {
                    val err = "ERR: batch preparation failed: ${t.message}"
                    Log.e(TAG, err, t)
                    status = appContext.getString(
                        R.string.error_generic,
                        appContext.getString(R.string.error_batch_prepare_failed),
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

    // Dispatch prep's items to the service. Called synchronously
    // by the composable when it consumes the PreparedBatch event,
    // so the service it hands the items to is the then-current
    // bound one -- never a tap-time instance captured across
    // prep's async gap. A refusal (no service, the foreground
    // service cannot start, or the service declines the batch)
    // leaves the prep-created outputs owned by nobody: take them
    // back and show the error, and do not adopt the job (batchJob
    // stays with whoever launched or adopted the held state).
    fun dispatchPreparedBatch(
        service: DecryptionService?,
        items: List<BatchItem>,
        format: OutputFormat,
        ndsFormat: NdsOutputFormat,
    ) {
        val boundService = service ?: run {
            val err = "ERR: decrypt service unavailable"
            Log.e(TAG, err)
            status = appContext.getString(
                R.string.error_generic,
                appContext.getString(R.string.error_service_unavailable),
            )
            deleteOutputsAsync(items)
            return
        }
        if (!DecryptionService.launch(appContext)) {
            status = appContext.getString(
                R.string.error_generic,
                appContext.getString(R.string.error_service_start_failed),
            )
            deleteOutputsAsync(items)
            return
        }
        when (val startResult = boundService.startBatch(items, format, ndsFormat)) {
            BatchStart.Started -> {
                requestedFormat = format
                batchJob = true
                // The new job replaces any finished batch
                // display at once, not when its first log
                // line lands.
                clearBatchMirror()
                logPreviousSize.value = 0
            }
            BatchStart.Busy, BatchStart.StartFailed -> {
                deleteOutputsAsync(items)
                status = appContext.getString(
                    R.string.error_generic,
                    appContext.getString(
                        if (startResult == BatchStart.Busy) {
                            R.string.error_service_busy
                        } else {
                            R.string.error_service_start_failed
                        }
                    ),
                )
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
    var pickedArchiveUri by state::pickedArchiveUri
    var pickedArchiveName by state::pickedArchiveName
    var archiveEntries by state::archiveEntries
    var archiveScanning by state::archiveScanning
    var archiveScanRefusal by state::archiveScanRefusal
    var archiveEntryRefusalText by state::archiveEntryRefusalText
    var archivePrepSkipped by state::archivePrepSkipped
    var multiPickEntries by state::multiPickEntries
    var multiPickSkipped by state::multiPickSkipped
    var multiPickScanning by state::multiPickScanning
    var multiPickScanFailed by state::multiPickScanFailed
    val archiveEntryCount = archiveEntries.size

    var format by state::format
    var ndsFormat by state::ndsFormat
    var requestedFormat by state::requestedFormat
    var archiveGrouped by state::archiveGrouped

    var isRunning by state::isRunning
    var jobRunning by state::jobRunning
    var runningJob by state::runningJob
    var metadata by state::metadata
    var gamePreview by state::gamePreview
    var previewLoading by state::previewLoading
    var preparingBatch by state::preparingBatch

    // Mirror the service job into this state (see ServiceMirror):
    // a leaf composable, so its per-tick collections recompose
    // only itself and the log/action leaves reading the mirrors --
    // never this root, and so never the input tiles below.
    ServiceMirror(service, state)

    // While a job runs (single, batch or batch prep) the input cannot
    // change: the pickers are disabled on this predicate, and an
    // incoming VIEW intent waits pending on it (see the effect at
    // the bottom of this composable).
    val inputSwitchDisabled = isRunning || jobRunning || preparingBatch

    var pendingLowSpace by state::pendingLowSpace

    // Tapping the running bottom bar asks first (see the stop
    // dialog below); the dialog's Stop does the old stop icon's job.
    var showStopDialog by remember { mutableStateOf(false) }

    val isBatch = when (inputMode) {
        InputMode.Archive -> archiveEntryCount > 1
        InputMode.MultiPick -> true
        else -> false
    }

    fun resetForNewInput() = state.resetForNewInput()

    var singleFileError by state::singleFileError

    // Re-settle a single input whose sniff failed: a single file
    // re-runs its sniff in the state (startSingleSniff); a
    // single-entry archive re-sniffs its entry, the same retry batch
    // prep does per entry, and restamps the entry's verdict.
    fun retrySniff() {
        when (inputMode) {
            InputMode.SingleFile -> state.startSingleSniff()
            InputMode.Archive -> state.retrySingleArchiveSniff()
            InputMode.MultiPick, InputMode.None -> {}
        }
    }

    // OpenMultipleDocuments: one file lands in exactly the old
    // single-file flow, two or more become a multi-pick batch. The
    // callback only forwards the Uris: acceptance (name/size
    // gather, sniff) runs on IO in the state, so no provider work
    // sits on this main-thread callback.
    val pickFile = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        state.acceptPickedUris(uris, R.string.single_pick_rejected_other)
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
        state.startSingleAfterOutputPicked(service, outUri, inputBytes)
    }

    // Only forwards the picked Uri: the space preflight runs on
    // IO in the state (see onSingleOutputPicked).
    val pickOutputFile = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/octet-stream")
    ) { uri ->
        if (uri != null) {
            state.onSingleOutputPicked(uri)
        }
    }

    fun startBatchAfterTreePicked(uri: Uri) {
        requestNotificationsIfNeeded()
        state.startBatch(service, outputTemplateState.value, uri)
    }

    // Only forwards the picked tree Uri: the space preflight runs
    // on IO in the state (see onBatchOutputPicked).
    val pickOutputTree = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (uri != null) {
            state.onBatchOutputPicked(outputTemplateState.value, uri)
        }
    }

    // Consume the starts the ViewModel's async checks handed back
    // (see PendingStart): this effect runs in the live
    // composition, so its notification launcher is registered and
    // `service` is the current binding. While no service is bound
    // yet the event stays pending (the key change re-runs the
    // effect when it binds) instead of dispatching into a stale
    // or missing service; a new input clears it in the state (and
    // takes back any created output) before it can be consumed.
    LaunchedEffect(state.pendingStart, service) {
        val pending = state.pendingStart ?: return@LaunchedEffect
        val boundService = service ?: return@LaunchedEffect
        state.pendingStart = null
        when (pending) {
            is PendingStart.Single -> {
                requestNotificationsIfNeeded()
                state.startSingleAfterOutputPicked(boundService, pending.output, pending.inputBytes)
            }
            is PendingStart.BatchTree -> {
                requestNotificationsIfNeeded()
                state.startBatch(boundService, pending.template, pending.tree)
            }
            is PendingStart.PreparedBatch ->
                state.dispatchPreparedBatch(boundService, pending.items, pending.format, pending.ndsFormat)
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
            InputMode.Archive -> archiveEntries.map { it.verdict }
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
            InputMode.Archive -> archiveEntryCount == 1
            InputMode.MultiPick -> false
            InputMode.None -> false
        } && state.effectiveNdsVerdict() == NdsVerdict.Unknown
        val singleDetecting = singleUnsettled && (previewLoading || archiveScanning)
        // A refused archive scan has no entries to convert, so
        // neither format row applies to it: without this the
        // non-batch default below showed the 3DS row (and the tile
        // its "0 files inside" subtitle) under the refusal text.
        val archiveRefused = inputMode == InputMode.Archive && archiveScanRefusal != null
        val showNdsRow = if (archiveRefused) false else if (isBatch) batchHasNds else state.isNds()
        val showThreeDsRow =
            if (archiveRefused) false else if (isBatch) batchHas3ds else !showNdsRow && !singleUnsettled
        val useNdsForAction = !isBatch && showNdsRow
        // Every job needs the bound service; single jobs
        // run through it too. previewLoading gates the
        // single-file sniff: until it settles, the verdict
        // (and with it the rows, the suggested name and the
        // pick-time charge) is not yet made. A settled-but-
        // failed sniff (singleUnsettled) blocks the same way
        // until its retry settles. A batch whose
        // entries all failed to settle cannot start either.
        // Single-entry archives have no separate preview flight:
        // their entries settled in the pick-time scan, which
        // archiveScanning above already gates.
        val canStart = !isRunning &&
            !previewLoading &&
            !singleUnsettled &&
            !preparingBatch &&
            service != null &&
            !jobRunning &&
            !archiveScanning &&
            !multiPickScanning &&
            !batchNoSettled &&
            when (inputMode) {
                InputMode.SingleFile -> singleFileUri != null
                InputMode.Archive -> pickedArchiveUri != null && archiveEntryCount > 0
                InputMode.MultiPick -> multiPickEntries.isNotEmpty()
                else -> false
            }
        val startAction: () -> Unit = {
                if (isBatch) {
                    pickOutputTree.launch(null)
                } else {
                    val baseName = when (inputMode) {
                        InputMode.SingleFile -> singleFileName?.substringBeforeLast('.')
                        InputMode.Archive -> archiveEntries.firstOrNull()?.name?.substringAfterLast('/')?.substringBeforeLast('.')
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
            // Remembered so the tile below keeps the same lambda
            // (and ClearAction equality) across recompositions.
            val clearInput = remember {
                {
                    resetForNewInput()
                    state.inputMode = InputMode.None
                }
            }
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
            if (inputMode == InputMode.Archive) {
                // No loose progress line above the tile: its
                // scanning progress bar sits inside the tile
                // (PreviewCard's scanning, below).
                archiveScanRefusal?.let { refused ->
                    Text(
                        archiveRefusalText(
                            ctx, refused.reason, refused.neededBytes, refused.limitBytes,
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                archiveEntryRefusalText?.let { msg ->
                    Text(
                        msg,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                if (archivePrepSkipped.isNotEmpty()) {
                    // The first few skipped entries plus one
                    // "+N more" line: a hostile archive can skip
                    // entries by the thousand, and the tile must
                    // not measure/draw one line per entry.
                    val skippedLines = archivePrepSkipped
                        .take(ARCHIVE_PREP_SKIPPED_SHOWN_COUNT)
                        .map { skipped ->
                            "${skipped.entryName}: " + skippedArchiveEntryText(ctx, skipped)
                        } +
                        if (archivePrepSkipped.size > ARCHIVE_PREP_SKIPPED_SHOWN_COUNT) {
                            listOf(
                                stringResource(
                                    R.string.archive_prep_skipped_more,
                                    archivePrepSkipped.size - ARCHIVE_PREP_SKIPPED_SHOWN_COUNT,
                                ),
                            )
                        } else {
                            emptyList()
                        }
                    Text(
                        skippedLines.joinToString("\n"),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                if (!archiveScanning && archiveScanRefusal == null && archiveEntries.isEmpty()) {
                    Text(
                        stringResource(R.string.batch_archive_no_files),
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
                        stringResource(
                            if (multiPickScanFailed) {
                                R.string.multi_pick_scan_failed
                            } else {
                                R.string.multi_pick_no_convertible
                            }
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }

            // A single-entry archive whose scan-time settle sniffed the
            // entry already carries its info on the entry verdict;
            // a prefix-settled entry carries none, and no banner is
            // fetched for it -- copying the whole entry just for the
            // card would duplicate the extraction the service does
            // (and the one full sniff it runs) for the job itself.
            val info = (state.ndsVerdict as? NdsVerdict.Nds)?.info
                ?: (archiveEntries.singleOrNull()?.verdict as? NdsVerdict.Nds)?.info
            // The loaded input's tile takes the pick button's place;
            // its X unloads the input and brings the button back.
            val clear = ClearAction(onClick = clearInput, enabled = !inputSwitchDisabled)
            if (inputMode == InputMode.SingleFile) {
                if (info != null) {
                    NdsPreviewCard(info, clear)
                } else {
                    GamePreviewCard(gamePreview, previewLoading, singleFileName ?: "?", clear)
                }
            } else if (inputMode == InputMode.Archive && !isBatch && info != null) {
                // A single-entry archive sniffed as an NDS title gets
                // the card (banner icon included) instead.
                NdsPreviewCard(info, clear)
            } else if (inputMode == InputMode.Archive) {
                PreviewCard(
                    title = pickedArchiveName ?: "?",
                    subtitle = when {
                        archiveScanning -> stringResource(R.string.archive_scanning)
                        archiveRefused -> ""
                        else -> pluralStringResource(R.plurals.archive_entries_inside, archiveEntryCount, archiveEntryCount)
                    },
                    icon = null,
                    reserveIconSlot = false,
                    scanning = archiveScanning,
                    clear = clear,
                )
                MetadataLine(metadata)
            } else if (inputMode == InputMode.MultiPick) {
                // Every picked file gets its own tile, grouped by
                // family like the single-file screen: the 3DS
                // games first, then the one 3DS output row, then
                // the NDS/DSi games, then the one NDS output row.
                // Files whose sniff failed sit after the NDS row;
                // skipped files (an archive, or an unsupported name)
                // close the list. Each group's row appears only
                // with its group, and each tile's X removes just
                // that file. Tiles exist only once the settle
                // scan has published its entries (scanning clears
                // in the same step), so there is no tile to remove
                // while the scan runs.
                val tileClearEnabled = !inputSwitchDisabled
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
                    key(entry.uri) {
                        MultiPickGameTile(state, entry, tileClearEnabled)
                    }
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
                    key(entry.uri) {
                        val onClear = remember(entry.uri) {
                            { state.removeMultiPickEntry(entry) }
                        }
                        val entryClear = ClearAction(
                            onClick = onClear,
                            enabled = tileClearEnabled,
                        )
                        // A multi-pick NDS verdict always carries its
                        // info (the scan builds it from the sniff
                        // result, and that is the only way a multi-pick
                        // entry is built), so every such tile is the
                        // banner card -- there is no info-less case to
                        // guard, and none may silently lose its tile
                        // (and with it the file's remove X).
                        val entryInfo = requireNotNull((entry.verdict as NdsVerdict.Nds).info)
                        NdsPreviewCard(entryInfo, entryClear)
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
                    key(entry.uri) {
                        val onClear = remember(entry.uri) {
                            { state.removeMultiPickEntry(entry) }
                        }
                        PreviewCard(
                            title = entry.name,
                            subtitle = stringResource(R.string.multi_pick_verdict_unsettled),
                            icon = null,
                            clear = ClearAction(
                                onClick = onClear,
                                enabled = tileClearEnabled,
                            ),
                        )
                    }
                }
                multiPickSkipped.forEach { skipped ->
                    key(skipped.name) {
                        val onClear = remember(skipped) {
                            { state.removeMultiPickSkipped(skipped) }
                        }
                        PreviewCard(
                            title = skipped.name,
                            subtitle = stringResource(
                                if (skipped.isArchive) {
                                    R.string.multi_pick_skipped_archive_reason
                                } else {
                                    R.string.multi_pick_skipped_unsupported_reason
                                }
                            ),
                            icon = null,
                            reserveIconSlot = false,
                            clear = ClearAction(
                                onClick = onClear,
                                enabled = tileClearEnabled,
                            ),
                        )
                    }
                }
            } else {
                MetadataLine(metadata)
            }

            if (inputMode != InputMode.None) {
                // One verdict drives the rows. A single input follows
                // isNds(): a DSiWare .cia shows the NDS row though its
                // name looks 3DS, a sniffed-not-NDS file the 3DS row.
                // A batch follows its entries' settled verdicts
                // (archive entries scanned, multi-pick files sniffed, at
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
                    if (!archiveScanning && !multiPickScanning) {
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
                        label = stringResource(R.string.format_label_3ds),
                        format = format,
                        onFormatChange = { format = it },
                        enabled = !inputSwitchDisabled,
                    )
                }
                if (showNdsRow && inputMode != InputMode.MultiPick) {
                    NdsFormatRow(
                        label = stringResource(R.string.format_label_nds),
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

                if (isBatch && inputMode == InputMode.Archive) {
                    Text(stringResource(R.string.batch_archive_output_label))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(
                            selected = !archiveGrouped,
                            onClick = { archiveGrouped = false },
                            enabled = !inputSwitchDisabled,
                            label = { Text(stringResource(R.string.batch_archive_flat)) },
                        )
                        FilterChip(
                            selected = archiveGrouped,
                            onClick = { archiveGrouped = true },
                            enabled = !inputSwitchDisabled,
                            label = { Text(stringResource(R.string.batch_archive_grouped)) },
                        )
                    }
                    Text(
                        text = if (archiveGrouped)
                            stringResource(R.string.batch_archive_grouped_help)
                        else stringResource(R.string.batch_archive_flat_help),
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
                // A batch archive stacks both format rows and the archive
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
                    StatusLogPanel(state, Modifier.weight(1f))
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
                    StatusLogPanel(state, Modifier.weight(1f))
                }
            }
        }
        JobActionBar(
            state = state,
            isBatch = isBatch,
            actionLabel = actionLabel,
            singleDetecting = singleDetecting,
            singleUnsettled = singleUnsettled,
            canStart = canStart,
            inputSwitchDisabled = inputSwitchDisabled,
            launchPicker = launchPicker,
            startAction = startAction,
            onStopTap = { showStopDialog = true },
        )
        }
    }

    // The stop dialog belongs to a running job only: clear its
    // flag when the job ends, so it cannot stay open over the
    // finished bar (Stop would call cancel() on a finished job)
    // or reappear when the next job starts.
    LaunchedEffect(inputSwitchDisabled) {
        if (!inputSwitchDisabled) showStopDialog = false
    }

    if (showStopDialog && inputSwitchDisabled) {
        AlertDialog(
            onDismissRequest = { showStopDialog = false },
            title = { Text(stringResource(R.string.stop_decrypting_title)) },
            confirmButton = {
                TextButton(onClick = {
                    showStopDialog = false
                    if (preparingBatch) runningJob?.cancel() else service?.cancel()
                }) { Text(stringResource(R.string.stop_action)) }
            },
            dismissButton = {
                TextButton(onClick = { showStopDialog = false }) {
                    Text(stringResource(R.string.keep_going))
                }
            },
        )
    }

    pendingLowSpace?.let { warn ->
        AlertDialog(
            onDismissRequest = { state.dismissLowSpaceWarning() },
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
                TextButton(onClick = { state.dismissLowSpaceWarning() }) {
                    Text(stringResource(R.string.space_low_cancel))
                }
            },
        )
    }

    // The single-file sniff + preview run in the state
    // (startSingleSniff, launched at install and on retry), not
    // in an effect here: a settled file must not be re-sniffed
    // just because this screen left composition and returned.

    // The multi-pick tiles' 3DS previews, fetched off the main
    // thread a few at a time and cached per file in state (see
    // loadMultiPickPreviews); keyed on the entry list so a
    // settled scan or a removal starts exactly the missing
    // fetches, and recomposition alone starts none.
    LaunchedEffect(multiPickEntries, state.inputGeneration) {
        if (inputMode == InputMode.MultiPick) {
            state.loadMultiPickPreviews()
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
        // Forward only: the name lookup and install run on
        // IO in the state (acceptPickedUris), generation-guarded.
        incomingUriState.value = null
        state.acceptPickedUris(listOf(uri), R.string.incoming_unsupported)
    }
}

// Mirror a service job into DecryptUiState: the single-file
// fields, the batch log lines (pulled from the service's
// append-only BatchLog by cursor whenever its conflated version
// flow moves -- however many lines that spans, and catching up
// lines emitted while this screen was in Settings/About), the
// running-batch snapshot the action bar reads, and a finished
// batch's results/cancel, so all of it survives leaving this
// composition and the finished service's destruction alike.
// Keyed on the service state (a StateFlow, so a fresh bind
// replays its current value and re-attaches here).
//
// Ownership: a Running job is always adopted (inputSwitchDisabled
// blocks any new input while it runs, so it cannot be stale), and
// loads its log. A held Done/Cancelled is mirrored only for a job
// this state launched or adopted while running (singleJob /
// batchJob); after resetForNewInput clears those flags a held
// terminal state must not resurrect onto the new input. There is
// deliberately no adoption for a finished job when no input is
// loaded: a finished job stopSelf'd its service, so a fresh bind
// reads the new instance's Idle, never that Done -- such a
// branch could never run. Its display, when this state launched
// it, is already in the mirrors above.
@Composable
private fun ServiceMirror(service: DecryptionService?, state: DecryptUiState) {
    val ctx = LocalContext.current
    val bs = service?.state?.collectAsState()?.value
    val jobLog = service?.batchLog?.collectAsState()?.value
    val logVersion = jobLog?.version?.collectAsState()?.value ?: 0
    LaunchedEffect(bs, jobLog, logVersion) {
        state.jobRunning = bs is BatchState.Running
        state.runningBatch = bs as? BatchState.Running
        val bs = bs ?: return@LaunchedEffect
        val isBatchJob = when (bs) {
            is BatchState.Running -> bs.total > 1
            is BatchState.Done -> bs.results.size > 1
            is BatchState.Cancelled -> bs.total > 1
            BatchState.Idle -> false
        }
        if (bs is BatchState.Running && isBatchJob) state.batchJob = true
        val ownsJob = when (bs) {
            is BatchState.Running -> true
            is BatchState.Done -> if (isBatchJob) state.batchJob else state.singleJob
            is BatchState.Cancelled -> if (bs.total > 1) state.batchJob else state.singleJob
            BatchState.Idle -> false
        }
        // Catch the log mirrors up first (cursor reads, a no-op
        // when already current), so terminal branches below see
        // every line -- including ones emitted between the last
        // Running pass and this Done/Cancelled.
        if (ownsJob && jobLog != null) {
            if (isBatchJob) {
                state.catchUpBatchLog(jobLog)
            } else {
                state.catchUpSingleLog(jobLog)
            }
        }
        when (bs) {
            is BatchState.Running -> {
                if (isBatchJob || bs.total != 1) return@LaunchedEffect
                state.singleJob = true
                state.isRunning = true
                // Adopt the launched format too: a job adopted
                // after relaunch never went through a launch
                // here, so without this the fallback warning
                // below would read the Cia default until Done.
                state.requestedFormat = bs.requestedFormat
                state.percent = bs.currentPercent
                if (bs.statusMessage.isNotEmpty()) state.status = bs.statusMessage
                state.metadata = bs.currentMetadata
            }
            is BatchState.Done -> {
                if (isBatchJob) {
                    if (!state.batchJob) return@LaunchedEffect
                    state.finishedBatchResults = bs.results
                    state.batchCancelled = false
                    state.isRunning = false
                    return@LaunchedEffect
                }
                if (!state.singleJob) return@LaunchedEffect
                val r = bs.results.singleOrNull() ?: return@LaunchedEffect
                state.requestedFormat = bs.requestedFormat
                state.isRunning = false
                state.lastResult = r.result
                state.metadata = r.metadata
                // The item's one log copy lives in the BatchLog
                // section; the catch-up above already mirrored it
                // incrementally, this makes the finished body exact.
                if (jobLog != null && jobLog.sectionCount > 0) {
                    state.replaceLogBody(jobLog.itemBodyLines(0))
                    state.mirroredSingleLog = jobLog
                    state.singleLogSeen = jobLog.bodySize(0)
                    state.singleLogSeenEvictions = jobLog.evictions
                }
                state.status = when (val result = r.result) {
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
            is BatchState.Cancelled -> {
                if (bs.total > 1) {
                    if (!state.batchJob) return@LaunchedEffect
                    state.batchCancelled = true
                    state.finishedBatchResults = null
                    state.isRunning = false
                    return@LaunchedEffect
                }
                if (!state.singleJob) return@LaunchedEffect
                state.isRunning = false
                state.lastResult = DecryptResult.Cancelled
                state.status = ctx.getString(R.string.single_cancelled)
                // The catch-up above already mirrored the log up
                // to the cancel (BatchState.Cancelled carries no
                // log copy); only the cancelled line is added here.
                val cancelledLine = ctx.getString(R.string.log_cancelled_by_user)
                if (state.logLines.lastOrNull() != cancelledLine) {
                    state.logLines += cancelledLine
                    state.mirroredLogSize += 1
                }
            }
            BatchState.Idle -> {}
        }
    }
}

// The status line over the log panel, reading only DecryptUiState
// mirrors: a leaf, so log ticks recompose it without touching the
// controls (tiles included) beside it. A multi-item job renders
// the batch view even when this state has no batch input loaded
// (relaunched while a batch runs or after it ended, while this
// state launched it); a finished batch renders from the mirrors
// above, so it is still here after a Settings/About round-trip
// destroyed the service that produced it.
@Composable
private fun StatusLogPanel(state: DecryptUiState, modifier: Modifier = Modifier) {
    val batchJobView = state.batchJob ||
        ((state.runningBatch?.total ?: 0) > 1)
    if (batchJobView) {
        if (state.runningBatch == null && state.status.isNotEmpty()) {
            Text(
                text = state.status,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
        }
        // The mirrored whole-batch log (header, one section per
        // item, the summary at the end); the session-header
        // logLines only stand in before the first catch-up lands.
        val batchLines = state.batchLogLines.ifEmpty { state.logLines }
        LogPanel(
            lines = batchLines,
            listState = state.logListState,
            previousSize = state.logPreviousSize,
            modifier = modifier,
        )
    } else {
        // The single-mode status line, as in the batch branch
        // above: while running the pill carries it, and once
        // finished it is the only place the outcome wording
        // (incl. launch failures no log line covers) reaches
        // the screen.
        if (!state.isRunning && state.status.isNotEmpty()) {
            Text(
                text = state.status,
                style = MaterialTheme.typography.bodySmall,
                color = when (state.lastResult) {
                    is DecryptResult.Failure -> MaterialTheme.colorScheme.error
                    is DecryptResult.AlreadyDecrypted -> MaterialTheme.colorScheme.tertiary
                    else -> MaterialTheme.colorScheme.onSurfaceVariant
                },
            )
        }
        LogPanel(
            lines = state.logLines,
            listState = state.logListState,
            previousSize = state.logPreviousSize,
            modifier = modifier,
        )
    }
}

// The bar along the bottom: the start button and the progress in
// one. Tap it to start, it fills while the job runs and says how
// the job ended; tapping it while a job runs (or while a batch is
// being prepared) asks first (onStopTap). A leaf reading only
// DecryptUiState mirrors, so a progress tick recomposes this bar
// alone. A finished batch (finishedBatchResults) shows its
// summary bar instead of re-arming the start button for the same
// input; resetForNewInput clearing the mirror is what re-arms it.
@Composable
private fun JobActionBar(
    state: DecryptUiState,
    isBatch: Boolean,
    actionLabel: String,
    singleDetecting: Boolean,
    singleUnsettled: Boolean,
    canStart: Boolean,
    inputSwitchDisabled: Boolean,
    launchPicker: () -> Unit,
    startAction: () -> Unit,
    onStopTap: () -> Unit,
) {
    val bs = state.runningBatch
    val scheme = MaterialTheme.colorScheme
    val stopLabel = stringResource(R.string.stop_decrypting)
    val tapToStop = stringResource(R.string.tap_to_stop)
    val pill: ProgressPillState = when {
        bs != null -> ProgressPillState(
            fill = ((bs.index + bs.currentPercent.coerceIn(0, 100) / 100f) / bs.total.coerceAtLeast(1)),
            fillColor = scheme.primary,
            label = stringResource(
                R.string.batch_running,
                bs.index + 1, bs.total, bs.currentPercent, bs.currentName,
            ),
            trailingHint = tapToStop,
            onClick = onStopTap,
            onClickLabel = stopLabel,
        )
        state.preparingBatch -> ProgressPillState(
            fill = 0f,
            fillColor = scheme.primary,
            label = stringResource(R.string.batch_preparing),
            trailingHint = tapToStop,
            onClick = onStopTap,
            onClickLabel = stopLabel,
        )
        state.isRunning -> ProgressPillState(
            fill = state.percent.coerceIn(0, 100) / 100f,
            fillColor = scheme.primary,
            label = (if (state.status.isNotEmpty()) {
                stringResource(R.string.progress_percent_status, state.percent, state.status)
            } else {
                stringResource(R.string.progress_percent, state.percent)
            }),
            trailingHint = tapToStop,
            onClick = onStopTap,
            onClickLabel = stopLabel,
        )
        state.finishedBatchResults != null -> {
            val results = state.finishedBatchResults!!
            val ok = results.count { it.result is DecryptResult.Success }
            val skipped = results.count { it.result is DecryptResult.AlreadyDecrypted }
            val failed = results.count { it.result is DecryptResult.Failure }
            ProgressPillState(
                fill = 1f,
                fillColor = if (failed > 0) scheme.error else scheme.primary,
                label = stringResource(R.string.batch_done_summary, ok, skipped, failed),
            )
        }
        state.batchCancelled ->
            ProgressPillState(1f, scheme.onSurfaceVariant, stringResource(R.string.progress_cancelled))
        !isBatch && state.lastResult is DecryptResult.Success ->
            ProgressPillState(1f, scheme.primary, stringResource(R.string.progress_done))
        !isBatch && state.lastResult is DecryptResult.AlreadyDecrypted ->
            ProgressPillState(1f, scheme.tertiary, stringResource(R.string.already_decrypted))
        !isBatch && state.lastResult is DecryptResult.Cancelled ->
            ProgressPillState(1f, scheme.onSurfaceVariant, stringResource(R.string.progress_cancelled))
        !isBatch && state.lastResult is DecryptResult.Failure ->
            ProgressPillState(1f, scheme.error, stringResource(R.string.progress_failed))
        state.inputMode == InputMode.None -> ProgressPillState(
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
    ProgressPill(pill, modifier = Modifier.fillMaxWidth())
}

// One multi-pick 3DS tile: reads its own preview from the state's
// maps, so one file's preview landing recomposes only its tile,
// and a service tick recomposes none of them (the maps are not
// touched by job state, and the clear callback is remembered).
@Composable
private fun MultiPickGameTile(
    state: DecryptUiState,
    entry: MultiPickEntryInfo,
    clearEnabled: Boolean,
) {
    val onClear = remember(entry.uri) { { state.removeMultiPickEntry(entry) } }
    GamePreviewCard(
        preview = state.multiPickPreviews[entry.uri],
        loading = state.multiPickPreviewLoading[entry.uri] == true,
        fileName = entry.name,
        clear = ClearAction(onClick = onClear, enabled = clearEnabled),
    )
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
    // A scan progress bar along the tile's bottom edge, inside
    // the card: the archive tile's scanning state, never a loose
    // line above the tile.
    scanning: Boolean = false,
    clear: ClearAction? = null,
) {
    // Wrapped once per distinct bitmap: asImageBitmap() per
    // recomposition would re-wrap every tile icon on each tick.
    val imageBitmap = remember(icon) { icon?.asImageBitmap() }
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
                    if (imageBitmap != null) {
                        // Low is the bitmap Image default (the 3DS
                        // card); the NDS card passes None for sharp
                        // 32x32 banner pixels.
                        Image(
                            bitmap = imageBitmap,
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
        if (scanning) {
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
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
    val title = preview?.name
        ?: preview?.titleId?.takeIf { it.isNotBlank() }
        ?: fileName
    PreviewCard(
        title = title,
        // The titleId the title fell back to is not repeated in
        // the subtitle under itself.
        subtitle = titleSubtitleParts(
            preview?.kind,
            preview?.version,
            preview?.titleId?.takeIf { it.isNotBlank() && it != title },
        ).joinToString("  ·  "),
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
    val title = info.bannerTitle.takeIf { it.isNotBlank() }
        ?: info.title.takeIf { it.isNotBlank() }
        ?: info.gamecode.takeIf { it.isNotBlank() }
        ?: stringResource(R.string.nds_preview_unknown_title)
    PreviewCard(
        title = title,
        subtitle = buildList {
            // Not repeated when it already is the title.
            if (info.gamecode != title) {
                info.gamecode.takeIf { it.isNotBlank() }?.let { add(it) }
            }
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
// A data class so a tile's params compare equal across
// recompositions (with a remembered onClick): without equality
// every service tick would recompose and re-wrap every tile.
private data class ClearAction(val onClick: () -> Unit, val enabled: Boolean)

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
// copy is needed the way an archive entry's is. Batch prep's retry of an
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

// A start cleared by the ViewModel's async space check (or a
// finished batch prep) that the composable must perform with its
// current notification launcher and bound service: handing a
// composition lambda or a tap-time service into a viewModelScope
// coroutine would call them after an async gap, when the launcher
// may be unregistered and the service destroyed. The composable
// consumes the event synchronously (see the pendingStart effect).
sealed interface PendingStart {
    // inputBytes is the size the space check already charged.
    data class Single(val output: Uri, val inputBytes: Long) : PendingStart
    data class BatchTree(val template: String, val tree: Uri) : PendingStart
    data class PreparedBatch(
        val items: List<BatchItem>,
        val format: OutputFormat,
        val ndsFormat: NdsOutputFormat,
    ) : PendingStart
}

private fun lowSpaceLogLine(inputBytes: Long, neededBytes: Long, availableBytes: Long): String =
    "space preflight failed: inputBytes=$inputBytes neededBytes=$neededBytes availableBytes=$availableBytes"

private const val TAG = "cia3ds-ui"

// How many prep-skipped entries the archive tile lists (and the
// prep log names) before collapsing the rest into one "+N more"
// line: an archive of up to MAX_ARCHIVE_ENTRIES corrupt entries
// must not become thousands of lines of tile text.
private const val ARCHIVE_PREP_SKIPPED_SHOWN_COUNT = 3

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
        IconButton(onClick = { showHelp = true }) {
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

