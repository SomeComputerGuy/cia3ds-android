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
import androidx.core.app.NotificationCompat
import io.github.cia3ds.R
import io.github.cia3ds.jni.Cia3ds
import io.github.cia3ds.jni.DecryptResult
import io.github.cia3ds.jni.NdsOutputFormat
import io.github.cia3ds.jni.OutputFormat
import io.github.cia3ds.jni.NdsSniffResult
import io.github.cia3ds.ui.MainActivity
import io.github.cia3ds.util.LogStream
import io.github.cia3ds.util.SpaceCheckResult
import io.github.cia3ds.util.checkFreeSpace
import io.github.cia3ds.util.extractZipEntryToTemp
import io.github.cia3ds.util.isCiaName
import io.github.cia3ds.util.isThreeDsRomName
import io.github.cia3ds.util.spaceHeadroomMultiplier
import io.github.cia3ds.util.spaceNeededBytes
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

class DecryptionService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var batchJob: Job? = null
    private val pendingTempFiles = mutableListOf<java.io.File>()

    override fun onBind(intent: Intent?): IBinder = LocalBinder()

    inner class LocalBinder : android.os.Binder() {
        val service: DecryptionService get() = this@DecryptionService
    }

    private val _state = MutableStateFlow<BatchState>(BatchState.Idle)
    val state: StateFlow<BatchState> = _state.asStateFlow()

    fun startBatch(items: List<BatchItem>, format: OutputFormat, ndsFormat: NdsOutputFormat = NdsOutputFormat.Nds) {
        if (batchJob?.isActive == true) return
        startForegroundCompat(items.size, 0, 0)
        _state.value = BatchState.Running(0, items.size, "", emptyList(), emptyList())
        synchronized(pendingTempFiles) { pendingTempFiles.clear() }
        batchJob = scope.launch {
            val engine = Cia3ds.get(this@DecryptionService)
            val tmpRoot = cacheDir.resolve("cia3ds-zip-tmp").apply { mkdirs() }
            val results = mutableListOf<BatchResult>()
            var failed = 0
            LogStream.start(this@DecryptionService, append = false)
            LogStream.append("== batch start: ${items.size} item(s) ==")
            items.forEachIndexed { index, item ->
                LogStream.append("")
                LogStream.append("== batch item ${index + 1}/${items.size}: ${item.displayName} ==")
                val currentLog = mutableListOf<String>()
                var currentPercent = 0
                fun publish() {
                    _state.value = BatchState.Running(
                        index = index,
                        total = items.size,
                        currentName = item.displayName,
                        finishedSoFar = results.toList(),
                        currentLog = currentLog.toList(),
                        currentPercent = currentPercent,
                    )
                }
                publish()
                updateNotification(items.size, index, failed)

                var tempFile: java.io.File? = null
                val r = try {
                    val inputUri: Uri = when (val src = item.source) {
                        is BatchSource.Direct -> src.uri
                        is BatchSource.ZipEntry -> {
                            currentLog += "extracting ${src.entryName} from zip…"
                            LogStream.append("extracting ${src.entryName} from zip…")
                            publish()
                            val tmp = extractZipEntryToTemp(this@DecryptionService, src.zipUri, src.entryIndex, src.entryName, tmpRoot)
                            if (tmp == null) {
                                results += BatchResult(
                                    item.displayName,
                                    DecryptResult.Failure("zip extract failed"),
                                    currentLog.toList(),
                                )
                                failed += 1
                                return@forEachIndexed
                            }
                            tempFile = tmp
                            synchronized(pendingTempFiles) { pendingTempFiles.add(tmp) }
                            Uri.fromFile(tmp)
                        }
                    }
                    // The service sniffs its own extracted temp
                    // authoritatively, whatever the prep-time hint
                    // (BatchItem.ndsHint, settled at prep before the
                    // output was named) said: the sniff reads a file
                    // already on disk and supplies the info the NDS
                    // dispatch needs. A failed sniff fails this item
                    // below instead of silently routing an NDS item
                    // to the 3DS engine.
                    // Space before the sniff: for a DSiWare CIA the
                    // sniff itself stages the CIA and extracts its
                    // SRL (native/jni/nds_jni.cpp extract_twl_srl),
                    // so charge the full job peak first -- on the
                    // hint (an unsettled .cia as DSiWare, its worst
                    // case). The exact check on the sniffed info
                    // below still gates the engine itself.
                    val preSniffLow = if (item.ndsHint != BatchNdsHint.NotNds) {
                        checkFreeSpace(this@DecryptionService, spaceNeededBytes(
                            item.inputSizeBytes,
                            spaceHeadroomMultiplier(
                                isNds = true,
                                isTwlCia = item.displayName.isCiaName(),
                            ),
                        ), item.output) as? SpaceCheckResult.Low
                    } else {
                        null
                    }
                    val sniffResult: NdsSniffResult? =
                        if (preSniffLow != null) {
                            null
                        } else if (item.ndsHint != BatchNdsHint.NotNds) {
                            engine.ndsInfo(inputUri)
                        } else {
                            null
                        }
                    val sniffedInfo = (sniffResult as? NdsSniffResult.Nds)?.info
                    val progressEmit: (Int, String) -> Unit = { pct, _ ->
                        currentPercent = pct
                        publish()
                    }
                    val logEmit: (String) -> Unit = { line ->
                        currentLog += line
                        if (currentLog.size > MAX_PER_FILE_LOG) currentLog.removeAt(0)
                        publish()
                    }
                    suspend fun runEngine(): DecryptResult {
                        return if (sniffedInfo != null) {
                            val requestedNdsFormat = item.ndsFormat ?: ndsFormat
                            engine.processNds(
                                input = inputUri,
                                output = item.output,
                                ops = requestedNdsFormat.opsFor(sniffedInfo),
                                originalName = item.displayName,
                                progressEmit = progressEmit,
                                logEmit = logEmit,
                            )
                        } else {
                            engine.decrypt(
                                input = inputUri,
                                output = item.output,
                                format = format,
                                originalName = item.displayName,
                                progressEmit = progressEmit,
                                logEmit = logEmit,
                            )
                        }
                    }
                    if (preSniffLow != null) {
                        val err = lowSpaceLogLine(item.inputSizeBytes, preSniffLow.needed, preSniffLow.available)
                        android.util.Log.e(TAG, err)
                        currentLog += "ERR: $err"
                        LogStream.append("ERR: $err")
                        publish()
                        DecryptResult.Failure(
                            getString(
                                R.string.space_low_error,
                                io.github.cia3ds.util.formatBytes(item.inputSizeBytes),
                                io.github.cia3ds.util.formatBytes(preSniffLow.needed),
                                io.github.cia3ds.util.formatBytes(preSniffLow.available),
                            )
                        )
                    } else if (sniffResult is NdsSniffResult.Failed) {
                        val err = "NDS sniff failed: ${sniffResult.reason}"
                        currentLog += "ERR: $err"
                        LogStream.append("ERR: $err")
                        publish()
                        DecryptResult.Failure(err)
                    } else when (val space = checkFreeSpace(
                        this@DecryptionService,
                        // The zip temp (when any) already exists here,
                        // so its bytes are out of the free total and
                        // only the base peak remains: fromZip stays
                        // false.
                        spaceNeededBytes(
                            item.inputSizeBytes,
                            spaceHeadroomMultiplier(
                                isNds = sniffedInfo != null,
                                isTwlCia = sniffedInfo?.isTwlCia == true,
                                threeDsRomName = item.displayName.isThreeDsRomName(),
                                useNcsdRebuild = format.useNcsdRebuild,
                            ),
                        ),
                        item.output,
                    )) {
                        is SpaceCheckResult.Low -> {
                            val err = lowSpaceLogLine(item.inputSizeBytes, space.needed, space.available)
                            android.util.Log.e(TAG, err)
                            currentLog += "ERR: $err"
                            LogStream.append("ERR: $err")
                            publish()
                            DecryptResult.Failure(
                                getString(
                                    R.string.space_low_error,
                                    io.github.cia3ds.util.formatBytes(item.inputSizeBytes),
                                    io.github.cia3ds.util.formatBytes(space.needed),
                                    io.github.cia3ds.util.formatBytes(space.available),
                                )
                            )
                        }
                        is SpaceCheckResult.Ok -> {
                            val msg = lowSpaceLogLine(item.inputSizeBytes, space.needed, space.available).replace("failed", "ok")
                            android.util.Log.i(TAG, msg)
                            LogStream.append(msg)
                            runCatching { runEngine() }
                                .getOrElse { DecryptResult.Failure(it.message ?: "crash") }
                        }
                        SpaceCheckResult.Unknown -> {
                            val msg = "space preflight unknown: inputBytes=${item.inputSizeBytes}"
                            android.util.Log.w(TAG, msg)
                            LogStream.append(msg)
                            runCatching { runEngine() }
                                .getOrElse { DecryptResult.Failure(it.message ?: "crash") }
                        }
                    }
                } finally {
                    tempFile?.let { tf ->
                        runCatching { tf.delete() }
                        synchronized(pendingTempFiles) { pendingTempFiles.remove(tf) }
                    }
                }
                if (r is DecryptResult.Failure) failed += 1
                results += BatchResult(item.displayName, r, currentLog.toList())
                LogStream.append("== batch item ${index + 1} result: $r ==")
            }
            LogStream.append("")
            LogStream.append("== batch done: ${results.size - failed} succeeded, $failed failed ==")
            LogStream.stop()
            _state.value = BatchState.Done(results.toList(), format)
            stopForegroundCompat()
            postDoneNotification(results)
        }
    }

    fun cancel() {
        runCatching { Cia3ds.get(this).cancel() }
        batchJob?.cancel()
        batchJob = null
        _state.value = BatchState.Idle
        stopForegroundCompat()
        synchronized(pendingTempFiles) {
            pendingTempFiles.forEach { runCatching { it.delete() } }
            pendingTempFiles.clear()
        }
    }

    private fun startForegroundCompat(total: Int, done: Int, failed: Int) {
        startForeground(NOTIF_ID, buildNotification(total, done, failed), serviceTypeData())
    }

    private fun updateNotification(total: Int, done: Int, failed: Int) {
        val nm = androidx.core.app.NotificationManagerCompat.from(this)
        if (nm.areNotificationsEnabled()) {
            try {
                nm.notify(NOTIF_ID, buildNotification(total, done, failed))
            } catch (_: SecurityException) {
            }
        }
    }

    private fun buildNotification(total: Int, done: Int, failed: Int): Notification {
        val pi = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val text = if (failed > 0) {
            getString(R.string.notif_text_with_failures, done, total, failed)
        } else {
            getString(R.string.notif_text, done, total)
        }
        return NotificationCompat.Builder(this, getString(R.string.notif_channel_id))
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle(getString(R.string.notif_title))
            .setContentText(text)
            .setProgress(total, done, false)
            .setOngoing(true)
            .setContentIntent(pi)
            .build()
    }

    private fun postDoneNotification(results: List<BatchResult>) {
        val ok = results.count { it.result is DecryptResult.Success }
        val skipped = results.count { it.result is DecryptResult.AlreadyDecrypted }
        val failed = results.size - ok - skipped
        val nm = androidx.core.app.NotificationManagerCompat.from(this)
        if (!nm.areNotificationsEnabled()) return
        val pi = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val notif = NotificationCompat.Builder(this, getString(R.string.notif_channel_id))
            .setSmallIcon(R.drawable.ic_launcher_foreground)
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
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val NOTIF_ID = 0xC1A
        private const val NOTIF_DONE_ID = 0xC1B
        fun bindIntent(ctx: Context) = Intent(ctx, DecryptionService::class.java)
    }
}

// Where a batch item stands before the service sniffs it: settled
// by name/prefix at pick time (Nds / NotNds), or Unknown when the
// prefix settles nothing. Batch prep rewrites Unknown by sniffing
// the extracted entry before it creates and names the output file,
// so a BatchItem never carries Unknown; the service still re-sniffs
// authoritatively when it runs the item.
enum class BatchNdsHint { Nds, NotNds, Unknown }

data class BatchItem(
    val source: BatchSource,
    val output: Uri,
    val displayName: String,
    val inputSizeBytes: Long = 0L,
    val ndsFormat: NdsOutputFormat? = null,
    // The prep-settled name/prefix verdict for this item (never
    // Unknown; prep settles unsettled entries by sniffing them
    // before naming the output). The service sniffs its own
    // extracted temp for every item that is not settled NotNds
    // here and dispatches on that tri-state result; a failed sniff
    // fails the item instead of being carried here as a null that
    // reads as "3DS engine".
    val ndsHint: BatchNdsHint = BatchNdsHint.Unknown,
)

sealed interface BatchSource {
    data class Direct(val uri: Uri) : BatchSource
    data class ZipEntry(val zipUri: Uri, val entryName: String, val entryIndex: Int) : BatchSource
}

data class BatchResult(
    val name: String,
    val result: DecryptResult,
    val log: List<String> = emptyList(),
)

sealed interface BatchState {
    data object Idle : BatchState
    data class Running(
        val index: Int,
        val total: Int,
        val currentName: String,
        val finishedSoFar: List<BatchResult>,
        val currentLog: List<String>,
        val currentPercent: Int = 0,
    ) : BatchState
    data class Done(
        val results: List<BatchResult>,
        val requestedFormat: OutputFormat,
    ) : BatchState
}

private fun lowSpaceLogLine(inputBytes: Long, neededBytes: Long, availableBytes: Long): String =
    "space preflight failed: inputBytes=$inputBytes neededBytes=$neededBytes availableBytes=$availableBytes"

private const val MAX_PER_FILE_LOG = 50000
private const val TAG = "cia3ds-service"
