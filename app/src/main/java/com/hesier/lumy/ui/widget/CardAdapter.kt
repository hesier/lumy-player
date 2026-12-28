package com.hesier.lumy.ui.widget

import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.RecyclerView
import androidx.recyclerview.widget.SimpleItemAnimator
import com.hesier.lumy.core.HubStyle
import com.hesier.lumy.core.MediaItem
import com.hesier.lumy.core.MediaServer
import com.hesier.lumy.core.MediaType
import com.hesier.lumy.R
import com.hesier.lumy.ui.cardSubtitle
import com.hesier.lumy.ui.cardTitle
import com.hesier.lumy.ui.landscapeSubtitle
import com.hesier.lumy.ui.formatClock
import coil.dispose
import coil.load

/**
 * 海报卡片 / 横版卡片，首页各行、媒体库网格、搜索结果共用。
 * 支持稀疏数据：先用 [resize] 占好总数，未加载的位置显示占位卡片，
 * 绑定到占位时通过 [onMissing] 通知外部去加载那一页，便于快速跳转到任意位置。
 */
class CardAdapter(
    private var server: MediaServer,
    private val style: HubStyle,
    private val onFocused: (MediaItem) -> Unit,
    private val onClick: (MediaItem) -> Unit = {},
    private val onLongClick: ((MediaItem) -> Unit)? = null,
    private val onMissing: ((position: Int) -> Unit)? = null,
    private val onPositionClick: ((MediaItem, Int) -> Unit)? = null,
    private val showFavoriteBadge: Boolean = true,
) : RecyclerView.Adapter<CardAdapter.Holder>() {

    private val items = ArrayList<MediaItem?>()

    /** 选中（不一定有焦点）的条目，显示金色描边；剧集列表里表示“当前详情对应的那一集” */
    var selectedId: String? = null
        set(value) {
            if (field == value) return
            field = value
            refreshSelection()
        }

    // Playlist entries can share a media ID.
    var selectedPosition: Int = RecyclerView.NO_POSITION
        set(value) {
            field = value
            refreshSelection()
        }

    private fun isSelected(position: Int): Boolean {
        val item = items.getOrNull(position) ?: return false
        return if (selectedPosition >= 0) position == selectedPosition else item.id == selectedId
    }

    private fun refreshSelection() {
        // Rebinding would interrupt the focus scale animation.
        val rv = recyclerView ?: return
        for (i in 0 until rv.childCount) {
            val child = rv.getChildAt(i)
            child.isSelected = isSelected(rv.getChildAdapterPosition(child))
        }
    }

    internal fun updateServer(next: MediaServer) {
        if (server === next) return
        server = next
        if (items.isNotEmpty()) notifyItemRangeChanged(0, items.size)
    }

    fun indexOf(id: String): Int = items.indexOfFirst { it?.id == id }

    fun submit(list: List<MediaItem>) {
        if (items == list) return
        val oldItems = items.toList()
        val diff = DiffUtil.calculateDiff(object : DiffUtil.Callback() {
            override fun getOldListSize() = oldItems.size
            override fun getNewListSize() = list.size
            override fun areItemsTheSame(oldPosition: Int, newPosition: Int) =
                // Keep cast slots fixed when the same actor has a different billing order in another episode.
                if (style == HubStyle.PERSON) oldPosition == newPosition
                else oldItems[oldPosition]?.id == list[newPosition].id
            override fun areContentsTheSame(oldPosition: Int, newPosition: Int) =
                oldItems[oldPosition] == list[newPosition]
        })
        items.clear()
        items.addAll(list)
        // Keep unchanged card views and their focus/scale when a hub refreshes.
        diff.dispatchUpdatesTo(this)
    }

    fun resize(total: Int) {
        items.clear()
        repeat(total) { items.add(null) }
        notifyDataSetChanged()
    }

    fun fill(offset: Int, list: List<MediaItem>) {
        list.forEachIndexed { i, item -> if (offset + i < items.size) items[offset + i] = item }
        notifyItemRangeChanged(offset, list.size.coerceAtMost(items.size - offset))
    }

    fun isLoaded(position: Int) = items.getOrNull(position) != null

    /** 标记已看等操作后，按 id 原地替换 */
    fun update(item: MediaItem) {
        items.forEachIndexed { i, old -> if (old?.id == item.id) { items[i] = item; notifyItemChanged(i) } }
    }

    override fun getItemCount() = items.size

    override fun getItemViewType(position: Int) = style.ordinal

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val layout = when (style) {
            HubStyle.POSTER -> R.layout.item_card_poster
            HubStyle.LANDSCAPE -> R.layout.item_card_landscape
            HubStyle.PERSON -> R.layout.item_card_person
        }
        return Holder(LayoutInflater.from(parent.context).inflate(layout, parent, false))
    }

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val item = items[position]
        holder.bind(item, position)
        if (item == null) onMissing?.invoke(position)
    }

    private var recyclerView: RecyclerView? = null

    override fun onAttachedToRecyclerView(recyclerView: RecyclerView) {
        this.recyclerView = recyclerView
        // 数据刷新（进度、已看）时不做替换动画，焦点卡片保持同一个 View
        (recyclerView.itemAnimator as? SimpleItemAnimator)?.supportsChangeAnimations = false
    }

    override fun onDetachedFromRecyclerView(recyclerView: RecyclerView) {
        if (this.recyclerView === recyclerView) this.recyclerView = null
    }

    override fun onViewAttachedToWindow(holder: Holder) {
        // Cached cards may return without a bind after the active entry changes.
        holder.itemView.isSelected = isSelected(holder.bindingAdapterPosition)
    }

    override fun onViewRecycled(holder: Holder) {
        holder.image.dispose()
        holder.image.setImageDrawable(null)
    }

    inner class Holder(view: View) : RecyclerView.ViewHolder(view) {
        val image: ImageView = view.findViewById(R.id.image)
        private val frame: View = view.findViewById(R.id.frame)
        private val title: TextView = view.findViewById(R.id.title)
        private val subtitle: TextView = view.findViewById(R.id.subtitle)
        private val topBadges: View = view.findViewById(R.id.top_badges)
        private val favorite: View = view.findViewById(R.id.favorite_badge)
        private val corner: View = view.findViewById(R.id.unwatched_corner)
        private val watched: View = view.findViewById(R.id.watched_badge)
        private val badge: TextView = view.findViewById(R.id.badge)
        private val progress: ProgressLine = view.findViewById(R.id.progress)
        private val playbackPosition: TextView? = view.findViewById(R.id.playback_position)
        private var item: MediaItem? = null

        /**
         * 首页各行共用卡片池，卡片可能是别的行（别的 adapter）创建的：
         * 回调和选中状态要取当前绑定的 adapter，不能用创建它的那个
         */
        private val owner: CardAdapter get() = bindingAdapter as? CardAdapter ?: this@CardAdapter

        init {
            frame.clipToRoundedBackground()
            // 头像用圆形：背景是椭圆，按背景裁剪就是圆
            view.scaleOnFocus(frame)
            val baseFocus = view.onFocusChangeListener
            view.setOnFocusChangeListener { v, hasFocus ->
                baseFocus?.onFocusChange(v, hasFocus)
                if (hasFocus) item?.let(owner.onFocused)
            }
            view.setOnClickListener {
                val current = item ?: return@setOnClickListener
                val click = owner.onPositionClick
                if (click == null) owner.onClick(current)
                else bindingAdapterPosition.takeIf { it != RecyclerView.NO_POSITION }?.let { click(current, it) }
            }
            view.setOnLongClickListener {
                val longClick = owner.onLongClick ?: return@setOnLongClickListener false
                item?.let(longClick)
                item != null
            }
            // 很多遥控器长按确认键不可靠，菜单键同样打开操作菜单
            view.setOnKeyListener { _, keyCode, event ->
                val longClick = owner.onLongClick ?: return@setOnKeyListener false
                if (keyCode == KeyEvent.KEYCODE_MENU && event.action == KeyEvent.ACTION_UP) {
                    item?.let(longClick)
                }
                keyCode == KeyEvent.KEYCODE_MENU && item != null
            }
        }

        fun bind(item: MediaItem?, adapterIndex: Int) {
            this.item = item
            // Only cards backed by a context menu should participate in long-press tracking.
            itemView.isLongClickable = item != null && owner.onLongClick != null
            itemView.syncFocusScale(frame)
            itemView.isSelected = owner.isSelected(adapterIndex)
            if (item == null) {
                title.text = null
                subtitle.text = null
                image.dispose()
                image.setImageDrawable(null)
                favorite.visibility = View.GONE
                corner.visibility = View.GONE
                watched.visibility = View.GONE
                badge.visibility = View.GONE
                progress.visibility = View.GONE
                playbackPosition?.text = null
                playbackPosition?.visibility = View.GONE
                return
            }
            val ctx = itemView.context
            title.text = item.cardTitle()
            val sub = if (style == HubStyle.LANDSCAPE) item.landscapeSubtitle(ctx) else item.cardSubtitle(ctx)
            subtitle.text = sub
            subtitle.visibility = if (sub.isNullOrEmpty()) View.GONE else View.VISIBLE

            val ref = if (style == HubStyle.LANDSCAPE) item.thumb ?: item.backdrop ?: item.poster else item.poster
            val lp = frame.layoutParams
            if (ref != null) {
                val server = owner.server
                image.load(server.imageUrl(ref, lp.width, lp.height)) {
                    serverArtwork(server)
                    size(lp.width, lp.height)
                    // Avoid blending every newly visible poster while the list scrolls.
                    crossfade(false)
                }
            } else {
                image.dispose()
                image.setImageDrawable(null)
            }

            val showFavorite = owner.showFavoriteBadge && owner.server.supportsFavorites &&
                style != HubStyle.PERSON && item.canFavorite && item.favorite
            favorite.visibility = if (showFavorite) View.VISIBLE else View.GONE
            val unwatchedEpisodes = item.unwatchedCount?.takeIf { it > 0 && item.type != MediaType.EPISODE }
            badge.visibility = if (unwatchedEpisodes != null) View.VISIBLE else View.GONE
            badge.text = unwatchedEpisodes?.toString()
            watched.visibility = if (item.watched && unwatchedEpisodes == null && style != HubStyle.PERSON) View.VISIBLE else View.GONE
            val inProgress = item.progress?.takeIf { it > 0f && !item.watched }
            val showUnwatchedCorner =
                unwatchedEpisodes == null && !item.watched && inProgress == null && item.type == MediaType.MOVIE
            corner.visibility = if (showUnwatchedCorner) View.VISIBLE else View.GONE
            val badgeMarginEnd = ((if (showUnwatchedCorner) 22 else 6) * ctx.resources.displayMetrics.density).toInt()
            (topBadges.layoutParams as? ViewGroup.MarginLayoutParams)?.let { params ->
                if (params.marginEnd != badgeMarginEnd) {
                    params.marginEnd = badgeMarginEnd
                    topBadges.layoutParams = params
                }
            }
            progress.visibility = if (inProgress != null) View.VISIBLE else View.GONE
            progress.progress = inProgress ?: 0f
            val position = item.viewOffsetMs?.takeIf {
                it > 0 && (item.type == MediaType.MOVIE || item.type == MediaType.EPISODE)
            }
            val duration = item.durationMs?.takeIf { it > 0 }
            val time = when {
                item.type == MediaType.EPISODE && duration != null -> {
                    if (!item.watched && position != null && position < duration)
                        ctx.getString(R.string.card_playback_time, formatClock(position), formatClock(duration))
                    else formatClock(duration)
                }
                !item.watched -> position?.let(::formatClock)
                else -> null
            }
            playbackPosition?.text = time
            playbackPosition?.visibility = if (time != null) View.VISIBLE else View.GONE
        }
    }
}
