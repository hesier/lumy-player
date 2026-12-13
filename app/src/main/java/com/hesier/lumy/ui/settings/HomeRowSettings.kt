package com.hesier.lumy.ui.settings

import android.widget.Toast
import androidx.lifecycle.lifecycleScope
import com.hesier.lumy.LumyApp
import com.hesier.lumy.R
import com.hesier.lumy.core.Hub
import com.hesier.lumy.ui.home.HomeRows
import com.hesier.lumy.ui.widget.Option
import com.hesier.lumy.ui.widget.OptionsPanel
import com.hesier.lumy.ui.widget.ReorderPanel
import com.hesier.lumy.ui.widget.attempt
import com.hesier.lumy.ui.widget.readableMessage
import kotlinx.coroutines.launch

internal class HomeRowSettings(private val activity: SettingsActivity, private val serverId: String) {
    private val app get() = LumyApp.instance
    private var cachedHubs: List<Hub>? = null

    fun show(focus: Int = 0): Unit = with(activity) {
        if (isFinishing || isDestroyed) return
        val options = listOf(
            Option(getString(R.string.home_rows_visibility)),
            Option(getString(R.string.home_rows_order)),
            Option(getString(R.string.home_rows_reset)),
        )
        OptionsPanel(this, getString(R.string.home_rows), options) { index ->
            when (index) {
                0 -> load(0) { it.pick(activity) { show(0) } }
                1 -> load(1, ::reorder)
                2 -> confirmReset()
            }
        }.withInitialFocus(focus).show()
    }

    private fun load(focus: Int, open: (HomeRows) -> Unit): Unit = with(activity) {
        if (serverId != app.currentEntry?.id) return
        cachedHubs?.let { return open(HomeRows(app.settings, serverId, it)) }
        val server = app.currentServer() ?: return
        var completed = false
        val loading = OptionsPanel(this, getString(R.string.search_loading_more), listOf(Option(getString(R.string.cancel)))) {}
        loading.show()
        val job = lifecycleScope.launch {
            val result = attempt { server.homeHubs() }
            if (!loading.isShowing || isFinishing || isDestroyed) return@launch
            completed = true
            loading.dismiss()
            if (serverId != app.currentEntry?.id) return@launch
            val hubs = result.getOrElse {
                Toast.makeText(activity, getString(R.string.load_failed, it.readableMessage()), Toast.LENGTH_LONG).show()
                show(focus)
                return@launch
            }
            if (hubs.isEmpty()) {
                Toast.makeText(activity, R.string.home_empty, Toast.LENGTH_SHORT).show()
                show(focus)
            } else {
                cachedHubs = hubs
                open(HomeRows(app.settings, serverId, hubs))
            }
        }
        loading.setOnDismissListener {
            job.cancel()
            if (!completed) show(focus)
        }
    }

    private fun reorder(rows: HomeRows): Unit = with(activity) {
        val entries = rows.entries(this)
        if (entries.isEmpty()) {
            Toast.makeText(this, R.string.home_rows_hidden, Toast.LENGTH_SHORT).show()
            show(1)
        } else {
            ReorderPanel(this, getString(R.string.home_rows_order), entries, getString(R.string.reorder_hint)) { ids ->
                if (ids != entries.map { it.first }) rows.saveOrder(ids)
                show(1)
            }.show()
        }
    }

    private fun confirmReset(): Unit = with(activity) {
        val title = getString(R.string.home_rows_reset_title)
        val options = listOf(Option(getString(R.string.cancel)), Option(getString(R.string.home_rows_reset_confirm)))
        OptionsPanel(this, title, options) {
            if (it == 1) {
                app.settings.resetHomeRows(serverId)
                Toast.makeText(this, R.string.home_rows_reset_done, Toast.LENGTH_SHORT).show()
            }
        }.apply { setOnDismissListener { show(2) } }.show()
    }
}
