package io.github.cia3ds.util

import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.os.StatFs
import android.util.Log
import androidx.documentfile.provider.DocumentFile
import io.github.cia3ds.jni.NdsVerdict

sealed interface SpaceCheckResult {
    data class Ok(val available: Long, val needed: Long) : SpaceCheckResult
    data class Low(val available: Long, val needed: Long) : SpaceCheckResult
    data object Unknown : SpaceCheckResult
}

private const val TAG = "cia3ds-space"

const val SPACE_HEADROOM_MULTIPLIER = 2.5
const val NCSD_SPACE_HEADROOM_MULTIPLIER = 4.0
const val NDS_SPACE_HEADROOM_MULTIPLIER = 2.5
const val TWL_CIA_SPACE_HEADROOM_MULTIPLIER = 3.0
const val ZIP_TEMP_EXTRA_MULTIPLIER = 1.0

// The one headroom chooser, beside the constants it selects among.
// isNds is the caller's sniff verdict for the input (never a name
// guess where a sniff has run); isTwlCia is the DSiWare-CIA case of
// that verdict (NdsInfo.isTwlCia, native "container=twl-cia") and
// wins over plain isNds. The base multipliers cover the peaks of
// the native jobs, as multiples of the input size, by what the job
// holds at once per volume: a plain ROM job (nativeProcessNds in
// native/jni/nds_jni.cpp) stages a copy of the input and writes the
// output next to it, an exact 2x the 2.5 keeps a margin over; a
// DSiWare CIA job additionally holds the staged CIA and the SRL
// that extract_twl_srl (native/jni/nds_jni.cpp, using
// native/jni/twl_cia.cpp) pulled out of it while the output is
// written, roughly CIA + SRL + output, each at most the CIA, so
// 3.0; the 3DS/NCSD-rebuild jobs (nativeDecryptCia in
// native/jni/cia3ds_jni.cpp) hold their staged input, the extracted
// partitions and the rebuilt output at once, covered by the 2.5 and
// 4.0 bases. fromZip adds one extracted-zip temp copy of the input
// on top of the base peak in every branch -- false once that temp
// already exists (its bytes are already out of the free-space
// total). threeDsRomName + useNcsdRebuild pick the NCSD rebuild
// multiplier.
fun spaceHeadroomMultiplier(
    isNds: Boolean,
    isTwlCia: Boolean = false,
    fromZip: Boolean = false,
    threeDsRomName: Boolean = false,
    useNcsdRebuild: Boolean = false,
): Double {
    val base = when {
        isTwlCia -> TWL_CIA_SPACE_HEADROOM_MULTIPLIER
        isNds -> NDS_SPACE_HEADROOM_MULTIPLIER
        threeDsRomName && useNcsdRebuild -> NCSD_SPACE_HEADROOM_MULTIPLIER
        else -> SPACE_HEADROOM_MULTIPLIER
    }
    return if (fromZip) base + ZIP_TEMP_EXTRA_MULTIPLIER else base
}

// The one verdict-to-charge mapping, next to the multiplier it feeds:
// returns the (isNds, isTwlCia) pair for spaceHeadroomMultiplier. A
// settled verdict charges what it settled as -- a full sniff's info
// carries isTwlCia, a prefix-settled Nds carries none, so a .cia
// name is its only signal and is charged as DSiWare. Unknown charges
// its worst case by name: a .cia as DSiWare (the TWL multiplier wins
// in spaceHeadroomMultiplier), any other name at the plain base,
// which is also the NDS multiplier and still leaves a 3DS ROM name
// reaching the NCSD-rebuild branch.
fun spaceFlagsForVerdict(verdict: NdsVerdict, isCiaName: Boolean): Pair<Boolean, Boolean> =
    when (verdict) {
        NdsVerdict.NotNds -> false to false
        is NdsVerdict.Nds -> true to (verdict.info?.isTwlCia ?: isCiaName)
        NdsVerdict.Unknown -> false to isCiaName
    }

fun spaceNeededBytes(inputSizeBytes: Long, headroomMultiplier: Double): Long =
    (inputSizeBytes * headroomMultiplier).toLong()

fun checkFreeSpace(
    ctx: Context,
    neededBytes: Long,
    destinationUri: Uri?,
): SpaceCheckResult {
    if (neededBytes <= 0L) return SpaceCheckResult.Unknown

    val cacheAvail = runCatching { StatFs(ctx.cacheDir.path).availableBytes }
        .onFailure { Log.w(TAG, "StatFs(cache) failed", it) }
        .getOrNull()

    val destAvail = destinationUri?.let { availableForUri(ctx, it) }

    val limiting = listOfNotNull(cacheAvail, destAvail).minOrNull()
        ?: return SpaceCheckResult.Unknown

    return if (limiting < neededBytes) SpaceCheckResult.Low(limiting, neededBytes)
    else SpaceCheckResult.Ok(limiting, neededBytes)
}

private fun availableForUri(ctx: Context, uri: Uri): Long? {
    runCatching {
        val doc = if (DocumentsContractTreeId(uri)) {
            DocumentFile.fromTreeUri(ctx, uri)
        } else {
            DocumentFile.fromSingleUri(ctx, uri)
        }
        val parent = doc?.parentFile ?: doc
        val raw = parent?.uri?.path
        if (raw != null) {
            val cut = raw.indexOf(':')
            val candidate = if (cut >= 0) raw.substring(cut + 1) else raw
            val f = java.io.File(candidate)
            if (f.exists()) {
                val avail = StatFs(f.path).availableBytes
                if (avail > 0) return avail
            }
        }
    }.onFailure { Log.w(TAG, "availableForUri tree path failed", it) }

    runCatching {
        ctx.contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
            return statFsFromFd(pfd)
        }
    }.onFailure { Log.w(TAG, "availableForUri fd path failed", it) }

    return null
}

private fun DocumentsContractTreeId(uri: Uri): Boolean {
    val segments = uri.pathSegments
    return segments.size >= 2 && segments[0] == "tree"
}

private fun statFsFromFd(pfd: ParcelFileDescriptor): Long? {
    return runCatching { StatFs("/proc/self/fd/${pfd.fd}").availableBytes }
        .getOrNull()
}

fun formatBytes(bytes: Long): String {
    if (bytes <= 0) return "0 B"
    val units = arrayOf("B", "KB", "MB", "GB", "TB")
    var v = bytes.toDouble()
    var i = 0
    while (v >= 1024.0 && i < units.lastIndex) {
        v /= 1024.0
        i++
    }
    return if (i == 0) "${bytes} B" else String.format("%.1f %s", v, units[i])
}
