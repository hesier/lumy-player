package com.hesier.lumy.data

import android.content.Context
import com.hesier.lumy.core.SubtitleRule
import com.hesier.lumy.core.TrackLanguage
import com.hesier.lumy.net.HttpProxyAddress
import com.hesier.lumy.net.ProxyType
import org.json.JSONArray
import java.util.Locale

enum class SkipMode { OFF, BUTTON, AUTO }

/** 画面比例：适应屏幕（留黑边）、裁剪填满、拉伸全屏 */
enum class VideoScale { FIT, ZOOM, FILL }

/** 默认字幕：跟随服务器、按首选语言、仅强制字幕、关闭 */
enum class SubtitleMode { SERVER, LANGUAGE, FORCED_ONLY, OFF }

/** 界面主题；播放器始终是深色 */
enum class ThemeMode { DARK, LIGHT, SYSTEM }

/** 界面语言；[locale] 为 null 表示跟随系统。zh-TW 在各版本上都能匹配到 values-zh-rTW */
enum class AppLanguage(val locale: Locale?) {
    SYSTEM(null),
    ENGLISH(Locale.ENGLISH),
    SIMPLIFIED_CHINESE(Locale.SIMPLIFIED_CHINESE),
    TRADITIONAL_CHINESE(Locale.TRADITIONAL_CHINESE),
}

/** 用户偏好设置，播放器每次起播时读取 */
class Settings(context: Context) {
    private val prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
    internal val recentServerProxy: RecentServerProxy?
        get() {
            val address = prefs.getString("recent_server_proxy_address", null)
                ?.let(HttpProxyAddress::parse) ?: return null
            val storedType = prefs.getString("recent_server_proxy_type", null)
            val type = ProxyType.entries.firstOrNull { it.name == storedType } ?: ProxyType.HTTP
            return RecentServerProxy(type, address)
        }

    internal fun serverProxy(id: String): ServerProxy {
        val stored = prefs.getString("network_proxy:$id", null) ?: return ServerProxy()
        val config = decodeNetworkProxy(stored)
        val enabled = config != null && org.json.JSONObject(stored).optBoolean("enabled", true)
        return ServerProxy(enabled, config)
    }

    internal fun setServerProxy(id: String, policy: ServerProxy) {
        val editor = prefs.edit().putString("network_proxy:$id", policy.config?.let { policy.encode() })
        policy.activeConfig?.let {
            editor.putString("recent_server_proxy_address", it.address.authority)
                .putString("recent_server_proxy_type", it.type.name)
        }
        editor.apply()
    }

    var plexHomeAutoSignIn: Boolean
        get() = prefs.getBoolean("plex_home_auto_sign_in", true)
        set(value) = prefs.edit().putBoolean("plex_home_auto_sign_in", value).apply()

    val danmaku = DanmakuSettings(prefs)
    val danmakuSource = DanmakuSourceSettings(prefs)

    /** 把 AC3/DTS 等原始码流交给功放；正在直通的音轨无法倍速 */
    var passthrough: Boolean
        get() = prefs.getBoolean("passthrough", false)
        set(v) = prefs.edit().putBoolean("passthrough", v).apply()

    /** 对应播放器画质菜单的下标，0 为原画 */
    var defaultQuality: Int
        get() = prefs.getInt("default_quality", 0)
        set(v) = prefs.edit().putInt("default_quality", v).apply()

    var videoScale: VideoScale
        get() = prefs.getString("video_scale", null)
            ?.let { runCatching { VideoScale.valueOf(it) }.getOrNull() } ?: VideoScale.FIT
        set(v) = prefs.edit().putString("video_scale", v.name).apply()

    var seekForwardSeconds: Int
        get() = prefs.getInt("seek_forward_seconds", 30).takeIf { it in SEEK_INTERVALS } ?: 30
        set(v) = prefs.edit().putInt("seek_forward_seconds", v).apply()

    var seekBackSeconds: Int
        get() = prefs.getInt("seek_back_seconds", 10).takeIf { it in SEEK_INTERVALS } ?: 10
        set(v) = prefs.edit().putInt("seek_back_seconds", v).apply()

    var holdSpeed: Float
        get() = prefs.getFloat("hold_speed", 2f).takeIf { it in HOLD_SPEEDS } ?: 2f
        set(v) = prefs.edit().putFloat("hold_speed", v).apply()

    var showRemainingTime: Boolean
        get() = prefs.getBoolean("show_remaining_time", true)
        set(v) = prefs.edit().putBoolean("show_remaining_time", v).apply()

    val seekForwardMs: Long get() = seekForwardSeconds * 1_000L
    val seekBackMs: Long get() = seekBackSeconds * 1_000L

    /** [SUBTITLE_POSITIONS] 的下标 */
    var subtitlePosition: Int
        get() = prefs.getInt("subtitle_position", 1).coerceIn(0, SUBTITLE_POSITIONS.lastIndex)
        set(v) = prefs.edit().putInt("subtitle_position", v).apply()

    /** 字幕下面加半透明黑底 */
    var subtitleBackground: Boolean
        get() = prefs.getBoolean("subtitle_background", false)
        set(v) = prefs.edit().putBoolean("subtitle_background", v).apply()

    var subtitleScale: Float
        get() = prefs.getFloat("subtitle_scale", 1f)
        set(v) = prefs.edit().putFloat("subtitle_scale", v).apply()

    var secondarySubtitleScale: Float
        get() = prefs.getFloat("secondary_subtitle_scale", 0.85f)
        set(v) = prefs.edit().putFloat("secondary_subtitle_scale", v).apply()

    var secondarySubtitleColor: Int
        get() = prefs.getInt("secondary_subtitle_color", -1)
        set(v) = prefs.edit().putInt("secondary_subtitle_color", v).apply()

    var secondarySubtitleBackground: Boolean
        get() = prefs.getBoolean("secondary_subtitle_background", subtitleBackground)
        set(v) = prefs.edit().putBoolean("secondary_subtitle_background", v).apply()

    // Preserve the legacy value until each server has its own explicit preference.
    fun allowTranscode(serverId: String): Boolean =
        prefs.getBoolean("allow_transcode:$serverId", prefs.getBoolean("allow_transcode", true))

    fun setAllowTranscode(serverId: String, enabled: Boolean) =
        prefs.edit().putBoolean("allow_transcode:$serverId", enabled).apply()

    fun serverQualityOverride(serverId: String): Int? =
        prefs.getInt("default_quality:$serverId", -1).takeIf { it >= 0 }

    fun setServerQualityOverride(serverId: String, quality: Int?) {
        val key = "default_quality:$serverId"
        if (quality == null) prefs.edit().remove(key).apply()
        else prefs.edit().putInt(key, quality).apply()
    }

    fun bandwidthMbps(serverId: String): Int =
        prefs.getInt("bandwidth_mbps:$serverId", 0).takeIf { it in BANDWIDTH_OPTIONS } ?: 0

    fun setBandwidthMbps(serverId: String, mbps: Int) =
        prefs.edit().putInt("bandwidth_mbps:$serverId", mbps).apply()

    var allowSoftwareVideoDecoding: Boolean
        get() = prefs.getBoolean("allow_software_video_decoding", false)
        set(v) = prefs.edit().putBoolean("allow_software_video_decoding", v).apply()

    /**
     * 电视是否支持 HDR。系统检测到的结果不可靠（不少盒子总是报支持或什么都不报），所以让用户自己选。
     * 关闭后 HDR 片源交给服务器转成 SDR，避免画面发灰
     */
    var displaySupportsHdr: Boolean
        get() = prefs.getBoolean("display_supports_hdr", true)
        set(v) = prefs.edit().putBoolean("display_supports_hdr", v).apply()

    /** 默认不让服务器烧录字幕：烧录要重新编码视频，画质和服务器负担都不好 */
    var allowSubtitleBurn: Boolean
        get() = prefs.getBoolean("allow_subtitle_burn", false)
        set(v) = prefs.edit().putBoolean("allow_subtitle_burn", v).apply()

    /**
     * 不在侧边栏显示的媒体库 id（以及 [PLAYLISTS_ID]、[FAVORITES_ID]）。按服务器分开保存：
     * 不同服务器的媒体库 id 会重复（Plex 都是 1、2、3…）
     */
    fun hiddenSidebarItems(serverId: String): Set<String> =
        prefs.getStringSet("hidden_sidebar:$serverId", emptySet())!!.toSet()

    fun setHiddenSidebarItems(serverId: String, ids: Set<String>) =
        prefs.edit().putStringSet("hidden_sidebar:$serverId", ids).apply()

    /** 侧边栏媒体库的顺序（媒体库 id，以及 [PLAYLISTS_ID]、[FAVORITES_ID]）；不在列表里的新媒体库排在后面 */
    fun sidebarOrder(serverId: String): List<String> =
        prefs.getString("sidebar_order:$serverId", null)?.split(',')?.filter { it.isNotBlank() } ?: emptyList()

    fun setSidebarOrder(serverId: String, ids: List<String>) =
        prefs.edit().putString("sidebar_order:$serverId", ids.joinToString(",")).apply()

    fun hiddenHomeRows(serverId: String): Set<String> =
        prefs.getStringSet("hidden_home_rows:$serverId", emptySet()).orEmpty().toSet()

    fun setHiddenHomeRows(serverId: String, ids: Set<String>) {
        val key = "hidden_home_rows:$serverId"
        if (ids.isEmpty()) prefs.edit().remove(key).apply()
        else prefs.edit().putStringSet(key, ids.toSet()).apply()
    }

    fun homeRowOrder(serverId: String): List<String> {
        val raw = prefs.getString("home_row_order:$serverId", null) ?: return emptyList()
        return runCatching { parseHomeRowOrder(raw) }.getOrDefault(emptyList())
    }

    fun setHomeRowOrder(serverId: String, ids: List<String>) {
        val key = "home_row_order:$serverId"
        // Server-provided row IDs may contain commas.
        if (ids.isEmpty()) prefs.edit().remove(key).apply()
        else prefs.edit().putString(key, JSONArray(ids.distinct()).toString()).apply()
    }

    fun resetHomeRows(serverId: String) =
        prefs.edit().remove("hidden_home_rows:$serverId").remove("home_row_order:$serverId").apply()

    internal fun searchesAllServers(entryId: String, accountSet: String): Boolean =
        prefs.getString("search_all:$entryId", null) == accountSet

    internal fun setSearchScope(entryId: String, accountSet: String?) {
        prefs.edit().putString("search_all:$entryId", accountSet).apply()
    }

    /** 删除服务器时一起清掉 */
    fun forgetServer(serverId: String) =
        prefs.edit().remove("hidden_sidebar:$serverId").remove("sidebar_order:$serverId")
            .remove("allow_transcode:$serverId").remove("bandwidth_mbps:$serverId")
            .remove("hidden_home_rows:$serverId").remove("home_row_order:$serverId")
            .remove("default_quality:$serverId").remove("search_all:$serverId")
            .remove("network_proxy:$serverId").apply()

    /** 旧版本只有一台服务器，侧边栏设置没有按服务器区分，归到升级后的那台 */
    fun migrateSidebar(serverId: String) {
        val hidden = prefs.getStringSet("hidden_sidebar", null)
        val order = prefs.getString("sidebar_order", null)
        prefs.edit().apply {
            hidden?.let { putStringSet("hidden_sidebar:$serverId", it) }
            order?.let { putString("sidebar_order:$serverId", it) }
            remove("hidden_sidebar")
            remove("sidebar_order")
        }.apply()
    }

    var theme: ThemeMode
        get() = prefs.getString("theme", null)
            ?.let { runCatching { ThemeMode.valueOf(it) }.getOrNull() } ?: ThemeMode.DARK
        set(v) = prefs.edit().putString("theme", v.name).apply()

    /** 改语言要走 [com.hesier.lumy.LumyApp.setLanguage]，Plex 请求头也要跟着换 */
    var language: AppLanguage
        get() = prefs.getString("language", null)
            ?.let { runCatching { AppLanguage.valueOf(it) }.getOrNull() } ?: AppLanguage.SYSTEM
        set(v) = prefs.edit().putString("language", v.name).apply()

    /** 界面整体缩放（[UI_SCALES] 里的值），播放器不缩放 */
    var uiScale: Float
        get() = prefs.getFloat("ui_scale", 1f)
        set(v) = prefs.edit().putFloat("ui_scale", v).apply()

    /** 详情页底部各区块是否显示 */
    var detailShowCast: Boolean
        get() = prefs.getBoolean("detail_show_cast", true)
        set(v) = prefs.edit().putBoolean("detail_show_cast", v).apply()

    var detailShowSimilar: Boolean
        get() = prefs.getBoolean("detail_show_similar", true)
        set(v) = prefs.edit().putBoolean("detail_show_similar", v).apply()

    var detailShowFileInfo: Boolean
        get() = prefs.getBoolean("detail_show_file_info", true)
        set(v) = prefs.edit().putBoolean("detail_show_file_info", v).apply()

    var watchNextEnabled: Boolean
        get() = prefs.getBoolean("watch_next_enabled", true)
        set(v) = prefs.edit().putBoolean("watch_next_enabled", v).apply()

    var matchFrameRate: Boolean
        get() = prefs.getBoolean("match_frame_rate", false)
        set(v) = prefs.edit().putBoolean("match_frame_rate", v).apply()

    /**
     * Locally failed Dolby Vision profiles use HEVC compatibility decoding on later attempts.
     * P5 colors may be incorrect; this device capability cache is independent of the server.
     */
    var brokenDolbyVisionProfiles: Set<Int>
        get() = prefs.getStringSet("broken_dovi_profiles", emptySet())!!.mapNotNull { it.toIntOrNull() }.toSet()
        set(v) = prefs.edit().putStringSet("broken_dovi_profiles", v.map { it.toString() }.toSet()).apply()

    var audioDelayMs: Long
        get() = prefs.getLong("audio_delay_ms", 0)
        set(v) = prefs.edit().putLong("audio_delay_ms", v).apply()

    var autoPlayNext: Boolean
        get() = prefs.getBoolean("auto_play_next", true)
        set(v) = prefs.edit().putBoolean("auto_play_next", v).apply()

    var skipIntro: SkipMode
        get() = enumOr(prefs.getString("skip_intro", null), SkipMode.BUTTON)
        set(v) = prefs.edit().putString("skip_intro", v.name).apply()

    var skipCredits: SkipMode
        get() = enumOr(prefs.getString("skip_credits", null), SkipMode.BUTTON)
        set(v) = prefs.edit().putString("skip_credits", v.name).apply()

    /** 首选音轨语言（[TrackLanguage] 的取值），null 表示跟随服务器 */
    var audioLanguage: String?
        get() = prefs.getString("audio_language", null)
        set(v) = prefs.edit().putString("audio_language", v).apply()

    var rememberAudioSelection: Boolean
        get() = prefs.getBoolean("remember_audio_selection", true)
        set(v) = prefs.edit().putBoolean("remember_audio_selection", v).apply()

    var rememberSubtitleSelection: Boolean
        get() = prefs.getBoolean("remember_subtitle_selection", true)
        set(v) = prefs.edit().putBoolean("remember_subtitle_selection", v).apply()

    var subtitleMode: SubtitleMode
        get() = prefs.getString("subtitle_mode", null)
            ?.let { runCatching { SubtitleMode.valueOf(it) }.getOrNull() } ?: SubtitleMode.SERVER
        set(v) = prefs.edit().putString("subtitle_mode", v.name).apply()

    var subtitleLanguage: String
        get() = prefs.getString("subtitle_language", null) ?: TrackLanguage.ZH_HANS
        set(v) = prefs.edit().putString("subtitle_language", v).apply()

    /** 设置里的字幕规则；跟随服务器时为 null */
    val subtitleRule: SubtitleRule?
        get() = when (subtitleMode) {
            SubtitleMode.SERVER -> null
            SubtitleMode.LANGUAGE -> SubtitleRule.Language(subtitleLanguage)
            SubtitleMode.FORCED_ONLY -> SubtitleRule.ForcedOnly(subtitleLanguage)
            SubtitleMode.OFF -> SubtitleRule.Off
        }

    /** 启动时每天最多检查一次新版本 */
    var autoCheckUpdates: Boolean
        get() = prefs.getBoolean("auto_check_updates", true)
        set(v) = prefs.edit().putBoolean("auto_check_updates", v).apply()

    var lastUpdateCheck: Long
        get() = prefs.getLong("last_update_check", 0)
        set(v) = prefs.edit().putLong("last_update_check", v).apply()

    /** 自动检查时不再提示的版本（versionCode）；手动检查仍会显示 */
    var skippedUpdate: Int
        get() = prefs.getInt("skipped_update", 0)
        set(v) = prefs.edit().putInt("skipped_update", v).apply()

    /** Persisted UpdateInfo JSON for the latest detected update so badges survive restarts. */
    var availableUpdate: String?
        get() = prefs.getString("available_update", null)?.takeIf { it.isNotBlank() }
        set(v) = prefs.edit().apply {
            if (v.isNullOrBlank()) remove("available_update") else putString("available_update", v)
        }.apply()

    /** github.com 很慢或打不开时，版本信息和 APK 都通过 [updateMirrorUrl] 下载 */
    var useUpdateMirror: Boolean
        get() = prefs.getBoolean("use_update_mirror", false)
        set(v) = prefs.edit().putBoolean("use_update_mirror", v).apply()

    /** A blank value or the retired default uses the built-in mirror list. */
    var updateMirrorUrl: String
        get() {
            val saved = prefs.getString("update_mirror_url", null)?.trim().orEmpty()
            val address = saved.removePrefix("https://").removePrefix("http://").trimEnd('/')
            val hasAddress = saved.any { !it.isWhitespace() && it != ',' && it != '，' }
            return saved.takeIf { hasAddress && !address.equals("ghfast.top", ignoreCase = true) }
                ?: DEFAULT_UPDATE_MIRRORS
        }
        set(v) = prefs.edit().putString("update_mirror_url", v.trim()).apply()

    val updateMirror: String? get() = updateMirrorUrl.takeIf { useUpdateMirror }

    private fun enumOr(name: String?, default: SkipMode) =
        name?.let { runCatching { SkipMode.valueOf(it) }.getOrNull() } ?: default

    companion object {
        internal fun parseHomeRowOrder(raw: String): List<String> {
            val rows = JSONArray(raw)
            return List(rows.length()) { rows.get(it) as String }
        }

        val BANDWIDTH_OPTIONS = listOf(0, 10, 20, 30, 50, 60, 100)

        /** 按保存的顺序排列，没排过序的保持原顺序放在后面 */
        fun <T> applyOrder(items: List<T>, order: List<String>, id: (T) -> String): List<T> {
            val rank = order.withIndex().associate { it.value to it.index }
            return items.withIndex()
                .sortedWith(compareBy({ rank[id(it.value)] ?: Int.MAX_VALUE }, { it.index }))
                .map { it.value }
        }

        const val PLAYLISTS_ID = "__playlists"
        const val FAVORITES_ID = "__favorites"
        /** GitHub 下载代理：原地址拼在它后面 */
        const val DEFAULT_UPDATE_MIRRORS =
            "https://gh-proxy.org/, https://edgeone.gh-proxy.org/, https://gitproxy.127731.xyz/, https://gh.ddlc.top/"
        val SUBTITLE_SCALES = listOf(0.6f, 0.8f, 1f, 1.25f, 1.5f)
        val HOLD_SPEEDS = listOf(1.25f, 1.5f, 2f, 2.5f, 3f)
        val SEEK_INTERVALS = listOf(5, 10, 15, 30, 60, 120)
        val UI_SCALES = listOf(0.8f, 0.9f, 1f, 1.1f, 1.2f)
        /** 字幕离底部的距离（占画面高度的比例）：靠下、标准、偏高、更高 */
        val SUBTITLE_POSITIONS = listOf(0.02f, 0.06f, 0.12f, 0.2f)
    }
}
