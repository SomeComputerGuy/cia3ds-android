package io.github.cia3ds.ui

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.graphics.Bitmap
import android.net.Uri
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
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.AlertDialog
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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.documentfile.provider.DocumentFile
import io.github.cia3ds.R
import io.github.cia3ds.jni.ActualFormat
import io.github.cia3ds.jni.Cia3ds
import io.github.cia3ds.jni.DecryptMetadata
import io.github.cia3ds.jni.DecryptResult
import io.github.cia3ds.jni.DecryptUpdate
import io.github.cia3ds.jni.GamePreview
import io.github.cia3ds.jni.NdsFamily
import io.github.cia3ds.jni.NdsInfo
import io.github.cia3ds.jni.NdsOutputFormat
import io.github.cia3ds.jni.NdsSniffResult
import io.github.cia3ds.jni.OutputFormat
import io.github.cia3ds.jni.TitleKind
import io.github.cia3ds.prefs.applyTemplate
import io.github.cia3ds.service.BatchItem
import io.github.cia3ds.service.BatchNdsHint
import io.github.cia3ds.service.BatchSource
import io.github.cia3ds.service.BatchState
import io.github.cia3ds.service.DecryptionService
import io.github.cia3ds.util.CIA_PREFIX_BYTES
import io.github.cia3ds.util.LogStream
import io.github.cia3ds.util.NDS_HEADER_PREFIX_BYTES
import io.github.cia3ds.util.SpaceCheckResult
import io.github.cia3ds.util.ZipEntryInfo
import io.github.cia3ds.util.checkFreeSpace
import io.github.cia3ds.util.extractZipEntryToTemp
import io.github.cia3ds.util.formatBytes
import io.github.cia3ds.util.isCiaName
import io.github.cia3ds.util.isNdsRomName
import io.github.cia3ds.util.isSupportedInputName
import io.github.cia3ds.util.isThreeDsRomName
import io.github.cia3ds.util.scanZip
import io.github.cia3ds.util.spaceHeadroomMultiplier
import io.github.cia3ds.util.spaceNeededBytes
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

enum class InputMode { None, SingleFile, Zip }

// The one sniff verdict for the current input, held on
// DecryptUiState: Unknown until a sniff has settled it, then Nds
// (with the info payload) or NotNds. Negative results are cached
// too -- a 3DS file must not be re-sniffed at every tap. A failed
// sniff never lands here (see storeNdsSniff), so the next tap
// re-sniffs instead of acting on a cached failure.
sealed interface NdsVerdict {
    data object Unknown : NdsVerdict
    data object NotNds : NdsVerdict
    data class Nds(val info: NdsInfo) : NdsVerdict
}

class DecryptUiState {
    var inputMode by mutableStateOf(InputMode.None)
    var singleFileUri by mutableStateOf<Uri?>(null)
    var singleFileName by mutableStateOf<String?>(null)
    var pickedZipUri by mutableStateOf<Uri?>(null)
    var pickedZipName by mutableStateOf<String?>(null)
    var zipEntries by mutableStateOf<List<ZipEntryInfo>>(emptyList())
    var zipScanning by mutableStateOf(false)
    var output by mutableStateOf<Uri?>(null)
    var format by mutableStateOf(OutputFormat.Cia)
    var ndsFormat by mutableStateOf(NdsOutputFormat.Nds)
    var ndsVerdict by mutableStateOf<NdsVerdict>(NdsVerdict.Unknown)
    var zipGrouped by mutableStateOf(false)
    var isRunning by mutableStateOf(false)
    var runningJob by mutableStateOf<Job?>(null)
    var percent by mutableStateOf(0)
    var status by mutableStateOf("")
    var lastResult by mutableStateOf<DecryptResult?>(null)
    var metadata by mutableStateOf(DecryptMetadata())
    var gamePreview by mutableStateOf<GamePreview?>(null)
    var previewLoading by mutableStateOf(false)
    // Bumped on every new input; async work snapshots it at click and
    // drops its result when the input has since changed.
    var inputGeneration by mutableStateOf(0)
    var resolvingOutputName by mutableStateOf(false)
    var preparingBatch by mutableStateOf(false)
    var pendingTempFile by mutableStateOf<File?>(null)
    var pendingLowSpace by mutableStateOf<PendingSpaceWarning?>(null)
    var singleFileError by mutableStateOf<String?>(null)
    val logLines = mutableStateListOf<String>()

    fun resetRuntime() {
        isRunning = false
        resolvingOutputName = false
        preparingBatch = false
        runningJob?.cancel()
        runningJob = null
        percent = 0
        status = ""
        lastResult = null
        metadata = DecryptMetadata()
        logLines.clear()
        output = null
        pendingTempFile?.let { runCatching { it.delete() } }
        pendingTempFile = null
    }

    fun resetForNewInput() {
        inputGeneration++
        singleFileUri = null
        singleFileName = null
        pickedZipUri = null
        pickedZipName = null
        zipEntries = emptyList()
        zipScanning = false
        gamePreview = null
        ndsVerdict = NdsVerdict.Unknown
        previewLoading = false
        resetRuntime()
    }

    // The settled verdict, or null while no sniff has settled one
    // for this input. Reset with every new input (resetForNewInput),
    // so a verdict in hand always belongs to the current input.
    fun settledNds(): Boolean? = when (val v = ndsVerdict) {
        is NdsVerdict.Nds -> true
        NdsVerdict.NotNds -> false
        NdsVerdict.Unknown -> null
    }

    // The single writer for sniff verdicts: a settled result lands
    // exactly once per input, whichever async path ran the sniff,
    // and only while its generation is still current. A Failed
    // result is never cached and never overwrites a settled
    // verdict -- the caller that needed it surfaces the error, and
    // the next tap re-sniffs.
    fun storeNdsSniff(generation: Int, result: NdsSniffResult) {
        if (generation != inputGeneration) return
        ndsVerdict = when (result) {
            is NdsSniffResult.Nds -> NdsVerdict.Nds(result.info)
            NdsSniffResult.NotNds -> NdsVerdict.NotNds
            is NdsSniffResult.Failed -> ndsVerdict
        }
    }

    // Display verdict for a single input: the settled sniff when
    // one has run, otherwise the name/prefix hint (a plain-ROM
    // name, or a single zip entry the index prefix already proved
    // DSiWare). The format rows and the pick-time space check read
    // this one verdict; naming, dispatch and the final space check
    // settle it authoritatively at tap time.
    fun isNdsHint(ctx: Context): Boolean {
        settledNds()?.let { return it }
        return when (inputMode) {
            InputMode.SingleFile -> singleFileName?.isNdsRomName() == true
            InputMode.Zip -> zipEntries.singleOrNull()?.ndsHint == BatchNdsHint.Nds
            InputMode.None -> false
        }
    }

    fun startSingleDecrypt(
        ctx: Context,
        appScope: CoroutineScope,
        inUri: Uri,
        outUri: Uri,
        displayName: String,
        tempFile: File?,
        freshLog: Boolean = true,
    ) {
        Log.i(TAG, "decrypt: input=$inUri output=$outUri format=$format")
        isRunning = true
        percent = 0
        status = ""
        lastResult = null
        metadata = DecryptMetadata()
        if (freshLog) {
            logLines.clear()
            LogStream.start(ctx)
        }
        val firstLine = "tap Decrypt: input=$displayName format=${format.extension}"
        logLines += firstLine
        LogStream.append(firstLine)
        pendingTempFile = tempFile
        val decryptGeneration = inputGeneration
        runningJob = appScope.launch {
            val engine = runCatching { Cia3ds.get(ctx) }
                .onFailure { t ->
                    Log.e(TAG, "Cia3ds.get failed", t)
                    val err = "ERR: failed to load native engine: ${t.message}"
                    logLines += err
                    LogStream.append(err)
                    LogStream.stop()
                    isRunning = false
                    lastResult = DecryptResult.Failure(t.message ?: "load failed")
                    status = ctx.getString(R.string.error_generic, lastResult.toString())
                    runningJob = null
                    pendingTempFile?.let { runCatching { it.delete() } }
                    pendingTempFile = null
                }
                .getOrNull() ?: return@launch
            // Dispatch on the verdict already sniffed for this input
            // (preview, naming fallback, or the zip extraction sniff
            // below); sniff here only if none has settled yet. A
            // failed sniff surfaces as an error instead of silently
            // routing the file to the 3DS engine.
            val sniffResult = when (val v = ndsVerdict) {
                is NdsVerdict.Nds -> NdsSniffResult.Nds(v.info)
                NdsVerdict.NotNds -> NdsSniffResult.NotNds
                NdsVerdict.Unknown -> engine.ndsInfo(inUri)
            }
            storeNdsSniff(decryptGeneration, sniffResult)
            if (sniffResult is NdsSniffResult.Failed) {
                val err = "ERR: NDS sniff failed: ${sniffResult.reason}"
                Log.e(TAG, err)
                logLines += err
                LogStream.append(err)
                LogStream.stop()
                isRunning = false
                runningJob = null
                val failure = DecryptResult.Failure("NDS sniff failed: ${sniffResult.reason}")
                lastResult = failure
                status = ctx.getString(R.string.error_generic, failure.message)
                pendingTempFile?.let { runCatching { it.delete() } }
                pendingTempFile = null
                return@launch
            }
            val resolvedNdsInfo = (sniffResult as? NdsSniffResult.Nds)?.info
            val capturedNdsFormat = ndsFormat
            if (resolvedNdsInfo != null) {
                val infoLine = "nds: family=${resolvedNdsInfo.family.token} secure=${resolvedNdsInfo.secure.token} " +
                    "modcrypt=${resolvedNdsInfo.modcrypt.token} format=${capturedNdsFormat.token()}"
                logLines += infoLine
                LogStream.append(infoLine)
            }
            val inputBytes = inputSizeForUri(ctx, inUri)
            // The extracted zip temp (pendingTempFile), when present, already
            // occupies cache space, so StatFs available already excludes it:
            // the base peak (staged copies + output, no zip temp) remains.
            // Zip entries are charged that peak plus the temp upfront at
            // pick time, before extraction.
            when (val space = checkFreeSpace(ctx, spaceNeededBytes(inputBytes, spaceHeadroomMultiplier(
                isNds = resolvedNdsInfo != null,
                isTwlCia = resolvedNdsInfo?.isTwlCia == true,
                threeDsRomName = displayName.isThreeDsRomName(),
                useNcsdRebuild = format.useNcsdRebuild,
            )), outUri)) {
                is SpaceCheckResult.Low -> {
                    val err = lowSpaceLogLine(inputBytes, space.needed, space.available)
                    Log.e(TAG, err)
                    logLines += "ERR: $err"
                    LogStream.append("ERR: $err")
                    LogStream.stop()
                    isRunning = false
                    runningJob = null
                    lastResult = DecryptResult.Failure(
                        ctx.getString(
                            R.string.space_low_error,
                            formatBytes(inputBytes),
                            formatBytes(space.needed),
                            formatBytes(space.available),
                        )
                    )
                    status = (lastResult as DecryptResult.Failure).message
                    pendingTempFile?.let { runCatching { it.delete() } }
                    pendingTempFile = null
                    return@launch
                }
                is SpaceCheckResult.Ok -> {
                    val msg = lowSpaceLogLine(inputBytes, space.needed, space.available).replace("failed", "ok")
                    Log.i(TAG, msg)
                    LogStream.append(msg)
                }
                SpaceCheckResult.Unknown -> {
                    val msg = "space preflight unknown: inputBytes=$inputBytes"
                    Log.w(TAG, msg)
                    LogStream.append(msg)
                }
            }
            try {
                val updates: Flow<DecryptUpdate> = if (resolvedNdsInfo != null) {
                    engine.processNdsAsFlow(
                        input = inUri,
                        output = outUri,
                        ops = capturedNdsFormat.opsFor(resolvedNdsInfo),
                        originalName = displayName,
                    )
                } else {
                    engine.decryptAsFlow(
                        input = inUri,
                        output = outUri,
                        format = format,
                        originalName = displayName,
                    )
                }
                updates.collectLatest { upd ->
                    when (upd) {
                        is DecryptUpdate.Progress -> {
                            percent = upd.percent
                            status = upd.message
                        }
                        is DecryptUpdate.Log -> {
                            logLines += upd.line
                            if (logLines.size > MAX_LOG_LINES) logLines.removeAt(0)
                        }
                        is DecryptUpdate.Metadata -> { metadata = upd.metadata }
                        is DecryptUpdate.Finished -> {
                            isRunning = false
                            lastResult = upd.result
                            runningJob = null
                            status = when (val r = upd.result) {
                                is DecryptResult.Success -> ctx.getString(
                                    if (resolvedNdsInfo != null && capturedNdsFormat.trimmed &&
                                        !metadata.trimFallback
                                    ) {
                                        R.string.single_done_trimmed
                                    } else {
                                        R.string.single_done
                                    }
                                )
                                is DecryptResult.AlreadyDecrypted -> ctx.getString(R.string.error_already_decrypted)
                                is DecryptResult.Failure -> ctx.getString(R.string.error_generic, r.message)
                            }
                            pendingTempFile?.let { runCatching { it.delete() } }
                            pendingTempFile = null
                            LogStream.stop()
                        }
                    }
                }
            } catch (_: CancellationException) {
                logLines += "Cancelled by user."
                LogStream.append("Cancelled by user.")
                LogStream.stop()
                isRunning = false
                runningJob = null
                lastResult = DecryptResult.Failure(ctx.getString(R.string.single_cancelled))
                status = ctx.getString(R.string.single_cancelled)
                pendingTempFile?.let { runCatching { it.delete() } }
                pendingTempFile = null
            } catch (t: Throwable) {
                Log.e(TAG, "decrypt flow threw", t)
                val err = "ERR: ${t.javaClass.simpleName}: ${t.message}"
                logLines += err
                LogStream.append(err)
                LogStream.stop()
                isRunning = false
                runningJob = null
                lastResult = DecryptResult.Failure(t.message ?: t.javaClass.simpleName)
                status = ctx.getString(R.string.error_generic, lastResult.toString())
                pendingTempFile?.let { runCatching { it.delete() } }
                pendingTempFile = null
            }
        }
    }

    fun startSingleAfterOutputPicked(ctx: Context, appScope: CoroutineScope, outUri: Uri) {
        when (inputMode) {
            InputMode.SingleFile -> {
                val inUri = singleFileUri ?: return
                startSingleDecrypt(ctx, appScope, inUri, outUri, singleFileName ?: "input", null)
            }
            InputMode.Zip -> {
                val zipUri = pickedZipUri ?: return
                val firstEntry = zipEntries.firstOrNull() ?: return
                isRunning = true
                status = ctx.getString(R.string.status_extracting_zip)
                percent = 0
                logLines.clear()
                LogStream.start(ctx)
                val extractMsg = "extracting ${firstEntry.name}…"
                logLines += extractMsg
                LogStream.append(extractMsg)
                val extractGeneration = inputGeneration
                runningJob = appScope.launch {
                    val extracted = withContext(Dispatchers.IO) {
                        extractZipEntryToTemp(ctx, zipUri, firstEntry.index, firstEntry.name)
                    }
                    if (inputGeneration != extractGeneration) {
                        extracted?.let { runCatching { it.delete() } }
                        return@launch
                    }
                    if (extracted == null) {
                        val err = "ERR: could not extract entry from zip"
                        logLines += err
                        LogStream.append(err)
                        LogStream.stop()
                        isRunning = false
                        runningJob = null
                        val extractFailure = ctx.getString(R.string.error_zip_extract_failed)
                        lastResult = DecryptResult.Failure(extractFailure)
                        status = ctx.getString(R.string.error_generic, extractFailure)
                        return@launch
                    }
                    val displayName = firstEntry.name.substringAfterLast('/').ifBlank { "entry.bin" }
                    val extractedSniff = runCatchingCancellable {
                        Cia3ds.get(ctx).ndsInfo(Uri.fromFile(extracted))
                    }.getOrElse { NdsSniffResult.Failed(it.message ?: "NDS sniff failed") }
                    // The one authoritative sniff of the extracted
                    // entry (positive or negative), carried into
                    // startSingleDecrypt so dispatch and space-check
                    // run on it instead of sniffing the temp again.
                    // A failure caches nothing: dispatch re-sniffs
                    // the temp and surfaces the error if it fails
                    // again.
                    storeNdsSniff(extractGeneration, extractedSniff)
                    startSingleDecrypt(
                        ctx,
                        appScope,
                        Uri.fromFile(extracted),
                        outUri,
                        "${pickedZipName ?: "zip"} / $displayName",
                        extracted,
                        freshLog = false,
                    )
                }
            }
            else -> {}
        }
    }

    // Naming-only NDS test for the save-as template. Answers from the
    // cached sniff verdict when one has completed for this input;
    // otherwise from a prefix/header check -- the TWL prefix test for
    // a .cia, the ROM-header test for a plain ROM (the zip index
    // prefix, or the picked file's first bytes) -- never a full
    // sniff, which for a zip entry means extracting the whole ROM
    // just to choose a filename and throw it away. Only a prefix
    // that settles nothing (unreadable, or too short for the TWL
    // test) falls back to the full sniff, whose verdict is then
    // cached like any other. The caller passes the input generation
    // from the click; if the input changed meanwhile
    // (resetForNewInput bumps the generation), results are dropped.
    suspend fun isNdsForNaming(ctx: Context, clickedGeneration: Int): Boolean {
        if (clickedGeneration != inputGeneration) return false
        settledNds()?.let { return it }
        val cheap: Boolean? = when (inputMode) {
            InputMode.SingleFile -> {
                val uri = singleFileUri ?: return false
                val name = singleFileName ?: ""
                when {
                    name.isNdsRomName() -> withContext(Dispatchers.IO) {
                        readUriPrefix(ctx, uri, NDS_HEADER_PREFIX_BYTES)
                    }?.let {
                        runCatchingCancellable { Cia3ds.get(ctx).isNdsRomPrefix(it) }.getOrNull()
                    }
                    name.isCiaName() -> {
                        val prefix = withContext(Dispatchers.IO) {
                            readUriPrefix(ctx, uri, CIA_PREFIX_BYTES)
                        }
                        when (prefix?.let {
                            runCatchingCancellable { Cia3ds.get(ctx).isTwlCia(it) }.getOrNull()
                        }) {
                            1 -> true
                            0 -> false
                            else -> null
                        }
                    }
                    else -> false
                }
            }
            InputMode.Zip -> {
                // The pick-time scan already classified this entry
                // from its retained prefix; only an Unknown verdict
                // falls through to the full sniff below.
                val firstEntry = zipEntries.firstOrNull() ?: return false
                when (firstEntry.ndsHint) {
                    BatchNdsHint.Nds -> true
                    BatchNdsHint.NotNds -> false
                    BatchNdsHint.Unknown -> null
                }
            }
            else -> false
        }
        if (cheap != null) return cheap
        val result = when (inputMode) {
            InputMode.SingleFile -> {
                val uri = singleFileUri ?: return false
                runCatchingCancellable { Cia3ds.get(ctx).ndsInfo(uri) }
                    .getOrElse { NdsSniffResult.Failed(it.message ?: "NDS sniff failed") }
            }
            InputMode.Zip -> {
                val zipUri = pickedZipUri ?: return false
                val firstEntry = zipEntries.firstOrNull() ?: return false
                withContext(Dispatchers.IO) { sniffNdsEntry(ctx, zipUri, firstEntry) }
            }
            else -> NdsSniffResult.NotNds
        }
        storeNdsSniff(clickedGeneration, result)
        // On a failed sniff the suggested name falls back to the 3DS
        // template; dispatch re-sniffs authoritatively and surfaces
        // the failure instead of decrypting under the wrong engine.
        return result is NdsSniffResult.Nds
    }

    fun startBatch(
        ctx: Context,
        appScope: CoroutineScope,
        service: DecryptionService?,
        template: String,
        treeUri: Uri,
    ) {
        val zipUri = pickedZipUri ?: return
        val zipName = pickedZipName ?: "archive.zip"
        val entriesSnapshot = zipEntries.toList()
        val capturedFormat = format
        val capturedNdsFormat = ndsFormat
        val capturedGrouped = zipGrouped
        // Check the service before preparation: prep deletes/creates
        // output files, so it must not run when there is no service
        // to hand the work to. The start button is disabled until
        // bound (canStart); this also covers the low-space Continue
        // path, which can land here after a disconnect.
        val boundService = service ?: run {
            val err = "ERR: batch service unavailable"
            Log.e(TAG, err)
            status = ctx.getString(
                R.string.error_generic,
                ctx.getString(R.string.error_batch_service_unavailable),
            )
            return
        }
        if (preparingBatch) return
        val prepareGeneration = inputGeneration
        preparingBatch = true
        status = ""
        appScope.launch {
            try {
                val items = withContext(Dispatchers.IO) {
                    val outDir = DocumentFile.fromTreeUri(ctx, treeUri) ?: return@withContext null
                    buildBatchItemsForZip(
                        ctx = ctx,
                        zipUri = zipUri,
                        zipName = zipName,
                        entries = entriesSnapshot,
                        outDir = outDir,
                        format = capturedFormat,
                        ndsFormat = capturedNdsFormat,
                        zipGrouped = capturedGrouped,
                        template = template,
                    )
                } ?: emptyList()
                if (inputGeneration != prepareGeneration) return@launch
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
                val intent = Intent(ctx, DecryptionService::class.java)
                ctx.startForegroundService(intent)
                boundService.startBatch(items, capturedFormat, capturedNdsFormat)
            } catch (t: CancellationException) {
                throw t
            } catch (t: Throwable) {
                if (inputGeneration == prepareGeneration) {
                    val err = "ERR: batch preparation failed: ${t.message}"
                    Log.e(TAG, err, t)
                    status = ctx.getString(
                        R.string.error_generic,
                        t.message ?: ctx.getString(R.string.error_batch_prepare_failed),
                    )
                }
            } finally {
                if (inputGeneration == prepareGeneration) {
                    preparingBatch = false
                }
            }
        }
    }
}

@Composable
fun DecryptScreen(state: DecryptUiState, appScope: CoroutineScope) {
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
    val zipEntryCount = zipEntries.size
    var output by state::output

    var format by state::format
    var ndsFormat by state::ndsFormat
    var zipGrouped by state::zipGrouped

    var isRunning by state::isRunning
    var runningJob by state::runningJob
    var percent by state::percent
    var status by state::status
    var lastResult by state::lastResult
    var metadata by state::metadata
    var gamePreview by state::gamePreview
    var previewLoading by state::previewLoading
    var resolvingOutputName by state::resolvingOutputName
    var preparingBatch by state::preparingBatch
    val logLines = state.logLines
    var pendingTempFile by state::pendingTempFile

    val batchState = service?.state?.collectAsState()

    // While a job runs (single, batch or batch prep) the input cannot
    // change: the pickers are disabled on this predicate, and an
    // incoming VIEW intent is ignored on it too (see the effect at
    // the bottom of this composable).
    val inputSwitchDisabled = isRunning ||
        batchState?.value is BatchState.Running || preparingBatch

    var pendingLowSpace by state::pendingLowSpace

    val saveLogLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("text/plain")
    ) { uri ->
        if (uri != null) {
            appScope.launch(Dispatchers.IO) {
                runCatching {
                    val src = LogStream.file(ctx)
                    if (src.exists()) {
                        ctx.contentResolver.openOutputStream(uri, "wt")?.use { os ->
                            src.inputStream().use { it.copyTo(os) }
                        }
                    }
                }
            }
        }
    }
    fun launchSaveLog() {
        val ts = java.text.SimpleDateFormat("yyyyMMdd-HHmmss", java.util.Locale.US)
            .format(java.util.Date())
        saveLogLauncher.launch("cia3dsnds-log-$ts.txt")
    }

    val isBatch = when (inputMode) {
        InputMode.Zip -> zipEntryCount > 1
        else -> false
    }

    fun resetForNewInput() = state.resetForNewInput()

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
        zipScanning = true
        val scanGeneration = state.inputGeneration
        appScope.launch {
            val entries = withContext(Dispatchers.IO) { scanZipIndex(ctx, uri) }
            if (state.inputGeneration != scanGeneration) return@launch
            zipEntries = entries
            zipScanning = false
        }
    }

    val pickSingleFile = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            val name = DocumentFile.fromSingleUri(ctx, uri)?.name
            val lower = name?.lowercase() ?: ""
            if (lower.endsWith(".zip")) {
                singleFileError = ctx.getString(R.string.single_pick_rejected_zip)
                return@rememberLauncherForActivityResult
            }
            if (!lower.isSupportedInputName()) {
                singleFileError = ctx.getString(R.string.single_pick_rejected_other)
                return@rememberLauncherForActivityResult
            }
            acceptSingle(uri, name)
        }
    }

    val pickZipFile = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            acceptZip(uri, DocumentFile.fromSingleUri(ctx, uri)?.name)
        }
    }

    fun startSingleAfterOutputPicked(outUri: Uri) =
        state.startSingleAfterOutputPicked(ctx, appScope, outUri)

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
            // The one display verdict (settled sniff, else the
            // name/prefix hint). The post-extraction check in
            // startSingleDecrypt re-checks on the authoritative
            // settled verdict.
            val spaceIsNds = state.isNdsHint(ctx)
            val spaceIsTwlCia = (state.ndsVerdict as? NdsVerdict.Nds)?.info?.isTwlCia
                ?: (spaceIsNds && spaceName.isCiaName())
            val check = checkFreeSpace(ctx, spaceNeededBytes(inputBytes, spaceHeadroomMultiplier(
                isNds = spaceIsNds,
                isTwlCia = spaceIsTwlCia,
                fromZip = inputMode == InputMode.Zip,
                threeDsRomName = spaceName.isThreeDsRomName(),
                useNcsdRebuild = format.useNcsdRebuild,
            )), uri)
            if (check is SpaceCheckResult.Low) {
                Log.e(TAG, lowSpaceLogLine(inputBytes, check.needed, check.available))
                pendingLowSpace = PendingSpaceWarning.Single(uri, check.available, check.needed)
            } else {
                startSingleAfterOutputPicked(uri)
            }
        }
    }

    fun startBatchAfterTreePicked(uri: Uri) =
        state.startBatch(ctx, appScope, service, outputTemplateState.value, uri)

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
            val totalBytes = zipEntries.sumOf { it.size }
            // Items run one at a time, so the upfront need is the
            // largest per-item peak (zip temp + base peak, on the
            // same name/prefix hints the service sniffs per item;
            // an unsettled .cia is charged as DSiWare, its worst
            // case), not a multiplier of the summed sizes.
            val peakNeededBytes = zipEntries.maxOfOrNull { entry ->
                val hint = entry.ndsHint
                spaceNeededBytes(entry.size, spaceHeadroomMultiplier(
                    isNds = hint == BatchNdsHint.Nds,
                    isTwlCia = hint != BatchNdsHint.NotNds && entry.name.isCiaName(),
                    fromZip = true,
                    threeDsRomName = entry.name.isThreeDsRomName(),
                    useNcsdRebuild = format.useNcsdRebuild,
                ))
            } ?: 0L
            val check = checkFreeSpace(ctx, peakNeededBytes, uri)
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
        val controlsContent: @Composable () -> Unit = {
            if (inputMode != InputMode.Zip) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Button(
                        enabled = !inputSwitchDisabled,
                        onClick = { pickSingleFile.launch(arrayOf("application/octet-stream", "application/x-nintendo-ds-rom", "*/*")) },
                        modifier = Modifier.weight(1f),
                    ) {
                        Text(
                            text = if (inputMode == InputMode.SingleFile)
                                singleFileName ?: stringResource(R.string.single_pick)
                            else stringResource(R.string.single_pick),
                            maxLines = 1,
                            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                        )
                    }
                    if (inputMode == InputMode.SingleFile) {
                        IconButton(
                            onClick = { resetForNewInput(); inputMode = InputMode.None },
                            enabled = !inputSwitchDisabled,
                        ) {
                            Icon(
                                imageVector = Icons.Filled.Close,
                                contentDescription = stringResource(R.string.action_clear),
                            )
                        }
                    }
                }
                Text(
                    stringResource(R.string.single_pick_help),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                singleFileError?.let { msg ->
                    Text(
                        msg,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
            if (inputMode != InputMode.SingleFile) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    OutlinedButton(
                        enabled = !inputSwitchDisabled,
                        onClick = {
                            pickZipFile.launch(arrayOf("application/zip", "application/x-zip-compressed", "*/*"))
                        },
                        modifier = Modifier.weight(1f),
                    ) {
                        Text(
                            text = when {
                                inputMode != InputMode.Zip -> stringResource(R.string.batch_pick_zip)
                                zipScanning -> "${pickedZipName ?: "?"}  (scanning…)"
                                else -> "${pickedZipName ?: "?"}  ($zipEntryCount inside)"
                            },
                            maxLines = 1,
                            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                        )
                    }
                    if (inputMode == InputMode.Zip) {
                        IconButton(
                            onClick = { resetForNewInput(); inputMode = InputMode.None },
                            enabled = !inputSwitchDisabled,
                        ) {
                            Icon(
                                imageVector = Icons.Filled.Close,
                                contentDescription = stringResource(R.string.action_clear),
                            )
                        }
                    }
                }
                if (zipScanning) {
                    LinearProgressIndicator(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 4.dp),
                    )
                }
                if (inputMode == InputMode.Zip && !zipScanning && zipEntries.isEmpty()) {
                    Text(
                        stringResource(R.string.batch_zip_no_files),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                Text(
                    stringResource(R.string.batch_pick_zip_help),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            val info = (state.ndsVerdict as? NdsVerdict.Nds)?.info
            if (inputMode == InputMode.SingleFile) {
                if (info != null) {
                    NdsPreviewCard(info)
                } else {
                    GamePreviewCard(gamePreview, previewLoading)
                }
            } else if (inputMode == InputMode.Zip && !isBatch && info != null) {
                // A single-entry zip sniffed as an NDS title gets
                // the card (banner icon included) instead.
                NdsPreviewCard(info)
            } else {
                MetadataLine(metadata)
            }

            if (inputMode != InputMode.None) {
                // One verdict drives the rows. A single input follows
                // isNdsHint (settled sniff, else name/prefix hint):
                // a DSiWare .cia shows the NDS row though its name
                // looks 3DS, a sniffed-not-NDS file the 3DS row. A
                // batch zip follows its entries' pick-time hints
                // (stored on the entries at scan time): a settled
                // NDS entry counts toward the NDS row, a settled
                // non-NDS entry toward the 3DS row, and an Unknown
                // entry toward both -- it may settle either way, and
                // batch prep settles it before naming its output.
                val entryHints = zipEntries.map { it.ndsHint }
                val zipHasNds = entryHints.any {
                    it == BatchNdsHint.Nds || it == BatchNdsHint.Unknown
                }
                val zipHas3ds = entryHints.any {
                    it == BatchNdsHint.NotNds || it == BatchNdsHint.Unknown
                }
                val showNdsRow = if (isBatch) zipHasNds else state.isNdsHint(ctx)
                val showThreeDsRow = if (isBatch) zipHas3ds else !showNdsRow
                val bothRows = showThreeDsRow && showNdsRow
                val useNdsForAction = !isBatch && showNdsRow
                if (!bothRows) {
                    Text(
                        stringResource(R.string.format_label),
                        style = MaterialTheme.typography.labelLarge,
                    )
                }
                if (showThreeDsRow) {
                    if (bothRows) {
                        Text(
                            stringResource(R.string.format_label_3ds),
                            style = MaterialTheme.typography.labelLarge,
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        OutputFormat.entries.forEach { f ->
                            FilterChip(
                                selected = format == f,
                                onClick = { format = f },
                                label = { Text(".${f.extension}") },
                            )
                        }
                    }
                    Text(
                        text = stringResource(
                            when (format) {
                                OutputFormat.Cia -> R.string.format_desc_cia
                                OutputFormat.Cci -> R.string.format_desc_cci
                                OutputFormat.ThreeDs -> R.string.format_desc_3ds
                            }
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (showNdsRow) {
                    if (bothRows) {
                        Text(
                            stringResource(R.string.format_label_nds),
                            style = MaterialTheme.typography.labelLarge,
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        FilterChip(
                            selected = ndsFormat.extension == "nds",
                            onClick = { ndsFormat = ndsFormat.withExtension("nds") },
                            label = { Text(".nds") },
                        )
                        FilterChip(
                            selected = ndsFormat.extension == "dsi",
                            onClick = { ndsFormat = ndsFormat.withExtension("dsi") },
                            label = { Text(".dsi") },
                        )
                        FilterChip(
                            selected = ndsFormat.trimmed,
                            onClick = { ndsFormat = ndsFormat.withTrimmed(!ndsFormat.trimmed) },
                            label = { Text(stringResource(R.string.nds_trimmed)) },
                        )
                    }
                    Text(
                        text = stringResource(
                            if (ndsFormat.trimmed) {
                                R.string.format_desc_nds_trimmed
                            } else {
                                R.string.format_desc_nds_decrypted
                            },
                            ndsFormat.extension,
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                if (isBatch && zipHas3ds && format != OutputFormat.Cia) {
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
                            label = { Text(stringResource(R.string.batch_zip_flat)) },
                        )
                        FilterChip(
                            selected = zipGrouped,
                            onClick = { zipGrouped = true },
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

                // A batch needs the bound service; a single decrypt does not.
                val canStart = !isRunning &&
                    !resolvingOutputName &&
                    !preparingBatch &&
                    (!isBatch || service != null) &&
                    (batchState?.value !is BatchState.Running) &&
                    !zipScanning &&
                    when (inputMode) {
                        InputMode.SingleFile -> singleFileUri != null
                        InputMode.Zip -> pickedZipUri != null && zipEntryCount > 0
                        else -> false
                    }
                Button(
                    enabled = canStart,
                    modifier = Modifier.fillMaxWidth(),
                    onClick = {
                        if (isBatch) {
                            pickOutputTree.launch(null)
                        } else {
                            resolvingOutputName = true
                            val clickedNdsFormat = ndsFormat
                            val clickedFormat = format
                            val clickedGeneration = state.inputGeneration
                            val template = outputTemplateState.value
                            val baseName = when (inputMode) {
                                InputMode.SingleFile -> singleFileName?.substringBeforeLast('.')
                                InputMode.Zip -> pickedZipName?.substringBeforeLast('.')
                                else -> null
                            } ?: "decrypted"
                            appScope.launch {
                                try {
                                    val isNds = state.isNdsForNaming(ctx, clickedGeneration)
                                    if (state.inputGeneration != clickedGeneration) return@launch
                                    val suggestedName = if (isNds) {
                                        applyTemplate(template, baseName, clickedNdsFormat)
                                    } else {
                                        applyTemplate(template, baseName, clickedFormat)
                                    }
                                    pickOutputFile.launch(suggestedName)
                                } finally {
                                    if (state.inputGeneration == clickedGeneration) {
                                        resolvingOutputName = false
                                    }
                                }
                            }
                        }
                    },
                ) {
                    Text(
                        when {
                            isBatch && zipHas3ds && zipHasNds && ndsFormat.trimmed -> stringResource(R.string.batch_process_all)
                            isBatch && !zipHas3ds && zipHasNds && ndsFormat.trimmed -> stringResource(R.string.batch_trim_all)
                            isBatch -> stringResource(R.string.batch_decrypt_all)
                            useNdsForAction && ndsFormat.trimmed -> stringResource(R.string.single_trim_save_as)
                            else -> stringResource(R.string.single_save_as)
                        }
                    )
                }

                if (preparingBatch) {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    Text(
                        stringResource(R.string.batch_preparing),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                if (isRunning && !isBatch) {
                    OutlinedButton(
                        modifier = Modifier.fillMaxWidth(),
                        onClick = {
                            runCatching { Cia3ds.get(ctx).cancel() }
                            runningJob?.cancel()
                            service?.cancel()
                        },
                    ) { Text(stringResource(R.string.single_cancel)) }
                }

                FormatFallbackWarning(requested = format, metadata = metadata)

                if (!isBatch && lastResult is DecryptResult.Success && output != null) {
                    val shareTitle = stringResource(R.string.single_share_decrypted)
                    OutlinedButton(
                        modifier = Modifier.fillMaxWidth(),
                        onClick = {
                            val send = Intent(Intent.ACTION_SEND).apply {
                                type = "application/octet-stream"
                                putExtra(Intent.EXTRA_STREAM, output)
                                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                            }
                            ctx.startActivity(Intent.createChooser(send, shareTitle))
                        },
                    ) { Text(stringResource(R.string.single_share)) }
                }
            }

            Box(modifier = Modifier.fillMaxWidth())
        }
        val statusLogContent: @Composable ColumnScope.() -> Unit = {
            if (isBatch) {
                if (batchState?.value !is BatchState.Running && status.isNotEmpty()) {
                    Text(
                        text = status,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                BatchStateBlock(
                    state = batchState?.value,
                    onCancel = {
                        runCatching { Cia3ds.get(ctx).cancel() }
                        runningJob?.cancel()
                        service?.cancel()
                    },
                )
                LogPanel(
                    lines = (batchState?.value as? BatchState.Running)?.currentLog ?: emptyList(),
                    modifier = Modifier.weight(1f),
                    onCopy = {
                        val running = batchState?.value as? BatchState.Running ?: return@LogPanel
                        val cm = ctx.getSystemService(android.content.ClipboardManager::class.java)
                        cm?.setPrimaryClip(
                            android.content.ClipData.newPlainText(
                                "cia3dsnds log",
                                running.currentLog.joinToString("\n"),
                            )
                        )
                    },
                    onSave = { launchSaveLog() },
                )
            } else {
                if (isRunning || lastResult != null) {
                    ProgressCard(
                        percent = percent,
                        statusMessage = status.ifEmpty { "Working…" },
                        isRunning = isRunning,
                        lastResult = lastResult,
                    )
                }
                LogPanel(
                    lines = logLines,
                    modifier = Modifier.weight(1f),
                    onCopy = {
                        val cm = ctx.getSystemService(android.content.ClipboardManager::class.java)
                        cm?.setPrimaryClip(
                            android.content.ClipData.newPlainText("cia3dsnds log", logLines.joinToString("\n"))
                        )
                    },
                    onSave = { launchSaveLog() },
                )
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
                        .padding(12.dp)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    controlsContent()
                }
            }
        }
        if (singleColumn) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .statusBarsPadding()
                    .padding(start = 12.dp, end = 12.dp, top = 12.dp, bottom = 8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                controlsCard(
                    Modifier
                        .fillMaxWidth()
                        .weight(1f),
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
                    .fillMaxSize()
                    .statusBarsPadding()
                    .padding(start = 12.dp, end = 12.dp, top = 12.dp, bottom = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                controlsCard(
                    Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .padding(top = 8.dp),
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
                        is PendingSpaceWarning.Single -> startSingleAfterOutputPicked(w.output)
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

    LaunchedEffect(singleFileUri) {
        val uri = singleFileUri
        if (uri == null || inputMode != InputMode.SingleFile) {
            gamePreview = null
            previewLoading = false
            return@LaunchedEffect
        }
        val effectGeneration = state.inputGeneration
        gamePreview = null
        previewLoading = true
        val sniff = runCatchingCancellable { Cia3ds.get(ctx).ndsInfo(uri) }
            .getOrElse { NdsSniffResult.Failed(it.message ?: "NDS sniff failed") }
        if (state.inputGeneration != effectGeneration) return@LaunchedEffect
        // Cache settled verdicts either way: not-NDS is a result
        // too, and rows, naming, space and dispatch all read the
        // one verdict from state instead of sniffing this file
        // again. A failed sniff caches nothing (see storeNdsSniff);
        // the 3DS preview below is attempted just the same.
        state.storeNdsSniff(effectGeneration, sniff)
        if (sniff !is NdsSniffResult.Nds) {
            gamePreview = runCatchingCancellable { Cia3ds.get(ctx).preview(uri) }.getOrNull()
            if (state.inputGeneration != effectGeneration) return@LaunchedEffect
        }
        previewLoading = false
    }

    // A single-entry zip holding a .cia may be a DSiWare title; sniff
    // its entry now so the format rows and save-as name follow the
    // NDS side before the user taps save.
    LaunchedEffect(pickedZipUri, zipEntries) {
        if (inputMode != InputMode.Zip || zipEntries.size != 1) return@LaunchedEffect
        val entry = zipEntries.first()
        if (!entry.name.isCiaName()) return@LaunchedEffect
        val zipUri = pickedZipUri ?: return@LaunchedEffect
        val effectGeneration = state.inputGeneration
        val sniff = withContext(Dispatchers.IO) { sniffNdsEntry(ctx, zipUri, entry) }
        if (state.inputGeneration == effectGeneration) {
            state.storeNdsSniff(effectGeneration, sniff)
        }
    }

    LaunchedEffect(incomingUriState.value) {
        val uri = incomingUriState.value ?: return@LaunchedEffect
        try {
            // Same gate as the pickers: while a job runs, an incoming
            // file must not reset the UI (that would orphan the job,
            // which resetRuntime cannot cancel). Ignore it -- the
            // user can open the file again once the job finishes.
            if (!inputSwitchDisabled) {
                val name = DocumentFile.fromSingleUri(ctx, uri)?.name
                val lower = name?.lowercase() ?: ""
                when {
                    lower.endsWith(".zip") -> acceptZip(uri, name)
                    lower.isSupportedInputName() -> acceptSingle(uri, name)
                    else -> {
                        singleFileError = ctx.getString(R.string.incoming_unsupported)
                    }
                }
            }
        } finally {
            incomingUriState.value = null
        }
    }
}

@Composable
private fun MetadataLine(metadata: DecryptMetadata) {
    val subtitle = metadata.subtitleText()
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
    iconFilterQuality: FilterQuality? = null,
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant,
        ),
    ) {
        Row(
            modifier = Modifier.padding(12.dp),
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
                        // Null keeps the default filtering (the 3DS
                        // card); the NDS card passes None for sharp
                        // 32x32 banner pixels.
                        if (iconFilterQuality != null) {
                            Image(
                                bitmap = icon.asImageBitmap(),
                                contentDescription = null,
                                contentScale = ContentScale.Fit,
                                filterQuality = iconFilterQuality,
                                modifier = Modifier.fillMaxSize(),
                            )
                        } else {
                            Image(
                                bitmap = icon.asImageBitmap(),
                                contentDescription = null,
                                contentScale = ContentScale.Fit,
                                modifier = Modifier.fillMaxSize(),
                            )
                        }
                    } else if (loading) {
                        CircularProgressIndicator(modifier = Modifier.size(24.dp), strokeWidth = 2.dp)
                    }
                }
                Spacer(Modifier.width(12.dp))
            }
            Column {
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
        }
    }
}

@Composable
private fun GamePreviewCard(preview: GamePreview?, loading: Boolean) {
    if (preview == null && !loading) return
    PreviewCard(
        title = preview?.name
            ?: preview?.titleId?.takeIf { it.isNotBlank() }
            ?: stringResource(R.string.preview_reading),
        subtitle = titleSubtitleParts(preview?.kind, preview?.version, preview?.titleId)
            .joinToString("  ·  "),
        icon = preview?.icon,
        loading = loading,
    )
}

@Composable
private fun NdsPreviewCard(info: NdsInfo) {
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
        badge = ndsFamilyBadge(info.family),
        reserveIconSlot = false,
        iconFilterQuality = FilterQuality.None,
    )
}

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
private fun BatchStateBlock(state: BatchState?, onCancel: () -> Unit) {
    val ctx = LocalContext.current
    when (state) {
        null, BatchState.Idle -> {}
        is BatchState.Running -> {
            Text(
                stringResource(R.string.batch_overall_progress) + ": " +
                    stringResource(R.string.batch_progress, state.index + 1, state.total),
                fontWeight = FontWeight.Medium,
            )
            LinearProgressIndicator(
                progress = { (state.index.toFloat() / state.total.coerceAtLeast(1)) },
                modifier = Modifier.fillMaxWidth(),
            )
            Text(
                stringResource(R.string.batch_file_progress) + ": ${state.currentName}",
                style = MaterialTheme.typography.bodySmall,
            )
            val runningMeta = parseMetadata(state.currentLog)
            val runningSubtitle = runningMeta.subtitleText()
            if (runningSubtitle.isNotEmpty()) {
                Text(
                    runningSubtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            LinearProgressIndicator(
                progress = { (state.currentPercent.coerceIn(0, 100)) / 100f },
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedButton(
                onClick = onCancel,
                modifier = Modifier.fillMaxWidth(),
            ) { Text(stringResource(R.string.batch_cancel)) }
        }
        is BatchState.Done -> {
            val ok = state.results.count { it.result is DecryptResult.Success }
            val skipped = state.results.count { it.result is DecryptResult.AlreadyDecrypted }
            val failed = state.results.size - ok - skipped
            Text(
                stringResource(R.string.batch_done_summary, ok, skipped, failed),
                fontWeight = FontWeight.Medium,
            )
            state.results.forEach { r ->
                val color = when (r.result) {
                    is DecryptResult.Success -> MaterialTheme.colorScheme.onSurface
                    is DecryptResult.AlreadyDecrypted -> MaterialTheme.colorScheme.tertiary
                    is DecryptResult.Failure -> MaterialTheme.colorScheme.error
                }
                val tag = when (val rr = r.result) {
                    is DecryptResult.Success -> "ok"
                    is DecryptResult.AlreadyDecrypted -> "skipped"
                    is DecryptResult.Failure -> rr.message
                }
                Text(
                    "• ${r.name}: $tag",
                    color = color,
                    style = MaterialTheme.typography.bodySmall,
                )
                val meta = parseMetadata(r.log)
                val subtitle = meta.subtitleText()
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

private fun parseMetadata(log: List<String>): DecryptMetadata {
    var meta = DecryptMetadata()
    for (line in log) {
        if (line.trim().startsWith("META:")) meta = meta.mergedWith(line)
    }
    return meta
}

// The one family-label map: every subtitle and preview badge uses it.
@Composable
private fun ndsFamilyBadge(family: NdsFamily?): String? = when (family) {
    NdsFamily.Nds -> stringResource(R.string.nds_badge_nds)
    NdsFamily.DsiEnhanced -> stringResource(R.string.nds_badge_dsi_enhanced)
    NdsFamily.DsiOnly -> stringResource(R.string.nds_badge_dsi_only)
    null -> null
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

@Composable
private fun DecryptMetadata.subtitleText(): String =
    buildList {
        ndsFamilyBadge(ndsFamily)?.let { add(it) }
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

// Pick-time zip index: one scan of the archive, kept in UI state so
// batch prep never re-scans the zip per entry. Only supported inputs
// are indexed, matching what the pickers accept. Each surviving
// entry's name/prefix hint is classified once here, on the IO
// thread the pick runs on, and stored on the entry: composition,
// the format rows and batch prep then read the stored verdict
// instead of paying a native prefix test per recomposition.
private fun scanZipIndex(ctx: Context, uri: Uri): List<ZipEntryInfo> =
    scanZip(ctx, uri)
        .filter { it.name.isSupportedInputName() }
        .map { entry ->
            ZipEntryInfo(
                entry.name,
                entry.size,
                entry.index,
                entry.prefix,
                ndsHint = zipEntryNdsHint(ctx, entry),
            )
        }

private suspend fun sniffNdsEntry(
    ctx: Context,
    zipUri: Uri,
    entry: ZipEntryInfo,
): NdsSniffResult {
    // A .cia entry's DSiWare-ness is decided by its leading bytes alone
    // (the TMD title id), so a plain 3DS CIA never pays for a full-entry
    // temp copy just to be sniffed. The prefix comes from the pick-time
    // zip index; only a TWL entry — or one the prefix does not settle —
    // is extracted in full below, by entry index. Used for the
    // single-entry zip paths (preview and naming fallback) and by
    // batch prep, which settles Unknown-hint entries through this
    // sniff before it creates and names their outputs; the service
    // still sniffs its own extracted temp per item authoritatively.
    if (entry.name.isCiaName()) {
        val twl = entry.prefix?.let { runCatchingCancellable { Cia3ds.get(ctx).isTwlCia(it) }.getOrNull() }
        if (twl == 0) return NdsSniffResult.NotNds
    }
    val tmp = extractZipEntryToTemp(ctx, zipUri, entry.index, entry.name)
        ?: return NdsSniffResult.Failed("could not extract entry from zip")
    return try {
        runCatchingCancellable { Cia3ds.get(ctx).ndsInfo(Uri.fromFile(tmp)) }
            .getOrElse { NdsSniffResult.Failed(it.message ?: "NDS sniff failed") }
    } finally {
        runCatching { tmp.delete() }
    }
}

// The name/prefix hint for one zip entry, computed once at pick
// time by scanZipIndex and stored on the entry: a plain-ROM entry
// whose retained header bytes pass the ROM-header test is Nds, one
// whose full 0x160 header fails it is NotNds (the full sniff starts
// with the same test, so the verdicts agree), and a plain-ROM entry
// shorter than the header is Unknown; a .cia is decided by the TWL
// prefix test, Unknown when the prefix settles nothing; anything
// else is NotNds. Unknown entries are settled by a full sniff at
// batch prep, before their output is named.
private fun zipEntryNdsHint(ctx: Context, entry: ZipEntryInfo): BatchNdsHint = when {
    entry.name.isNdsRomName() -> {
        val prefix = entry.prefix
        if (prefix == null || prefix.size < NDS_HEADER_PREFIX_BYTES) {
            BatchNdsHint.Unknown
        } else when (runCatching { Cia3ds.get(ctx).isNdsRomPrefix(prefix) }.getOrNull()) {
            true -> BatchNdsHint.Nds
            false -> BatchNdsHint.NotNds
            null -> BatchNdsHint.Unknown
        }
    }
    entry.name.isCiaName() -> when (
        entry.prefix?.let { runCatching { Cia3ds.get(ctx).isTwlCia(it) }.getOrNull() }
    ) {
        1 -> BatchNdsHint.Nds
        0 -> BatchNdsHint.NotNds
        else -> BatchNdsHint.Unknown
    }
    else -> BatchNdsHint.NotNds
}

private suspend fun buildBatchItemsForZip(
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
    val targetDir: DocumentFile = if (zipGrouped) {
        outDir.findFile(zipBaseName)?.takeIf { it.isDirectory }
            ?: outDir.createDirectory(zipBaseName)
            ?: return emptyList()
    } else {
        outDir
    }
    val out = mutableListOf<BatchItem>()
    // Names assigned in this batch (lowercased): a later entry must not
    // reuse one, or findFile below would delete the earlier output file.
    val usedOutNames = mutableSetOf<String>()
    for (entry in entries) {
        val entryName = entry.name
        val entryFileName = entryName.substringAfterLast('/')
        val baseName = entryFileName.substringBeforeLast('.')
        // Prep names the output from the settled hint only. A
        // settled entry is never extracted at prep (the service
        // extracts it once and sniffs its own temp before
        // dispatching, so a batch of large ROMs pays one extraction,
        // not two); an Unknown entry is settled here by sniffing
        // its extracted entry first, so the created file's extension
        // always matches the family the service will dispatch. An
        // entry whose settling sniff fails is skipped: no output is
        // created under a guessed name.
        var hint = entry.ndsHint
        if (hint == BatchNdsHint.Unknown) {
            hint = when (sniffNdsEntry(ctx, zipUri, entry)) {
                is NdsSniffResult.Nds -> BatchNdsHint.Nds
                NdsSniffResult.NotNds -> BatchNdsHint.NotNds
                is NdsSniffResult.Failed -> {
                    Log.e(TAG, "batch prep: could not settle ${entry.name}, skipping it")
                    continue
                }
            }
        }
        var outName = if (hint == BatchNdsHint.Nds) {
            applyTemplate(template, baseName, ndsFormat)
        } else {
            applyTemplate(template, baseName, format)
        }
        if (outName.lowercase() in usedOutNames) {
            val stem = outName.substringBeforeLast('.', outName)
            val ext = outName.substringAfterLast('.', "")
            var n = 2
            while (true) {
                val candidate = if (ext.isEmpty()) "$stem ($n)" else "$stem ($n).$ext"
                if (candidate.lowercase() !in usedOutNames) {
                    outName = candidate
                    break
                }
                n += 1
            }
        }
        usedOutNames.add(outName.lowercase())
        val outFile = targetDir.findFile(outName)?.also { it.delete() }
            .let { targetDir.createFile("application/octet-stream", outName) }
            ?: continue
        out.add(
            BatchItem(
                source = BatchSource.ZipEntry(zipUri, entryName, entry.index),
                output = outFile.uri,
                displayName = "$zipName / $entryFileName",
                inputSizeBytes = entry.size,
                ndsFormat = if (hint == BatchNdsHint.Nds) ndsFormat else null,
                ndsHint = hint,
            )
        )
    }
    return out
}

sealed interface PendingSpaceWarning {
    val available: Long
    val needed: Long

    data class Single(val output: Uri, override val available: Long, override val needed: Long) : PendingSpaceWarning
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

// The first maxBytes of a picked file, for the prefix tests in
// isNdsForNaming. Null when the uri cannot be opened.
private fun readUriPrefix(ctx: Context, uri: Uri, maxBytes: Int): ByteArray? = runCatching {
    ctx.contentResolver.openInputStream(uri)?.use { input ->
        val buf = java.io.ByteArrayOutputStream()
        val scratch = ByteArray(DEFAULT_BUFFER_SIZE)
        var remaining = maxBytes
        while (remaining > 0) {
            val read = input.read(scratch, 0, minOf(scratch.size, remaining))
            if (read <= 0) break
            buf.write(scratch, 0, read)
            remaining -= read
        }
        buf.toByteArray()
    }
}.getOrNull()

private fun inputSizeForUri(ctx: Context, uri: Uri): Long = when (uri.scheme) {
    "file" -> uri.path?.let { File(it).length() } ?: 0L
    else -> DocumentFile.fromSingleUri(ctx, uri)?.length()?.takeIf { it > 0 } ?: 0L
}

private fun lowSpaceLogLine(inputBytes: Long, neededBytes: Long, availableBytes: Long): String =
    "space preflight failed: inputBytes=$inputBytes neededBytes=$neededBytes availableBytes=$availableBytes"

private const val MAX_LOG_LINES = 50000
private const val TAG = "cia3ds-ui"
