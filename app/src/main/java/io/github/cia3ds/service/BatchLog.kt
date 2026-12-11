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
//
// Sections are held separately (header line plus a bounded body
// deque) instead of one flat list: evicting the oldest body line
// of a full section is then O(1) instead of shifting every line
// after it. The snapshot is built lazily and cached until the
// next mutation, so a publish that changed no log line (a pure
// progress tick) reuses the very same list instance instead of
// copying the whole batch log again; reusing the instance also
// lets StateFlow and Compose equality short-circuit on it.
class BatchLog(header: List<String>, private val maxLinesPerItem: Int = DEFAULT_MAX_LINES_PER_ITEM) {

    private class Section(val headerLine: String) {
        val body = ArrayDeque<String>()
    }

    private val headerLines = header.toList()
    // Lines appended before the first item begins (the engine-load
    // failure path): they belong to no section and are never
    // evicted, as before.
    private val prelude = mutableListOf<String>()
    private val sections = mutableListOf<Section>()
    private val trailer = mutableListOf<String>()
    private var cachedSnapshot: List<String>? = null

    val snapshot: List<String>
        get() {
            cachedSnapshot?.let { return it }
            val built = mutableListOf<String>()
            built += headerLines
            built += prelude
            sections.forEachIndexed { index, section ->
                if (index > 0) built += ""
                built += section.headerLine
                built += section.body
            }
            built += trailer
            cachedSnapshot = built
            return built
        }

    fun beginItem(index: Int, total: Int, name: String) {
        sections += Section("== ${index + 1}/$total $name ==")
        cachedSnapshot = null
    }

    fun append(line: String) {
        val section = sections.lastOrNull()
        if (section == null) {
            prelude += line
        } else {
            section.body.addLast(line)
            if (section.body.size > maxLinesPerItem) section.body.removeFirst()
        }
        cachedSnapshot = null
    }

    // Appends the summary line (formatted by the caller from the
    // shared batch_done_summary string, so the log and the bottom
    // bar always read the same) and one line per failed or skipped
    // item with its reason, in batch order; returns the lines added
    // so the caller can put the same lines in the log file. A
    // successful item contributes the caller's fallback lines (the
    // format/trim notices the single view shows prominently), so a
    // batch success saved under a fallback is visible in the
    // summary instead of reading as plain "ok".
    fun finish(
        results: List<BatchResult>,
        summaryLine: (ok: Int, skipped: Int, failed: Int) -> String,
        fallbackLine: (BatchResult) -> List<String> = { emptyList() },
    ): List<String> {
        val ok = results.count { it.result is DecryptResult.Success }
        val skipped = results.count { it.result is DecryptResult.AlreadyDecrypted }
        val failed = results.count { it.result is DecryptResult.Failure }
        val summary = mutableListOf("", summaryLine(ok, skipped, failed))
        results.forEach { r ->
            when (val result = r.result) {
                is DecryptResult.Success ->
                    fallbackLine(r).forEach { summary += "${r.name}: $it" }
                is DecryptResult.AlreadyDecrypted -> summary += "${r.name}: already decrypted"
                is DecryptResult.Cancelled -> summary += "${r.name}: cancelled"
                is DecryptResult.Failure -> summary += "${r.name}: ${result.message}"
            }
        }
        trailer += summary
        cachedSnapshot = null
        return summary
    }

    companion object {
        const val DEFAULT_MAX_LINES_PER_ITEM = 50_000
    }
}
