package com.hesier.lumy.ui.settings

import androidx.lifecycle.lifecycleScope
import com.hesier.lumy.R
import com.hesier.lumy.data.Settings
import com.hesier.lumy.net.InvalidUpdateManifestException
import com.hesier.lumy.net.InvalidUpdateUrlException
import com.hesier.lumy.net.UpdateClient
import com.hesier.lumy.ui.settings.SettingsActivity.Row
import com.hesier.lumy.ui.widget.InputPanel
import com.hesier.lumy.ui.widget.TextPanel
import com.hesier.lumy.ui.widget.readableMessage
import com.hesier.lumy.update.AppUpdater
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.net.SocketTimeoutException
import java.net.UnknownHostException

internal class UpdateMirrorSettingsSection(
    private val activity: SettingsActivity,
    private val settings: Settings,
    private val render: () -> Unit,
) {
    private var testJob: Job? = null
    private var testSummary: String? = null

    fun rows(): List<Row> = with(activity) {
        val enabled = settings.useUpdateMirror
        val toggle = Row(
            getString(R.string.update_mirror),
            getString(if (enabled) R.string.on else R.string.off),
            getString(R.string.update_mirror_detail),
        ) {
            settings.useUpdateMirror = !enabled
            clearTest()
            render()
        }
        if (!enabled) return@with listOf(toggle)

        val address = Row(
            getString(R.string.update_mirror_url),
            addressSummary(settings.updateMirrorUrl),
            getString(R.string.update_mirror_url_detail),
        ) { editAddresses() }
        val test = Row(
            getString(R.string.update_mirror_test),
            if (testJob != null) getString(R.string.update_mirror_testing)
            else testSummary ?: getString(R.string.update_mirror_not_tested),
        ) { testMirrors() }
        listOf(toggle, address, test)
    }

    private fun editAddresses() = with(activity) {
        InputPanel(
            this, getString(R.string.update_mirror_url), settings.updateMirrorUrl,
            Settings.DEFAULT_UPDATE_MIRRORS, getString(R.string.server_rename_save),
        ) {
            settings.updateMirrorUrl = it
            clearTest()
            render()
        }.show()
    }

    private fun testMirrors(): Unit = with(activity) {
        if (testJob != null) return@with
        val addresses = settings.updateMirrorUrl
        val job = lifecycleScope.launch(start = CoroutineStart.LAZY) {
            val results = AppUpdater.testMirrors(addresses)
            testJob = null
            if (isFinishing || isDestroyed) return@launch
            testSummary = getString(R.string.update_mirror_test_summary, results.count { it.second.isSuccess }, results.size)
            render()
            val text = results.joinToString("\n\n") { (address, result) ->
                val status = result.fold(
                    onSuccess = { getString(R.string.update_mirror_test_available, it.versionName) },
                    onFailure = { errorLabel(it) },
                )
                "$address\n$status"
            }
            TextPanel(this@with, getString(R.string.update_mirror_test), text).show()
        }
        testJob = job
        render()
        job.start()
    }

    private fun clearTest() {
        testJob?.cancel()
        testJob = null
        testSummary = null
    }

    private fun addressSummary(addresses: String): String {
        val mirrors = UpdateClient.parseMirrors(addresses)
        return when (mirrors.size) {
            0 -> addresses
            1 -> mirrors.first()
            else -> "${mirrors.first()} (+${mirrors.size - 1})"
        }
    }

    private fun errorLabel(error: Throwable): String = with(activity) {
        when (error) {
            is UnknownHostException -> getString(R.string.update_mirror_test_dns)
            is SocketTimeoutException -> getString(R.string.update_mirror_test_timeout)
            is InvalidUpdateUrlException -> getString(R.string.update_mirror_test_invalid_url)
            is InvalidUpdateManifestException -> getString(R.string.update_mirror_test_invalid_manifest)
            else -> getString(R.string.update_mirror_test_failed, error.readableMessage())
        }
    }
}
