package com.github.logviewer

import android.widget.TextView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RecentLogcatAdapterTest {
    @Test
    fun oversizedBatchKeepsOnlyTheNewestTwoThousandEntries() {
        val adapter = RecentLogcatAdapter()
        val logs = List(2_003) { index -> log("entry $index") }
        adapter.appendAll(logs)

        assertEquals(2_000, adapter.itemCount)
        assertEquals("entry 2002", rowContent(adapter, 0))
        assertEquals("entry 3", rowContent(adapter, 1_999))
    }

    @Test
    fun drainingABurstDoesNotKeepOlderRowsInPlaceOfNewOnes() {
        val context = RuntimeEnvironment.getApplication()
        val fragment = LogcatFragment.newInstance()
        val adapter = ReflectionHelpers.getField<RecentLogcatAdapter>(fragment, "adapter")
        val pending = ReflectionHelpers.getField<ArrayDeque<LogItem>>(fragment, "logBuffer")
        adapter.appendAll(List(2_000) { log("entry $it") })
        // Preload a stalled UI's queue without paying the per-line reader throttle.
        repeat(1_000) { pending.addLast(log("entry ${2_000 + it}")) }

        LogcatHistory(context.cacheDir).use { history ->
            val reader = Thread.currentThread()
            ReflectionHelpers.setField(fragment, "history", history)
            ReflectionHelpers.setField(fragment, "readThread", reader)
            ReflectionHelpers.callInstanceMethod<Unit>(
                fragment,
                "queueLine",
                ClassParameter.from(String::class.java, log("entry 3000").origin),
                ClassParameter.from(Thread::class.java, reader),
            )
            adapter.appendAll(pending.toList())
        }

        assertEquals(2_000, adapter.itemCount)
        assertEquals("entry 3000", rowContent(adapter, 0))
        assertEquals("entry 1001", rowContent(adapter, 1_999))
    }

    @Test
    fun appendingWithFiltersRemovesOnlyTheExpiredMatchAndInsertsOnlyTheNewMatch() {
        val adapter = RecentLogcatAdapter()
        adapter.setLevelFilter("W")
        adapter.setTextFilter("NET work")
        val oldestMatch = log("work old", "W", "Net")
        val retainedMatch = log("work keep", "E", "Net")
        adapter.appendAll(listOf(oldestMatch) + List(1_998) { log("ignored") } + retainedMatch)

        val updates = mutableListOf<String>()
        adapter.registerAdapterDataObserver(
            object : RecyclerView.AdapterDataObserver() {
                override fun onChanged() {
                    updates += "refresh"
                }

                override fun onItemRangeRemoved(positionStart: Int, itemCount: Int) {
                    updates += "remove $positionStart $itemCount"
                }

                override fun onItemRangeInserted(positionStart: Int, itemCount: Int) {
                    updates += "insert $positionStart $itemCount"
                }
            },
        )
        adapter.appendAll(listOf(log("work new", "W", "Net"), log("work ignored", "I", "Net")))

        assertEquals(listOf("remove 1 1", "insert 0 1"), updates)
        assertEquals("work new", rowContent(adapter, 0))
        assertEquals("work keep", rowContent(adapter, 1))

        adapter.setTextFilter("only in content")
        assertEquals(0, adapter.itemCount)
        adapter.appendAll(listOf(log("ONLY IN CONTENT", "F")))
        assertEquals("ONLY IN CONTENT", rowContent(adapter, 0))
        adapter.clear()
        adapter.setTextFilter(null)
        assertEquals(0, adapter.itemCount)
    }

    private fun rowContent(adapter: RecentLogcatAdapter, position: Int): String {
        val context = RuntimeEnvironment.getApplication()
        val parent = RecyclerView(context).apply { layoutManager = LinearLayoutManager(context) }
        val holder = adapter.onCreateViewHolder(parent, 0)
        adapter.onBindViewHolder(holder, position)
        return holder.itemView
            .findViewById<TextView>(R.id.content)
            .text
            .toString()
    }
}

internal fun log(content: String, priority: String = "I", tag: String = "Test") =
    LogItem("01-01 12:00:00.000 123 456 $priority $tag: $content")
