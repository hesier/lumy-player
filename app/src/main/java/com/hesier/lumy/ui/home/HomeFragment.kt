package com.hesier.lumy.ui.home

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.RecyclerView
import com.hesier.lumy.core.Hub
import com.hesier.lumy.core.HubLabel
import com.hesier.lumy.core.MediaItem
import com.hesier.lumy.core.MediaServer
import com.hesier.lumy.LumyApp
import com.hesier.lumy.R
import com.hesier.lumy.databinding.FragmentHomeBinding
import com.hesier.lumy.tv.WatchNextManager
import com.hesier.lumy.tv.WatchNextSession
import com.hesier.lumy.ui.heroMeta
import com.hesier.lumy.ui.heroTitle
import com.hesier.lumy.ui.widget.HubRowAdapter
import com.hesier.lumy.ui.widget.StartAlignedLayoutManager
import com.hesier.lumy.ui.widget.attempt
import com.hesier.lumy.ui.widget.hide
import com.hesier.lumy.ui.widget.isAuthExpired
import com.hesier.lumy.ui.widget.readableMessage
import com.hesier.lumy.ui.widget.showLoading
import com.hesier.lumy.ui.widget.showMessage
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

class HomeFragment : Fragment(), ItemChangeListener {

    private var _binding: FragmentHomeBinding? = null
    private val binding get() = _binding!!
    private val host get() = requireActivity() as HomeHost
    private var rowsAdapter: HubRowAdapter? = null
    private var stale = false
    private var loadJob: Job? = null
    private var layout: HomeRows? = null
    private var displayedIds = emptyList<String>()

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        _binding = FragmentHomeBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        binding.rows.layoutManager = StartAlignedLayoutManager(requireContext(), RecyclerView.VERTICAL)
        binding.rows.setItemViewCacheSize(4)
        // 刷新数据时不做“替换”动画：动画会用新的 View 替换整行，之前记住的焦点卡片就失效了
        (binding.rows.itemAnimator as? androidx.recyclerview.widget.SimpleItemAnimator)?.supportsChangeAnimations = false
        load()
    }

    override fun onStop() {
        super.onStop()
        // 去看了详情或播放，回来时“继续观看”可能变了
        stale = true
    }

    override fun onStart() {
        super.onStart()
        if (stale) refresh()
    }

    override fun onItemChanged(item: MediaItem) = refresh()

    private fun refresh() {
        stale = false
        layout?.let { cached ->
            // Applying a changed layout invalidates the sidebar's previous card target.
            if (cached.visible().map { it.id } != displayedIds) {
                rowsAdapter = null
                display(cached)
            }
        }
        load(silent = layout != null)
    }

    override fun onDestroyView() {
        rowsAdapter = null
        layout = null
        displayedIds = emptyList()
        stale = false
        _binding = null
        super.onDestroyView()
    }

    private fun load(silent: Boolean = false) {
        loadJob?.cancel()
        if (!silent) binding.state.showLoading()
        loadJob = viewLifecycleOwner.lifecycleScope.launch {
            val app = LumyApp.instance
            val id = app.currentEntry?.id ?: return@launch
            val server = host.server
            val session = WatchNextManager.captureSession(server)
            if (silent) app.awaitPendingReports()
            val result = attempt { server.homeHubs() }
            ensureActive()
            if (_binding == null || app.currentEntry?.id != id) return@launch
            val hubs = result.getOrElse {
                if (!silent) {
                    if (it.isAuthExpired()) {
                        binding.state.showMessage(getString(R.string.session_expired), getString(R.string.server_relogin)) { host.relogin() }
                    } else {
                        binding.state.showMessage(getString(R.string.load_failed, it.readableMessage()),
                            getString(R.string.reconnect)) { host.reconnect() }
                    }
                }
                return@launch
            }
            // Launcher sync must always see the unfiltered server response.
            syncWatchNext(server, session, hubs)
            layout = hubs.takeIf { it.isNotEmpty() }?.let { HomeRows(app.settings, id, it) }
            display(layout)
        }
    }

    private fun display(rows: HomeRows?) {
        val screen = binding
        val visible = rows?.visible().orEmpty()
        displayedIds = visible.map { it.id }
        if (visible.isEmpty()) {
            rowsAdapter = null
            screen.rows.adapter = null
            screen.heroTitle.text = ""
            screen.heroMeta.text = ""
            host.showBackdrop(null)
            if (rows == null) screen.state.showMessage(getString(R.string.home_empty))
            else screen.state.showMessage(getString(R.string.home_rows_hidden), getString(R.string.home_rows_visibility)) {
                rows.pick(requireContext()) { if (_binding === screen) display(layout) }
            }
            return
        }
        screen.state.hide()
        rowsAdapter?.let { return it.update(visible) }
        rowsAdapter = HubRowAdapter(host.server, visible, ::onItemFocused, host::openItem, host::showItemMenu)
        screen.rows.adapter = rowsAdapter
        screen.rows.post {
            if (_binding !== screen) return@post
            val firstRow = screen.rows.getChildAt(0)?.findViewById<RecyclerView>(R.id.items)
            firstRow?.post { if (_binding === screen) firstRow.getChildAt(0)?.requestFocus() }
        }
    }

    private fun syncWatchNext(server: MediaServer, session: WatchNextSession?, hubs: List<Hub>) {
        if (!LumyApp.instance.settings.watchNextEnabled) {
            WatchNextManager.onServerChanged(requireContext().applicationContext)
            return
        }
        val items = hubs.filter { it.label is HubLabel.ContinueWatching }.flatMap { it.items }
        viewLifecycleOwner.lifecycleScope.launch {
            WatchNextManager.syncContinueWatching(requireContext().applicationContext, server, items, session)
        }
    }

    private fun onItemFocused(item: MediaItem) {
        val b = _binding ?: return
        val ctx = requireContext()
        b.heroTitle.text = item.heroTitle()
        b.heroMeta.text = item.heroMeta(ctx)
        host.showBackdrop(item)
    }
}
