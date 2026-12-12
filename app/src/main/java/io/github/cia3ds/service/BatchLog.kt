// SPDX-License-Identifier: GPL-3.0-only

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
// copies the log: appending a line is O(1) (ring growth aside,
// which amortizes), and the reader (the UI mirror) pulls only the
// lines after its cursor with readFrom, however many ticks it
// slept through. Each item's section body is bounded the way the
// per-file log always was (the oldest line of the section drops
// first, the section title never does).
//
// Storage is the visible segments themselves: the header (plus any
// lines logged before the first item), one Section per item, and
// the finish summary. A section's body is a ring buffer capped at
// maxLinesPerItem, so evicting the oldest line of a full section
// only advances the ring head -- no other line moves. Assembling
// the visible sequence happens only on a read, and a slice read
// skips whole segments by size, copying just the slice.
//
// Readers run on the UI thread while the job appends on IO, so
// every entry point is synchronized. The cursor protocol is one
// synchronized read: readFrom compares the caller's seen eviction
// count inside the same lock acquisition that copies the lines,
// so a line appended (or evicted) mid-read can neither be skipped
// nor delivered twice -- on any eviction since the caller's last
// read it returns the whole log for a resync instead of a slice
// whose positions have shifted. bodyFrom is the same protocol for
// one item's body (the single-file reader).
//
// version is bumped once per mutation and collected by the UI:
// as a StateFlow it conflates, so a burst of engine lines between
// two UI passes lands as one catch-up read, not one publish (and
// one whole-log copy) per line. The log lines themselves are
// held exactly once, here: a finished item's lines are its
// section's body, read on demand with bodyFrom -- BatchResult
// carries no second copy.
class BatchLog(header: List<String>, private val maxLinesPerItem: Int = DEFAULT_MAX_LINES_PER_ITEM) {

    // One item's section: its title lines (the blank separator and
    // the "== n/total name ==" line, never evicted) followed by the
    // body ring. The ring grows by doubling up to the cap and then
    // wraps: append and evict-the-oldest are both O(1) slot writes,
    // and a slice copies only the slots asked for, wherever the
    // wrap put them.
    private class Section(val titleLines: List<String>, maxLines: Int) {
        private val cap = maxLines.coerceAtLeast(0)
        private var buf: Array<String?> = arrayOfNulls(minOf(cap, INITIAL_CAPACITY).coerceAtLeast(1))
        private var head = 0
        var size = 0
            private set

        operator fun get(index: Int): String = buf[(head + index) % buf.size]!!

        fun slice(from: Int, until: Int): List<String> = List(until - from) { get(from + it) }

        // Appends one body line; true when a line was dropped to
        // stay within the cap (the oldest body line, or this line
        // itself when the cap is zero).
        fun append(line: String): Boolean {
            if (cap == 0) return true
            var evicted = false
            if (size == cap) {
                head = (head + 1) % buf.size
                size--
                evicted = true
            }
            if (size == buf.size) {
                val grown: Array<String?> = arrayOfNulls(minOf(cap, buf.size * 2))
                for (i in 0 until size) grown[i] = get(i)
                buf = grown
                head = 0
            }
            buf[(head + size) % buf.size] = line
            size++
            return evicted
        }

        companion object {
            // Bodies start small and grow on demand: most items log
            // a handful of lines, and a batch has many sections.
            private const val INITIAL_CAPACITY = 16
        }
    }

    // The result of one cursor read: the lines to mirror, the
    // cursor to pass back next time, the eviction count they were
    // read against, and whether lines is the whole log (the
    // caller's cursor no longer mapped, so its mirror must be
    // replaced rather than appended to).
    data class CursorRead(
        val lines: List<String>,
        val cursor: Int,
        val evictions: Int,
        val resynced: Boolean,
    )

    // The bodyFrom twin, for one item's body: lines, the new body
    // offset, the eviction count, the resync flag, and whether the
    // section exists at all.
    data class BodyRead(
        val lines: List<String>,
        val offset: Int,
        val evictions: Int,
        val resynced: Boolean,
        val found: Boolean,
    )

    // The header and any pre-first-item lines (the engine-load
    // failure path), then the sections, then the finish summary:
    // the visible sequence, in order. Only a section body is ever
    // evicted from; everything else only grows.
    private val headLines = header.toMutableList()
    private val sections = mutableListOf<Section>()
    private val tailLines = mutableListOf<String>()

    private val _version = MutableStateFlow(0)
    val version: StateFlow<Int> = _version.asStateFlow()

    // Lines evicted so far (section bodies over their cap). A
    // cursor reader passes back the count its last read returned:
    // a mismatch inside readFrom/bodyFrom means positions shifted
    // and it resyncs from the whole log instead of a slice.
    private var evictions = 0

    private fun visibleCountLocked(): Int =
        headLines.size + tailLines.size + sections.sumOf { it.titleLines.size + it.size }

    // Copies the visible lines from [start] on: whole segments are
    // skipped by size, so the copy is sized by what the caller has
    // not read yet. Caller holds the lock (via readFrom).
    private fun collectFrom(start: Int): List<String> {
        val out = mutableListOf<String>()
        var skip = start
        fun take(lines: List<String>) {
            if (skip >= lines.size) {
                skip -= lines.size
                return
            }
            for (i in skip until lines.size) out += lines[i]
            skip = 0
        }
        take(headLines)
        for (section in sections) {
            take(section.titleLines)
            if (skip >= section.size) {
                skip -= section.size
            } else {
                for (i in skip until section.size) out += section[i]
                skip = 0
            }
        }
        take(tailLines)
        return out
    }

    // One synchronized cursor read: the visible lines at and after
    // [cursor], the cursor to continue from, and the eviction
    // count at the moment of the read. When [seenEvictions] is
    // stale (lines were evicted since the caller's last read) the
    // cursor no longer maps to the visible sequence, so the whole
    // log is returned with resynced set instead of a shifted slice.
    @Synchronized
    fun readFrom(cursor: Int, seenEvictions: Int): CursorRead {
        val total = visibleCountLocked()
        val resynced = seenEvictions != evictions || cursor < 0 || cursor > total
        val lines = if (resynced) collectFrom(0) else collectFrom(cursor)
        return CursorRead(lines, total, evictions, resynced)
    }

    // The same protocol for one item's body, at a body offset: the
    // single-file reader's cursor. A missing section reads as not
    // found, with no lines.
    @Synchronized
    fun bodyFrom(itemIndex: Int, offset: Int, seenEvictions: Int): BodyRead {
        val section = sections.getOrNull(itemIndex)
            ?: return BodyRead(emptyList(), offset, evictions, resynced = false, found = false)
        val resynced = seenEvictions != evictions || offset < 0 || offset > section.size
        val from = if (resynced) 0 else offset
        return BodyRead(
            section.slice(from, section.size),
            section.size,
            evictions,
            resynced,
            found = true,
        )
    }

    @Synchronized
    fun beginItem(index: Int, total: Int, name: String) {
        val title = if (sections.isEmpty()) {
            listOf("== ${index + 1}/$total $name ==")
        } else {
            listOf("", "== ${index + 1}/$total $name ==")
        }
        sections += Section(title, maxLinesPerItem)
        _version.value++
    }

    @Synchronized
    fun append(line: String) {
        val section = sections.lastOrNull()
        if (section == null) {
            // Before the first item (the engine-load failure
            // path): belongs to no section and is never evicted.
            headLines += line
        } else if (section.append(line)) {
            evictions++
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
        tailLines += summary
        _version.value++
        return summary
    }

    companion object {
        const val DEFAULT_MAX_LINES_PER_ITEM = 50_000
    }
}
