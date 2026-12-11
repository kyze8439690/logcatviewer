package com.github.logviewer

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LogcatCursorTest {
    @get:Rule
    val files = TemporaryFolder()

    @Test
    fun resumingSkipsOnlyAlreadyReadOccurrencesAtTheLastTimestamp() {
        val cursor = LogcatCursor()
        val repeated = log("repeated")
        val distinct = log("different entry")
        assertTrue(cursor.accept(repeated))
        assertTrue(cursor.accept(repeated))
        assertTrue(cursor.accept(distinct))

        cursor.resume()

        assertFalse(cursor.accept(repeated))
        assertFalse(cursor.accept(repeated))
        assertFalse(cursor.accept(distinct))
        assertTrue(cursor.accept(repeated))
        assertTrue(cursor.accept(log("new entry at the same millisecond")))
        assertTrue(cursor.accept(LogItem("01-01 12:00:00.001 123 456 I Test: next timestamp")))
    }

    @Test
    fun resumeCountsReplaysAcrossOutOfOrderTimestamps() {
        val cursor = LogcatCursor()
        val earlier = log("repeated")
        val later = LogItem("01-01 12:00:00.001 123 456 I Test: later timestamp")
        val last = log("arrived last")
        for (item in listOf(earlier, earlier, later, last)) {
            assertTrue(cursor.accept(item))
        }

        assertEquals(last.time, cursor.resume())

        for (item in listOf(earlier, earlier, later, last)) {
            assertFalse(item.origin, cursor.accept(LogItem(item.origin)))
        }
        assertTrue(cursor.accept(LogItem(earlier.origin)))
    }

    @Test
    fun freshLineOlderThanTheResumeCutoffIsNotDropped() {
        val cursor = LogcatCursor()
        val earlier = log("before the cutoff")
        val cutoff = LogItem("01-01 12:00:00.001 123 456 I Test: resume cutoff")
        assertTrue(cursor.accept(earlier))
        assertTrue(cursor.accept(cutoff))

        assertEquals(cutoff.time, cursor.resume())
        assertFalse(cursor.accept(LogItem(cutoff.origin)))

        // logd skipped the original earlier line in its first flush. A clock correction can
        // produce the same text and timestamp later in the live stream.
        assertTrue(cursor.accept(LogItem(earlier.origin)))
    }

    @Test
    fun replayWindowEvictsOldOccurrencesEvenIfTheTimestampNeverChanges() {
        val cursor = LogcatCursor()
        val oldest = log("first entry")
        val newest = log("last entry")
        assertTrue(cursor.accept(oldest))
        repeat(1_999) { assertTrue(cursor.accept(log("intervening entry $it"))) }
        assertTrue(cursor.accept(newest))

        cursor.resume()

        assertTrue(cursor.accept(oldest))
        assertFalse(cursor.accept(newest))
    }

    @Test
    fun clearDoesNotResetTheReaderCursorOnResume() =
        runBlocking {
            val cursor = LogcatCursor()
            val previous = log("before Clear")
            val next = log("after Clear with the same timestamp")
            val exportDirectory = files.newFolder()
            LogcatHistory(files.newFolder()).use { history ->
                if (cursor.accept(previous)) history.append(previous.origin)
                history.clear()
                cursor.resume()
                for (item in listOf(previous, next)) {
                    if (cursor.accept(item)) history.append(item.origin)
                }
                val file = ExportLogFileUtils.exportHistory(history) { exportDirectory }
                assertEquals("${next.origin}\n", file?.readText())
            }
        }
}
