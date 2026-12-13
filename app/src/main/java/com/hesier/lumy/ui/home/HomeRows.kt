package com.hesier.lumy.ui.home

import android.content.Context
import com.hesier.lumy.R
import com.hesier.lumy.core.Hub
import com.hesier.lumy.core.HubLabel
import com.hesier.lumy.data.Settings
import com.hesier.lumy.ui.widget.Option
import com.hesier.lumy.ui.widget.OptionsPanel
import com.hesier.lumy.ui.widget.displayTitle

internal class HomeRows(
    private val settings: Settings,
    private val serverId: String,
    hubs: List<Hub>,
) {
    // Plex may use a different identifier for the fallback Continue Watching hub.
    private val resumeIndex = hubs.indexOfFirst { it.label == HubLabel.ContinueWatching }
    private val rows = hubs.mapIndexed { index, hub ->
        val key = when {
            index == resumeIndex -> "resume"
            hub.id.isBlank() -> "title:${hub.title}"
            else -> "hub:${hub.id}"
        }
        key to hub
    }
    private val order get() = settings.homeRowOrder(serverId)
    private val ordered get() = Settings.applyOrder(rows, order) { it.first }
    private val shown get() = settings.hiddenHomeRows(serverId).let { hidden -> ordered.filterNot { it.first in hidden } }

    fun visible(): List<Hub> = shown.map { it.second }

    fun entries(context: Context) = shown.map { (key, hub) -> key to hub.displayTitle(context) }

    fun saveOrder(ids: List<String>) {
        // Preserve slots for hidden rows and rows temporarily absent from the server.
        val previous = order
        val available = rows.map { it.first }.filterNot { it in previous }
        val next = ids.iterator()
        settings.setHomeRowOrder(serverId, (previous + available).map { if (it in ids) next.next() else it })
    }

    fun pick(context: Context, onDone: () -> Unit = {}) {
        val choices = ordered
        val hidden = settings.hiddenHomeRows(serverId).toMutableSet()
        val options = choices.map { (key, hub) -> Option(hub.displayTitle(context), selected = key !in hidden) }
        OptionsPanel(context, context.getString(R.string.home_rows_visibility), options, multi = true) { index ->
            val key = choices[index].first
            if (!hidden.add(key)) hidden.remove(key)
            settings.setHiddenHomeRows(serverId, hidden.toSet())
        }.apply { setOnDismissListener { onDone() } }.show()
    }
}
