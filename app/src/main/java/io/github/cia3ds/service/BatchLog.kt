package io.github.cia3ds.service

import io.github.cia3ds.jni.DecryptResult

// The whole-batch log: the session header, then one section per
// item ("== n/total name ==" followed by that item's log lines),
// then the finish summary. The service owns one of these per job
// and publishes snapshots in BatchState, so the log panel shows
// the whole batch while it runs and keeps it after it ends, on
// recomposition and across activity recreation alike. Lines are
// added as the item produces them; each item's section is bounded
// the way the per-file log always was (the oldest line of the
// section drops first, the section header never does).
class BatchLog(header: List<String>, private val maxLinesPerItem: Int = DEFAULT_MAX_LINES_PER_ITEM) {

    private val lines = header.toMutableList()
    private var sectionHeaderIndex = -1
    private var sectionLineCount = 0
    private var sectionBegun = false

    val snapshot: List<String> get() = lines.toList()

    fun beginItem(index: Int, total: Int, name: String) {
        if (sectionBegun) lines += ""
        sectionBegun = true
        sectionHeaderIndex = lines.size
        lines += "== ${index + 1}/$total $name =="
        sectionLineCount = 0
    }

    fun append(line: String) {
        lines += line
        sectionLineCount++
        if (sectionLineCount > maxLinesPerItem && sectionHeaderIndex >= 0) {
            lines.removeAt(sectionHeaderIndex + 1)
            sectionLineCount--
        }
    }

    // Appends the summary line (formatted by the caller from the
    // shared batch_done_summary string, so the log and the bottom
    // bar always read the same) and one line per failed or skipped
    // item with its reason, in batch order; returns the lines added
    // so the caller can put the same lines in the log file.
    fun finish(
        results: List<BatchResult>,
        summaryLine: (ok: Int, skipped: Int, failed: Int) -> String,
    ): List<String> {
        val ok = results.count { it.result is DecryptResult.Success }
        val skipped = results.count { it.result is DecryptResult.AlreadyDecrypted }
        val failed = results.count { it.result is DecryptResult.Failure }
        val summary = mutableListOf("", summaryLine(ok, skipped, failed))
        results.forEach { r ->
            when (val result = r.result) {
                is DecryptResult.Success -> {}
                is DecryptResult.AlreadyDecrypted -> summary += "${r.name}: already decrypted"
                is DecryptResult.Cancelled -> summary += "${r.name}: cancelled"
                is DecryptResult.Failure -> summary += "${r.name}: ${result.message}"
            }
        }
        lines += summary
        return summary
    }

    companion object {
        const val DEFAULT_MAX_LINES_PER_ITEM = 50_000
    }
}
