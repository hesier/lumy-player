package com.hesier.lumy.ui

import android.content.Context
import com.hesier.lumy.core.MediaItem
import com.hesier.lumy.core.MediaServer
import com.hesier.lumy.withSource
import com.hesier.lumy.core.MediaType
import com.hesier.lumy.ui.detail.DetailActivity
import com.hesier.lumy.ui.list.ItemListActivity

/** 点击卡片后去哪：影片/剧集进详情，合集/播放列表进列表页 */
object Navigator {
    fun open(context: Context, item: MediaItem, libraryId: String? = null) =
        navigate(context, item, libraryId, null)

    internal fun openWithSource(context: Context, item: MediaItem, server: MediaServer, libraryId: String? = null) =
        navigate(context, item, libraryId, server)

    private fun navigate(context: Context, item: MediaItem, libraryId: String?, server: MediaServer?) {
        val intent = when (item.type) {
            MediaType.COLLECTION, MediaType.PLAYLIST -> ItemListActivity.container(context, item)
            MediaType.PERSON -> libraryId?.let { ItemListActivity.person(context, item, it) } ?: return
            else -> DetailActivity.intent(context, item)
        }
        if (server != null) intent.withSource(server)
        if (context is ThemedActivity && intent.component?.className == DetailActivity::class.java.name) {
            context.openDetail(intent)
        } else {
            context.startActivity(intent)
        }
    }
}
