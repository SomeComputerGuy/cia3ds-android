package io.github.cia3ds.util

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import android.os.StatFs
import io.github.cia3ds.BuildConfig
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

// The lines every log starts with: when the app was started, which
// build is running and on what device. Settled once at process start
// (Cia3dsApp.onCreate) so the panel, a saved log and a bug report all
// carry the same header.
object SessionInfo {
    @Volatile var header: List<String> = emptyList()
        private set

    fun init(ctx: Context) {
        val now = SimpleDateFormat("yyyy-MM-dd HH:mm:ss zzz", Locale.US).format(Date())
        val mem = runCatching {
            val info = ActivityManager.MemoryInfo()
            ctx.getSystemService(ActivityManager::class.java)?.getMemoryInfo(info)
            "${formatBytes(info.totalMem)} total, ${formatBytes(info.availMem)} free"
        }.getOrDefault("unknown")
        val storage = runCatching {
            val st = StatFs(ctx.cacheDir.path)
            "${formatBytes(st.availableBytes)} free of ${formatBytes(st.totalBytes)}"
        }.getOrDefault("unknown")
        header = listOf(
            "== CIA/NDS Decryptor ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}) ==",
            "Started: $now",
            // Many models already start with the maker ("AYN Thor"):
            // don't print it twice.
            "Device: " + (
                if (Build.MODEL.startsWith(Build.MANUFACTURER, ignoreCase = true)) {
                    Build.MODEL
                } else {
                    "${Build.MANUFACTURER} ${Build.MODEL}"
                }
            ) + " (${Build.DEVICE})",
            "Android: ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}), build ${Build.DISPLAY}",
            "ABIs: ${Build.SUPPORTED_ABIS.joinToString(", ")}",
            "RAM: $mem",
            "App storage: $storage",
        )
    }
}
