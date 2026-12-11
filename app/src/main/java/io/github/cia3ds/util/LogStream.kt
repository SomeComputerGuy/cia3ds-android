package io.github.cia3ds.util

import android.content.Context
import java.io.File
import java.io.FileWriter
import java.io.PrintWriter

object LogStream {
    @Volatile private var writer: PrintWriter? = null

    fun file(ctx: Context): File {
        val dir = ctx.cacheDir.resolve("decrypt-logs").apply { mkdirs() }
        return dir.resolve("current.log")
    }

    @Synchronized
    fun start(ctx: Context, append: Boolean = false) {
        runCatching { writer?.flush(); writer?.close() }
        val f = file(ctx)
        runCatching { f.parentFile?.mkdirs() }
        writer = runCatching { PrintWriter(FileWriter(f, append), false) }.getOrNull()
        if (!append) SessionInfo.header.forEach { line -> this.append(line) }
    }

    // At process start: a fresh log holding only the session header,
    // so Save/Copy have something before the first job. Skipped when a
    // log is already open (a job in this process owns it).
    @Synchronized
    fun startSession(ctx: Context) {
        if (writer != null) return
        start(ctx, append = false)
        stop()
    }

    @Synchronized
    fun append(line: String) {
        val w = writer ?: return
        runCatching {
            w.println(line)
            w.flush()
        }
    }

    @Synchronized
    fun stop() {
        runCatching { writer?.flush(); writer?.close() }
        writer = null
    }
}
