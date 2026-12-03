@file:OptIn(androidx.media3.common.util.UnstableApi::class)

package com.hesier.lumy.ui.player

import com.hesier.lumy.ui.widget.serverArtwork
import android.view.View
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.Player
import coil.load
import com.hesier.lumy.R
import com.hesier.lumy.core.Marker
import com.hesier.lumy.core.MarkerType
import com.hesier.lumy.core.MediaDetail
import com.hesier.lumy.core.MediaItem
import com.hesier.lumy.core.MediaServer
import com.hesier.lumy.core.MediaType
import com.hesier.lumy.core.ServerKind
import com.hesier.lumy.data.Settings
import com.hesier.lumy.data.SkipMode
import com.hesier.lumy.databinding.ActivityPlayerBinding
import com.hesier.lumy.ui.ThemedActivity
import com.hesier.lumy.ui.widget.clipToRoundedBackground
import com.hesier.lumy.util.DebugLog
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** Owns marker prompts and countdowns, with playback actions supplied by the Activity. */
internal class PlayerOverlayController(
    private val activity: ThemedActivity,
    private val binding: ActivityPlayerBinding,
    private val player: Player,
    private val settings: Settings,
    private val positionMs: () -> Long,
    private val durationMs: () -> Long,
    private val nextEpisode: () -> MediaItem?,
    private val onSeek: (Long) -> Unit,
    private val onEnded: () -> Unit,
    private val onPlayNext: () -> Unit,
) {
    private lateinit var server: MediaServer
    private lateinit var detail: MediaDetail
    private val autoSkipped = HashSet<Marker>()
    private var markerJob: Job? = null
    private var upNextJob: Job? = null
    private var skipTarget: Long? = null
    private var skipMarker: Marker? = null
    private var skipExpired = false
    private var skipJob: Job? = null
    private val controlsVisible get() = binding.controls.visibility == View.VISIBLE

    var upNextDismissed = false
        private set
    val hasFocus get() = binding.skip.hasFocus() || binding.upNext.hasFocus()
    val upNextVisible get() = binding.upNext.visibility == View.VISIBLE
    val upNextHasFocus get() = binding.upNext.hasFocus()
    val skipVisible get() = binding.skip.visibility == View.VISIBLE
    val skipHasFocus get() = binding.skip.hasFocus()

    init {
        binding.controls.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> updateSkipPosition() }
        binding.upNextFrame.clipToRoundedBackground()
        binding.upNextPlay.setOnClickListener { onPlayNext() }
        binding.upNextCancel.setOnClickListener { dismissUpNext() }
    }

    fun bind(server: MediaServer, detail: MediaDetail) {
        this.server = server
        this.detail = detail
        markerJob?.cancel()
        markerJob = activity.lifecycleScope.launch {
            while (isActive) {
                delay(MARKER_POLL_MS)
                if (player.playbackState == Player.STATE_READY) checkMarkers()
            }
        }
    }

    fun reset() {
        markerJob?.cancel()
        hideOverlays()
        autoSkipped.clear()
        skipMarker = null
        skipExpired = false
        upNextDismissed = false
    }

    private fun checkMarkers(revealSkip: Boolean = false) {
        val pos = positionMs()
        val duration = durationMs()
        val markers = if (server.session.kind == ServerKind.FNOS) detail.fnOsPlaybackMarkers(duration) else detail.markers
        val active = markers.firstOrNull { pos >= it.startMs && pos < it.endMs - 1_000 }
        if (active != skipMarker) {
            hideSkip()
            skipMarker = active
            skipExpired = false
        }
        val next = nextEpisode()?.takeIf { settings.autoPlayNext && !upNextDismissed }
        val autoSkipCredits = active?.type == MarkerType.CREDITS && settings.skipCredits == SkipMode.AUTO
        val unmarkedEnding = markers.none { it.type == MarkerType.CREDITS } &&
            duration > 0 && duration - pos in 1..UP_NEXT_FALLBACK_MS
        if (next != null && (autoSkipCredits || unmarkedEnding)) {
            showUpNext(next, countdown = autoSkipCredits)
            return
        }
        // Seeking out of credits hides the card without dismissing it permanently.
        if (upNextVisible) {
            upNextJob?.cancel()
            binding.upNext.visibility = View.GONE
        }
        // Cancelling up-next keeps the remaining credits playing until natural completion.
        val mode = when (active?.type) {
            MarkerType.INTRO -> settings.skipIntro
            MarkerType.CREDITS -> if (upNextDismissed) SkipMode.OFF else settings.skipCredits
            null -> SkipMode.OFF
        }
        when {
            active == null || mode == SkipMode.OFF -> hideSkip()
            mode == SkipMode.AUTO -> if (autoSkipped.add(active)) {
                hideSkip()
                skipTo(active.endMs)
            }
            else -> showSkip(active, revealSkip)
        }
    }

    private fun showSkip(marker: Marker, revealSkip: Boolean) {
        skipTarget = marker.endMs
        if (skipVisible || (skipExpired && !revealSkip)) return
        binding.skipLabel.setText(if (marker.type == MarkerType.INTRO) R.string.skip_intro else R.string.skip_credits)
        binding.skip.visibility = View.VISIBLE
        binding.skip.setOnClickListener { skipTarget?.let(::skipTo); hideSkip() }
        updateSkipPosition()
        if (!controlsVisible) binding.skip.requestFocus()
        skipJob?.cancel()
        skipJob = activity.lifecycleScope.launch {
            delay(SKIP_PROMPT_MS)
            skipExpired = true
            // Keep the prompt available while navigating the controls.
            if (!controlsVisible) hideSkip()
        }
    }

    fun hideSkip() {
        skipJob?.cancel()
        if (!skipVisible) return
        if (skipHasFocus && controlsVisible) binding.seek.requestFocus()
        binding.skip.visibility = View.GONE
        skipTarget = null
    }

    fun onControlsShown() {
        if (::detail.isInitialized) checkMarkers(revealSkip = true)
        updateSkipPosition()
    }

    fun onControlsHidden() {
        if (skipVisible) {
            skipExpired = true
            hideSkip()
        }
        updateSkipPosition()
    }

    private fun updateSkipPosition() {
        binding.skip.translationY = if (controlsVisible) {
            -(binding.controls.height - binding.controls.paddingTop).toFloat()
        } else 0f
    }

    private fun skipTo(target: Long) {
        val duration = durationMs()
        if (duration > 0 && target >= duration - 2_000) onEnded() else onSeek(target)
    }

    private fun showUpNext(next: MediaItem, countdown: Boolean) {
        if (upNextVisible || controlsVisible) return
        DebugLog.i(TAG, "up next ${next.id} at ${positionMs()}")
        hideSkip()
        binding.upNextLabel.setText(if (next.type == MediaType.EPISODE) R.string.up_next else R.string.up_next_item)
        binding.upNextTitle.text = next.title
        binding.upNextSub.text = next.seasonNumber?.let { s -> next.episodeNumber?.let { e -> activity.getString(R.string.episode_code, s, e) } }
        val frame = binding.upNextFrame.layoutParams
        (next.thumb ?: next.backdrop ?: next.poster)?.let { binding.upNextThumb.load(server.imageUrl(it, frame.width, frame.height)) { serverArtwork(server) } }
        binding.upNext.visibility = View.VISIBLE
        binding.upNextPlay.requestFocus()
        upNextJob?.cancel()
        binding.upNextPlay.setText(R.string.play_now)
        // Without a credits marker, only natural completion may advance automatically.
        if (!countdown) return
        upNextJob = activity.lifecycleScope.launch {
            for (left in UP_NEXT_SECONDS downTo 1) {
                binding.upNextPlay.text = activity.getString(R.string.play_now) + " · " + activity.getString(R.string.up_next_countdown, left)
                delay(1_000)
                // Pausing playback also pauses the countdown.
                while (!player.isPlaying) delay(300)
            }
            onPlayNext()
        }
    }

    fun dismissUpNext() {
        upNextDismissed = true
        upNextJob?.cancel()
        binding.upNext.visibility = View.GONE
    }

    private fun hideOverlays() {
        upNextJob?.cancel()
        binding.upNext.visibility = View.GONE
        hideSkip()
    }

    private companion object {
        const val TAG = "LumyPlayer"
        const val MARKER_POLL_MS = 500L
        const val SKIP_PROMPT_MS = 5_000L
        const val UP_NEXT_SECONDS = 10
        const val UP_NEXT_FALLBACK_MS = 10_000L
    }
}

/** Keep tail-anchored fnOS credits relative to the selected file without moving other ranges. */
internal fun MediaDetail.fnOsPlaybackMarkers(durationMs: Long): List<Marker> {
    if (durationMs <= 0 || durationMs == item.durationMs) return markers
    val adjusted = markers.mapNotNull { marker ->
        val current = if (marker.type == MarkerType.CREDITS && marker.endMs == item.durationMs) {
            marker.copy(startMs = durationMs - (marker.endMs - marker.startMs), endMs = durationMs)
        } else marker
        current.takeIf {
            it.startMs >= 0 && it.endMs > it.startMs && it.endMs <= durationMs && it.endMs - it.startMs < durationMs
        }
    }
    val openingEnd = adjusted.filter { it.type == MarkerType.INTRO }.maxOfOrNull { it.endMs } ?: 0
    return adjusted.filter { it.type != MarkerType.CREDITS || it.startMs > openingEnd }.sortedBy { it.startMs }
}
