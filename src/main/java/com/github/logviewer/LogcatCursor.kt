package com.github.logviewer

import java.util.Date

/** Tracks the last timestamp and recent entries that an approximate `logcat -T` can replay. */
internal class LogcatCursor {
    private val recent = ArrayDeque<LogItem>()
    private val remainingReplay = mutableMapOf<String, Int>()

    fun resume(): Date? {
        remainingReplay.clear()
        val cutoff = recent.lastOrNull()?.time ?: return null
        for (item in recent) {
            // logd filters earlier timestamps out of its initial flush, before live reading.
            if (item.time >= cutoff) {
                remainingReplay[item.origin] = (remainingReplay[item.origin] ?: 0) + 1
            }
        }
        return cutoff
    }

    fun accept(item: LogItem): Boolean {
        val line = item.origin
        val alreadyRead = remainingReplay[line]
        if (alreadyRead != null) {
            // Same timestamp and text can still be two different log entries.
            if (alreadyRead == 1) {
                remainingReplay.remove(line)
            } else {
                remainingReplay[line] = alreadyRead - 1
            }
            return false
        }
        if (recent.size == MAX_REPLAY_ENTRIES) recent.removeFirst()
        recent.addLast(item)
        return true
    }

    private companion object {
        const val MAX_REPLAY_ENTRIES = 2_000
    }
}
