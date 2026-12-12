package io.github.cia3ds.service

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.documentfile.provider.DocumentFile
import io.github.cia3ds.R
import io.github.cia3ds.jni.ActualFormat
import io.github.cia3ds.jni.Cia3ds
import io.github.cia3ds.jni.DecryptMetadata
import io.github.cia3ds.jni.DecryptResult
import io.github.cia3ds.jni.DecryptUpdate
import io.github.cia3ds.jni.NdsOutputFormat
import io.github.cia3ds.jni.OutputFormat
import io.github.cia3ds.jni.NdsSniffResult
import io.github.cia3ds.jni.NdsVerdict
import io.github.cia3ds.ui.MainActivity
import io.github.cia3ds.util.ArchiveExtract
import io.github.cia3ds.util.ArchiveKind
import io.github.cia3ds.util.LogStream
import io.github.cia3ds.util.SessionInfo
import io.github.cia3ds.util.SpaceCheckResult
import io.github.cia3ds.util.SpaceVolumes
import io.github.cia3ds.util.StagedArchiveSession
import io.github.cia3ds.util.sweepArchiveTmpDir
import io.github.cia3ds.util.archiveRefusalText
import io.github.cia3ds.util.extractArchiveEntryToTemp
import io.github.cia3ds.util.inputExtensionOf
import io.github.cia3ds.util.resolveSpaceVolumes
import io.github.cia3ds.util.spaceChargeBytes
import io.github.cia3ds.util.spaceFlagsForVerdict
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class DecryptionService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile private var batchJob: Job? = null
    @Volatile private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder = LocalBinder()

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_CANCEL) {
            cancel()
            return START_NOT_STICKY
        }
        // startForegroundService imposes a ~5 s deadline: enter the
        // foreground here, not in the binder call behind it, whose
        // active-job guard could return without ever calling
        // startForeground. The placeholder counts are replaced by
        // startBatch's own startForeground call right behind this
        // one; a job already running is in the foreground already.
        if (batchJob == null) {
            try {
                startForegroundCompat(1, 0, 0)
            } catch (e: Exception) {
                // Entering the foreground failed here; the binder
                // call behind it surfaces that as a failed job.
                android.util.Log.e(TAG, "startForeground on start failed", e)
            }
        }
        return START_NOT_STICKY
    }

    // Android 15 caps dataSync foreground-service time (6 h per
    // app per day at targetSdk 35); when the budget is spent the
    // system calls this and expects the service to stop. Cancel
    // the job so its completion path cleans up and leaves the
    // foreground, then stop being a started service.
    override fun onTimeout(startId: Int, type: Int) {
        super.onTimeout(startId, type)
        android.util.Log.w(TAG, "dataSync time limit reached; cancelling job")
        LogStream.append("${getString(R.string.error_fg_limit)}; cancelling job")
        cancel()
        stopForegroundCompat()
        stopSelf(startId)
    }

    inner class LocalBinder : android.os.Binder() {
        val service: DecryptionService get() = this@DecryptionService
    }

    private val _state = MutableStateFlow<BatchState>(BatchState.Idle)
    val state: StateFlow<BatchState> = _state.asStateFlow()

    // The current/last job's append-only log, outside the per-tick
    // BatchState above: set once when a job creates its BatchLog
    // and read incrementally (by cursor, on its conflated version
    // flow) by the UI mirror. A progress publish therefore never
    // copies the log, and a finished job's log stays readable
    // until the next job replaces it.
    private val _batchLog = MutableStateFlow<BatchLog?>(null)
    val batchLog: StateFlow<BatchLog?> = _batchLog.asStateFlow()

    // One job model: every decrypt is a list of items here -- a
    // batch is many archive entries, a single decrypt (file or
    // single archive entry) is a one-item list -- so every job runs in this
    // foreground service and keeps running in the background.
    // The outcome of a startBatch call, handed back to the binder
    // caller: Started means the service owns these items from
    // here; Busy
    // and StartFailed are refusals -- no job was started for these
    // items, so the caller still owns their prep-created outputs
    // and must take them back and tell the user. The service
    // publishes the failed Done itself on StartFailed, but does not
    // delete the outputs there: startBatch runs on the caller's
    // (main) thread, each delete is a DocumentsProvider binder
    // call, and the caller already takes them back on either
    // refusal (on IO). Returning Unit here would drop the request
    // silently: the caller could neither clean up nor say
    // anything.
    fun startBatch(items: List<BatchItem>, format: OutputFormat, ndsFormat: NdsOutputFormat = NdsOutputFormat.Nds): BatchStart {
        // Refuse while a batch collector has not finished (batchJob
        // is non-null from launch until its finally clears it: a
        // cancelled job is no longer active but still owns the
        // state, log and foreground cleanup) and while the engine's
        // native call is still finishing after its collector
        // completed (see the finally at the end of the job): a
        // second loop started then would share the log, the state
        // flow and the work directory with the finishing call. The
        // busy refusal stops the placeholder foreground
        // onStartCommand just started; no collector owns it then.
        // The running-job refusal must not stop it: the job will.
        if (batchJob != null) return BatchStart.Busy
        if (runCatching { Cia3ds.get(this).isNativeBusy }.getOrDefault(false)) {
            stopForegroundCompat()
            stopSelf()
            return BatchStart.Busy
        }
        try {
            startForegroundCompat(items.size, 0, 0)
        } catch (e: Exception) {
            // Could not enter the foreground (background-start
            // limits, OEM kills, ...): surface it as a failed job
            // the UI can show instead of crashing on startForeground.
            // The cause stays in the log; the Android 15 daily
            // budget has its own path in onTimeout.
            android.util.Log.e(TAG, "startForeground failed", e)
            // No job will run for these items. The prep-created
            // outputs stay the caller's to take back on this
            // refusal (see the startBatch doc): deleting them here
            // would run provider binder deletes on the caller's
            // main thread, and the caller does it on IO anyway.
            val msg = getString(R.string.error_service_start_failed)
            val failedResults = items.map { BatchResult(it.displayName, DecryptResult.Failure(msg)) }
            val batchLog = BatchLog(SessionInfo.header(), MAX_PER_FILE_LOG)
            batchLog.finish(failedResults, { ok, skipped, failed ->
                getString(R.string.batch_done_summary, ok, skipped, failed)
            })
            _batchLog.value = batchLog
            _state.value = BatchState.Done(failedResults, format, ndsFormat)
            stopSelf()
            return BatchStart.StartFailed
        }
        // Hold the CPU for the job: a foreground service alone does
        // not stop the device suspending with the screen off, which
        // would freeze a long batch mid-item. Released when the job
        // completes (or in onDestroy).
        val lock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "$TAG:batch")
        lock.setReferenceCounted(false)
        lock.acquire(WAKE_LOCK_TIMEOUT_MS)
        wakeLock = lock
        _state.value = BatchState.Running(
            0, items.size, "", emptyList(),
            requestedFormat = format,
            requestedNdsFormat = ndsFormat,
        )
        // Items whose result has landed, counted outside the job
        // body so the completion backstop below can tell (for a
        // job cancelled before its body ever ran) how many leading
        // outputs are already settled and take back only the rest.
        val completedCount = AtomicInteger(0)
        val job = scope.launch(start = CoroutineStart.LAZY) {
            val thisJob = coroutineContext[Job]!!
            // The job's one staged archive copy: the pick's own
            // session when its items carry one (the stage its scan
            // and prep already made, deleted here at job end --
            // the pick's later close on reset is then a no-op),
            // else a fresh one for this job alone.
            val stagedSession = (items.firstNotNullOfOrNull { item ->
                (item.source as? BatchSource.ArchiveEntry)?.session
            }) ?: StagedArchiveSession()
            // The job's pending staged-copy charge, held here: an
            // archive item that passes its pre-extract check with
            // the charge still pending consumes it (its extraction
            // then stages, or finds the pick's stage already made);
            // one that fails that check before extracting -- or an
            // extract that fails before any stage exists -- leaves
            // it pending for the next archive item, instead of a
            // prep-time stamp on the first created item losing it.
            var pendingStagedBytes = 0L
            val engine = try {
                Cia3ds.get(this@DecryptionService)
            } catch (t: Throwable) {
                android.util.Log.e(TAG, "Cia3ds.get failed", t)
                val failure = DecryptResult.Failure(t.message ?: "load failed")
                val failedResults = items.map { BatchResult(it.displayName, failure) }
                val batchLog = BatchLog(SessionInfo.header(), MAX_PER_FILE_LOG)
                batchLog.append("ERR: failed to load native engine: ${t.message}")
                val summary = batchLog.finish(failedResults, { ok, skipped, failed ->
                    getString(R.string.batch_done_summary, ok, skipped, failed)
                })
                LogStream.start(this@DecryptionService)
                LogStream.append("ERR: failed to load native engine: ${t.message}")
                summary.forEach { LogStream.append(it) }
                LogStream.stop()
                // Nothing ran for any item: take back every
                // prep-created output.
                items.forEach { deleteOutput(it) }
                _batchLog.value = batchLog
                _state.value = BatchState.Done(failedResults, format, ndsFormat)
                stopForegroundCompat()
                postDoneNotification(failedResults)
                stopSelf()
                // The job ends here without running: its staged
                // copy ends with it (the pick's own close on a
                // later reset is then a no-op).
                stagedSession.close()
                return@launch
            }
            val tmpRoot = cacheDir.resolve("cia3ds-archive-tmp").apply { mkdirs() }
            // Sweep temps orphaned by a process death mid-job,
            // which nothing else deletes. Everything present is
            // stale here: startBatch's guards mean no batch or
            // native job is active, and pick-time entry temps are
            // deleted by their own finally before the batch they
            // feed can start. The one exception spared is this
            // job's own staged copy when the pick handed its
            // session in: the stage is live, not orphaned. (A new
            // archive scan sweeps the same dir at pick time; this
            // is the backstop for a job started from a pick whose
            // process died after the scan.)
            sweepArchiveTmpDir(this@DecryptionService, stagedSession.stagedFiles())
            val results = mutableListOf<BatchResult>()
            var failed = 0
            val batchLog = BatchLog(SessionInfo.header(), MAX_PER_FILE_LOG)
            // The single view's format/trim fallback notices, per
            // item, shared by the finished and unexpected-failure
            // summaries below: a batch success saved as .cia instead
            // of the requested rebuild format, or saved untrimmed,
            // must not read as plain ok in the summary. Same
            // conditions as FormatFallbackWarning in the UI.
            val fallbackLine: (BatchResult) -> List<String> = { r ->
                if (r.result !is DecryptResult.Success) {
                    emptyList()
                } else {
                    buildList {
                        if (r.metadata.actualFormat == ActualFormat.Cia &&
                            format.useNcsdRebuild
                        ) {
                            add(getString(R.string.single_format_fallback, format.extension))
                        }
                        if (r.metadata.trimFallback) {
                            add(getString(R.string.single_trim_fallback))
                        }
                    }
                }
            }
            _batchLog.value = batchLog
            LogStream.start(this@DecryptionService)
            LogStream.append("== batch start: ${items.size} item(s) ==")
            // The job's one staged archive copy (stagedSession,
            // above): a pipe-backed archive is staged once for
            // the pick and every extraction reads it, instead of
            // a fresh whole-archive copy per item. Deleted in the
            // finally below, on every exit including cancellation.
            try {
                items.forEachIndexed { index, item ->
                    ensureActive()
                    LogStream.append("")
                    LogStream.append("== ${index + 1}/${items.size} ${item.displayName} ==")
                    batchLog.beginItem(index, items.size, item.displayName)
                    // The item's lines live only in batchLog's
                    // section for this item: addLog appends there
                    // (O(1), no publish, no second copy anywhere --
                    // BatchResult carries no log copy). publish()
                    // carries no log either: progress, metadata and
                    // status only, so a tick copies at most the
                    // finished-results list, never lines. The UI
                    // mirror pulls new lines from batchLog by
                    // cursor whenever its (conflated) version flow
                    // moves, so a burst of engine lines is one
                    // catch-up read, not one publish per line.
                    fun addLog(line: String) {
                        batchLog.append(line)
                    }
                    var currentPercent = 0
                    var currentStatus = ""
                    var lastNotifiedPercent = 0
                    var currentMetadata = DecryptMetadata()
                    fun publish() {
                        // A cancelled job must never resurrect Running:
                        // cancel() leaves the state to this job's own
                        // completion below, and late progress/log emits
                        // from a native call that is finishing under the
                        // NonCancellable shield land here first.
                        if (!thisJob.isActive) return
                        _state.value = BatchState.Running(
                            index = index,
                            total = items.size,
                            currentName = item.displayName,
                            finishedSoFar = results.toList(),
                            currentPercent = currentPercent,
                            currentMetadata = currentMetadata,
                            statusMessage = currentStatus,
                            requestedFormat = format,
                            requestedNdsFormat = ndsFormat,
                        )
                    }
                    publish()
                    updateNotification(items.size, index, failed)

                    // The one low-space failure construction, used by
                    // the pre-extract, pre-sniff and post-sniff checks
                    // alike: log lines recorded, Failure built.
                    fun lowSpaceFailure(needed: Long, available: Long): DecryptResult {
                        val err = lowSpaceLogLine(item.inputSizeBytes, needed, available)
                        android.util.Log.e(TAG, err)
                        addLog("ERR: $err")
                        LogStream.append("ERR: $err")
                        publish()
                        return DecryptResult.Failure(
                            getString(
                                R.string.space_low_error,
                                io.github.cia3ds.util.formatBytes(item.inputSizeBytes),
                                io.github.cia3ds.util.formatBytes(needed),
                                io.github.cia3ds.util.formatBytes(available),
                            )
                        )
                    }

                    // The one charge for this item, at every phase
                    // (pre-extract, pre-sniff, post-sniff): the
                    // verdict that phase is judging -- the
                    // prep-settled one before the sniff, the sniffed
                    // one after it -- through spaceFlagsForVerdict.
                    // fromArchive only at the pre-extract charge:
                    // once the temp exists its bytes are already out
                    // of the free total. The staged copy a
                    // pipe-backed archive needed also rides that
                    // pre-extract charge, as the job's pending
                    // charge (pendingStagedBytes): charged on the
                    // first archive item that actually reaches
                    // extraction, cleared once the session holds
                    // the stage, and carried over items that fail
                    // before extracting.
                    fun spaceCharge(
                        verdict: NdsVerdict,
                        fromArchive: Boolean,
                        stagedArchiveBytes: Long = 0L,
                    ): Pair<Long, Long> {
                        val (isNds, isTwlCia) = spaceFlagsForVerdict(verdict, item.isCia)
                        return spaceChargeBytes(
                            item.inputSizeBytes,
                            isNds = isNds,
                            isTwlCia = isTwlCia,
                            fromArchive = fromArchive,
                            threeDsRomName = item.isThreeDsRom,
                            useNcsdRebuild = format.useNcsdRebuild,
                            stagedArchiveBytes = stagedArchiveBytes,
                        )
                    }

                    // The one volume resolution for this item,
                    // taken lazily at its first space check and
                    // reused by the pre-extract, pre-sniff and
                    // post-sniff checks alike: resolving the cache
                    // and the output's volumes (StatFs, provider
                    // queries, an fd open) is the expensive part
                    // and cannot change between phases -- only the
                    // charge drawn on them does. The one change: an
                    // archive extraction writes its temp into the cache
                    // volume, so the snapshot is dropped after a
                    // successful extract (see runItem) and the next
                    // check re-resolves against fresh free space.
                    var spaceVolumes: SpaceVolumes? = null
                    fun checkSpace(cacheNeededBytes: Long, destNeededBytes: Long): SpaceCheckResult {
                        val volumes = spaceVolumes
                            ?: resolveSpaceVolumes(this@DecryptionService, item.output)
                                .also { spaceVolumes = it }
                        return volumes.checkFreeSpace(cacheNeededBytes, destNeededBytes)
                    }

                    var tempFile: java.io.File? = null
                    // One item, producing its result: every early exit
                    // (pre-extract space, extract failure) returns a
                    // result here and falls through to the shared
                    // completion tail below, so the take-back, the
                    // result recording, the log-file line and the
                    // trailing ensureActive exist exactly once.
                    suspend fun runItem(): DecryptResult {
                        val inputUri: Uri = when (val src = item.source) {
                            is BatchSource.Direct -> src.uri
                            is BatchSource.ArchiveEntry -> {
                                // Charge the full archive peak (the
                                // extracted temp in cache included,
                                // as the UI's peak preflight does,
                                // plus the job's pending staged-copy
                                // charge while its session holds no
                                // stage yet) before writing any of
                                // it. The temp
                                // lands in cache, so without this a
                                // job started past a low-space
                                // warning -- or started just before
                                // the disk filled -- would write
                                // gigabytes into cache until ENOSPC
                                // and report only a generic extract
                                // failure. A session already holding
                                // the stage (the pick staged it)
                                // needs no charge: its bytes are
                                // already out of the free total.
                                pendingStagedBytes = maxOf(
                                    pendingStagedBytes,
                                    item.stagedArchiveBytes,
                                )
                                val stagedCharge =
                                    if (stagedSession.stagedBytesFor(src.archiveUri) > 0L) {
                                        0L
                                    } else {
                                        pendingStagedBytes
                                    }
                                val (preExtractCacheBytes, preExtractDestBytes) =
                                    spaceCharge(item.verdict, fromArchive = true, stagedArchiveBytes = stagedCharge)
                                val preExtractLow = checkSpace(
                                    preExtractCacheBytes,
                                    preExtractDestBytes,
                                ) as? SpaceCheckResult.Low
                                if (preExtractLow != null) {
                                    return lowSpaceFailure(
                                        preExtractLow.needed,
                                        preExtractLow.available,
                                    )
                                }
                                addLog("extracting ${src.entryName} from archive…")
                                LogStream.append("extracting ${src.entryName} from archive…")
                                publish()
                                val extracted = extractArchiveEntryToTemp(
                                    this@DecryptionService, src.archiveUri, src.archiveName,
                                    src.entryIndex, src.entryName, item.inputSizeBytes, tmpRoot,
                                    kind = src.kind, session = stagedSession,
                                )
                                // The stage now exists: the pending
                                // charge is spent. An extract that
                                // failed before staging anything
                                // leaves it pending for the next
                                // archive item.
                                if (stagedSession.stagedBytesFor(src.archiveUri) > 0L) {
                                    pendingStagedBytes = 0L
                                }
                                // Take ownership of the temp before
                                // the next cancellation point: a
                                // cancel during extraction deletes
                                // the temp inside extractArchiveEntryToTemp
                                // and throws, while one landing after
                                // it returns is seen at the
                                // ensureActive below, where the
                                // per-item finally must already see
                                // the file to delete it.
                                if (extracted is ArchiveExtract.Extracted) {
                                    tempFile = extracted.file
                                }
                                ensureActive()
                                if (extracted is ArchiveExtract.Refused) {
                                    // The extract-time twin of the
                                    // scan refusals: the same plain
                                    // message (with its figures, for
                                    // a too-large dictionary) instead
                                    // of one generic extract failure.
                                    val msg = archiveRefusalText(
                                        this@DecryptionService, extracted.reason,
                                        extracted.neededBytes, extracted.limitBytes,
                                    )
                                    val err = "archive extract refused for ${src.entryName}: $msg"
                                    android.util.Log.e(TAG, err)
                                    addLog("ERR: $err")
                                    LogStream.append("ERR: $err")
                                    publish()
                                    return DecryptResult.Failure(msg)
                                }
                                val tmp = (extracted as ArchiveExtract.Extracted).file
                                // The extraction just wrote the temp
                                // into the cache volume: the volumes
                                // snapshot taken for the pre-extract
                                // check overstates free space by the
                                // temp's size from here on. Drop it so
                                // the pre-sniff check re-resolves fresh
                                // free space (the destination side is
                                // re-resolved with it, one StatFs).
                                spaceVolumes = null
                                Uri.fromFile(tmp)
                            }
                        }
                        // An item whose verdict already carries the
                        // pick-time (or prep-time) NdsInfo reuses it
                        // here: re-sniffing would extract and verify
                        // a DSiWare CIA a second time just to re-derive
                        // the same ops, and nativeProcessNds gates the
                        // input itself (its 20/22/23/24 rejects) before
                        // transforming it. Only an item settled by
                        // prefix alone (Nds with no info) or still
                        // Unknown is sniffed here, authoritatively,
                        // whatever the prep-settled verdict said: the
                        // sniff reads a file already on disk and
                        // supplies the info the NDS dispatch needs. A
                        // failed sniff fails this item below instead
                        // of silently routing an NDS item to the 3DS
                        // engine.
                        // Space before the sniff: when the sniff does
                        // run on a DSiWare CIA it stages the CIA and
                        // extracts its SRL (native/jni/nds_jni.cpp
                        // extract_twl_srl), so charge the full job
                        // peak first -- on the hint (an unsettled .cia
                        // as DSiWare, its worst case). The exact check
                        // on the sniffed info below still gates the
                        // engine itself.
                        var preSniffCharge: Pair<Long, Long>? = null
                        var preSniffResult: SpaceCheckResult? = null
                        if (item.verdict != NdsVerdict.NotNds) {
                            val charge = spaceCharge(item.verdict, fromArchive = false)
                            preSniffCharge = charge
                            preSniffResult = checkSpace(charge.first, charge.second)
                        }
                        val preSniffLow = preSniffResult as? SpaceCheckResult.Low
                        val carriedInfo = (item.verdict as? NdsVerdict.Nds)?.info
                        val sniffResult: NdsSniffResult? =
                            if (preSniffLow != null || carriedInfo != null) {
                                null
                            } else if (item.verdict != NdsVerdict.NotNds) {
                                engine.ndsInfo(inputUri)
                            } else {
                                null
                            }
                        ensureActive()
                        val sniffedInfo = carriedInfo ?: (sniffResult as? NdsSniffResult.Nds)?.info
                        // The one engine API the single-file UI uses:
                        // collect its Flow here too, so the typed
                        // DecryptMetadata the engine already produces
                        // lands on the BatchResult instead of being
                        // re-scraped out of the "META:" log lines the
                        // batch UI used to parse.
                        suspend fun runEngine(): DecryptResult {
                            val updates = if (sniffedInfo != null) {
                                engine.processNdsAsFlow(
                                    input = inputUri,
                                    output = item.output,
                                    ops = ndsFormat.opsFor(sniffedInfo),
                                    originalName = item.displayName,
                                )
                            } else {
                                engine.decryptAsFlow(
                                    input = inputUri,
                                    output = item.output,
                                    format = format,
                                    originalName = item.displayName,
                                )
                            }
                            var result: DecryptResult? = null
                            updates.collect { upd ->
                                when (upd) {
                                    is DecryptUpdate.Progress -> {
                                        // The native side posts per
                                        // chunk (~256 KiB); only a
                                        // percent or message change
                                        // is worth a state publish.
                                        // The notification below
                                        // already gated on percent.
                                        val changed = upd.percent != currentPercent ||
                                            (upd.message.isNotEmpty() && upd.message != currentStatus)
                                        currentPercent = upd.percent
                                        if (upd.message.isNotEmpty()) currentStatus = upd.message
                                        if (changed) publish()
                                        if (upd.percent != lastNotifiedPercent) {
                                            lastNotifiedPercent = upd.percent
                                            updateNotification(items.size, index, failed, upd.percent)
                                        }
                                    }
                                    is DecryptUpdate.Log -> {
                                        // Append only, no publish: the
                                        // batchLog version flow wakes the
                                        // UI mirror, which pulls this line
                                        // (and any burst around it) by cursor.
                                        addLog(upd.line)
                                    }
                                    is DecryptUpdate.Metadata -> {
                                        currentMetadata = upd.metadata
                                        publish()
                                    }
                                    is DecryptUpdate.Finished -> result = upd.result
                                }
                            }
                            if (result is DecryptResult.Success &&
                                (sniffedInfo?.alreadyDecrypted == true ||
                                    currentMetadata.alreadyDecrypted)
                            ) {
                                // Only converted an already-decrypted
                                // input: say so per item, with the
                                // format actually written.
                                if (sniffedInfo != null) {
                                    currentMetadata =
                                        currentMetadata.copy(alreadyDecrypted = true)
                                }
                                val ext = if (sniffedInfo != null) {
                                    ndsFormat.extension
                                } else if (currentMetadata.actualFormat == ActualFormat.Cia) {
                                    "cia"
                                } else {
                                    format.extension
                                }
                                val line = "Already decrypted; converted to .$ext."
                                addLog(line)
                                LogStream.append(line)
                                publish()
                            }
                            return result ?: DecryptResult.Failure("engine finished without a result")
                        }
                        // runCatching for the engine call: a
                        // CancellationException propagates so a cancelled
                        // batch stops, instead of becoming a per-item
                        // Failure the loop would carry on past.
                        suspend fun runEngineCancellable(): DecryptResult = try {
                            runEngine()
                        } catch (e: CancellationException) {
                            throw e
                        } catch (t: Throwable) {
                            DecryptResult.Failure(t.message ?: "crash")
                        }
                        val (cacheBytes, destBytes) = spaceCharge(
                            if (sniffedInfo != null) NdsVerdict.Nds(sniffedInfo) else NdsVerdict.NotNds,
                            fromArchive = false,
                        )
                        return if (preSniffLow != null) {
                            lowSpaceFailure(preSniffLow.needed, preSniffLow.available)
                        } else if (sniffResult is NdsSniffResult.Failed) {
                            val err = "NDS sniff failed: ${sniffResult.reason}"
                            addLog("ERR: $err")
                            LogStream.append("ERR: $err")
                            publish()
                            DecryptResult.Failure(err)
                        } else if (sniffedInfo != null &&
                            ndsFormat.isNoOp(
                                sniffedInfo,
                                inputExtensionOf(item.displayName),
                            )
                        ) {
                            // Already decrypted and the requested
                            // output is the input's own format
                            // untrimmed: write nothing. The empty
                            // prep-created output is taken back by
                            // the non-Success cleanup below, like
                            // every other result that wrote nothing.
                            val line = "Already decrypted, nothing to do."
                            addLog(line)
                            LogStream.append(line)
                            publish()
                            DecryptResult.AlreadyDecrypted
                        } else when (val space =
                            // Reuse the pre-sniff verdict when the
                            // sniffed charge is the pair already
                            // checked (the common case: the sniff
                            // confirmed the prep verdict): the same
                            // volumes against the same charge can
                            // only repeat it. A changed charge --
                            // the sniff reclassified the item --
                            // still gets its own check.
                            preSniffResult?.takeIf {
                                preSniffCharge == (cacheBytes to destBytes)
                            } ?: checkSpace(cacheBytes, destBytes)) {
                            is SpaceCheckResult.Low -> lowSpaceFailure(space.needed, space.available)
                            is SpaceCheckResult.Ok -> {
                                val msg = lowSpaceLogLine(item.inputSizeBytes, space.needed, space.available).replace("failed", "ok")
                                android.util.Log.i(TAG, msg)
                                addLog(msg)
                                LogStream.append(msg)
                                runEngineCancellable()
                            }
                            SpaceCheckResult.Unknown -> {
                                val msg = "space preflight unknown: inputBytes=${item.inputSizeBytes}"
                                android.util.Log.w(TAG, msg)
                                addLog(msg)
                                LogStream.append(msg)
                                runEngineCancellable()
                            }
                        }
                    }
                    val r = try {
                        runItem()
                    } finally {
                        // Each item deletes its own temp here, on
                        // every exit including cancellation.
                        tempFile?.let { runCatching { it.delete() } }
                    }
                    if (shouldDeleteBatchOutput(r)) {
                        // Every non-Success result: the empty
                        // prep-created output, or the partial data
                        // an engine Failure wrote into it. A
                        // correctly named 0-byte (or truncated)
                        // file must not survive looking like a
                        // real decrypt.
                        deleteOutput(item)
                    }
                    if (r is DecryptResult.Failure) failed += 1
                    results += BatchResult(item.displayName, r, currentMetadata)
                    completedCount.incrementAndGet()
                    LogStream.append("== batch item ${index + 1} result: $r ==")
                    ensureActive()
                }
                val summary = batchLog.finish(results.toList(), { ok, skipped, failed ->
                    getString(R.string.batch_done_summary, ok, skipped, failed)
                }, fallbackLine)
                summary.forEach { LogStream.append(it) }
                LogStream.stop()
                _state.value = BatchState.Done(results.toList(), format, ndsFormat)
                stopForegroundCompat()
                postDoneNotification(results)
            } catch (e: CancellationException) {
                // Take back the current item's and every unreached
                // item's prep-created output: the current item may
                // hold only the empty prep file (or partial engine
                // data), the rest hold nothing but the empty file.
                // Items whose result already landed are past the
                // cut and keep their (successful) outputs.
                unfinishedItems(items, results.size).forEach { deleteOutput(it) }
                batchLog.append("== batch cancelled ==")
                LogStream.append("== batch cancelled ==")
                LogStream.stop()
                _state.value = BatchState.Cancelled(items.size)
                stopForegroundCompat()
                throw e
            } catch (t: Throwable) {
                // An unexpected failure mid-batch settles here, in
                // place: every item it cut off is a Failure, the
                // finished items keep their results, and the state,
                // foreground and done notification settle exactly as
                // on the finished path. Rethrowing instead would
                // settle nothing -- the finally below clears batchJob
                // before the completion backstop can recognise this
                // job, leaving Running forever, and an uncaught throw
                // from this SupervisorJob launch (no exception
                // handler) kills the process.
                android.util.Log.e(TAG, "batch stopped unexpectedly", t)
                val failure = DecryptResult.Failure(t.message ?: "unexpected error")
                val cutOff = unfinishedItems(items, results.size)
                cutOff.forEach { deleteOutput(it) }
                val finalResults = results.toList() +
                    cutOff.map { BatchResult(it.displayName, failure) }
                val errLine =
                    "ERR: batch stopped unexpectedly: ${t.message ?: "unexpected error"}"
                batchLog.append(errLine)
                LogStream.append(errLine)
                val summary = batchLog.finish(finalResults, { ok, skipped, failed ->
                    getString(R.string.batch_done_summary, ok, skipped, failed)
                }, fallbackLine)
                summary.forEach { LogStream.append(it) }
                LogStream.stop()
                _state.value = BatchState.Done(finalResults, format, ndsFormat)
                stopForegroundCompat()
                postDoneNotification(finalResults)
            } finally {
                // The job's staged archive copy ends with the job,
                // on every exit (done, cancelled, unexpected).
                stagedSession.close()
                // batchJob is cleared only when this collector
                // finishes, and startBatch also refuses while the
                // engine is busy: cancelling completes this
                // collector while the native call may still be
                // finishing on the producer thread, and a new loop
                // must not start beside it over the same work
                // directory, log and global native cancel flag.
                // Cleared last, after stopSelf: clearing first
                // would let a new batch take the field in the
                // window before this stopSelf lands, and be
                // killed by it.
                if (batchJob === thisJob) {
                    stopSelf()
                    batchJob = null
                }
            }
        }
        batchJob = job
        job.invokeOnCompletion {
            // Release this job's own lock only: a new job may
            // already have taken the field.
            runCatching { if (lock.isHeld) lock.release() }
            if (wakeLock === lock) wakeLock = null
            // Backstop terminal cleanup for the paths that never
            // reach the job body's finally: a LAZY job cancelled
            // before the dispatcher ran its body (the body, and
            // its finally with it, never executes), and the engine
            // load failure that returns before the try. The body
            // settles Done/Cancelled and the foreground itself on
            // every path it runs, so a state still Running is this
            // job's alone to settle; Done needs only the field
            // cleared. batchJob is cleared last, after the cleanup
            // above: until then startBatch still refuses (the
            // field is non-null), so no new batch can take the
            // field, the state or the foreground that this handler
            // is still settling.
            if (batchJob === job) {
                // The log itself already sits in this job's
                // BatchLog (read by cursor into the UI mirror);
                // Cancelled carries only the total, as the body's
                // own cancel path does.
                val running = _state.value as? BatchState.Running
                if (running != null) {
                    // A job cancelled before its body ran never
                    // reached the body's own cancel cleanup: take
                    // back every output no result has settled.
                    // (When the body did run and cancelled itself,
                    // it already settled Cancelled above, so this
                    // branch is not taken a second time.) The
                    // deletes are DocumentsProvider binder calls and
                    // this handler runs synchronously in the
                    // cancelling thread for such a job -- the main
                    // thread when the UI/notification cancel lands --
                    // so dispatch them on IO under NonCancellable
                    // (as the UI-side take-backs do) and settle the
                    // state only after they finish: batchJob stays
                    // set until then, so startBatch still refuses
                    // meanwhile, exactly as the cleanup above says.
                    scope.launch {
                        try {
                            withContext(NonCancellable + Dispatchers.IO) {
                                unfinishedItems(items, completedCount.get())
                                    .forEach { deleteOutput(it) }
                            }
                        } finally {
                            _state.value =
                                BatchState.Cancelled(running.total)
                            stopForegroundCompat()
                            stopSelf()
                            if (batchJob === job) batchJob = null
                        }
                    }
                } else {
                    batchJob = null
                }
            }
        }
        // LAZY above: the field and handler are in place before the
        // body can run or complete.
        job.start()
        return BatchStart.Started
    }

    // Take back one item's prep-created output (see
    // shouldDeleteBatchOutput). A delete that fails is only a
    // leftover empty/partial file; never let it fail the job.
    private fun deleteOutput(item: BatchItem) {
        runCatching {
            DocumentFile.fromSingleUri(this, item.output)?.delete()
        }.onFailure { android.util.Log.e(TAG, "failed to delete output for ${item.displayName}", it) }
    }

    fun cancel() {
        // Signal only. The batch job observes the cancellation at
        // its next step (or finishes its native call, which polls
        // the flag above) and its completion path sets Cancelled,
        // clears batchJob and deletes the current item's temp file.
        // Clearing state or the job here would let the still-running
        // loop resurrect Running for the remaining items and a
        // quick restart would launch a second loop beside it.
        runCatching { Cia3ds.get(this).cancel() }
        batchJob?.cancel()
    }

    private fun releaseWakeLock() {
        val lock = wakeLock ?: return
        wakeLock = null
        runCatching { if (lock.isHeld) lock.release() }
    }

    private fun startForegroundCompat(total: Int, done: Int, failed: Int, percent: Int = 0) {
        // The type argument needs API 29; minSdk is 24, so the
        // two-arg call serves the older versions.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, buildNotification(total, done, failed, percent), serviceTypeData())
        } else {
            startForeground(NOTIF_ID, buildNotification(total, done, failed, percent))
        }
    }

    private fun updateNotification(total: Int, done: Int, failed: Int, percent: Int = 0) {
        val nm = androidx.core.app.NotificationManagerCompat.from(this)
        if (nm.areNotificationsEnabled()) {
            try {
                nm.notify(NOTIF_ID, buildNotification(total, done, failed, percent))
            } catch (_: SecurityException) {
            }
        }
    }

    private fun buildNotification(total: Int, done: Int, failed: Int, percent: Int = 0): Notification {
        val pi = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val cancelPi = PendingIntent.getService(
            this, NOTIF_ID,
            Intent(this, DecryptionService::class.java).setAction(ACTION_CANCEL),
            PendingIntent.FLAG_IMMUTABLE,
        )
        // A one-item job reports the item's own percent; a batch
        // reports items done out of the total.
        val single = total == 1
        val text = when {
            single -> getString(R.string.notif_text_percent, percent.coerceIn(0, 100))
            failed > 0 -> getString(R.string.notif_text_with_failures, done, total, failed)
            else -> getString(R.string.notif_text, done, total)
        }
        return NotificationCompat.Builder(this, getString(R.string.notif_channel_id))
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(getString(R.string.notif_title))
            .setContentText(text)
            .setProgress(if (single) 100 else total, if (single) percent.coerceIn(0, 100) else done, false)
            .setOngoing(true)
            .setContentIntent(pi)
            .addAction(
                android.R.drawable.ic_menu_close_clear_cancel,
                getString(R.string.batch_cancel),
                cancelPi,
            )
            .build()
    }

    private fun postDoneNotification(results: List<BatchResult>) {
        val ok = results.count { it.result is DecryptResult.Success }
        val skipped = results.count { it.result is DecryptResult.AlreadyDecrypted }
        val failed = results.count { it.result is DecryptResult.Failure }
        val nm = androidx.core.app.NotificationManagerCompat.from(this)
        if (!nm.areNotificationsEnabled()) return
        val pi = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val notif = NotificationCompat.Builder(this, getString(R.string.notif_channel_id))
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(getString(R.string.notif_done_title))
            .setContentText(getString(R.string.notif_done_text, ok, skipped, failed))
            .setAutoCancel(true)
            .setContentIntent(pi)
            .build()
        try {
            nm.notify(NOTIF_DONE_ID, notif)
        } catch (_: SecurityException) {
        }
    }

    @Suppress("DEPRECATION")
    private fun stopForegroundCompat() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            stopForeground(true)
        }
    }

    private fun serviceTypeData(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0

    override fun onDestroy() {
        releaseWakeLock()
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val NOTIF_ID = 0xC1A
        private const val NOTIF_DONE_ID = 0xC1B
        const val ACTION_CANCEL = "io.github.cia3ds.action.CANCEL_JOB"
        fun bindIntent(ctx: Context) = Intent(ctx, DecryptionService::class.java)

        // Start the foreground service (which the bound startBatch
        // call then puts in the foreground). False when the system
        // refuses -- e.g. the Android 15 dataSync daily budget is
        // already spent -- so the caller can show that instead of
        // crashing; ContextCompat picks startService pre-API 26.
        fun launch(ctx: Context): Boolean = try {
            ContextCompat.startForegroundService(ctx, bindIntent(ctx))
            true
        } catch (e: Exception) {
            android.util.Log.e(TAG, "failed to start foreground service", e)
            false
        }
    }
}

// The outcome of DecryptionService.startBatch, handed back to the
// binder caller. Started: the job owns these items from here.
// Busy: a previous job (or its finishing native call) still owns
// the service, so nothing was started. StartFailed: the service
// could not enter the foreground; it publishes the failed Done
// itself. On either refusal the caller still owns the
// prep-created outputs and must take them back and say so.
enum class BatchStart {
    Started,
    Busy,
    StartFailed,
}

data class BatchItem(
    val source: BatchSource,
    val output: Uri,
    val displayName: String,
    // -1 when the provider reported no input size (unknown): the
    // space charges then read Unknown and proceed, instead of
    // treating a fabricated 0 as a measured empty input.
    val inputSizeBytes: Long = -1L,
    // The settled verdict for this item when one has run (batch
    // prep settles unsettled entries by sniffing them before naming
    // the output; a single direct file may still be Unknown here).
    // An NdsInfo riding on the verdict is reused by the service
    // for dispatch (opsFor) instead of re-sniffing -- nativeProcessNds
    // gates the input itself -- while an item settled by prefix
    // alone (Nds with no info) or still Unknown is sniffed by the
    // service, and a failed sniff fails the item instead of being
    // carried here as a null that reads as "3DS engine".
    val verdict: NdsVerdict = NdsVerdict.Unknown,
    // The entry-name facts the space charges need, set once at prep
    // where the entry name is known: whether the entry is a .cia
    // (an unsettled one is charged as DSiWare) and whether it is a
    // 3DS ROM name. Never re-derived by the service from
    // displayName, which is only a human-readable label.
    val isCia: Boolean = false,
    val isThreeDsRom: Boolean = false,
    // The staged archive copy's bytes when reading this job's
    // archive needed one at scan/prep time (a pipe-backed 7z),
    // else 0: every archive item carries it as the job's pending
    // charge source, and the service charges it on the first
    // archive item that actually reaches extraction (see
    // runItem), clearing it once the job's session holds the
    // stage. Charged once per job, not per item.
    val stagedArchiveBytes: Long = 0L,
)

sealed interface BatchSource {
    data class Direct(val uri: Uri) : BatchSource
    // One entry of a picked archive: the archive uri and name (the
    // name derives a raw single-file entry's name), with the entry's
    // scan name and its index among the archive's non-directory
    // entries, and the reader kind the scan detected (null when no
    // scan stamped one: detected again at extract time). session
    // is the pick's one staged-copy session, handed to the job so
    // its extractions reuse the stage the scan/prep made (null
    // when no pick session exists: the job stages its own).
    data class ArchiveEntry(
        val archiveUri: Uri,
        val archiveName: String,
        val entryName: String,
        val entryIndex: Int,
        val kind: ArchiveKind? = null,
        val session: StagedArchiveSession? = null,
    ) : BatchSource
}

// One item's outcome. Its log lines are not carried here: they
// live exactly once, in the job's BatchLog section for the item
// (one copy per item), read on demand by the UI mirror.
data class BatchResult(
    val name: String,
    val result: DecryptResult,
    val metadata: DecryptMetadata = DecryptMetadata(),
)

sealed interface BatchState {
    data object Idle : BatchState
    // Carries only the total, so the UI can tell a single cancel
    // from a batch cancel after relaunch (when no input is loaded
    // to say which it was). The log up to the cancel lives in the
    // job's BatchLog (DecryptionService.batchLog), pulled into
    // the UI mirror by cursor like every other line.
    data class Cancelled(
        val total: Int = 0,
    ) : BatchState
    // Per-tick progress only: no log lines ride along (neither the
    // running item's nor the whole-batch log -- both live in the
    // job's BatchLog, outside this state, append-only).
    data class Running(
        val index: Int,
        val total: Int,
        val currentName: String,
        val finishedSoFar: List<BatchResult>,
        val currentPercent: Int = 0,
        val currentMetadata: DecryptMetadata = DecryptMetadata(),
        val statusMessage: String = "",
        val requestedFormat: OutputFormat,
        val requestedNdsFormat: NdsOutputFormat,
    ) : BatchState
    data class Done(
        val results: List<BatchResult>,
        val requestedFormat: OutputFormat,
        val requestedNdsFormat: NdsOutputFormat,
    ) : BatchState
}

private fun lowSpaceLogLine(inputBytes: Long, neededBytes: Long, availableBytes: Long): String =
    "space preflight failed: inputBytes=$inputBytes neededBytes=$neededBytes availableBytes=$availableBytes"

private const val MAX_PER_FILE_LOG = 50000
// Bounds a leaked wake lock; job completion releases it long
// before this in every realistic batch.
private const val WAKE_LOCK_TIMEOUT_MS = 86_400_000L
private const val TAG = "cia3ds-service"
