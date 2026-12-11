package com.github.logviewer

import android.annotation.SuppressLint
import android.view.ViewGroup
import androidx.annotation.MainThread
import androidx.recyclerview.widget.RecyclerView
import java.util.Locale

/** The viewer's bounded, newest-first list. Updates belong on the main thread. */
@MainThread
internal class RecentLogcatAdapter : RecyclerView.Adapter<LogcatAdapter.Holder>() {
    private val recent = ArrayDeque<LogItem>()
    private val visible = ArrayDeque<LogItem>()
    private var levelFilter: String? = null
    private var textFilter: String? = null

    fun appendAll(items: List<LogItem>) {
        if (items.isEmpty()) return
        val incomingCount = minOf(items.size, MAX_RECENT_ENTRIES)
        val oldVisibleSize = visible.size
        val expired = (recent.size + incomingCount - MAX_RECENT_ENTRIES).coerceAtLeast(0)
        repeat(expired) {
            if (recent.removeFirst() === visible.firstOrNull()) visible.removeFirst()
        }
        val retained = visible.size
        val incoming = items.listIterator(items.size - incomingCount)
        while (incoming.hasNext()) {
            val item = incoming.next()
            recent.addLast(item)
            if (item.matchesLogcatFilters(levelFilter, textFilter)) visible.addLast(item)
        }
        val removed = oldVisibleSize - retained
        val inserted = visible.size - retained
        if (removed > 0) notifyItemRangeRemoved(retained, removed)
        if (inserted > 0) notifyItemRangeInserted(0, inserted)
    }

    fun clear() {
        val removed = visible.size
        recent.clear()
        visible.clear()
        if (removed > 0) notifyItemRangeRemoved(0, removed)
    }

    fun setLevelFilter(filter: String?) {
        if (levelFilter == filter) return
        levelFilter = filter
        applyFilters()
    }

    fun setTextFilter(filter: String?) {
        val needle = filter?.takeIf { it.isNotEmpty() }?.lowercase(Locale.getDefault())
        if (textFilter == needle) return
        textFilter = needle
        applyFilters()
    }

    @SuppressLint("NotifyDataSetChanged")
    private fun applyFilters() {
        visible.clear()
        recent.filterTo(visible) { it.matchesLogcatFilters(levelFilter, textFilter) }
        notifyDataSetChanged()
    }

    override fun getItemCount(): Int = visible.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) = createLogcatHolder(parent)

    override fun onBindViewHolder(holder: LogcatAdapter.Holder, position: Int) {
        holder.bind(visible[visible.lastIndex - position])
    }

    companion object {
        const val MAX_RECENT_ENTRIES = 2_000
    }
}
