package io.github.cia3ds.service

import io.github.cia3ds.jni.DecryptResult
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

// The whole-batch log: the session header, then one section per
// item ("== n/total name ==" followed by that item's log lines),
// then the finish summary. The service owns one of these per job
// and exposes it outside the per-tick BatchState (see
// DecryptionService.batchLog), so publishing a progress tick never
// copies the log: appending a line is O(1), and the reader (the
// UI mirror) pulls only the lines after its cursor with
// linesFrom, however many ticks it slept through. Each item's
// section is bounded the way the per-file log always was (the
// oldest line of the section drops first, the section header
// never does).
//
// Storage is one flat append-only list in visible order plus a
// (bodyStart, bodySize) range per section, so a slice read copies
// only the slice. Evicting the oldest body line of a full section
// removes it at its flat position (only the current section's
// lines follow it while it runs) and bumps evictions, which is
// how a cursor reader notices its cursor no longer maps: it then
// resyncs from one snapshot copy instead of tracking shifts.
// Readers run on the UI thread while the job appends on IO, so
// every entry point is synchronized; the lock is held only for
// the append or the slice copy itself.
//
// version is bumped once per mutation and collected by the UI:
// as a StateFlow it conflates, so a burst of engine lines between
// two UI passes lands as one catch-up read, not one publish (and
// one whole-log copy) per line. The log lines themselves are
// held exactly once, here: a finished item's lines are its
// section's body range, read on demand with itemBodyLines /
// bodyLinesFrom -- BatchResult carries no second copy.
class BatchLog(header: List<String>, private val maxLinesPerItem: Int = DEFAULT_MAX_LINES_PER_ITEM) {

    private class Section(var bodyStart: Int, var bodySize: Int)

    private val flat = mutableListOf<String>().apply { addAll(header) }
    private val sections = mutableListOf<Section>()

    private val _version = MutableStateFlow(0)
    val version: StateFlow<Int> = _version.asStateFlow()

    // Lines evicted so far (section bodies over their cap). A
    // cursor reader compares this against the value it last saw:
    // a change means flat positions shifted and it must resync.
    var evictions = 0
        private set

    val visibleCount: Int
        get() = synchronized(this) { flat.size }

    val sectionCount: Int
        get() = synchronized(this) { sections.size }

    // One copy of every visible line, for a resync after eviction
    // and for callers that need the whole log once (tests, a
    // terminal mirror) -- never per tick.
    fun snapshot(): List<String> = synchronized(this) { flat.toList() }

    // The visible lines at [start, visibleCount): the slice copy
    // is the only copy made, sized by what the caller has not
    // read yet.
    fun linesFrom(start: Int): List<String> = synchronized(this) {
        if (start >= flat.size) emptyList() else flat.subList(start, flat.size).toList()
    }

    fun bodySize(itemIndex: Int): Int = synchronized(this) {
        sections.getOrNull(itemIndex)?.bodySize ?: 0
    }

    // The whole body of one item's section: the one copy of that
    // item's lines, made once when the item's result is mirrored.
    fun itemBodyLines(itemIndex: Int): List<String> = synchronized(this) {
        val section = sections.getOrNull(itemIndex) ?: return@synchronized emptyList()
        flat.subList(section.bodyStart, section.bodyStart + section.bodySize).toList()
    }

    // Body lines of one item from an offset the caller has
    // already mirrored: the incremental twin of itemBodyLines.
    fun bodyLinesFrom(itemIndex: Int, from: Int): List<String> = synchronized(this) {
        val section = sections.getOrNull(itemIndex) ?: return@synchronized emptyList()
        val start = section.bodyStart + from
        val end = section.bodyStart + section.bodySize
        if (start >= end) emptyList() else flat.subList(start, end).toList()
    }

    @Synchronized
    fun beginItem(index: Int, total: Int, name: String) {
        if (sections.isNotEmpty()) flat += ""
        flat += "== ${index + 1}/$total $name =="
        sections += Section(flat.size, 0)
        _version.value++
    }

    @Synchronized
    fun append(line: String) {
        val section = sections.lastOrNull()
        if (section == null) {
            // Before the first item (the engine-load failure
            // path): belongs to no section and is never evicted.
            flat += line
        } else {
            flat += line
            section.bodySize++
            if (section.bodySize > maxLinesPerItem) {
                flat.removeAt(section.bodyStart)
                section.bodySize--
                evictions++
            }
        }
        _version.value++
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
    @Synchronized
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
        flat += summary
        _version.value++
        return summary
    }

    companion object {
        const val DEFAULT_MAX_LINES_PER_ITEM = 50_000
    }
}
