package com.hesier.lumy.ui.settings

import com.hesier.lumy.ui.widget.serverArtwork
import coil.dispose
import coil.load
import coil.transform.CircleCropTransformation
import android.content.Intent
import android.os.Bundle
import android.view.LayoutInflater
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import com.hesier.lumy.ui.ThemedActivity
import com.hesier.lumy.ui.backup.BackupController
import androidx.core.view.children
import androidx.lifecycle.lifecycleScope
import com.hesier.lumy.ui.widget.attempt
import com.hesier.lumy.ui.widget.readableMessage
import com.hesier.lumy.update.AppUpdater
import com.hesier.lumy.update.UpdatePanel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.hesier.lumy.core.TrackLanguage
import com.hesier.lumy.core.PlaybackBandwidth
import com.hesier.lumy.BuildConfig
import com.hesier.lumy.LumyApp
import com.hesier.lumy.R
import com.hesier.lumy.data.AppLanguage
import com.hesier.lumy.tv.WatchNextManager
import com.hesier.lumy.data.Settings
import com.hesier.lumy.data.SkipMode
import com.hesier.lumy.data.SubtitleMode
import com.hesier.lumy.data.ThemeMode
import com.hesier.lumy.data.VideoScale
import com.hesier.lumy.databinding.ActivitySettingsBinding
import com.hesier.lumy.databinding.ItemSettingBinding
import com.hesier.lumy.databinding.ItemSettingCategoryBinding
import com.hesier.lumy.core.ServerKind
import com.hesier.lumy.data.SavedServer
import com.hesier.lumy.ui.detail
import com.hesier.lumy.ui.icon
import com.hesier.lumy.ui.home.HomeActivity
import com.hesier.lumy.ui.servers.AddServerActivity
import com.hesier.lumy.ui.player.Quality
import com.hesier.lumy.ui.player.qualityLabel
import com.hesier.lumy.ui.player.videoScaleLabel
import com.hesier.lumy.ui.servers.ServersActivity
import com.hesier.lumy.ui.widget.InputPanel
import com.hesier.lumy.ui.widget.Option
import com.hesier.lumy.ui.widget.OptionsPanel
import com.hesier.lumy.ui.widget.ReorderPanel
import com.hesier.lumy.ui.widget.StepperPanel
import com.hesier.lumy.ui.widget.TextPanel
import com.hesier.lumy.ui.player.formatDelay

class SettingsActivity : ThemedActivity() {

    internal data class Row(val label: String, val value: String, val detail: String? = null, val icon: Int? = null,
        val detailMaxLines: Int = 2, val avatarUrl: String? = null, val avatarServerId: String? = null, val badge: Boolean = false, val onClick: () -> Unit)

    private lateinit var binding: ActivitySettingsBinding
    private val app get() = LumyApp.instance
    private val settings: Settings get() = app.settings
    private val adapter = Adapter()
    private val categoryAdapter = CategoryAdapter()
    private var aboutBadgeShown = false
    /** 每个分类的条目，下标对应 [CATEGORIES] */
    private var sections: List<List<Row>> = emptyList()
    private var category = 0
    /** 每个分类右侧上次聚焦的行，切回来时焦点落在原处 */
    private val lastFocused = IntArray(CATEGORIES.size)
    /** 恢复焦点之前系统会先把焦点给第一个分类，这时不能跟着切换分类 */
    private var focusRestored = false
    private lateinit var backup: BackupController
    private val watchNextSection by lazy { WatchNextSettingsSection(this, settings, ::render) }
    /** 侧边栏设置针对当前服务器 */
    private val entryId: String get() = app.currentEntry?.id.orEmpty()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        backup = BackupController(this)
        binding = ActivitySettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.categories.layoutManager = LinearLayoutManager(this)
        binding.categories.setHasFixedSize(true)
        binding.categories.itemAnimator = null
        binding.categories.adapter = categoryAdapter
        binding.categories.keepVerticalFocus = true
        // 从右侧按左键回到当前分类，而不是几何上最近的那一项
        binding.categories.preferredPosition = { category }
        binding.list.layoutManager = LinearLayoutManager(this)
        binding.list.setHasFixedSize(true)
        binding.list.itemAnimator = null
        // The default pool of five discards rows needed again when switching between categories.
        binding.list.recycledViewPool.setMaxRecycledViews(0, MAX_RECYCLED_SETTING_ROWS)
        binding.list.adapter = adapter
        binding.list.keepVerticalFocus = true
        binding.list.preferredPosition = { lastFocused[category] }
        // 换主题重建后回到原来的分类和那一行
        savedInstanceState?.let {
            category = it.getInt(KEY_CATEGORY)
            it.getIntArray(KEY_LAST_FOCUSED)?.copyInto(lastFocused)
        }
        render()
        val inList = savedInstanceState?.getBoolean(KEY_IN_LIST) == true
        val target = if (inList) binding.list else binding.categories
        val position = if (inList) lastFocused[category] else category
        target.scrollToPosition(position)
        target.post {
            focusRestored = true
            target.findViewHolderForAdapterPosition(position)?.itemView?.requestFocus()
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(KEY_CATEGORY, category)
        outState.putIntArray(KEY_LAST_FOCUSED, lastFocused)
        outState.putBoolean(KEY_IN_LIST, binding.list.hasFocus())
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        // 在右侧按返回先回到左侧分类，在左侧再按才退出
        if (event.keyCode == KeyEvent.KEYCODE_BACK && binding.list.hasFocus()) {
            if (event.action == KeyEvent.ACTION_UP) binding.categories.requestFocus()
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    private fun serverSettingDetail(detail: String): String =
        detail + " · " + getString(R.string.settings_current_server_only)

    private fun bandwidthLabel(mbps: Int): String =
        if (mbps == 0) getString(R.string.bandwidth_unlimited) else getString(R.string.bandwidth_mbps, mbps)

    private fun bandwidthDetail(mbps: Int): String {
        val total = PlaybackBandwidth.maxTotalKbps(mbps)
        val detail = if (total == null) getString(R.string.settings_bandwidth_unlimited_detail)
            else getString(R.string.settings_bandwidth_limit_detail, "%.2f".format(total / 1000f))
        val scopedDetail = serverSettingDetail(detail)
        return if (settings.allowTranscode(entryId)) scopedDetail
            else scopedDetail + "\n" + getString(R.string.settings_bandwidth_transcode_disabled)
    }

    private fun serverQualityRow(): Row? {
        val id = app.currentEntry?.id ?: return null
        if (!settings.allowTranscode(id)) return null
        val presets = Quality.presets.map { qualityLabel(this, it) }
        val global = presets.getOrElse(settings.defaultQuality) { presets.first() }
        val labels = listOf(getString(R.string.settings_inherit_quality, global)) + presets
        val selected = settings.serverQualityOverride(id)?.takeIf { it in presets.indices }?.plus(1) ?: 0
        val title = R.string.settings_server_quality
        return Row(getString(title), labels[selected], getString(R.string.settings_current_server_only)) {
            choose(title, labels, selected) { index ->
                settings.setServerQualityOverride(id, if (index == 0) null else index - 1)
            }
        }
    }

    private fun pickBandwidth() {
        val serverId = entryId
        val options = Settings.BANDWIDTH_OPTIONS.map { mbps ->
            val total = PlaybackBandwidth.maxTotalKbps(mbps)
            val detail = if (total == null) getString(R.string.settings_bandwidth_unlimited_detail)
                else getString(R.string.settings_bandwidth_option_detail, "%.2f".format(total / 1000f))
            Option(bandwidthLabel(mbps), detail, settings.bandwidthMbps(serverId) == mbps)
        }
        OptionsPanel(this, getString(R.string.settings_server_bandwidth), options) { index ->
            settings.setBandwidthMbps(serverId, Settings.BANDWIDTH_OPTIONS[index])
            render()
        }.show()
    }

    private fun selectCategory(index: Int) {
        if (index == category || index !in CATEGORIES.indices) return
        category = index
        for (child in binding.categories.children) child.isActivated = binding.categories.getChildAdapterPosition(child) == category
        binding.list.scrollToPosition(lastFocused[category])
        showRows()
    }

    /** 刷新右侧；行数变了（删了服务器）时 notifyDataSetChanged 会丢焦点，要放回去 */
    private fun showRows() {
        val rows = sections[category]
        val hadFocus = binding.list.hasFocus()
        val sameShape = adapter.rows.size == rows.size
        lastFocused[category] = lastFocused[category].coerceIn(0, rows.lastIndex)
        adapter.rows = rows
        if (hadFocus && !sameShape) {
            binding.list.post { binding.list.findViewHolderForAdapterPosition(lastFocused[category])?.itemView?.requestFocus() }
        }
    }

    private fun render() {
        val subtitleLabels = listOf(R.string.subtitle_size_xsmall, R.string.subtitle_size_small, R.string.subtitle_size_normal,
            R.string.subtitle_size_large, R.string.subtitle_size_xlarge)
            .map(::getString)
        // Fall back by scale value so adding presets never changes the default label.
        val scaleIndex = Settings.SUBTITLE_SCALES.indexOf(settings.subtitleScale).takeIf { it >= 0 }
            ?: Settings.SUBTITLE_SCALES.indexOf(1f)
        val positionLabels = listOf(R.string.subtitle_position_low, R.string.subtitle_position_normal, R.string.subtitle_position_high, R.string.subtitle_position_higher)
            .map(::getString)
        sections = listOf(
            listOfNotNull(
            Row(getString(R.string.settings_language), languageLabel(settings.language)) {
                val languages = AppLanguage.entries
                OptionsPanel(this, getString(R.string.settings_language), languages.map { Option(languageLabel(it), selected = it == settings.language) }) {
                    if (languages[it] == settings.language) return@OptionsPanel
                    app.setLanguage(languages[it])
                    // 和换主题一样：当前页面立即重建，返回栈里的页面回到前台时重建
                    recreate()
                }.show()
            },
            Row(getString(R.string.settings_theme), themeLabel(settings.theme), getString(R.string.settings_theme_detail)) {
                val modes = ThemeMode.entries
                OptionsPanel(this, getString(R.string.settings_theme), modes.map { Option(themeLabel(it), selected = it == settings.theme) }) {
                    if (modes[it] == settings.theme) return@OptionsPanel
                    settings.theme = modes[it]
                    // 当前页面立即重建；返回栈里的页面回到前台时由 ThemedActivity 重建
                    recreate()
                }.show()
            },
            Row(getString(R.string.settings_ui_scale), uiScaleLabel(settings.uiScale), getString(R.string.settings_ui_scale_detail)) {
                val scales = Settings.UI_SCALES
                OptionsPanel(this, getString(R.string.settings_ui_scale), scales.map { Option(uiScaleLabel(it), selected = it == settings.uiScale) }) {
                    if (scales[it] == settings.uiScale) return@OptionsPanel
                    settings.uiScale = scales[it]
                    // 和换主题一样：当前页面立即重建，返回栈里的页面回到前台时重建
                    recreate()
                }.show()
            },
            app.currentEntry?.let {
                Row(getString(R.string.settings_sidebar), sidebarSummary(), getString(
                    if (app.currentServer()?.supportsFavorites == true) R.string.settings_sidebar_favorites_detail
                    else R.string.settings_sidebar_detail,
                )) { pickSidebarItems() }
            },
            app.currentEntry?.let {
                Row(getString(R.string.settings_sidebar_order), "", getString(R.string.settings_sidebar_order_detail)) { reorderSidebar() }
            },
            app.currentEntry?.let { entry ->
                Row(getString(R.string.home_rows), "", getString(R.string.home_rows_detail)) {
                    HomeRowSettings(this, entry.id).show()
                }
            },
            Row(getString(R.string.settings_detail_cast), onOff(settings.detailShowCast)) {
                settings.detailShowCast = !settings.detailShowCast
                render()
            },
            Row(getString(R.string.settings_detail_similar), onOff(settings.detailShowSimilar)) {
                settings.detailShowSimilar = !settings.detailShowSimilar
                render()
            },
            Row(getString(R.string.settings_detail_file_info), onOff(settings.detailShowFileInfo)) {
                settings.detailShowFileInfo = !settings.detailShowFileInfo
                render()
            },
            ) + watchNextSection.rows(),
            listOf(
            Row(getString(R.string.settings_default_quality), qualityLabel(this, Quality.presets[settings.defaultQuality.coerceIn(0, Quality.presets.lastIndex)])) {
                choose(R.string.settings_default_quality, Quality.presets.map { qualityLabel(this, it) }, settings.defaultQuality) { settings.defaultQuality = it }
            },
            Row(getString(R.string.settings_video_scale), videoScaleLabel(this, settings.videoScale), getString(R.string.settings_video_scale_detail)) {
                val scales = VideoScale.entries
                choose(R.string.settings_video_scale, scales.map { videoScaleLabel(this, it) }, scales.indexOf(settings.videoScale)) { settings.videoScale = scales[it] }
            },
            Row(getString(R.string.settings_frame_rate), onOff(settings.matchFrameRate), getString(R.string.settings_frame_rate_detail)) {
                settings.matchFrameRate = !settings.matchFrameRate
                render()
            },
            Row(getString(R.string.settings_seek_forward), getString(R.string.skip_seconds, settings.seekForwardSeconds)) {
                choose(R.string.settings_seek_forward, Settings.SEEK_INTERVALS.map { getString(R.string.skip_seconds, it) },
                    Settings.SEEK_INTERVALS.indexOf(settings.seekForwardSeconds)) { settings.seekForwardSeconds = Settings.SEEK_INTERVALS[it] }
            },
            Row(getString(R.string.settings_seek_back), getString(R.string.skip_seconds, settings.seekBackSeconds)) {
                choose(R.string.settings_seek_back, Settings.SEEK_INTERVALS.map { getString(R.string.skip_seconds, it) },
                    Settings.SEEK_INTERVALS.indexOf(settings.seekBackSeconds)) { settings.seekBackSeconds = Settings.SEEK_INTERVALS[it] }
            },
            Row(getString(R.string.settings_hold_speed), getString(R.string.playback_speed_value, settings.holdSpeed.toString()),
                getString(R.string.settings_hold_speed_detail)) {
                choose(R.string.settings_hold_speed,
                    Settings.HOLD_SPEEDS.map { getString(R.string.playback_speed_value, it.toString()) },
                    Settings.HOLD_SPEEDS.indexOf(settings.holdSpeed)) { settings.holdSpeed = Settings.HOLD_SPEEDS[it] }
            },
            Row(getString(R.string.settings_progress_time), getString(
                if (settings.showRemainingTime) R.string.progress_time_remaining else R.string.progress_time_total,
            )) {
                choose(R.string.settings_progress_time,
                    listOf(getString(R.string.progress_time_total), getString(R.string.progress_time_remaining)),
                    if (settings.showRemainingTime) 1 else 0) { settings.showRemainingTime = it == 1 }
            },
            Row(getString(R.string.settings_auto_next), onOff(settings.autoPlayNext)) {
                settings.autoPlayNext = !settings.autoPlayNext
                render()
            },
            Row(getString(R.string.settings_skip_intro), skipLabel(settings.skipIntro)) {
                chooseSkip(R.string.settings_skip_intro, settings.skipIntro) { settings.skipIntro = it }
            },
            Row(getString(R.string.settings_skip_credits), skipLabel(settings.skipCredits)) {
                chooseSkip(R.string.settings_skip_credits, settings.skipCredits) { settings.skipCredits = it }
            },
            ),
            listOf(
            Row(getString(R.string.settings_passthrough), onOff(settings.passthrough), getString(R.string.settings_passthrough_detail)) {
                settings.passthrough = !settings.passthrough
                render()
            },
            Row(getString(R.string.settings_audio_delay), formatDelay(this, settings.audioDelayMs), getString(R.string.settings_audio_delay_detail)) {
                StepperPanel(
                    this, getString(R.string.settings_audio_delay), getString(R.string.delay_hint), settings.audioDelayMs,
                    100, 1_000, -5_000L..5_000L, { formatDelay(this, it) },
                ) { settings.audioDelayMs = it }.apply { setOnDismissListener { render() } }.show()
            },
            Row(getString(R.string.settings_audio_language), audioLanguageLabel(), getString(R.string.settings_audio_language_detail)) {
                val codes = listOf(null) + AUDIO_LANGUAGES.map { it.first }
                choose(R.string.settings_audio_language, listOf(getString(R.string.follow_server)) + AUDIO_LANGUAGES.map { getString(it.second) }, codes.indexOf(settings.audioLanguage).coerceAtLeast(0)) {
                    settings.audioLanguage = codes[it]
                }
            },
            Row(getString(R.string.settings_remember_audio), onOff(settings.rememberAudioSelection), getString(R.string.settings_remember_audio_detail)) {
                settings.rememberAudioSelection = !settings.rememberAudioSelection
                render()
            },
            Row(getString(R.string.settings_clear_audio_memory), "", getString(R.string.settings_clear_audio_memory_detail)) {
                app.trackMemory.clearAudio()
                Toast.makeText(this, R.string.track_memory_cleared, Toast.LENGTH_SHORT).show()
            },
            ),
            listOf(
            Row(getString(R.string.settings_subtitle_size), subtitleLabels[scaleIndex]) {
                choose(R.string.settings_subtitle_size, subtitleLabels, scaleIndex) { settings.subtitleScale = Settings.SUBTITLE_SCALES[it] }
            },
            Row(getString(R.string.settings_subtitle_position), positionLabels[settings.subtitlePosition], getString(R.string.settings_subtitle_position_detail)) {
                choose(R.string.settings_subtitle_position, positionLabels, settings.subtitlePosition) { settings.subtitlePosition = it }
            },
            Row(
                getString(R.string.settings_subtitle_background), onOff(settings.subtitleBackground),
                getString(R.string.settings_subtitle_background_detail),
            ) {
                settings.subtitleBackground = !settings.subtitleBackground
                render()
            },
            Row(getString(R.string.settings_subtitle_mode), subtitleModeLabel(settings.subtitleMode), getString(R.string.settings_subtitle_mode_detail)) {
                val modes = SubtitleMode.entries
                choose(R.string.settings_subtitle_mode, modes.map(::subtitleModeLabel), modes.indexOf(settings.subtitleMode)) { settings.subtitleMode = modes[it] }
            },
            Row(getString(R.string.settings_subtitle_language), subtitleLanguageLabel(), getString(R.string.settings_subtitle_language_detail)) {
                val codes = SUBTITLE_LANGUAGES.map { it.first }
                choose(R.string.settings_subtitle_language, SUBTITLE_LANGUAGES.map { getString(it.second) }, codes.indexOf(settings.subtitleLanguage).coerceAtLeast(0)) {
                    settings.subtitleLanguage = codes[it]
                }
            },
            Row(getString(R.string.settings_allow_burn), onOff(settings.allowSubtitleBurn), getString(R.string.settings_allow_burn_detail)) {
                settings.allowSubtitleBurn = !settings.allowSubtitleBurn
                render()
            },
            Row(getString(R.string.settings_remember_subtitles), onOff(settings.rememberSubtitleSelection), getString(R.string.settings_remember_subtitles_detail)) {
                settings.rememberSubtitleSelection = !settings.rememberSubtitleSelection
                render()
            },
            Row(getString(R.string.settings_clear_subtitle_memory), "", getString(R.string.settings_clear_subtitle_memory_detail)) {
                app.trackMemory.clearSubtitles()
                Toast.makeText(this, R.string.track_memory_cleared, Toast.LENGTH_SHORT).show()
            },
            ),
            DanmakuSettingsSection(this, settings.danmaku, ::render).rows() +
                DanmakuSourcesSection(this, settings.danmakuSource, ::render).rows(),
            listOfNotNull(
            Row(getString(R.string.settings_allow_transcode), onOff(settings.allowTranscode(entryId)),
                serverSettingDetail(getString(R.string.settings_allow_transcode_detail))) {
                settings.setAllowTranscode(entryId, !settings.allowTranscode(entryId))
                render()
            }.takeIf { app.currentEntry != null },
            serverQualityRow(),
            Row(getString(R.string.settings_server_bandwidth), bandwidthLabel(settings.bandwidthMbps(entryId)),
                bandwidthDetail(settings.bandwidthMbps(entryId))) {
                pickBandwidth()
            }.takeIf { app.currentEntry != null },
            Row(getString(R.string.settings_allow_software_video_decoding), onOff(settings.allowSoftwareVideoDecoding), getString(R.string.settings_allow_software_video_decoding_detail)) {
                settings.allowSoftwareVideoDecoding = !settings.allowSoftwareVideoDecoding
                render()
            },
            Row(getString(R.string.settings_display_hdr), onOff(settings.displaySupportsHdr), getString(R.string.settings_display_hdr_detail)) {
                settings.displaySupportsHdr = !settings.displaySupportsHdr
                render()
            },
            ),
            plexHomeRows() + serverRows() + Row(getString(R.string.settings_add_server), "", getString(R.string.settings_add_server_detail)) {
                // Reuse an existing AddServerActivity beneath Settings when opened before signing in.
                val intent = AddServerActivity.intent(this)
                if (app.currentEntry == null) intent.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                startActivity(intent)
            },
            listOf(
                Row(getString(R.string.settings_version), BuildConfig.VERSION_NAME) {},
                Row(getString(R.string.update_check), updateStatus(), getString(R.string.update_check_detail), badge = AppUpdater.hasUpdateBadge) { openOrCheckForUpdate() },
                Row(getString(R.string.update_auto_check), onOff(settings.autoCheckUpdates), getString(R.string.update_auto_check_detail)) {
                    settings.autoCheckUpdates = !settings.autoCheckUpdates
                    render()
                },
                Row(getString(R.string.update_mirror), onOff(settings.useUpdateMirror), getString(R.string.update_mirror_detail)) {
                    settings.useUpdateMirror = !settings.useUpdateMirror
                    render()
                },
            ) + listOfNotNull(
                // 打开镜像后才显示地址
                Row(getString(R.string.update_mirror_url), settings.updateMirrorUrl, getString(R.string.update_mirror_url_detail)) {
                    InputPanel(this, getString(R.string.update_mirror_url), settings.updateMirrorUrl, Settings.DEFAULT_UPDATE_MIRROR, getString(R.string.server_rename_save)) {
                        settings.updateMirrorUrl = it
                        render()
                    }.show()
                }.takeIf { settings.useUpdateMirror },
            ) + listOf(
                Row(getString(R.string.backup_title), "", getString(R.string.backup_create_detail)) { backup.show() },
                Row(getString(R.string.diagnostics_export), "", getString(R.string.diagnostics_detail)) { com.hesier.lumy.ui.diagnostics.DiagnosticTransferPanel(this).show() },
                Row(getString(R.string.device_info), "", getString(R.string.device_info_detail)) { showDeviceInfo() },
            ),
        )
        val hasAboutBadge = AppUpdater.hasUpdateBadge
        if (hasAboutBadge != aboutBadgeShown) {
            aboutBadgeShown = hasAboutBadge
            categoryAdapter.notifyItemChanged(ABOUT_CATEGORY)
        }
        showRows()
    }

    override fun onRestart() {
        super.onRestart()
        // 从添加服务器的页面回来，列表可能变了
        render()
    }

    private fun plexHomeRows(): List<Row> {
        val entry = app.currentEntry
        if (!com.hesier.lumy.ui.login.PlexHomeNavigation.isAvailable(entry)) return emptyList()
        return listOf(
            Row(getString(R.string.plex_home_switch_user), entry?.plexHome?.userName.orEmpty(),
                icon = R.drawable.ic_person, avatarUrl = entry?.plexHome?.thumb, avatarServerId = entry?.id) {
                entry?.let { com.hesier.lumy.ui.login.PlexHomeNavigation.open(this, it) }
            },
            Row(getString(R.string.plex_home_auto_sign_in), onOff(settings.plexHomeAutoSignIn),
                getString(R.string.plex_home_auto_sign_in_detail)) {
                lifecycleScope.launch {
                    attempt { WatchNextManager.setPlexHomeAutoSignIn(applicationContext, !settings.plexHomeAutoSignIn) }
                        .onFailure {
                            Toast.makeText(this@SettingsActivity,
                                getString(R.string.settings_watch_next_failed, it.readableMessage()), Toast.LENGTH_LONG).show()
                        }
                    render()
                }
            },
        )
    }

    private fun serverRows(): List<Row> {
        val currentId = app.currentEntry?.id
        return app.store.servers.map { s ->
            val current = s.id == currentId
            Row(s.displayName, if (current) getString(R.string.server_current) else "", s.detail(this), s.kind.icon) { manageServer(s, current) }
        }
    }

    /** 服务器的操作：切换过去、（Plex）在账号下重新选择、重命名、删除 */
    private fun manageServer(server: SavedServer, current: Boolean, focus: Int = 0) {
        if (isFinishing || isDestroyed) return
        val actions = buildList<Pair<String, () -> Unit>> {
            if (!current) {
                add(getString(R.string.server_switch) to {
                    app.switchTo(server.id)
                    HomeActivity.restart(this@SettingsActivity)
                })
            }
            val token = server.accountToken
            if (server.kind == ServerKind.PLEX && token != null) {
                add(getString(R.string.server_repick) to {
                    if (!current || app.needsPlexHomeSelection(server)) {
                        com.hesier.lumy.ui.login.PlexHomeNavigation.open(this@SettingsActivity, server)
                    } else startActivity(ServersActivity.intent(this@SettingsActivity, token, replaceId = server.id))
                })
            }
            val proxy = settings.serverProxy(server.id)
            val proxyIndex = size
            add(proxy.summary(this@SettingsActivity) to {
                var saved = false
                NetworkProxyForm(this@SettingsActivity, proxy, { app.testServerProxy(server, it) }) { policy ->
                    saved = true
                    app.setServerProxy(server.id, policy)
                    render()
                }.apply {
                    setOnDismissListener { if (!saved) manageServer(server, current, proxyIndex) }
                }.show()
            })
            val renameIndex = size
            add(getString(R.string.server_rename) to { renameServer(server, current, renameIndex) })
            val removeIndex = size
            add(getString(R.string.server_remove) to { confirmRemove(server, current, removeIndex) })
        }
        OptionsPanel(this, server.displayName, actions.map { Option(it.first) }) { i -> actions[i].second() }
            .withInitialFocus(focus)
            .show()
    }

    /** 留空保存则恢复服务端返回的名称；改的是当前服务器时首页回来会按列表变化重建，侧边栏的名字跟着更新 */
    private fun renameServer(server: SavedServer, current: Boolean, returnFocus: Int) {
        var submitted = false
        InputPanel(this, getString(R.string.server_rename), server.customName.orEmpty(), server.session.name, getString(R.string.server_rename_save)) {
            submitted = true
            app.renameServer(server.id, it)
            render()
        }.apply {
            setOnDismissListener { if (!submitted) manageServer(server, current, returnFocus) }
        }.show()
    }

    /** 删除要再确认一次，默认焦点在“取消”上，避免遥控器误触 */
    private fun confirmRemove(server: SavedServer, current: Boolean, returnFocus: Int) {
        var removed = false
        val options = listOf(Option(getString(R.string.cancel)), Option(getString(R.string.server_remove_confirm)))
        OptionsPanel(this, getString(R.string.server_remove), options) { i ->
            if (i != 1) return@OptionsPanel
            removed = true
            val wasCurrent = app.currentEntry?.id == server.id
            app.removeServer(server.id)
            // 删的是当前服务器（或删完了）就重新打开首页：会换到下一台，或者进入添加服务器
            if (wasCurrent) HomeActivity.restart(this) else render()
        }.apply {
            setOnDismissListener { if (!removed) manageServer(server, current, returnFocus) }
        }.show()
    }

    private var sidebarCandidates: List<Pair<String, String>> = emptyList()

    private fun sidebarSummary(): String {
        val hidden = settings.hiddenSidebarItems(entryId)
        if (hidden.isEmpty()) return getString(R.string.sidebar_all)
        val total = sidebarCandidates.size.takeIf { it > 0 } ?: return resources.getQuantityString(R.plurals.sidebar_hidden_n, hidden.size, hidden.size)
        return getString(R.string.sidebar_shown_n, total - sidebarCandidates.count { it.first in hidden }, total)
    }

    /** 列出媒体库和“播放列表”，勾选的显示在侧边栏 */
    private fun pickSidebarItems() {
        val server = app.currentServer() ?: return
        lifecycleScope.launch {
            val libraries = attempt { server.libraries() }.getOrDefault(emptyList())
            sidebarCandidates = libraries.map { it.id to it.title } + sidebarShortcuts(server.supportsFavorites)
            val hidden = settings.hiddenSidebarItems(entryId).toMutableSet()
            val options = sidebarCandidates.map { Option(it.second, selected = it.first !in hidden) }
            OptionsPanel(this@SettingsActivity, getString(R.string.settings_sidebar), options, multi = true) { i ->
                val id = sidebarCandidates[i].first
                if (!hidden.add(id)) hidden.remove(id)
                settings.setHiddenSidebarItems(entryId, hidden.toSet())
            }.apply { setOnDismissListener { render() } }.show()
        }
    }

    private fun sidebarShortcuts(supportsFavorites: Boolean): List<Pair<String, String>> = buildList {
        add(Settings.PLAYLISTS_ID to getString(R.string.nav_playlists))
        if (supportsFavorites) add(Settings.FAVORITES_ID to getString(R.string.nav_favorites))
    }

    private var checkingUpdate = false

    private fun updateStatus() = when {
        checkingUpdate -> getString(R.string.update_checking)
        else -> AppUpdater.available?.let { getString(R.string.update_available_short, it.versionName) }.orEmpty()
    }

    private fun openOrCheckForUpdate() {
        val pending = AppUpdater.pendingUpdate
        if (pending != null) {
            UpdatePanel(this, pending, allowSkip = true).apply { setOnDismissListener { render() } }.show()
            return
        }
        checkForUpdate()
    }

    private fun checkForUpdate() {
        if (checkingUpdate) return
        checkingUpdate = true
        render()
        lifecycleScope.launch {
            val result = attempt { AppUpdater.check() }
            checkingUpdate = false
            render()
            result.onSuccess { info ->
                if (info == null) Toast.makeText(this@SettingsActivity, R.string.update_up_to_date, Toast.LENGTH_SHORT).show()
                else UpdatePanel(this@SettingsActivity, info, allowSkip = info.versionCode != settings.skippedUpdate)
                    .apply { setOnDismissListener { render() } }.show()
            }.onFailure { e ->
                val hint = if (settings.useUpdateMirror) "" else "\n" + getString(R.string.update_mirror_hint)
                Toast.makeText(this@SettingsActivity, getString(R.string.update_check_failed, e.readableMessage()) + hint, Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun showDeviceInfo() {
        lifecycleScope.launch {
            val text = withContext(Dispatchers.Default) { DeviceInfo.build(this@SettingsActivity) }
            TextPanel(this@SettingsActivity, getString(R.string.device_info), text).show()
        }
    }

    private fun reorderSidebar() {
        val server = app.currentServer() ?: return
        lifecycleScope.launch {
            val libraries = attempt { server.libraries() }.getOrDefault(emptyList())
            // 播放列表也参与排序，没排过时在媒体库最后
            val entries = libraries.map { it.id to it.title } + sidebarShortcuts(server.supportsFavorites)
            val ordered = Settings.applyOrder(entries, settings.sidebarOrder(entryId)) { it.first }
            val hidden = settings.hiddenSidebarItems(entryId)
            val visible = ordered.filterNot { it.first in hidden }
            if (visible.isEmpty()) {
                Toast.makeText(this@SettingsActivity, R.string.settings_sidebar_empty, Toast.LENGTH_SHORT).show()
                return@launch
            }
            ReorderPanel(this@SettingsActivity, getString(R.string.settings_sidebar_order), visible, getString(R.string.reorder_hint)) { ids ->
                // 隐藏的项不参与排序但留在原位，显示中的项按新顺序填回原来的位置；取消隐藏后回到原处
                val next = ids.iterator()
                settings.setSidebarOrder(entryId, ordered.map { if (it.first in hidden) it.first else next.next() })
            }.show()
        }
    }

    private fun audioLanguageLabel() = AUDIO_LANGUAGES.firstOrNull { it.first == settings.audioLanguage }
        ?.let { getString(it.second) } ?: getString(R.string.follow_server)

    private fun subtitleLanguageLabel() = SUBTITLE_LANGUAGES.firstOrNull { it.first == settings.subtitleLanguage }
        ?.let { getString(it.second) } ?: settings.subtitleLanguage

    private fun subtitleModeLabel(mode: SubtitleMode) = getString(
        when (mode) {
            SubtitleMode.SERVER -> R.string.follow_server
            SubtitleMode.LANGUAGE -> R.string.subtitle_mode_language
            SubtitleMode.FORCED_ONLY -> R.string.subtitle_mode_forced
            SubtitleMode.OFF -> R.string.subtitle_mode_off
        },
    )

    /** 各语言用自己的文字显示，选错了也认得出来 */
    private fun languageLabel(language: AppLanguage) = getString(
        when (language) {
            AppLanguage.SYSTEM -> R.string.theme_system
            AppLanguage.ENGLISH -> R.string.language_english
            AppLanguage.SIMPLIFIED_CHINESE -> R.string.language_zh_hans
            AppLanguage.TRADITIONAL_CHINESE -> R.string.language_zh_hant
        },
    )

    private fun uiScaleLabel(scale: Float) =
        if (scale == 1f) getString(R.string.ui_scale_default) else getString(R.string.ui_scale_percent, (scale * 100).roundToInt())

    private fun themeLabel(mode: ThemeMode) = getString(
        when (mode) {
            ThemeMode.DARK -> R.string.theme_dark
            ThemeMode.LIGHT -> R.string.theme_light
            ThemeMode.SYSTEM -> R.string.theme_system
        },
    )

    private fun onOff(v: Boolean) = getString(if (v) R.string.on else R.string.off)

    private fun skipLabel(mode: SkipMode) = getString(
        when (mode) {
            SkipMode.OFF -> R.string.skip_off
            SkipMode.BUTTON -> R.string.skip_button
            SkipMode.AUTO -> R.string.skip_auto
        },
    )

    private fun chooseSkip(title: Int, current: SkipMode, save: (SkipMode) -> Unit) {
        val modes = SkipMode.entries
        choose(title, modes.map(::skipLabel), modes.indexOf(current)) { save(modes[it]) }
    }

    private fun choose(title: Int, labels: List<String>, selected: Int, save: (Int) -> Unit) {
        OptionsPanel(this, getString(title), labels.mapIndexed { i, l -> Option(l, selected = i == selected) }) {
            save(it)
            render()
        }.show()
    }

    private inner class Adapter : RecyclerView.Adapter<ItemHolder>() {
        var rows: List<Row> = emptyList()
            set(value) {
                val previous = field
                field = value
                // Ignore callback identity: clicks read the current rows without rebinding unchanged text.
                if (previous.size != value.size) {
                    notifyDataSetChanged()
                } else {
                    value.forEachIndexed { index, row ->
                        if (!previous[index].hasSameContent(row)) notifyItemChanged(index)
                    }
                }
            }

        override fun getItemCount() = rows.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ItemHolder {
            val holder = ItemHolder(ItemSettingBinding.inflate(LayoutInflater.from(parent.context), parent, false))
            holder.itemView.setOnFocusChangeListener { _, hasFocus ->
                if (hasFocus && holder.bindingAdapterPosition >= 0) lastFocused[category] = holder.bindingAdapterPosition
            }
            holder.itemView.setOnClickListener {
                rows.getOrNull(holder.bindingAdapterPosition)?.onClick?.invoke()
            }
            return holder
        }

        override fun onBindViewHolder(holder: ItemHolder, position: Int) = holder.bind(rows[position])
    }

    private inner class CategoryAdapter : RecyclerView.Adapter<CategoryHolder>() {
        override fun getItemCount() = CATEGORIES.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): CategoryHolder {
            val b = ItemSettingCategoryBinding.inflate(LayoutInflater.from(parent.context), parent, false)
            val holder = CategoryHolder(b)
            // 上下移动即切换右侧内容，不用按确认
            b.root.setOnFocusChangeListener { _, hasFocus -> if (hasFocus && focusRestored) selectCategory(holder.bindingAdapterPosition) }
            // 遥控器按确认进入右侧；触屏点击不会移动焦点，上面的焦点监听不触发，要在这里切换分类
            b.root.setOnClickListener {
                if (b.root.isInTouchMode) selectCategory(holder.bindingAdapterPosition) else binding.list.requestFocus()
            }
            return holder
        }

        override fun onBindViewHolder(holder: CategoryHolder, position: Int) {
            holder.b.label.setText(CATEGORIES[position])
            holder.b.badge.visibility = if (position == ABOUT_CATEGORY && AppUpdater.hasUpdateBadge) View.VISIBLE else View.GONE
            holder.itemView.isActivated = position == category
        }
    }

    private class CategoryHolder(val b: ItemSettingCategoryBinding) : RecyclerView.ViewHolder(b.root)

    private class ItemHolder(private val b: ItemSettingBinding) : RecyclerView.ViewHolder(b.root) {
        fun bind(row: Row) {
            b.label.text = row.label
            b.badge.visibility = if (row.badge) View.VISIBLE else View.GONE
            b.value.text = row.value
            b.detail.text = row.detail
            b.detail.maxLines = row.detailMaxLines
            b.detail.visibility = if (row.detail == null) View.GONE else View.VISIBLE
            b.icon.dispose()
            b.icon.visibility = if (row.icon == null && row.avatarUrl == null) View.GONE else View.VISIBLE
            if (row.avatarUrl != null) {
                b.icon.load(row.avatarUrl) {
                    serverArtwork(row.avatarServerId)
                    placeholder(R.drawable.ic_person)
                    error(R.drawable.ic_person)
                    transformations(CircleCropTransformation())
                }
            } else b.icon.setImageResource(row.icon ?: 0)
        }
    }

    private fun Row.hasSameContent(other: Row): Boolean =
        label == other.label && value == other.value && detail == other.detail &&
            icon == other.icon && detailMaxLines == other.detailMaxLines && avatarUrl == other.avatarUrl && avatarServerId == other.avatarServerId &&
            badge == other.badge

    private companion object {
        const val MAX_RECYCLED_SETTING_ROWS = 16
        const val KEY_CATEGORY = "category"
        const val KEY_LAST_FOCUSED = "last_focused"
        const val KEY_IN_LIST = "in_list"
        /** 左侧分类，顺序与 [render] 里 sections 的顺序一致 */
        val CATEGORIES = listOf(
            R.string.settings_section_display,
            R.string.settings_section_playback,
            R.string.settings_section_audio,
            R.string.settings_section_subtitles,
            R.string.settings_section_danmaku,
            R.string.settings_section_compatibility,
            R.string.settings_section_servers,
            R.string.settings_section_about,
        )
        val ABOUT_CATEGORY = CATEGORIES.lastIndex
        val AUDIO_LANGUAGES = listOf(
            TrackLanguage.ZH to R.string.lang_mandarin,
            TrackLanguage.YUE to R.string.lang_cantonese,
            "eng" to R.string.lang_english,
            "jpn" to R.string.lang_japanese,
            "kor" to R.string.lang_korean,
        )
        val SUBTITLE_LANGUAGES = listOf(
            TrackLanguage.ZH_HANS to R.string.lang_zh_hans,
            TrackLanguage.ZH_HANT to R.string.lang_zh_hant,
            "eng" to R.string.lang_english,
            "jpn" to R.string.lang_japanese,
            "kor" to R.string.lang_korean,
        )
    }
}
