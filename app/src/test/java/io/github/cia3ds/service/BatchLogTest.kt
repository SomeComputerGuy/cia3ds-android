// SPDX-License-Identifier: GPL-3.0-only

package io.github.cia3ds.service

import io.github.cia3ds.jni.DecryptResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.random.Random

class BatchLogTest {

    // The whole visible log, asked for as one resync read (a
    // seen-eviction count that can never match).
    private fun visible(log: BatchLog): List<String> {
        val read = log.readFrom(0, -1)
        assertTrue(read.resynced)
        return read.lines
    }

    // Applies one cursor read to a mirror the way the UI does:
    // replace on resync, append otherwise.
    private fun applyRead(mirror: MutableList<String>, read: BatchLog.CursorRead) {
        if (read.resynced) mirror.clear()
        mirror.addAll(read.lines)
    }

    @Test
    fun visibleOrderIsHeaderSectionsThenSummary() {
        val log = BatchLog(listOf("H1", "H2"), maxLinesPerItem = 10)
        // Before the first item: belongs to no section (the
        // engine-load failure path) and is never evicted.
        log.append("pre")
        log.beginItem(0, 2, "a.cia")
        log.append("a1")
        log.append("a2")
        log.beginItem(1, 2, "b.cia")
        log.append("b1")
        val results = listOf(
            BatchResult("a.cia", DecryptResult.Success),
            BatchResult("b.cia", DecryptResult.Failure("boom")),
        )
        val summary = log.finish(results, { ok, skipped, failed -> "ok=$ok skipped=$skipped failed=$failed" })
        assertEquals(listOf("", "ok=1 skipped=0 failed=1", "b.cia: boom"), summary)
        assertEquals(
            listOf(
                "H1", "H2", "pre",
                "== 1/2 a.cia ==", "a1", "a2",
                "", "== 2/2 b.cia ==", "b1",
                "", "ok=1 skipped=0 failed=1", "b.cia: boom",
            ),
            visible(log),
        )
    }

    @Test
    fun alreadyDecryptedCountsSkippedWithItsReasonLine() {
        // A mixed batch: an encrypted item decrypts, an
        // already-decrypted same-type item is skipped (not
        // failed), and the summary counts it skipped with its
        // per-item reason line, in batch order.
        val log = BatchLog(listOf("H"), maxLinesPerItem = 10)
        log.beginItem(0, 3, "enc.cia")
        log.beginItem(1, 3, "dec.nds")
        log.beginItem(2, 3, "bad.cia")
        val results = listOf(
            BatchResult("enc.cia", DecryptResult.Success),
            BatchResult("dec.nds", DecryptResult.AlreadyDecrypted),
            BatchResult("bad.cia", DecryptResult.Failure("boom")),
        )
        val summary = log.finish(results, { ok, skipped, failed -> "ok=$ok skipped=$skipped failed=$failed" })
        assertEquals(
            listOf("", "ok=1 skipped=1 failed=1", "dec.nds: already decrypted", "bad.cia: boom"),
            summary,
        )
    }

    @Test
    fun evictionDropsOldestBodyLineOnlyOnceFull() {
        val log = BatchLog(listOf("H"), maxLinesPerItem = 3)
        log.beginItem(0, 2, "a")
        log.append("1")
        log.append("2")
        log.append("3")
        log.beginItem(1, 2, "b")
        log.append("x")
        log.append("y")
        log.append("z")
        log.append("w") // evicts "x", the oldest line of section b
        assertEquals(
            listOf("H", "== 1/2 a ==", "1", "2", "3", "", "== 2/2 b ==", "y", "z", "w"),
            visible(log),
        )
        // Section a kept every line: eviction never reaches back
        // into a finished section, titles included.
        val body0 = log.bodyFrom(0, 0, -1)
        assertTrue(body0.found)
        assertEquals(listOf("1", "2", "3"), body0.lines)
    }

    @Test
    fun ringWrapsAndStillSlicesByOffset() {
        val log = BatchLog(emptyList(), maxLinesPerItem = 5)
        log.beginItem(0, 1, "a")
        for (i in 0 until 12) log.append("L$i")
        // Only the last five survive, in order, however the ring
        // wrapped around its backing array.
        val body = log.bodyFrom(0, 0, -1)
        assertEquals(listOf("L7", "L8", "L9", "L10", "L11"), body.lines)
        assertEquals(5, body.offset)

        val first = log.bodyFrom(0, 0, body.evictions)
        assertFalse(first.resynced)
        log.append("L12") // evicts L7
        val stale = log.bodyFrom(0, first.offset, first.evictions)
        assertTrue(stale.resynced)
        assertEquals(listOf("L8", "L9", "L10", "L11", "L12"), stale.lines)
    }

    @Test
    fun incrementalCursorReadNeverResyncsWithoutEviction() {
        val log = BatchLog(listOf("H"), maxLinesPerItem = 4)
        log.beginItem(0, 1, "a")
        log.append("1")
        log.append("2")
        val mirror = mutableListOf<String>()
        var read = log.readFrom(0, 0)
        assertFalse(read.resynced)
        applyRead(mirror, read)
        assertEquals(visible(log), mirror)

        // Two appends, neither over the cap: a pure tail slice.
        log.append("3")
        log.append("4")
        val cursor = read.cursor
        val evictions = read.evictions
        read = log.readFrom(cursor, evictions)
        assertFalse(read.resynced)
        assertEquals(listOf("3", "4"), read.lines)
        applyRead(mirror, read)
        assertEquals(visible(log), mirror)

        // Caught up: empty slice, same cursor.
        val caughtUp = log.readFrom(read.cursor, read.evictions)
        assertFalse(caughtUp.resynced)
        assertTrue(caughtUp.lines.isEmpty())
        assertEquals(read.cursor, caughtUp.cursor)
    }

    @Test
    fun evictionBetweenReadsResyncsWholeLog() {
        val log = BatchLog(listOf("H"), maxLinesPerItem = 2)
        log.beginItem(0, 1, "a")
        log.append("1")
        log.append("2")
        val mirror = mutableListOf<String>()
        var read = log.readFrom(0, 0)
        applyRead(mirror, read)

        // One append over the cap evicts "1": every position after
        // it shifts, so the old cursor must not be used as a slice.
        log.append("3")
        read = log.readFrom(read.cursor, read.evictions)
        assertTrue(read.resynced)
        assertEquals(visible(log), read.lines)
        applyRead(mirror, read)
        assertEquals(visible(log), mirror)
    }

    @Test
    fun outOfRangeCursorResyncs() {
        val log = BatchLog(listOf("H"), maxLinesPerItem = 10)
        log.beginItem(0, 1, "a")
        log.append("1")
        val evictions = log.readFrom(0, -1).evictions
        val pastEnd = log.readFrom(99, evictions)
        assertTrue(pastEnd.resynced)
        assertEquals(visible(log), pastEnd.lines)
        val negative = log.readFrom(-1, evictions)
        assertTrue(negative.resynced)
        assertEquals(visible(log), negative.lines)
    }

    @Test
    fun bodyFromMissingSectionIsNotFound() {
        val log = BatchLog(listOf("H"), maxLinesPerItem = 10)
        log.append("pre")
        val read = log.bodyFrom(0, 0, 0)
        assertFalse(read.found)
        assertTrue(read.lines.isEmpty())
        // The pre-item line still shows in the whole log.
        assertEquals(listOf("H", "pre"), visible(log))
    }

    @Test
    fun zeroCapDropsEveryBodyLine() {
        val log = BatchLog(listOf("H"), maxLinesPerItem = 0)
        log.beginItem(0, 1, "a")
        log.append("1")
        log.append("2")
        assertEquals(listOf("H", "== 1/1 a =="), visible(log))
        val read = log.readFrom(0, 0)
        // Both lines dropped: the eviction count moved, so a
        // from-zero read at the old count resyncs.
        assertTrue(read.resynced)
        assertEquals(2, read.evictions)
    }

    @Test
    fun cursorMirrorMatchesNaiveModelUnderRandomOps() {
        val cap = 7
        val log = BatchLog(listOf("H"), maxLinesPerItem = cap)
        log.append("pre")
        // Naive model: head lines, then per-section title+body with
        // oldest-first eviction at the cap.
        val head = mutableListOf("H", "pre")
        val modelSections = mutableListOf<Pair<List<String>, MutableList<String>>>()
        val mirror = mutableListOf<String>()
        var cursor = 0
        var seenEvictions = 0
        var counter = 0
        val random = Random(42)
        repeat(300) {
            if (modelSections.isEmpty() || (modelSections.size < 4 && random.nextInt(5) == 0)) {
                val index = modelSections.size
                log.beginItem(index, 4, "item$index")
                val title = if (index == 0) {
                    listOf("== 1/4 item0 ==")
                } else {
                    listOf("", "== ${index + 1}/4 item$index ==")
                }
                modelSections += title to mutableListOf()
            } else {
                val line = "L${counter++}"
                log.append(line)
                val body = modelSections.last().second
                body += line
                if (body.size > cap) body.removeAt(0)
            }
            if (random.nextInt(3) == 0) {
                val read = log.readFrom(cursor, seenEvictions)
                applyRead(mirror, read)
                cursor = read.cursor
                seenEvictions = read.evictions
                val expected = head + modelSections.flatMap { (title, body) -> title + body }
                assertEquals(expected, mirror)
            }
        }
        // Final catch-up lands exactly on the model, summary and all.
        log.finish(
            listOf(BatchResult("item0", DecryptResult.Failure("x"))),
            { ok, skipped, failed -> "s:$ok/$skipped/$failed" },
        )
        val read = log.readFrom(cursor, seenEvictions)
        applyRead(mirror, read)
        val expected = head + modelSections.flatMap { (title, body) -> title + body } +
            listOf("", "s:0/0/1", "item0: x")
        assertEquals(expected, mirror)
    }

    @Test
    fun concurrentReaderNeverSkipsALine() {
        // The race the one-lock read exists for: the producer
        // appends (and, at this cap, constantly evicts) while the
        // reader applies cursor reads. Whatever interleaving
        // happens, a final catch-up must land the mirror exactly
        // on the log the producer finished with -- a line skipped
        // between two lock acquisitions would show up here.
        val log = BatchLog(listOf("H"), maxLinesPerItem = 100)
        log.beginItem(0, 1, "a")
        val mirror = mutableListOf<String>()
        val done = AtomicBoolean(false)
        var cursor = 0
        var seenEvictions = 0
        val reader = Thread {
            while (!done.get()) {
                val read = log.readFrom(cursor, seenEvictions)
                applyRead(mirror, read)
                cursor = read.cursor
                seenEvictions = read.evictions
            }
        }
        val producer = Thread {
            for (i in 0 until 20_000) log.append("L$i")
            done.set(true)
        }
        reader.start()
        producer.start()
        producer.join(30_000)
        reader.join(30_000)
        assertFalse("producer thread stuck", producer.isAlive)
        assertFalse("reader thread stuck", reader.isAlive)
        // One last catch-up after both threads stopped (the joins
        // above hand the reader's mirror safely to this thread).
        val finalRead = log.readFrom(cursor, seenEvictions)
        applyRead(mirror, finalRead)
        assertEquals(visible(log), mirror)
    }
}
