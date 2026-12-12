package io.github.cia3ds.util

import android.content.Context
import java.io.File
import java.io.FileWriter
import java.io.PrintWriter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

object LogStream {
    @Volatile private var writer: PrintWriter? = null

    // The serial dispatcher UI log lines are written on:
    // parallelism 1, so queued lines land in call order, one at a
    // time. The scope is this object's own and never cancelled: a
    // process-lifetime singleton's queued lines outlive any
    // ViewModel or prep coroutine that queued them.
    private val uiLineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1))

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

    // The log Save/Copy should offer: the current job's log when it
    // exists and is non-empty, else the previous log, else the
    // current file (which may not exist yet).
    @Synchronized
    fun readableFile(ctx: Context): File {
        val cur = file(ctx)
        if (cur.exists() && cur.length() > 0) return cur
        val prev = previousFile(ctx)
        if (prev.exists() && prev.length() > 0) return prev
        return cur
    }

    // header is the caller's already-built session header (the
    // same list its BatchLog opened with): the header's volatile
    // lines (start time, free RAM/storage) are computed once per
    // job, so the in-app log and the saved log file start with
    // identical lines instead of two readings taken moments apart.
    @Synchronized
    fun start(ctx: Context, header: List<String>) {
        runCatching { writer?.flush(); writer?.close() }
        val f = file(ctx)
        runCatching { f.parentFile?.mkdirs() }
        writer = runCatching { PrintWriter(FileWriter(f, false), false) }.getOrNull()
        header.forEach { line -> this.append(line) }
    }

    @Synchronized
    fun append(line: String) {
        val w = writer ?: return
        runCatching {
            w.println(line)
            w.flush()
        }
    }

    // A UI-originated line the service did not log (a refusal
    // before any job starts, or a single job's outcome wording):
    // while a job's writer is open it takes the line like any
    // other; with no writer (before a job, or after one settled
    // and stopped its writer) the line is appended to the file
    // Save/Copy would offer (readableFile: the current job's log
    // when there is one, else the previous process's), so the
    // saved log contains it without displacing the previous
    // job's text. The next job's start truncates current.log as
    // always, taking the panel reset with it. The write itself
    // never runs on the caller's thread: UI lines arrive on the
    // main thread (appendLogLine), and with no writer open the
    // append path is file I/O (readableFile's stat calls, mkdirs,
    // open/write/close), which the service side only ever does on
    // IO. So the line is queued onto the one serial dispatcher
    // above -- calls keep their order, a second identical refusal
    // written after the first, never raced past it -- and the
    // queued write then takes the same synchronized paths as a
    // direct call did.
    fun appendUiLine(ctx: Context, line: String) {
        uiLineScope.launch { writeUiLine(ctx, line) }
    }

    @Synchronized
    private fun writeUiLine(ctx: Context, line: String) {
        val w = writer
        if (w != null) {
            runCatching {
                w.println(line)
                w.flush()
            }
            return
        }
        runCatching {
            val f = readableFile(ctx)
            f.parentFile?.mkdirs()
            PrintWriter(FileWriter(f, true)).use { it.println(line) }
        }
    }

    @Synchronized
    fun stop() {
        runCatching { writer?.flush(); writer?.close() }
        writer = null
    }
}
