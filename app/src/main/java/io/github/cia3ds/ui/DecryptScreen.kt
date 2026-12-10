package io.github.cia3ds.ui

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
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
import io.github.cia3ds.jni.OutputFormat
import io.github.cia3ds.jni.TitleKind
import io.github.cia3ds.jni.isSupportedInputName
import io.github.cia3ds.jni.isThreeDsRomName
import io.github.cia3ds.prefs.applyTemplate
import io.github.cia3ds.service.BatchItem
import io.github.cia3ds.service.BatchSource
import io.github.cia3ds.service.BatchState
import io.github.cia3ds.service.DecryptionService
import io.github.cia3ds.util.LogStream
import io.github.cia3ds.util.NCSD_SPACE_HEADROOM_MULTIPLIER
import io.github.cia3ds.util.NDS_SPACE_HEADROOM_MULTIPLIER
import io.github.cia3ds.util.NDS_ZIP_SPACE_HEADROOM_MULTIPLIER
import io.github.cia3ds.util.SpaceCheckResult
import io.github.cia3ds.util.SPACE_HEADROOM_MULTIPLIER
import io.github.cia3ds.util.checkFreeSpace
import io.github.cia3ds.util.formatBytes
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID
import java.util.zip.ZipInputStream

enum class InputMode { None, SingleFile, Zip }

class DecryptUiState {
    var inputMode by mutableStateOf(InputMode.None)
    var singleFileUri by mutableStateOf<Uri?>(null)
    var singleFileName by mutableStateOf<String?>(null)
    var pickedZipUri by mutableStateOf<Uri?>(null)
    var pickedZipName by mutableStateOf<String?>(null)
    var zipEntryNames by mutableStateOf<List<String>>(emptyList())
    var zipScanning by mutableStateOf(false)
    var output by mutableStateOf<Uri?>(null)
    var format by mutableStateOf(OutputFormat.Cia)
    var ndsFormat by mutableStateOf(NdsOutputFormat.Nds)
    var ndsInfo by mutableStateOf<NdsInfo?>(null)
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
        zipEntryNames = emptyList()
        zipScanning = false
        gamePreview = null
        ndsInfo = null
        previewLoading = false
        resetRuntime()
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
            val resolvedNdsInfo = ndsInfo ?: engine.ndsInfo(inUri)
            val capturedNdsFormat = ndsFormat
            if (resolvedNdsInfo != null) {
                ndsInfo = resolvedNdsInfo
                val infoLine = "nds: family=${resolvedNdsInfo.family.token} secure=${resolvedNdsInfo.secure.token} " +
                    "modcrypt=${resolvedNdsInfo.modcrypt.token} format=${capturedNdsFormat.token()}"
                logLines += infoLine
                LogStream.append(infoLine)
            }
            val inputBytes = inputSizeForUri(ctx, inUri)
            // The extracted zip temp (pendingTempFile), when present, already
            // occupies cache space, so StatFs available already excludes it:
            // staged + output is the remaining 2x. Zip entries are charged
            // the full 3x upfront at pick time, before extraction.
            when (val space = checkFreeSpace(ctx, inputBytes, outUri, spaceHeadroomMultiplier(displayName, format, resolvedNdsInfo != null))) {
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
                                    if (resolvedNdsInfo != null && capturedNdsFormat.trimmed) {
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
                val firstEntry = zipEntryNames.firstOrNull() ?: return
                isRunning = true
                status = "Extracting from zip…"
                percent = 0
                logLines.clear()
                LogStream.start(ctx)
                val extractMsg = "extracting $firstEntry…"
                logLines += extractMsg
                LogStream.append(extractMsg)
                val extractGeneration = inputGeneration
                runningJob = appScope.launch {
                    val pair = withContext(Dispatchers.IO) {
                        extractZipEntryToTemp(ctx, zipUri, firstEntry)
                    }
                    if (inputGeneration != extractGeneration) {
                        pair?.first?.let { runCatching { it.delete() } }
                        return@launch
                    }
                    if (pair == null) {
                        val err = "ERR: could not extract entry from zip"
                        logLines += err
                        LogStream.append(err)
                        LogStream.stop()
                        isRunning = false
                        runningJob = null
                        lastResult = DecryptResult.Failure("zip extract failed")
                        status = ctx.getString(R.string.error_generic, "zip extract failed")
                        return@launch
                    }
                    val (extracted, displayName) = pair
                    val extractedNdsInfo = runCatchingCancellable {
                        Cia3ds.get(ctx).ndsInfo(Uri.fromFile(extracted))
                    }.getOrNull()
                    if (extractedNdsInfo != null) {
                        ndsInfo = extractedNdsInfo
                    }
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

    // Sniff the single input for output naming. The preview effect only covers
    // SingleFile, and a Zip entry is only sniffed after the output is picked,
    // so the save-as name must wait for this instead of trusting the file-name
    // guess. Returns the cached info when the preview sniff already finished.
    // The caller passes the input generation from the click; if the input
    // changed while sniffing (resetForNewInput bumps the generation), the
    // result is dropped instead of caching it for the new file.
    suspend fun sniffNdsInfoForNaming(ctx: Context, clickedGeneration: Int): NdsInfo? {
        if (clickedGeneration != inputGeneration) return null
        ndsInfo?.let { return it }
        val info = when (inputMode) {
            InputMode.SingleFile -> {
                val uri = singleFileUri ?: return null
                runCatchingCancellable { Cia3ds.get(ctx).ndsInfo(uri) }.getOrNull()
            }
            InputMode.Zip -> {
                val zipUri = pickedZipUri ?: return null
                val firstEntry = zipEntryNames.firstOrNull() ?: return null
                // A .cia entry can be a DSiWare title; sniffing it tells
                // the save-as name to use the NDS format instead.
                val firstIsCia = firstEntry.substringAfterLast('/').lowercase().endsWith(".cia")
                if (!isNdsEntryName(firstEntry) && !firstIsCia) {
                    null
                } else {
                    withContext(Dispatchers.IO) { sniffNdsEntry(ctx, zipUri, firstEntry) }
                }
            }
            else -> null
        }
        if (info != null && clickedGeneration == inputGeneration) {
            ndsInfo = info
        }
        return info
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
        val entryNamesSnapshot = zipEntryNames.toList()
        val capturedFormat = format
        val capturedNdsFormat = ndsFormat
        val capturedGrouped = zipGrouped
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
                        entryNames = entryNamesSnapshot,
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
                    logLines += err
                    LogStream.append(err)
                    status = ctx.getString(R.string.error_generic, "no files could be prepared")
                    return@launch
                }
                if (service == null) {
                    val err = "ERR: batch service unavailable"
                    Log.e(TAG, err)
                    logLines += err
                    LogStream.append(err)
                    status = ctx.getString(R.string.error_generic, "batch service unavailable")
                    return@launch
                }
                val intent = Intent(ctx, DecryptionService::class.java)
                ctx.startForegroundService(intent)
                service.startBatch(items, capturedFormat, capturedNdsFormat)
            } catch (t: CancellationException) {
                throw t
            } catch (t: Throwable) {
                if (inputGeneration == prepareGeneration) {
                    val err = "ERR: batch preparation failed: ${t.message}"
                    Log.e(TAG, err, t)
                    logLines += err
                    LogStream.append(err)
                    status = ctx.getString(
                        R.string.error_generic,
                        t.message ?: "batch preparation failed",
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
    var zipEntryNames by state::zipEntryNames
    var zipScanning by state::zipScanning
    val zipEntryCount = zipEntryNames.size
    var output by state::output

    var format by state::format
    var ndsFormat by state::ndsFormat
    var ndsInfo by state::ndsInfo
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
    }

    val pickZipFile = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            runCatching {
                ctx.contentResolver.takePersistableUriPermission(
                    uri, Intent.FLAG_GRANT_READ_URI_PERMISSION,
                )
            }
            resetForNewInput()
            inputMode = InputMode.Zip
            pickedZipUri = uri
            pickedZipName = DocumentFile.fromSingleUri(ctx, uri)?.name
            zipScanning = true
            val scanGeneration = state.inputGeneration
            appScope.launch {
                val names = withContext(Dispatchers.IO) { listZipEntries(ctx, uri) }
                if (state.inputGeneration != scanGeneration) return@launch
                zipEntryNames = names
                zipScanning = false
            }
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
                pickedZipUri,
                zipEntryNames.firstOrNull(),
            )
            val spaceName = singleFileName ?: zipEntryNames.firstOrNull() ?: "input"
            val spaceIsNds = ndsInfo != null || guessNdsFamily(spaceName) != null
            val check = checkFreeSpace(ctx, inputBytes, uri, spaceHeadroomMultiplier(spaceName, format, spaceIsNds, inputMode == InputMode.Zip))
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
            val zipUri = pickedZipUri ?: return@rememberLauncherForActivityResult
            val totalBytes = batchInputSizeBytes(ctx, zipUri, zipEntryNames)
            val batchMultiplier = if (zipEntryNames.any { isNdsEntryName(it) } &&
                zipEntryNames.none { isThreeDsEntryName(it) }) {
                NDS_SPACE_HEADROOM_MULTIPLIER
            } else {
                SPACE_HEADROOM_MULTIPLIER
            }
            val check = checkFreeSpace(ctx, totalBytes, uri, batchMultiplier)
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
            val inputSwitchDisabled = isRunning ||
                batchState?.value is BatchState.Running || preparingBatch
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
                Text(
                    stringResource(R.string.batch_pick_zip_help),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            val info = ndsInfo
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
                val zipHas3ds = zipEntryNames.any { isThreeDsEntryName(it) }
                val zipHasNds = zipEntryNames.any { isNdsEntryName(it) }
                val singleGuessFamily = guessNdsFamily(singleFileName)
                // A single-entry zip whose entry sniffed as an NDS
                // title (a DSiWare .cia) follows the NDS row even
                // though its name looks like a 3DS entry.
                val zipSingleNdsInfo = inputMode == InputMode.Zip && !isBatch && ndsInfo != null
                val showThreeDsRow = when (inputMode) {
                    InputMode.SingleFile -> ndsInfo == null && singleGuessFamily == null
                    InputMode.Zip -> (zipHas3ds || !zipHasNds) && !zipSingleNdsInfo
                    InputMode.None -> false
                }
                val showNdsRow = when (inputMode) {
                    InputMode.SingleFile -> ndsInfo != null || singleGuessFamily != null
                    InputMode.Zip -> zipHasNds || zipSingleNdsInfo
                    InputMode.None -> false
                }
                val bothRows = showThreeDsRow && showNdsRow
                val useNdsForAction = when (inputMode) {
                    InputMode.SingleFile -> showNdsRow
                    InputMode.Zip -> zipEntryNames.firstOrNull()?.let { isNdsEntryName(it) } == true || zipSingleNdsInfo
                    InputMode.None -> false
                }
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

                val canStart = !isRunning &&
                    !resolvingOutputName &&
                    !preparingBatch &&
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
                            val clickedUseNds = useNdsForAction
                            val clickedGeneration = state.inputGeneration
                            val template = outputTemplateState.value
                            val baseName = when (inputMode) {
                                InputMode.SingleFile -> singleFileName?.substringBeforeLast('.')
                                InputMode.Zip -> pickedZipName?.substringBeforeLast('.')
                                else -> null
                            } ?: "decrypted"
                            appScope.launch {
                                try {
                                    val resolvedInfo = state.sniffNdsInfoForNaming(ctx, clickedGeneration)
                                    if (state.inputGeneration != clickedGeneration) return@launch
                                    val suggestedName = if (clickedUseNds || resolvedInfo != null) {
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
        if (singleColumn) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .statusBarsPadding()
                    .padding(start = 12.dp, end = 12.dp, top = 12.dp, bottom = 8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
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
                Card(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .padding(top = 8.dp),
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
                TextButton(onClick = { pendingLowSpace = null }) {
                    Text(stringResource(android.R.string.ok))
                }
            },
        )
    }

    LaunchedEffect(singleFileUri) {
        val uri = singleFileUri
        if (uri == null || inputMode != InputMode.SingleFile) {
            gamePreview = null
            ndsInfo = null
            previewLoading = false
            return@LaunchedEffect
        }
        val effectGeneration = state.inputGeneration
        gamePreview = null
        ndsInfo = null
        previewLoading = true
        val info = runCatchingCancellable { Cia3ds.get(ctx).ndsInfo(uri) }.getOrNull()
        if (state.inputGeneration != effectGeneration) return@LaunchedEffect
        if (info != null) {
            ndsInfo = info
        } else {
            gamePreview = runCatchingCancellable { Cia3ds.get(ctx).preview(uri) }.getOrNull()
            if (state.inputGeneration != effectGeneration) return@LaunchedEffect
        }
        previewLoading = false
    }

    // A single-entry zip holding a .cia may be a DSiWare title; sniff
    // its entry now so the format rows and save-as name follow the
    // NDS side before the user taps save.
    LaunchedEffect(pickedZipUri, zipEntryNames) {
        if (inputMode != InputMode.Zip || zipEntryNames.size != 1) return@LaunchedEffect
        val entry = zipEntryNames.first()
        if (!entry.substringAfterLast('/').lowercase().endsWith(".cia")) return@LaunchedEffect
        val zipUri = pickedZipUri ?: return@LaunchedEffect
        val effectGeneration = state.inputGeneration
        val info = withContext(Dispatchers.IO) { sniffNdsEntry(ctx, zipUri, entry) }
        if (info != null && state.inputGeneration == effectGeneration) {
            ndsInfo = info
        }
    }

    LaunchedEffect(incomingUriState.value) {
        val uri = incomingUriState.value ?: return@LaunchedEffect
        val name = DocumentFile.fromSingleUri(ctx, uri)?.name
        val lower = name?.lowercase() ?: ""
        when {
            lower.endsWith(".zip") -> {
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
                    val names = withContext(Dispatchers.IO) { listZipEntries(ctx, uri) }
                    if (state.inputGeneration != scanGeneration) return@launch
                    zipEntryNames = names
                    zipScanning = false
                }
            }
            lower.isSupportedInputName() -> {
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
            else -> {
                singleFileError = ctx.getString(R.string.incoming_unsupported)
            }
        }
        incomingUriState.value = null
    }
}

@Composable
private fun MetadataLine(metadata: DecryptMetadata) {
    val parts = buildList {
        metadata.ndsFamily?.let { family ->
            add(
                when (family) {
                    "dsi-enhanced" -> stringResource(R.string.nds_badge_dsi_enhanced)
                    "dsi-only" -> stringResource(R.string.nds_badge_dsi_only)
                    "nds" -> stringResource(R.string.nds_badge_nds)
                    else -> family
                }
            )
        }
        metadata.kind?.takeIf { it != TitleKind.Unknown }?.let { add(it.display) }
        metadata.version?.takeIf { it.isNotBlank() && it != "0" }?.let { add("v$it") }
        metadata.titleId?.takeIf { it.isNotBlank() }?.let { add(it) }
    }
    if (parts.isEmpty()) return
    Text(
        text = parts.joinToString("  ·  "),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
private fun GamePreviewCard(preview: GamePreview?, loading: Boolean) {
    if (preview == null && !loading) return
    val sub = buildList {
        preview?.kind?.takeIf { it != TitleKind.Unknown }?.let { add(it.display) }
        preview?.version?.takeIf { it.isNotBlank() && it != "0" }?.let { add("v$it") }
        preview?.titleId?.takeIf { it.isNotBlank() }?.let { add(it) }
    }.joinToString("  ·  ")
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
            Box(
                modifier = Modifier
                    .size(48.dp)
                    .clip(RoundedCornerShape(8.dp)),
                contentAlignment = Alignment.Center,
            ) {
                val icon = preview?.icon
                if (icon != null) {
                    Image(
                        bitmap = icon.asImageBitmap(),
                        contentDescription = null,
                        contentScale = ContentScale.Fit,
                        modifier = Modifier.fillMaxSize(),
                    )
                } else if (loading) {
                    CircularProgressIndicator(modifier = Modifier.size(24.dp), strokeWidth = 2.dp)
                }
            }
            Spacer(Modifier.width(12.dp))
            Column {
                val title = preview?.name
                    ?: preview?.titleId?.takeIf { it.isNotBlank() }
                    ?: stringResource(R.string.preview_reading)
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                if (sub.isNotEmpty()) {
                    Text(
                        text = sub,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

@Composable
private fun NdsPreviewCard(info: NdsInfo) {
    val sub = buildList {
        info.gamecode.takeIf { it.isNotBlank() }?.let { add(it) }
        info.maker.takeIf { it.isNotBlank() }?.let { add(it) }
    }.joinToString("  ·  ")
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
            // Same 48dp slot as the 3DS card's icon; absent when the
            // ROM has no banner icon, and then the card is text-only
            // as before. FilterQuality.None keeps the 32x32 pixels
            // sharp (nearest-neighbour) at 48dp.
            val icon = info.icon
            if (icon != null) {
                Box(
                    modifier = Modifier
                        .size(48.dp)
                        .clip(RoundedCornerShape(8.dp)),
                    contentAlignment = Alignment.Center,
                ) {
                    Image(
                        bitmap = icon.asImageBitmap(),
                        contentDescription = null,
                        contentScale = ContentScale.Fit,
                        filterQuality = FilterQuality.None,
                        modifier = Modifier.fillMaxSize(),
                    )
                }
                Spacer(Modifier.width(12.dp))
            }
            Column {
                val title = info.bannerTitle.takeIf { it.isNotBlank() }
                    ?: info.title.takeIf { it.isNotBlank() }
                    ?: info.gamecode.takeIf { it.isNotBlank() }
                    ?: stringResource(R.string.nds_preview_unknown_title)
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                if (sub.isNotEmpty()) {
                    Text(
                        text = sub,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                val badge = when (info.family) {
                    NdsFamily.DsiEnhanced -> stringResource(R.string.nds_badge_dsi_enhanced)
                    NdsFamily.DsiOnly -> stringResource(R.string.nds_badge_dsi_only)
                    NdsFamily.Nds -> null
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
private fun FormatFallbackWarning(requested: OutputFormat, metadata: DecryptMetadata) {
    val actual = metadata.actualFormat ?: return
    val mismatch = requested.useNcsdRebuild && actual == ActualFormat.Cia
    if (!mismatch) return
    Text(
        text = stringResource(R.string.single_format_fallback, requested.extension),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.tertiary,
    )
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
            val runningSubtitle = formatSubtitle(runningMeta)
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
                val subtitle = formatSubtitle(meta)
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

@Composable
private fun formatSubtitle(meta: DecryptMetadata): String {
    val familyLabel = when (meta.ndsFamily) {
        "dsi-enhanced" -> stringResource(R.string.nds_badge_dsi_enhanced)
        "dsi-only" -> stringResource(R.string.nds_badge_dsi_only)
        "nds" -> stringResource(R.string.nds_badge_nds)
        else -> meta.ndsFamily
    }
    val parts = buildList {
        familyLabel?.let { add(it) }
        meta.kind?.takeIf { it != TitleKind.Unknown }?.let { add(it.display) }
        meta.version?.takeIf { it.isNotBlank() && it != "0" }?.let { add("v$it") }
        meta.titleId?.takeIf { it.isNotBlank() }?.let { add(it) }
    }
    return parts.joinToString("  ·  ")
}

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

private fun listZipEntries(ctx: Context, uri: Uri): List<String> {
    val out = mutableListOf<String>()
    runCatching {
        ctx.contentResolver.openInputStream(uri)?.use { input ->
            ZipInputStream(input).use { zin ->
                var entry = zin.nextEntry
                while (entry != null) {
                    val n = entry.name.lowercase()
                    if (!entry.isDirectory && n.isSupportedInputName()) {
                        out.add(entry.name)
                    }
                    zin.closeEntry()
                    entry = zin.nextEntry
                }
            }
        }
    }
    return out
}

private fun extractZipEntryToTemp(
    ctx: Context,
    zipUri: Uri,
    entryName: String,
): Pair<File, String>? {
    val tmpRoot = ctx.cacheDir.resolve("cia3ds-zip-tmp").apply { mkdirs() }
    val safeName = entryName.substringAfterLast('/').ifBlank { "entry.bin" }
    val tmp = File(tmpRoot, UUID.randomUUID().toString() + "_" + safeName)
    return runCatching {
        ctx.contentResolver.openInputStream(zipUri)?.use { input ->
            ZipInputStream(input).use { zin ->
                var entry = zin.nextEntry
                while (entry != null) {
                    if (!entry.isDirectory && entry.name == entryName) {
                        tmp.outputStream().use { os -> zin.copyTo(os) }
                        zin.closeEntry()
                        return@runCatching tmp to safeName
                    }
                    zin.closeEntry()
                    entry = zin.nextEntry
                }
            }
        }
        null
    }.getOrElse {
        runCatching { tmp.delete() }
        null
    }
}

private fun readZipEntryPrefix(
    ctx: Context,
    zipUri: Uri,
    entryName: String,
    maxBytes: Int,
): ByteArray? {
    return runCatching {
        ctx.contentResolver.openInputStream(zipUri)?.use { input ->
            ZipInputStream(input).use { zin ->
                var entry = zin.nextEntry
                while (entry != null) {
                    if (!entry.isDirectory && entry.name == entryName) {
                        val out = ByteArrayOutputStream()
                        val buf = ByteArray(8192)
                        var remaining = maxBytes
                        while (remaining > 0) {
                            val read = zin.read(buf, 0, minOf(buf.size, remaining))
                            if (read <= 0) break
                            out.write(buf, 0, read)
                            remaining -= read
                        }
                        zin.closeEntry()
                        return@runCatching out.toByteArray()
                    }
                    zin.closeEntry()
                    entry = zin.nextEntry
                }
            }
        }
        null
    }.getOrNull()
}

private suspend fun sniffNdsEntry(ctx: Context, zipUri: Uri, entryName: String): NdsInfo? {
    // A .cia entry's DSiWare-ness is decided by its leading bytes alone
    // (the TMD title id), so a plain 3DS CIA never pays for a full-entry
    // temp copy just to be sniffed. Only a TWL entry — or one the prefix
    // does not settle — is extracted in full below.
    if (entryName.substringAfterLast('/').lowercase().endsWith(".cia")) {
        val prefix = readZipEntryPrefix(ctx, zipUri, entryName, CIA_PREFIX_BYTES)
        val twl = prefix?.let { runCatchingCancellable { Cia3ds.get(ctx).isTwlCia(it) }.getOrNull() }
        if (twl == 0) return null
    }
    val tmp = extractZipEntryToTemp(ctx, zipUri, entryName)?.first ?: return null
    return try {
        runCatchingCancellable { Cia3ds.get(ctx).ndsInfo(Uri.fromFile(tmp)) }.getOrNull()
    } finally {
        runCatching { tmp.delete() }
    }
}

private suspend fun buildBatchItemsForZip(
    ctx: Context,
    zipUri: Uri,
    zipName: String,
    entryNames: List<String>,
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
    for (entryName in entryNames) {
        val entryFileName = entryName.substringAfterLast('/')
        val baseName = entryFileName.substringBeforeLast('.')
        val entryIsNds = isNdsEntryName(entryFileName)
        // A .cia entry may be a DSiWare title; sniffing decides whether
        // its output name (and per-item format) follows the NDS row.
        val entryMayBeNds = entryIsNds || entryFileName.lowercase().endsWith(".cia")
        val sniffedInfo = if (entryMayBeNds) sniffNdsEntry(ctx, zipUri, entryName) else null
        var outName = if (sniffedInfo != null) {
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
                source = BatchSource.ZipEntry(zipUri, entryName),
                output = outFile.uri,
                displayName = "$zipName / $entryFileName",
                inputSizeBytes = zipEntrySize(ctx, zipUri, entryName),
                ndsFormat = if (sniffedInfo != null) ndsFormat else null,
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
    pickedZipUri: Uri?,
    firstZipEntry: String?,
): Long {
    return when (inputMode) {
        InputMode.SingleFile -> {
            val u = singleFileUri ?: return 0L
            DocumentFile.fromSingleUri(ctx, u)?.length()?.takeIf { it > 0 } ?: 0L
        }
        InputMode.Zip -> {
            val u = pickedZipUri ?: return 0L
            val entry = firstZipEntry ?: return 0L
            zipEntrySize(ctx, u, entry)
        }
        else -> 0L
    }
}

private fun batchInputSizeBytes(ctx: Context, zipUri: Uri, entryNames: List<String>): Long {
    if (entryNames.isEmpty()) return 0L
    val wanted = entryNames.toHashSet()
    var total = 0L
    runCatching {
        ctx.contentResolver.openInputStream(zipUri)?.use { input ->
            ZipInputStream(input).use { zin ->
                var entry = zin.nextEntry
                while (entry != null) {
                    if (!entry.isDirectory && entry.name in wanted) {
                        if (entry.size > 0) total += entry.size
                    }
                    zin.closeEntry()
                    entry = zin.nextEntry
                }
            }
        }
    }
    return total
}

private fun zipEntrySize(ctx: Context, zipUri: Uri, entryName: String): Long {
    var size = 0L
    runCatching {
        ctx.contentResolver.openInputStream(zipUri)?.use { input ->
            ZipInputStream(input).use { zin ->
                var entry = zin.nextEntry
                while (entry != null) {
                    if (!entry.isDirectory && entry.name == entryName) {
                        if (entry.size > 0) size = entry.size
                        zin.closeEntry()
                        return@runCatching
                    }
                    zin.closeEntry()
                    entry = zin.nextEntry
                }
            }
        }
    }
    return size
}

private fun inputSizeForUri(ctx: Context, uri: Uri): Long = when (uri.scheme) {
    "file" -> uri.path?.let { File(it).length() } ?: 0L
    else -> DocumentFile.fromSingleUri(ctx, uri)?.length()?.takeIf { it > 0 } ?: 0L
}

private fun spaceHeadroomMultiplier(name: String, format: OutputFormat, isNds: Boolean = false, fromZip: Boolean = false): Double {
    if (isNds) {
        // From a zip the extracted temp stays alive next to the staged
        // copy and the output, so the peak is three copies, not two.
        return if (fromZip) NDS_ZIP_SPACE_HEADROOM_MULTIPLIER else NDS_SPACE_HEADROOM_MULTIPLIER
    }
    return if (name.isThreeDsRomName() && format.useNcsdRebuild) {
        NCSD_SPACE_HEADROOM_MULTIPLIER
    } else {
        SPACE_HEADROOM_MULTIPLIER
    }
}

private fun isThreeDsEntryName(name: String): Boolean {
    return name.isThreeDsRomName() ||
        name.substringAfterLast('/').lowercase().endsWith(".cia")
}

private fun isNdsEntryName(name: String): Boolean {
    val lower = name.substringAfterLast('/').lowercase()
    return lower.endsWith(".nds") || lower.endsWith(".dsi") || lower.endsWith(".srl")
}

private fun guessNdsFamily(name: String?): NdsFamily? {
    val lower = name?.substringAfterLast('/')?.lowercase() ?: return null
    return when {
        lower.endsWith(".nds") -> NdsFamily.Nds
        lower.endsWith(".dsi") || lower.endsWith(".srl") -> NdsFamily.DsiEnhanced
        else -> null
    }
}

private fun lowSpaceLogLine(inputBytes: Long, neededBytes: Long, availableBytes: Long): String =
    "space preflight failed: inputBytes=$inputBytes neededBytes=$neededBytes availableBytes=$availableBytes"

private const val MAX_LOG_LINES = 50000
// Leading bytes of a .cia entry read for the DSiWare test: the CIA
// header, cert chain and ticket plus the TMD title id fit well inside
// this; a prefix that does not settle it falls back to the full sniff.
private const val CIA_PREFIX_BYTES = 64 * 1024
private const val TAG = "cia3ds-ui"
