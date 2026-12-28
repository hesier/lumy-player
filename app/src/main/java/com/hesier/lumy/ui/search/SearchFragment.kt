package com.hesier.lumy.ui.search

import android.app.Activity
import android.content.Context
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.view.doOnNextLayout
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.RecyclerView
import com.hesier.lumy.LumyApp
import com.hesier.lumy.R
import com.hesier.lumy.core.Hub
import com.hesier.lumy.core.MediaItem
import com.hesier.lumy.core.ServerKind
import com.hesier.lumy.databinding.FragmentSearchBinding
import com.hesier.lumy.ui.Navigator
import com.hesier.lumy.ui.home.HomeActivity
import com.hesier.lumy.ui.home.HomeHost
import com.hesier.lumy.ui.home.ItemChangeListener
import com.hesier.lumy.ui.login.DirectLoginActivity
import com.hesier.lumy.ui.login.LoginActivity
import com.hesier.lumy.ui.widget.HubRowAdapter
import com.hesier.lumy.ui.widget.ItemMenu
import com.hesier.lumy.ui.widget.StartAlignedLayoutManager
import com.hesier.lumy.ui.widget.attempt
import com.hesier.lumy.ui.widget.displayTitle
import com.hesier.lumy.ui.widget.enableDpadNavigation
import com.hesier.lumy.ui.widget.isAuthExpired
import com.hesier.lumy.ui.widget.readableMessage
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** 边输入边搜索，结果按电影 / 剧集 / 单集分行 */
class SearchFragment : Fragment(), ItemChangeListener {

    private var _binding: FragmentSearchBinding? = null
    private val binding get() = _binding!!
    private val host get() = requireActivity() as HomeHost
    private var searchJob: Job? = null
    private var adapter: HubRowAdapter? = null
    private var requestVersion = 0
    private var phoneDialog: PhoneSearchDialog? = null
    private var resultQuery = ""
    private var sources: SearchSources? = null
    private var coordinator: SearchCoordinator? = null
    private var followFirstResult = false
    private var reloginTarget: Pair<SearchCoordinator, SearchCoordinator.Slot>? = null
    private val reloginLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val pending = reloginTarget
        reloginTarget = null
        if (result.resultCode != Activity.RESULT_OK || pending == null) return@registerForActivityResult
        val (search, slot) = pending
        if (coordinator !== search) return@registerForActivityResult
        val updated = LumyApp.instance.store.servers.firstOrNull { it.id == slot.entry.id } ?: return@registerForActivityResult
        sources?.refreshEntries()
        search.retryWithUpdatedEntry(slot, updated)
    }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        _binding = FragmentSearchBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        binding.rows.layoutManager = StartAlignedLayoutManager(requireContext(), RecyclerView.VERTICAL)
        sources = SearchSources(binding, viewLifecycleOwner.lifecycleScope).apply {
            bind {
                hideKeyboard()
                schedule(binding.query.text.toString(), 0)
            }
        }
        binding.searchStatus.setOnClickListener { coordinator?.let { sources?.showStatus(it, ::jumpToSource, ::reloginSource) } }
        binding.query.enableDpadNavigation { direction ->
            when (direction) {
                View.FOCUS_DOWN -> {
                    if (binding.searchStatus.isShown && (adapter?.itemCount ?: 0) == 0) binding.searchStatus.requestFocus()
                    else focusResultRow(0, direction)
                    null
                }
                View.FOCUS_LEFT -> binding.query.focusSearch(direction)
                View.FOCUS_RIGHT -> binding.searchScopeButton.takeIf { it.isShown } ?: binding.phoneSearch
                else -> null
            }
        }
        binding.phoneSearch.setOnClickListener { showPhoneSearch() }
        binding.query.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) = schedule(s?.toString().orEmpty(), DEBOUNCE_MS)
        })
        binding.query.setOnEditorActionListener { _, actionId, event ->
            val submit = actionId == EditorInfo.IME_ACTION_SEARCH ||
                (event?.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN)
            if (submit) {
                schedule(binding.query.text.toString(), 0, focusResults = true)
                hideKeyboard()
            }
            submit
        }
        // 等搜索框挂载后再接收焦点，让侧边栏随焦点离开自动收起。
        binding.query.post {
            if (_binding == null) return@post
            binding.query.requestFocus()
            showKeyboard()
        }
    }

    private fun showPhoneSearch() {
        if (phoneDialog?.isShowing == true) return
        hideKeyboard()
        phoneDialog = PhoneSearchDialog(requireActivity()) { query ->
            // A repeated phone search should start at the first card too.
            binding.rows.adapter = null
            adapter = null
            binding.query.requestFocus()
            binding.query.setText(query)
            binding.query.setSelection(query.length)
            hideKeyboard()
            schedule(query, 0, focusResults = true)
        }.apply {
            setOnDismissListener { if (phoneDialog === this) phoneDialog = null }
            show()
        }
    }

    override fun onResume() {
        super.onResume()
        coordinator?.checkAccess()
    }

    override fun onStop() {
        sources?.close()
        phoneDialog?.dismiss()
        phoneDialog = null
        super.onStop()
    }

    override fun onDestroyView() {
        requestVersion++
        searchJob?.cancel()
        coordinator?.cancel()
        coordinator = null
        sources?.close()
        sources = null
        adapter = null
        _binding = null
        super.onDestroyView()
    }

    override fun onItemChanged(item: MediaItem) {
        if (coordinator != null) return
        schedule(binding.query.text.toString(), 0)
    }

    internal fun moveResultFocus(focused: View, direction: Int, onMoved: () -> Unit): Boolean {
        val current = _binding ?: return false
        followFirstResult = false
        if (direction == View.FOCUS_DOWN && current.searchStatus.isShown) {
            if (focused === current.searchScopeButton || focused === current.phoneSearch) {
                return current.searchStatus.requestFocus(direction).also { if (it) onMoved() }
            }
            if (focused === current.searchStatus) {
                focusResultRow(0, direction, onMoved)
                return true
            }
        }
        val row = current.rows.findContainingViewHolder(focused) as? HubRowAdapter.Holder ?: return false
        val position = row.bindingAdapterPosition
        if (position == RecyclerView.NO_POSITION) return false
        val onViewAll = row.isViewAllFocused()
        val moved = when (direction) {
            View.FOCUS_UP -> if (position == 0) {
                val target = current.searchStatus.takeIf { it.isShown } ?: current.query
                target.requestFocus(direction)
            } else {
                focusResultRow(position - 1, direction, onMoved)
                return true
            }
            View.FOCUS_DOWN -> if (onViewAll) row.focusCards(direction) else {
                focusResultRow(position + 1, direction, onMoved)
                return true
            }
            View.FOCUS_LEFT -> if (onViewAll) row.focusCards(direction) else return false
            View.FOCUS_RIGHT -> if (onViewAll) return true else row.focusViewAllAfterLastCard(focused)
            else -> return false
        }
        if (moved) onMoved()
        return moved
    }

    private fun focusResultRow(position: Int, direction: Int, onMoved: () -> Unit = {}) {
        val rows = _binding?.rows ?: return
        val currentAdapter = rows.adapter ?: return
        if (position !in 0 until currentAdapter.itemCount) return
        val before = activity?.currentFocus
        fun focus() {
            val row = rows.findViewHolderForAdapterPosition(position) as? HubRowAdapter.Holder ?: return
            if (row.focusCards(direction) && activity?.currentFocus !== before) onMoved()
        }
        if (rows.findViewHolderForAdapterPosition(position) != null) {
            focus()
        } else {
            rows.scrollToPosition(position)
            rows.doOnNextLayout {
                if (_binding?.rows === rows && rows.adapter === currentAdapter && activity?.currentFocus === before) focus()
            }
        }
    }

    private fun schedule(query: String, delayMs: Long, focusResults: Boolean = false) {
        searchJob?.cancel()
        sources?.close()
        val old = coordinator
        old?.cancel()
        coordinator = null
        val version = ++requestVersion
        val q = query.trim()
        binding.progress.visibility = View.GONE
        binding.empty.visibility = View.GONE
        binding.searchStatus.visibility = View.GONE
        if (q != resultQuery || q.isEmpty() || old != null || sources?.all == true) {
            binding.rows.adapter = null
            adapter = null
            host.showBackdrop(null)
        }
        if (q.isEmpty()) return
        searchJob = viewLifecycleOwner.lifecycleScope.launch {
            delay(delayMs)
            if (sources?.all == true) {
                searchAll(q, focusResults)
                return@launch
            }
            binding.progress.visibility = View.VISIBLE
            val result = attempt { host.server.search(q) }
            if (version != requestVersion || _binding == null) return@launch
            binding.progress.visibility = View.GONE
            val hubs = result.getOrElse {
                binding.empty.text = if (it.isAuthExpired()) getString(R.string.session_expired)
                else getString(R.string.load_failed, it.readableMessage())
                binding.empty.visibility = View.VISIBLE
                return@launch
            }
            resultQuery = q
            binding.empty.text = getString(R.string.search_empty, q)
            binding.empty.visibility = if (hubs.isEmpty()) View.VISIBLE else View.GONE
            val existing = adapter
            if (existing != null && binding.rows.adapter === existing) {
                existing.update(hubs)
            } else {
                adapter = HubRowAdapter(host.server, hubs, host::showBackdrop, host::openItem, host::showItemMenu,
                    onViewAll = { hub ->
                        hub.searchScope?.let { scope ->
                            hideKeyboard()
                            startActivity(SearchResultsActivity.intent(requireContext(), resultQuery, scope, hub.displayTitle(requireContext())))
                        }
                    })
                binding.rows.adapter = adapter
            }
            if (focusResults && hubs.isNotEmpty() && binding.query.hasFocus()) {
                focusResultRow(0, View.FOCUS_DOWN)
            }
        }
    }

    private fun searchAll(query: String, focusResults: Boolean) {
        val controls = sources ?: return
        resultQuery = query
        followFirstResult = focusResults && binding.query.hasFocus()
        var firstId: String? = null
        val search = SearchCoordinator(viewLifecycleOwner.lifecycleScope, controls.entries, query) {
            val active = coordinator ?: return@SearchCoordinator
            controls.renderStatus(active.slots, query)
            val rows = controls.rows(active.slots)
            val existing = adapter
            if (existing != null) {
                existing.update(rows)
            } else if (rows.isNotEmpty()) {
                adapter = sourceAdapter(active, rows)
                binding.rows.adapter = adapter
            }
            val nextId = rows.firstOrNull()?.id
            if (followFirstResult && nextId != null && nextId != firstId) {
                followTopRow(active)
            }
            firstId = nextId
            if (active.slots.none { it.pending }) followFirstResult = false
        }
        coordinator = search
        search.start()
    }

    private fun reloginSource(slot: SearchCoordinator.Slot) {
        val active = coordinator ?: return
        val entry = slot.entry
        if (entry.kind == ServerKind.PLEX) {
            startActivity(LoginActivity.intent(requireContext(), replaceId = entry.id))
            return
        }
        reloginTarget = active to slot
        (activity as? HomeActivity)?.suppressNextServerListRecreate = true
        reloginLauncher.launch(DirectLoginActivity.intent(requireContext(), entry.kind, replaceId = entry.id, keepCurrent = true))
    }

    private fun jumpToSource(slot: SearchCoordinator.Slot) {
        val search = coordinator ?: return
        val list = binding.rows
        val before = activity?.currentFocus
        followFirstResult = false
        fun stillCurrent() = coordinator === search && activity?.currentFocus === before
        fun firstRow() = search.slots.takeWhile { it !== slot }.sumOf { it.rows.size }
        val position = firstRow()
        (list.layoutManager as StartAlignedLayoutManager).scrollToPositionWithOffset(position, 0)
        list.doOnNextLayout {
            if (!stillCurrent() || slot.rows.isEmpty()) return@doOnNextLayout
            // Other sources may have inserted rows while the panel was closing.
            if (firstRow() != position) return@doOnNextLayout jumpToSource(slot)
            val row = list.findViewHolderForAdapterPosition(position) as? HubRowAdapter.Holder
            row?.focusFirstCard(::stillCurrent)
        }
    }

    private fun followTopRow(search: SearchCoordinator) {
        val list = binding.rows
        val before = activity?.currentFocus ?: return
        if (!binding.query.hasFocus() && !list.hasFocus()) return
        // A slower server can insert rows above the previously focused card.
        (list.layoutManager as StartAlignedLayoutManager).scrollToPositionWithOffset(0, 0)
        list.doOnNextLayout {
            if (coordinator === search && activity?.currentFocus === before) {
                focusResultRow(0, View.FOCUS_DOWN)
            }
        }
    }

    private fun sourceAdapter(search: SearchCoordinator, rows: List<Hub>): HubRowAdapter {
        val home = requireActivity() as HomeActivity
        fun slot(hub: Hub) = search.slots.first { hub.id.startsWith("${it.key}:") }
        return HubRowAdapter(host.server, rows, {}, {}, {}, onViewAll = { hub ->
            val origin = slot(hub).source?.takeIf { it.isValid() } ?: return@HubRowAdapter
            hub.searchScope?.let { scope ->
                hideKeyboard()
                val intent = SearchResultsActivity.intent(home, resultQuery, scope, hub.title)
                startActivity(origin.attach(intent))
            }
        }).apply {
            sourceFor = { hub -> checkNotNull(slot(hub).boundServer) }
            onSourceFocus = { server, item -> home.showSourceBackdrop(server, item) }
            onSourceClick = { server, item ->
                search.sourceFor(server)?.let { Navigator.openWithSource(home, item, it.server) }
            }
            onSourceMenu = { server, item ->
                search.sourceFor(server)?.let { ItemMenu.show(home, it.server, item) { search.refresh(server) } }
            }
        }
    }

    private val keyboard get() = requireContext().getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
    private fun showKeyboard() = keyboard.showSoftInput(binding.query, InputMethodManager.SHOW_IMPLICIT)
    private fun hideKeyboard() = keyboard.hideSoftInputFromWindow(binding.query.windowToken, 0)

    private companion object {
        const val DEBOUNCE_MS = 500L
    }
}
