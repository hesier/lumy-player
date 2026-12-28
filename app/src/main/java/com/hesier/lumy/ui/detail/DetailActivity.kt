package com.hesier.lumy.ui.detail

import com.hesier.lumy.ui.widget.serverArtwork
import android.content.Context
import android.content.Intent
import android.graphics.Rect
import android.os.Bundle
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import com.hesier.lumy.ui.ThemedActivity
import androidx.core.view.doOnNextLayout
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.RecyclerView
import com.hesier.lumy.core.HubStyle
import com.hesier.lumy.core.MediaDetail
import com.hesier.lumy.core.MediaItem
import com.hesier.lumy.core.MediaServer
import com.hesier.lumy.core.MediaType
import com.hesier.lumy.core.MediaVersion
import com.hesier.lumy.LumyApp
import com.hesier.lumy.MediaSourceSession
import com.hesier.lumy.R
import com.hesier.lumy.databinding.ActivityDetailBinding
import com.hesier.lumy.ui.Navigator
import com.hesier.lumy.ui.formatClock
import com.hesier.lumy.ui.formatDuration
import com.hesier.lumy.ui.list.ItemListActivity
import com.hesier.lumy.ui.player.PlayerActivity
import com.hesier.lumy.ui.widget.CardAdapter
import com.hesier.lumy.ui.widget.ItemMenu
import com.hesier.lumy.ui.widget.Option
import com.hesier.lumy.ui.widget.OptionsPanel
import com.hesier.lumy.ui.widget.StartAlignedLayoutManager
import com.hesier.lumy.ui.widget.KeyRepeatThrottle
import com.hesier.lumy.ui.widget.TextPanel
import com.hesier.lumy.ui.widget.Backdrop
import com.hesier.lumy.ui.widget.canFavorite
import com.hesier.lumy.ui.widget.addActionButton
import com.hesier.lumy.ui.widget.addBadge
import com.hesier.lumy.ui.widget.attempt
import com.hesier.lumy.ui.widget.clipToRoundedBackground
import com.hesier.lumy.ui.widget.hide
import com.hesier.lumy.ui.widget.readableMessage
import com.hesier.lumy.ui.widget.showLoading
import com.hesier.lumy.ui.widget.showMessage
import coil.load
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * 详情页。电影一页一部；剧集类（剧 / 季 / 单集）合并成同一个“剧页面”：
 * 上方显示当前选中的那一集（没选时显示剧本身），下方是分季标签和剧集列表。
 * 遥控器在剧集间左右移动时上方实时切换，不打开新页面，返回键直接离开这部剧。
 */
class DetailActivity : ThemedActivity() {

    private lateinit var binding: ActivityDetailBinding
    private lateinit var source: MediaSourceSession
    private lateinit var server: MediaServer

    /** 电影，或剧本身（剧页面） */
    private var main: MediaDetail? = null
    private val isSeries get() = main?.item?.type == MediaType.SHOW

    /** 剧页面里当前选中的剧集，null 表示上方显示剧本身 */
    private var selectedEpisode: MediaItem? = null
    private val episodeDetails = HashMap<String, MediaDetail>()
    private val favoriteChanges = HashMap<String, Boolean>()
    private var episodeDetailJob: Job? = null
    private var headerJob: Job? = null

    private var seasons: List<MediaItem> = emptyList()
    private var currentSeasonId: String? = null
    private var seasonEpisodes: List<MediaItem> = emptyList()
    private var seasonJob: Job? = null
    private var episodesAdapter: CardAdapter? = null
    private var similarAdapter: CardAdapter? = null
    private var openedSimilarId: String? = null

    private var versionIndex = 0
    private lateinit var fileInfo: FileInfoSection
    private var firstLoad = true
    private var openJob: Job? = null
    private var loadingPlayTarget = true
    private var pendingPlay = false
    private var loadingConfirmKey: Int? = null

    /** “查看全部”选完季回来：切换到该季，焦点放在它的标签上 */
    private val seasonPicker = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val id = result.data?.getStringExtra(ItemListActivity.RESULT_SEASON_ID) ?: return@registerForActivityResult
        val index = seasons.indexOfFirst { it.id == id }.takeIf { it >= 0 } ?: return@registerForActivityResult
        switchSeason(seasons[index])
        binding.seasons.scrollToPosition(index)
        binding.seasons.post { binding.seasons.findViewHolderForAdapterPosition(index)?.itemView?.requestFocus() }
    }

    private var returnedPlaybackId: String? = null
    private val playerLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == RESULT_OK) {
            returnedPlaybackId = result.data?.getStringExtra(PlayerActivity.RESULT_ITEM_ID)
        }
    }

    private val keyThrottle = KeyRepeatThrottle()

    /** 长按方向键时放慢移动速度 */
    override fun dispatchKeyEvent(event: android.view.KeyEvent): Boolean {
        if (handleLoadingConfirm(event)) return true
        if (keyThrottle.shouldDrop(event)) return true
        val wasInActions = binding.actions.hasFocus()
        val handled = handleRowNavigation(event) || super.dispatchKeyEvent(event)
        // 从下方回到操作按钮时显示完整详情，不只把按钮滚进可见区域。
        if (event.action == android.view.KeyEvent.ACTION_DOWN &&
            event.keyCode == android.view.KeyEvent.KEYCODE_DPAD_UP && !wasInActions && binding.actions.hasFocus()
        ) binding.scroll.smoothScrollTo(0, 0)
        return handled
    }

    private fun handleRowNavigation(event: KeyEvent): Boolean {
        if (event.action != KeyEvent.ACTION_DOWN) return false
        val direction = when (event.keyCode) {
            KeyEvent.KEYCODE_DPAD_UP -> View.FOCUS_UP
            KeyEvent.KEYCODE_DPAD_DOWN -> View.FOCUS_DOWN
            else -> return false
        }
        val focused = currentFocus ?: return false
        val rows = listOf(binding.actions, binding.seasons, binding.episodes, binding.cast, binding.similar, binding.fileInfo)
            .filter { it.visibility == View.VISIBLE && it.hasFocusable() }
            // Keep the single season visible, but skip it when entering from another row.
            .filter { it !== binding.seasons || seasons.size > 1 || it.hasFocus() }
        val index = rows.indexOfFirst { it.hasFocus() }
        if (index < 0 || (index == 0 && direction == View.FOCUS_UP)) return false
        val target = rows.getOrNull(index + if (direction == View.FOCUS_DOWN) 1 else -1) ?: return true
        // Navigate by row so a distant preferred card cannot make geometry skip a row.
        val rect = Rect()
        focused.getDrawingRect(rect)
        binding.root.offsetDescendantRectToMyCoords(focused, rect)
        binding.root.offsetRectIntoDescendantCoords(target, rect)
        if (target.requestFocus(direction, rect) && direction == View.FOCUS_DOWN && target === binding.fileInfo) {
            // Focus scrolling only reveals the card bounds, leaving the page footer below the viewport.
            binding.scroll.post {
                if (binding.fileInfo.hasFocus()) binding.scroll.smoothScrollTo(0, binding.scroll.getChildAt(0).bottom)
            }
        }
        return true
    }

    private fun handleLoadingConfirm(event: KeyEvent): Boolean {
        if (event.keyCode != KeyEvent.KEYCODE_DPAD_CENTER &&
            event.keyCode != KeyEvent.KEYCODE_ENTER && event.keyCode != KeyEvent.KEYCODE_NUMPAD_ENTER
        ) return false
        if (!loadingPlayTarget && loadingConfirmKey != event.keyCode) return false
        when (event.action) {
            KeyEvent.ACTION_DOWN -> if (event.repeatCount == 0) loadingConfirmKey = event.keyCode
            KeyEvent.ACTION_UP -> if (loadingConfirmKey == event.keyCode) {
                loadingConfirmKey = null
                pendingPlay = !event.isCanceled
                playPendingIfReady()
            }
        }
        return true
    }

    private fun playPendingIfReady() {
        if (!pendingPlay || isFinishing) return
        // Cards for a specific movie or episode already identify the playback target.
        if (firstLoad) intent.getStringExtra(EXTRA_PLAY_ID)?.let { id ->
            pendingPlay = false
            startPlayer(id, 0, intent.getLongExtra(EXTRA_PLAY_START, 0))
            return
        }
        if (loadingPlayTarget) return
        pendingPlay = false
        val item = headerItem ?: return
        // A show's first action can be "mark watched" until its episodes arrive.
        if (item.type == MediaType.SHOW && seriesPlayTarget == null) return
        binding.actions.getChildAt(0)?.performClick()
    }

    private fun finishPlayTargetLoading() {
        loadingPlayTarget = false
        playPendingIfReady()
    }

    override fun onPause() {
        pendingPlay = false
        loadingConfirmKey = null
        super.onPause()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.getStringExtra(EXTRA_ID) != this.intent.getStringExtra(EXTRA_ID) ||
            !source.matches(intent)
        ) {
            startActivity(Intent(intent).setFlags(intent.flags and Intent.FLAG_ACTIVITY_SINGLE_TOP.inv()))
            return
        }
        pendingPlay = true
        playPendingIfReady()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!MediaSourceSession.isExplicit(intent) && com.hesier.lumy.ui.login.PlexHomeNavigation.gate(this)) return
        source = MediaSourceSession.resolve(this) ?: return finish()
        server = source.server
        binding = ActivityDetailBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.posterFrame.clipToRoundedBackground()
        fileInfo = FileInfoSection(binding.fileInfoTitle, binding.fileInfo, LumyApp.instance.settings.detailShowFileInfo)
        // Keep horizontal navigation inside each detail row.
        binding.seasons.layoutManager = StartAlignedLayoutManager(this, RecyclerView.HORIZONTAL, stayAtStart = true)
        binding.summary.setOnClickListener {
            val text = binding.summary.text?.toString().orEmpty()
            if (text.isNotBlank()) TextPanel(this, binding.title.text.toString(), text).show()
        }
        binding.episodes.layoutManager = StartAlignedLayoutManager(this, RecyclerView.HORIZONTAL, stayAtStart = true)
        binding.cast.layoutManager = StartAlignedLayoutManager(this, RecyclerView.HORIZONTAL, stayAtStart = true)
        // Avoid showing the previous episode’s cast during RecyclerView change animations.
        binding.cast.itemAnimator = null
        binding.similar.layoutManager = StartAlignedLayoutManager(this, RecyclerView.HORIZONTAL, stayAtStart = true)
        // 进入分季行落到当前季，进入剧集行落到选中的那集
        binding.seasons.preferredPosition = { seasons.indexOfFirst { it.id == currentSeasonId } }
        binding.episodes.preferredPosition = { selectedEpisode?.id?.let { episodesAdapter?.indexOf(it) } ?: -1 }
    }

    override fun onResume() {
        super.onResume()
        if (!::source.isInitialized || !source.isValid()) return finish()
        if (firstLoad) open(intent.getStringExtra(EXTRA_ID)!!) else refresh()
    }

    // ---- 首次加载 ----

    /** 打开任意条目：剧集和季都换算成“所属剧 + 选中的季/集” */
    private fun open(id: String) {
        if (openJob?.isActive == true) return
        loadingPlayTarget = true
        binding.state.showLoading()
        openJob = lifecycleScope.launch {
            val entry = attempt { source.withReconnect { it.detail(id) } }.getOrElse {
                loadingPlayTarget = false
                pendingPlay = false
                binding.state.showMessage(getString(R.string.load_failed, it.readableMessage()), getString(R.string.retry)) { open(id) }
                return@launch
            }
            server = source.server
            val item = entry.item
            val showId = when (item.type) {
                MediaType.EPISODE -> item.grandparentId
                MediaType.SEASON -> item.parentId
                else -> null
            }
            main = if (showId != null) attempt { server.detail(showId) }.getOrNull() ?: entry else entry
            when (item.type) {
                MediaType.EPISODE -> {
                    episodeDetails[item.id] = entry
                    selectedEpisode = item
                    currentSeasonId = item.parentId
                }
                MediaType.SEASON -> currentSeasonId = item.id
                else -> Unit
            }
            binding.state.hide()
            renderStatic(main!!)
            renderHeader()
            binding.actions.getChildAt(0)?.requestFocus()
            renderSimilar(main!!)
            if (isSeries) {
                // 季和剧集还在加载：先放占位卡片，下方不会空着直接露出演员行
                showEpisodePlaceholders()
                loadSeasons()
            }
            firstLoad = false
            if (!isSeries || selectedEpisode != null || seriesPlayTarget != null) finishPlayTargetLoading()
        }
    }

    /** 背景、海报：剧页面始终用剧的图，切换剧集时不跳动 */
    private fun renderStatic(d: MediaDetail) {
        val dm = resources.displayMetrics
        d.item.backdrop?.let { lifecycleScope.launch { Backdrop.showAsWindowBackground(this@DetailActivity, server.imageUrl(it, dm.widthPixels, dm.heightPixels), server) } }
        val lp = binding.posterFrame.layoutParams
        d.item.poster?.let { binding.poster.load(server.imageUrl(it, lp.width, lp.height)) { serverArtwork(server) } }
    }

    /** Refresh progress and follow the episode returned by the player. */
    private fun refresh() {
        lifecycleScope.launch {
            LumyApp.instance.awaitPendingReports()
            main?.item?.id?.let { id -> attempt { server.detail(id) }.getOrNull()?.let { main = it } }
            val playedId = returnedPlaybackId
            returnedPlaybackId = null
            openedSimilarId?.let { id ->
                openedSimilarId = null
                attempt { server.detail(id).item }.getOrNull()?.let { similarAdapter?.update(it) }
            }
            val previousSeason = currentSeasonId
            (playedId ?: selectedEpisode?.id)?.let { id ->
                attempt { server.detail(id) }.getOrNull()?.let {
                    if (isSeries && it.item.type == MediaType.EPISODE) {
                        headerJob?.cancel()
                        episodeDetailJob?.cancel()
                        seasonJob?.cancel()
                        episodeDetails[id] = it
                        if (id != selectedEpisode?.id) versionIndex = 0
                        selectedEpisode = it.item
                        currentSeasonId = it.item.parentId
                        episodesAdapter?.selectedId = id
                    }
                }
            }
            renderHeader()
            if (focusPlayOnReturn) {
                focusPlayOnReturn = false
                binding.actions.getChildAt(0)?.requestFocus()
            }
            currentSeasonId?.let { seasonId ->
                if (seasonId != previousSeason) {
                    updateTabStates()
                    binding.seasons.scrollToPosition(seasons.indexOfFirst { it.id == seasonId }.coerceAtLeast(0))
                    loadEpisodes(seasonId, scrollTo = selectedEpisode?.id)
                } else {
                    refreshEpisodes(seasonId, scrollTo = playedId)
                }
            }
        }
    }

    // ---- 上方详情 ----

    private val headerItem: MediaItem? get() = selectedEpisode ?: main?.item
    private val headerDetail: MediaDetail?
        get() = selectedEpisode?.let { episodeDetails[it.id] } ?: main.takeIf { selectedEpisode == null }
    private val seriesPlayTarget: MediaItem?
        get() = main?.onDeck?.takeIf { currentSeasonId == null || it.parentId == currentSeasonId }
            ?: seasonEpisodes.firstOrNull { !it.watched }
            ?: seasonEpisodes.firstOrNull()

    private fun renderHeader() {
        val item = headerItem ?: return
        val d = headerDetail
        val showDetail = main
        val isEpisode = item.type == MediaType.EPISODE

        // 剧页面上始终占位，选中剧集前后高度一致
        binding.parentTitle.visibility = when {
            isEpisode -> View.VISIBLE
            isSeries -> View.INVISIBLE
            else -> View.GONE
        }
        binding.parentTitle.text = listOfNotNull(
            item.showTitle ?: showDetail?.item?.title,
            item.seasonNumber?.let { s -> item.episodeNumber?.let { e -> getString(R.string.episode_code, s, e) } },
        ).joinToString("  ·  ")
        binding.title.text = item.title
        binding.meta.text = listOfNotNull(
            (item.year ?: showDetail?.item?.year)?.toString(),
            (d ?: showDetail)?.contentRating,
            item.durationMs?.takeIf { item.type != MediaType.SHOW }?.let { formatDuration(this, it) },
            d?.rating?.let { getString(R.string.rating, it) },
            (d?.genres?.takeIf { it.isNotEmpty() } ?: showDetail?.genres.orEmpty()).take(3).joinToString(" / ").ifEmpty { null },
        ).joinToString("  ·  ")
        val tagline = d?.tagline.takeIf { !isEpisode && !isSeries }
        binding.tagline.text = tagline
        binding.tagline.visibility = if (tagline.isNullOrBlank()) View.GONE else View.VISIBLE
        binding.summary.text = item.summary
        binding.summary.isFocusable = !item.summary.isNullOrBlank()
        // Keep the previous credits until the selected episode resolves.
        if (d != null) renderCredits(d)

        val versions = d?.versions.orEmpty()
        versionIndex = versionIndex.coerceIn(0, (versions.size - 1).coerceAtLeast(0))
        renderBadges(versions.getOrNull(versionIndex))
        fileInfo.render(versions.getOrNull(versionIndex))
        renderActions(item, d)
    }

    private fun renderBadges(version: MediaVersion?) {
        binding.badges.removeAllViews()
        val v = version ?: return
        listOfNotNull(
            v.video?.resolutionLabel,
            v.video?.hdr?.label,
            v.video?.codec?.uppercase(),
            v.audio.firstOrNull { it.selected }?.let { a -> listOfNotNull(a.codec.uppercase(), a.channelsLabel).joinToString(" ") },
        ).forEach { binding.badges.addBadge(it) }
    }

    /** 重建按钮时，焦点原本在按钮上就留在同一位置；在下方列表里就不打扰 */
    private fun renderActions(item: MediaItem, d: MediaDetail?) {
        val focused = binding.actions.indexOfChild(currentFocus)
        binding.actions.removeAllViews()
        if (item.type == MediaType.SHOW) {
            seriesPlayTarget?.let { next ->
                val label = if (next.seasonNumber != null && next.episodeNumber != null) {
                    getString(R.string.action_play_episode, next.seasonNumber!!, next.episodeNumber!!)
                } else {
                    getString(R.string.action_play)
                }
                binding.actions.addActionButton(R.drawable.ic_play, label, primary = true) { play(next, next.viewOffsetMs ?: 0) }
            }
        } else {
            val resume = item.viewOffsetMs?.takeIf { it > 30_000 }
            if (resume != null) {
                binding.actions.addActionButton(R.drawable.ic_play, getString(R.string.action_resume, formatClock(resume)), primary = true) { play(item, resume) }
                binding.actions.addActionButton(R.drawable.ic_replay, getString(R.string.action_restart)) { play(item, 0) }
            } else {
                binding.actions.addActionButton(R.drawable.ic_play, getString(R.string.action_play), primary = true) { play(item, 0) }
            }
            if ((d?.versions?.size ?: 0) > 1) {
                binding.actions.addActionButton(R.drawable.ic_layers, getString(R.string.action_version)) { pickVersion(d!!) }
            }
        }
        val (icon, label) = if (item.watched) R.drawable.ic_circle to R.string.mark_unwatched else R.drawable.ic_check to R.string.mark_watched
        binding.actions.addActionButton(icon, getString(label)) {
            ItemMenu.toggleWatched(this, server, item) { afterWatchedChange() }
        }
        addFavoriteAction(item)
        val buttons = (0 until binding.actions.childCount).map { binding.actions.getChildAt(it) }
        buttons.forEach { it.id = View.generateViewId() }
        buttons.forEachIndexed { index, button ->
            button.nextFocusLeftId = buttons[(index - 1).coerceAtLeast(0)].id
            button.nextFocusRightId = buttons[(index + 1).coerceAtMost(buttons.lastIndex)].id
        }
        if (focused >= 0) binding.actions.getChildAt(focused.coerceAtMost(binding.actions.childCount - 1))?.requestFocus()
    }

    private fun addFavoriteAction(item: MediaItem) {
        if (!server.supportsFavorites || !item.canFavorite) return
        val favoriteIcon = if (item.favorite) R.drawable.ic_favorite_filled else R.drawable.ic_favorite
        val favoriteLabel = if (item.favorite) R.string.remove_favorite else R.string.add_favorite
        val button = binding.actions.addActionButton(favoriteIcon, getString(favoriteLabel)) {}
        button.setOnClickListener {
            if (favoriteJob?.isActive == true) return@setOnClickListener
            favoriteJob = lifecycleScope.launch {
                attempt { server.setFavorite(item.id, !item.favorite) }
                    .onSuccess { afterFavoriteChange(item.copy(favorite = !item.favorite)) }
                    .onFailure {
                        android.widget.Toast.makeText(this@DetailActivity,
                            getString(R.string.load_failed, it.readableMessage()), android.widget.Toast.LENGTH_SHORT).show()
                    }
            }
        }
    }

    private var favoriteJob: Job? = null

    private fun afterFavoriteChange(item: MediaItem) {
        favoriteChanges[item.id] = item.favorite
        if (main?.item?.id == item.id) main = main?.copy(item = item)
        if (selectedEpisode?.id == item.id) selectedEpisode = item
        episodeDetails[item.id]?.let { episodeDetails[item.id] = it.copy(item = item) }
        seasonEpisodes = seasonEpisodes.map { if (it.id == item.id) item else it }
        episodesAdapter?.update(item)
        renderHeader()
    }

    private fun afterWatchedChange() {
        episodeDetails.clear()
        refresh()
        if (isSeries) lifecycleScope.launch {
            val fresh = attempt { server.children(main!!.item.id) }.getOrNull() ?: return@launch
            seasons = fresh
            updateTabStates()
        }
    }

    private fun pickVersion(d: MediaDetail) {
        val options = d.versions.mapIndexed { i, v ->
            Option(v.summary, v.bitrateKbps?.let { "%.1f Mbps · %s".format(it / 1000f, v.container.orEmpty().uppercase()) }, i == versionIndex)
        }
        OptionsPanel(this, getString(R.string.version_title), options) { i ->
            versionIndex = i
            renderBadges(d.versions[i])
            fileInfo.render(d.versions[i])
        }.show()
    }

    /** 从播放器回来时把焦点放到播放按钮上（不论是从按钮还是从剧集卡片开始播放的） */
    private var focusPlayOnReturn = false

    private fun play(item: MediaItem, startMs: Long) {
        val version = if (item.id == headerItem?.id) versionIndex else 0
        startPlayer(item.id, version, startMs)
    }

    private fun startPlayer(id: String, version: Int, startMs: Long) {
        focusPlayOnReturn = true
        playerLauncher.launch(source.attach(PlayerActivity.intent(this, id, version, startMs)))
    }

    // ---- 分季标签 ----

    private fun loadSeasons() {
        val show = main ?: return
        lifecycleScope.launch {
            seasons = attempt { server.children(show.item.id) }.getOrDefault(emptyList())
            if (seasons.isEmpty()) {
                finishPlayTargetLoading()
                return@launch
            }
            val initial = seasons.firstOrNull { it.id == currentSeasonId }
                ?: seasons.firstOrNull { it.id == show.onDeck?.parentId }
                ?: seasons.first()
            currentSeasonId = initial.id
            showEpisodePlaceholders()
            binding.seasons.visibility = View.VISIBLE
            binding.seasons.adapter = SeasonTabAdapter()
            binding.seasons.scrollToPosition(seasons.indexOf(initial))
            loadEpisodes(initial.id, scrollTo = selectedEpisode?.id ?: show.onDeck?.id)
        }
    }

    /**
     * 焦点在标签上停留 250 毫秒才切换：快速划过不会每个都请求，
     * 焦点被转到当前季之前短暂经过的标签也不会误触发。
     */
    private fun onSeasonFocused(season: MediaItem, tab: View) {
        seasonJob?.cancel()
        if (season.id == currentSeasonId) return
        seasonJob = lifecycleScope.launch {
            delay(SEASON_SWITCH_DELAY_MS)
            if (tab.hasFocus() || tab.isFocused) switchSeason(season)
        }
    }

    private fun switchSeason(season: MediaItem) {
        if (season.id == currentSeasonId) return
        currentSeasonId = season.id
        seasonEpisodes = emptyList()
        selectedEpisode = null
        renderHeader()
        updateTabStates()
        showEpisodePlaceholders()
        loadEpisodes(season.id, scrollTo = null)
    }

    /** 只改高亮状态，不刷新整行：刷新会重建有焦点的标签，焦点会丢到页面顶部 */
    private fun updateTabStates() {
        for (i in 0 until binding.seasons.childCount) {
            val child = binding.seasons.getChildAt(i)
            val position = binding.seasons.getChildAdapterPosition(child)
            child.isActivated = seasons.getOrNull(position)?.id == currentSeasonId
        }
    }

    /** 只显示季标题；多于一季时末尾有“查看全部”，用大卡片挑季 */
    private inner class SeasonTabAdapter : RecyclerView.Adapter<SeasonTabAdapter.Holder>() {
        private val hasViewAll get() = seasons.size > 1

        override fun getItemCount() = seasons.size + if (hasViewAll) 1 else 0

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
            Holder(LayoutInflater.from(parent.context).inflate(R.layout.item_season_tab, parent, false) as TextView)

        override fun onBindViewHolder(holder: Holder, position: Int) {
            if (position == seasons.size) {
                holder.view.text = getString(R.string.seasons_all)
                holder.view.isActivated = false
                holder.view.onFocusChangeListener = null
                holder.view.setOnLongClickListener(null)
                holder.view.isLongClickable = false
                holder.view.setOnKeyListener(null)
                holder.view.setOnClickListener {
                    val show = main?.item ?: return@setOnClickListener
                    seasonPicker.launch(source.attach(ItemListActivity.pickSeason(this@DetailActivity, show.id, show.title, currentSeasonId)))
                }
                return
            }
            val season = seasons[position]
            holder.view.text = season.title.ifBlank { season.seasonNumber?.let { getString(R.string.season_n, it) }.orEmpty() }
            holder.view.isActivated = season.id == currentSeasonId
            holder.view.setOnFocusChangeListener { v, hasFocus -> if (hasFocus) onSeasonFocused(season, v) }
            holder.view.setOnClickListener { seasonJob?.cancel(); switchSeason(season) }
            holder.view.setOnLongClickListener(null)
            holder.view.isLongClickable = false
            holder.view.setOnKeyListener(null)
        }

        inner class Holder(val view: TextView) : RecyclerView.ViewHolder(view)
    }

    // ---- 剧集列表 ----

    private fun episodesAdapter(): CardAdapter = episodesAdapter ?: CardAdapter(
        server, HubStyle.LANDSCAPE,
        onFocused = ::selectEpisode,
        onClick = ::onEpisodeClicked,
        onLongClick = ::showEpisodeMenu,
    ).also {
        episodesAdapter = it
        binding.episodes.adapter = it
    }

    /** 剧集还没加载出来时先放几张灰色占位卡片，行高不变，焦点也不会直接跳到演员行 */
    private fun showEpisodePlaceholders() {
        binding.episodes.visibility = View.VISIBLE
        val adapter = episodesAdapter()
        val hadFocus = binding.episodes.hasFocus()
        adapter.resize(PLACEHOLDER_COUNT)
        if (hadFocus) binding.episodes.post { binding.episodes.getChildAt(0)?.requestFocus() }
    }

    private fun loadEpisodes(seasonId: String, scrollTo: String?) {
        lifecycleScope.launch {
            val episodes = attempt { server.children(seasonId) }.getOrDefault(emptyList())
            if (seasonId != currentSeasonId) return@launch
            seasonEpisodes = episodes
            renderHeader()
            finishPlayTargetLoading()
            binding.episodes.visibility = View.VISIBLE
            val adapter = episodesAdapter()
            adapter.selectedId = selectedEpisode?.id
            adapter.submit(episodes)
            // 定位到选中的那集，其次是第一集没看完的
            val target = scrollTo?.let { id -> episodes.indexOfFirst { it.id == id } }?.takeIf { it >= 0 }
                ?: episodes.indexOfFirst { !it.watched }.coerceAtLeast(0)
            (binding.episodes.layoutManager as StartAlignedLayoutManager).scrollToPositionWithOffset(target, 0)
        }
    }

    private fun refreshEpisodes(seasonId: String, scrollTo: String? = null) {
        lifecycleScope.launch {
            val episodes = attempt { server.children(seasonId) }.getOrNull() ?: return@launch
            if (seasonId != currentSeasonId) return@launch
            seasonEpisodes = episodes
            episodesAdapter?.submit(episodes)
            val target = episodes.indexOfFirst { it.id == scrollTo }
            if (target >= 0) {
                (binding.episodes.layoutManager as StartAlignedLayoutManager).scrollToPositionWithOffset(target, 0)
            }
            renderHeader()
        }
    }

    /**
     * 遥控器：焦点移到哪集就选中哪集，上方立即换成这集（文字来自列表，格式等稍后补全）。
     * 鼠标点击不会移动焦点，所以点击未选中的集也是选中，点击已选中的才播放。
     */
    private fun selectEpisode(episode: MediaItem) {
        if (episode.id == selectedEpisode?.id) return
        selectedEpisode = episode
        versionIndex = 0
        episodesAdapter?.selectedId = episode.id
        // 上方详情的重新布局要几十毫秒，和卡片放大动画挤在同一帧会掉帧（看起来闪一下）。
        // 等放大动画结束再更新；快速连续切换时只更新最后停下的那一集
        headerJob?.cancel()
        headerJob = lifecycleScope.launch {
            delay(HEADER_UPDATE_DELAY_MS)
            renderHeader()
        }
        if (episodeDetails.containsKey(episode.id)) return
        episodeDetailJob?.cancel()
        episodeDetailJob = lifecycleScope.launch {
            delay(EPISODE_DETAIL_DELAY_MS)
            val loaded = attempt { server.detail(episode.id) }.getOrNull()
            if (loaded == null) {
                if (selectedEpisode?.id == episode.id) main?.let(::renderCredits)
                return@launch
            }
            // A favorite write can finish while this detail request is in flight.
            val d = favoriteChanges[episode.id]?.let { loaded.copy(item = loaded.item.copy(favorite = it)) } ?: loaded
            episodeDetails[episode.id] = d
            if (selectedEpisode?.id == episode.id) {
                selectedEpisode = d.item
                renderHeader()
            }
        }
    }

    private fun onEpisodeClicked(episode: MediaItem) {
        if (episode.id != selectedEpisode?.id) {
            selectEpisode(episode)
        } else {
            play(episode, episode.viewOffsetMs?.takeIf { it > 30_000 } ?: 0)
        }
    }

    // ---- 演员、更多类似 ----

    private val castAdapter by lazy {
        CardAdapter(server, HubStyle.PERSON, onFocused = {}, onClick = {
            Navigator.openWithSource(this, it, server, main?.libraryId ?: headerDetail?.libraryId)
        })
    }

    private fun renderCredits(detail: MediaDetail) {
        val directors = detail.directors.ifEmpty { main?.directors.orEmpty() }
        val cast = detail.cast.ifEmpty { main?.cast.orEmpty() }
        renderCast(detail.people.ifEmpty { main?.people.orEmpty() })
        binding.credits.text = listOfNotNull(
            directors.take(2).joinToString("、").ifEmpty { null }?.let { getString(R.string.director, it) },
            cast.take(4).joinToString("、").ifEmpty { null }?.let { getString(R.string.cast, it) },
        ).joinToString("    ")
    }

    private fun renderCast(people: List<MediaItem>) {
        val visible = LumyApp.instance.settings.detailShowCast && people.isNotEmpty()
        if (!visible && binding.cast.hasFocus()) binding.episodes.requestFocus()
        binding.castTitle.visibility = if (visible) View.VISIBLE else View.GONE
        binding.cast.visibility = binding.castTitle.visibility
        if (!visible) return
        if (binding.cast.adapter == null) binding.cast.adapter = castAdapter
        val row = binding.cast
        val focused = row.focusedChild?.let { row.getChildAdapterPosition(it) }
        castAdapter.submit(people.take(MAX_PEOPLE))
        // The user may enter the row before the episode request finishes.
        if (focused != null && row.hasPendingAdapterUpdates()) {
            row.doOnNextLayout {
                if (!row.hasFocus()) {
                    val index = focused.coerceIn(0, castAdapter.itemCount - 1)
                    row.findViewHolderForAdapterPosition(index)?.itemView?.requestFocus() ?: row.requestFocus()
                }
            }
        }
    }

    private fun renderSimilar(d: MediaDetail) {
        val settings = LumyApp.instance.settings
        // 关闭时连请求都不发
        if (!settings.detailShowSimilar || (d.item.type != MediaType.MOVIE && d.item.type != MediaType.SHOW)) return
        lifecycleScope.launch {
            val similar = attempt { server.similar(d.item.id) }.getOrDefault(emptyList())
            if (similar.isEmpty()) return@launch
            binding.similarTitle.visibility = View.VISIBLE
            binding.similar.visibility = View.VISIBLE
            val adapter = CardAdapter(
                server, HubStyle.POSTER,
                onFocused = {},
                onClick = {
                    openedSimilarId = it.id
                    Navigator.openWithSource(this@DetailActivity, it, server)
                },
                onLongClick = ::showSimilarMenu,
            ).also { it.submit(similar) }
            similarAdapter = adapter
            binding.similar.adapter = adapter
        }
    }

    private fun showEpisodeMenu(episode: MediaItem) {
        ItemMenu.show(this, server, episode, inDetail = true) { changed ->
            val favoriteOnly = changed.favorite != episode.favorite && changed.watched == episode.watched
            if (changed.favorite != episode.favorite) favoriteChanges[changed.id] = changed.favorite
            if (main?.item?.id == changed.id) main = main?.copy(item = changed)
            if (selectedEpisode?.id == changed.id) selectedEpisode = changed
            episodeDetails[changed.id]?.let { episodeDetails[changed.id] = it.copy(item = changed) }
            seasonEpisodes = seasonEpisodes.map { if (it.id == changed.id) changed else it }
            episodesAdapter?.update(changed)
            renderHeader()
            if (!favoriteOnly) afterWatchedChange()
        }
    }

    private fun showSimilarMenu(card: MediaItem) {
        ItemMenu.show(this, server, card) { changed ->
            similarAdapter?.update(changed)
        }
    }

    companion object {
        private const val EXTRA_ID = "id"
        private const val EXTRA_PLAY_ID = "play_id"
        private const val EXTRA_PLAY_START = "play_start"
        private const val MAX_PEOPLE = 20
        private const val SEASON_SWITCH_DELAY_MS = 250L
        private const val EPISODE_DETAIL_DELAY_MS = 300L
        private const val PLACEHOLDER_COUNT = 6
        private const val HEADER_UPDATE_DELAY_MS = 160L

        fun intent(context: Context, id: String, seasonId: String? = null): Intent =
            Intent(context, DetailActivity::class.java)
                .putExtra(EXTRA_ID, seasonId ?: id)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)

        fun intent(context: Context, item: MediaItem): Intent = intent(context, item.id).apply {
            if (item.type == MediaType.MOVIE || item.type == MediaType.EPISODE) {
                putExtra(EXTRA_PLAY_ID, item.id)
                putExtra(EXTRA_PLAY_START, item.viewOffsetMs?.takeIf { it > 30_000 } ?: 0)
            }
        }
    }
}
