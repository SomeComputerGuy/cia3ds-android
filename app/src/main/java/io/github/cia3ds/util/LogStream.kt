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

    fun previousFile(ctx: Context): File {
        val dir = ctx.cacheDir.resolve("decrypt-logs").apply { mkdirs() }
        return dir.resolve("previous.log")
    }

    // At process start: the previous process's current.log (a
    // finished job's log, or a crashed job's partial one) becomes
    // previous.log, so reopening the app never wipes the log the
    // user may still want to save. No new current.log is started
    // here: a job start (start) creates it, and until then
    // Save/Copy fall back to previous.log (readableFile).
    @Synchronized
    fun rotateAtProcessStart(ctx: Context) {
        if (writer != null) return
        val cur = file(ctx)
        if (!cur.exists() || cur.length() == 0L) return
        val prev = previousFile(ctx)
        runCatching {
            if (!cur.renameTo(prev)) {
                cur.copyTo(prev, overwrite = true)
                cur.delete()
            }
        }
    }

    // The log Save/Copy should offer: the current job's log once
    // it holds more than the session header, else the previous
    // log, else the current file (which may not exist yet).
    @Synchronized
    fun readableFile(ctx: Context): File {
        val cur = file(ctx)
        if (cur.exists() && cur.length() > 0 && !isHeaderOnly(cur)) return cur
        val prev = previousFile(ctx)
        if (prev.exists() && prev.length() > 0) return prev
        return cur
    }

    private fun isHeaderOnly(f: File): Boolean {
        val headerLines = SessionInfo.header().size
        return runCatching {
            f.bufferedReader().useLines { lines ->
                lines.take(headerLines + 1).count() <= headerLines
            }
        }.getOrDefault(false)
    }

    @Synchronized
    fun start(ctx: Context, append: Boolean = false) {
        runCatching { writer?.flush(); writer?.close() }
        val f = file(ctx)
        runCatching { f.parentFile?.mkdirs() }
        writer = runCatching { PrintWriter(FileWriter(f, append), false) }.getOrNull()
        if (!append) SessionInfo.header().forEach { line -> this.append(line) }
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
