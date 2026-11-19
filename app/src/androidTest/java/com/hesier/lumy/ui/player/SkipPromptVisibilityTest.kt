package com.hesier.lumy.ui.player

import android.app.Instrumentation
import android.os.SystemClock
import android.view.KeyEvent
import com.hesier.lumy.LumyApp
import com.hesier.lumy.core.Marker
import com.hesier.lumy.core.MarkerType
import com.hesier.lumy.core.MediaDetail
import com.hesier.lumy.core.MediaItem
import com.hesier.lumy.core.MediaServer
import com.hesier.lumy.core.MediaType
import com.hesier.lumy.data.SkipMode

internal class SkipPromptVisibilityTest(private val instrumentation: Instrumentation) {
    fun runAll(): String {
        for (type in MarkerType.entries) checkMarker(type)
        return "Intro and credits prompt expiry, controls visibility, D-pad focus and suppression passed"
    }

    private fun checkMarker(type: MarkerType) {
        val fixture = FeaturePlaybackFixture(instrumentation)
        try {
            fixture.open()
            with(fixture) {
                val overlays = main { activity.readPlaybackField("overlays") as PlayerOverlayController }
                val controls = main { activity.readPlaybackField("controls") as PlayerControls }
                val detail = MediaDetail(
                    MediaItem("first", MediaType.EPISODE, "first", durationMs = 20_000),
                    markers = listOf(Marker(type, 0, 20_000)),
                )
                val server = main { activity.readPlaybackField("server") as MediaServer }
                main {
                    player.pause()
                    overlays.reset()
                    controls.hide()
                    LumyApp.instance.settings.skipIntro = SkipMode.BUTTON
                    LumyApp.instance.settings.skipCredits = SkipMode.BUTTON
                    overlays.bind(server, detail)
                }
                await("initial skip prompt") { overlays.skipVisible }
                main { controls.show(PlayerControls.Focus.SEEK); controls.hide() }
                SystemClock.sleep(1_000)
                main { check(!overlays.skipVisible) { "Initial prompt survived closing controls before expiry: $type" } }
                main { overlays.reset(); overlays.bind(server, detail) }
                await("fresh skip prompt") { overlays.skipVisible }
                SystemClock.sleep(5_500)
                main { check(!overlays.skipVisible) { "Standalone prompt did not expire" } }
                main { controls.show(PlayerControls.Focus.SEEK) }
                main { check(overlays.skipVisible) { "Controls did not restore the prompt" } }
                // Keep controls open beyond the standalone prompt deadline.
                repeat(6) {
                    main { controls.scheduleHide() }
                    SystemClock.sleep(1_000)
                }
                main { check(overlays.skipVisible) { "Prompt expired while controls were open" } }
                instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_UP)
                main { check(overlays.skipHasFocus) { "Up did not select the prompt" } }
                main { controls.hide() }
                SystemClock.sleep(1_000)
                main { check(!overlays.skipVisible) { "Expired prompt returned after closing controls" } }
                main { controls.show(PlayerControls.Focus.SEEK) }
                main { check(overlays.skipVisible); controls.hide() }
                SystemClock.sleep(1_000)
                main { check(!overlays.skipVisible) { "Recalled prompt survived an early controls close" } }
            }
        } finally {
            fixture.close()
        }
    }
}
