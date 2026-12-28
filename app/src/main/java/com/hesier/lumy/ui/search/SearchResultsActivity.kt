package com.hesier.lumy.ui.search

import android.content.Context
import android.content.Intent
import android.graphics.Rect
import android.os.Bundle
import android.view.KeyEvent
import android.view.View
import androidx.lifecycle.lifecycleScope
import androidx.core.view.doOnNextLayout
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.hesier.lumy.LumyApp
import com.hesier.lumy.MediaSourceSession
import com.hesier.lumy.R
import com.hesier.lumy.core.HubStyle
import com.hesier.lumy.core.MediaItem
import com.hesier.lumy.core.MediaServer
import com.hesier.lumy.core.MediaType
import com.hesier.lumy.core.SearchScope
import com.hesier.lumy.databinding.ActivitySearchResultsBinding
import com.hesier.lumy.ui.Navigator
import com.hesier.lumy.ui.ThemedActivity
import com.hesier.lumy.ui.widget.CardAdapter
import com.hesier.lumy.ui.widget.ItemMenu
import com.hesier.lumy.ui.widget.KeyRepeatThrottle
import com.hesier.lumy.ui.widget.attempt
import com.hesier.lumy.ui.widget.readableMessage
import kotlinx.coroutines.launch

/** Full search pages always come from searchItems, never from the preview hub. */
class SearchResultsActivity : ThemedActivity() {
    private lateinit var binding: ActivitySearchResultsBinding
    private lateinit var source: MediaSourceSession
    private lateinit var server: MediaServer
    private lateinit var cards: CardAdapter
    private lateinit var layout: GridLayoutManager
    private val items = ArrayList<MediaItem>()
    private val keyThrottle = KeyRepeatThrottle()
    private var offset = 0
    private var hasMore = true
    private var loading = false
    private var focusedPosition = 0
    private var restoreOffset = 0
    private var restoreId: String? = null
    private var openedItemId: String? = null
    private val query get() = intent.getStringExtra(EXTRA_QUERY).orEmpty()
    private val scope get() = SearchScope(
        MediaType.valueOf(requireNotNull(intent.getStringExtra(EXTRA_TYPE))),
        intent.getStringExtra(EXTRA_LIBRARY),
    )

    override fun onResume() {
        super.onResume()
        if (!::source.isInitialized || !source.isValid()) return finish()
        syncConnection()
        val id = openedItemId ?: return
        openedItemId = null
        refreshOpenedItem(id)
    }

    private fun refreshOpenedItem(id: String) {
        lifecycleScope.launch {
            LumyApp.instance.awaitPendingReports()
            val fresh = attempt { server.detail(id).item }.getOrNull() ?: return@launch
            val index = items.indexOfFirst { it.id == fresh.id }
            if (index >= 0) items[index] = fresh
            cards.update(fresh)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!MediaSourceSession.isExplicit(intent) && com.hesier.lumy.ui.login.PlexHomeNavigation.gate(this)) return
        source = MediaSourceSession.resolve(this) ?: return finish()
        server = source.server
        binding = ActivitySearchResultsBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.title.text = getString(R.string.search_results_title, intent.getStringExtra(EXTRA_TITLE), query)
        focusedPosition = savedInstanceState?.getInt(STATE_POSITION) ?: 0
        restoreOffset = savedInstanceState?.getInt(STATE_OFFSET) ?: 0
        restoreId = savedInstanceState?.getString(STATE_ITEM)
        configureGrid()
        binding.more.setOnClickListener { loadPage() }
        binding.more.setOnKeyListener { _, key, event ->
            if (key != KeyEvent.KEYCODE_DPAD_UP || cards.itemCount == 0) return@setOnKeyListener false
            if (event.action == KeyEvent.ACTION_DOWN) focusCard(focusedPosition)
            true
        }
        loadPage()
    }

    private fun configureGrid() {
        val width = resources.displayMetrics.widthPixels - (112 * resources.displayMetrics.density).toInt()
        val cell = resources.getDimensionPixelSize(R.dimen.poster_width) + resources.getDimensionPixelSize(R.dimen.card_gap)
        layout = GridLayoutManager(this, (width / cell).coerceAtLeast(3))
        configureCards()
        binding.grid.layoutManager = layout
        binding.grid.addItemDecoration(object : RecyclerView.ItemDecoration() {
            override fun getItemOffsets(outRect: Rect, view: View, parent: RecyclerView, state: RecyclerView.State) {
                outRect.bottom = resources.getDimensionPixelSize(R.dimen.card_gap)
            }
        })
        binding.grid.preferredPosition = { focusedPosition.coerceIn(0, (items.size - 1).coerceAtLeast(0)) }
    }

    private fun configureCards() {
        cards = CardAdapter(server, HubStyle.POSTER,
            onFocused = { focusedPosition = cards.indexOf(it.id) },
            onClick = {
                openedItemId = it.id
                Navigator.openWithSource(this, it, server)
            },
            onLongClick = { ItemMenu.show(this, server, it) { changed ->
                val index = items.indexOfFirst { item -> item.id == changed.id }
                if (index >= 0) items[index] = changed
                cards.update(changed)
            } })
        cards.submit(items)
        binding.grid.adapter = cards
    }

    private fun syncConnection() {
        if (server === source.server) return
        server = source.server
        cards.updateServer(server)
    }

    private fun loadPage() {
        if (loading || !hasMore) return
        loading = true
        binding.status.visibility = View.GONE
        binding.more.visibility = View.VISIBLE
        binding.more.text = getString(R.string.search_loading_more)
        val requestedOffset = offset
        lifecycleScope.launch {
            val result = attempt { source.withReconnect { it.searchItems(query, scope, requestedOffset, PAGE_SIZE) } }
            loading = false
            syncConnection()
            val page = result.getOrElse {
                binding.status.text = getString(R.string.load_failed, it.readableMessage())
                binding.status.visibility = View.VISIBLE
                binding.more.text = getString(R.string.retry)
                if (cards.itemCount == 0) binding.more.requestFocus()
                return@launch
            }
            // Advance by the server page size even when duplicate IDs are omitted from the grid.
            offset = requestedOffset + page.items.size
            val knownIds = items.mapTo(HashSet()) { it.id }
            val firstNewPosition = items.size
            items.addAll(page.items.filter { knownIds.add(it.id) })
            hasMore = page.items.isNotEmpty() && page.hasMore
            // Restore the full previously loaded range, including pages beyond the focused item.
            if (offset < restoreOffset && hasMore) {
                loadPage()
                return@launch
            }
            val restoring = restoreOffset > 0
            if (restoring) {
                items.indexOfFirst { it.id == restoreId }.takeIf { it >= 0 }?.let { focusedPosition = it }
                restoreOffset = 0
                restoreId = null
            }
            cards.submit(items)
            renderPage(if (restoring) 0 else firstNewPosition)
        }
    }

    private fun renderPage(firstNewPosition: Int) {
        binding.count.text = getString(R.string.search_loaded_count, items.size)
        val focusNewPage = firstNewPosition == 0 || binding.more.hasFocus()
        binding.more.text = getString(R.string.search_load_more)
        binding.more.visibility = if (hasMore) View.VISIBLE else View.GONE
        if (items.isEmpty()) {
            binding.status.text = getString(R.string.search_empty, query)
            binding.status.visibility = View.VISIBLE
        } else if (focusNewPage) {
            focusCard(if (firstNewPosition == 0) focusedPosition else firstNewPosition)
        }
    }

    private fun focusCard(position: Int) {
        val target = position.coerceIn(0, items.lastIndex)
        binding.grid.doOnNextLayout {
            binding.grid.findViewHolderForAdapterPosition(target)?.itemView?.requestFocus()
        }
        binding.grid.scrollToPosition(target)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (keyThrottle.shouldDrop(event)) return true
        if (::binding.isInitialized && event.action == KeyEvent.ACTION_DOWN && binding.grid.hasFocus()) {
            val position = binding.grid.findContainingViewHolder(currentFocus ?: binding.grid)?.bindingAdapterPosition ?: -1
            if (position >= 0 && atBoundary(position, event.keyCode)) return true
        }
        return super.dispatchKeyEvent(event)
    }

    private fun atBoundary(position: Int, key: Int): Boolean = when (key) {
        KeyEvent.KEYCODE_DPAD_LEFT -> position % layout.spanCount == 0
        KeyEvent.KEYCODE_DPAD_RIGHT -> position % layout.spanCount == layout.spanCount - 1 || position == items.lastIndex
        KeyEvent.KEYCODE_DPAD_UP -> position < layout.spanCount
        KeyEvent.KEYCODE_DPAD_DOWN -> position + layout.spanCount >= items.size && !hasMore
        else -> false
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putInt(STATE_POSITION, focusedPosition)
        outState.putInt(STATE_OFFSET, maxOf(restoreOffset, offset))
        outState.putString(STATE_ITEM, restoreId ?: items.getOrNull(focusedPosition)?.id)
        super.onSaveInstanceState(outState)
    }

    companion object {
        private const val PAGE_SIZE = 60
        private const val EXTRA_QUERY = "query"
        private const val EXTRA_TYPE = "type"
        private const val EXTRA_LIBRARY = "library"
        private const val EXTRA_TITLE = "title"
        private const val STATE_OFFSET = "loaded_offset"
        private const val STATE_ITEM = "focused_item"
        private const val STATE_POSITION = "focused_position"

        fun intent(context: Context, query: String, scope: SearchScope, title: String): Intent =
            Intent(context, SearchResultsActivity::class.java)
                .putExtra(EXTRA_QUERY, query)
                .putExtra(EXTRA_TYPE, scope.type.name)
                .putExtra(EXTRA_LIBRARY, scope.libraryId)
                .putExtra(EXTRA_TITLE, title)
    }
}
