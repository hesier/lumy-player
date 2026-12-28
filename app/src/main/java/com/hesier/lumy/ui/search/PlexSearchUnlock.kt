package com.hesier.lumy.ui.search

import android.content.Context
import android.widget.Toast
import com.hesier.lumy.LumyApp
import com.hesier.lumy.R
import com.hesier.lumy.core.HttpStatusException
import com.hesier.lumy.data.SavedServer
import com.hesier.lumy.plex.PlexAccount
import com.hesier.lumy.sourceStamp
import com.hesier.lumy.ui.login.PlexHomePinPanel
import com.hesier.lumy.ui.widget.attempt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** Verify only the member named in the search scope. Never replace the active Home account. */
internal class PlexSearchUnlock(private val context: Context, private val scope: CoroutineScope) {
    private val app = LumyApp.instance
    private var task: Job? = null
    private var panel: PlexHomePinPanel? = null

    fun close() {
        task?.cancel()
        panel?.setOnDismissListener(null)
        panel?.dismiss()
        panel = null
    }

    fun start(entry: SavedServer, account: PlexAccount, onSuccess: () -> Unit) {
        close()
        val home = entry.plexHome ?: return
        val saved = app.store.servers.firstOrNull { it.id == entry.id }
        if (saved?.sourceStamp() != entry.sourceStamp()) return message(R.string.search_locked)
        task = scope.launch {
            val users = attempt { account.homeUsers(home.accountToken) }
                .getOrElse { return@launch message(it.errorMessage()) }
            val user = users.firstOrNull { it.id == home.userId }
                ?: return@launch message(R.string.plex_home_auth_error)
            fun submit(pin: String?) {
                task?.cancel()
                task = scope.launch {
                    // Home verification does not replace the saved media server credentials.
                    val result = attempt { account.switchHomeUser(home.accountToken, user.id, pin) }
                    finish(entry, result, pin != null, onSuccess)
                }
            }
            if (user.protected) {
                panel = PlexHomePinPanel(context, user.title, ::submit).apply {
                    setOnDismissListener { task?.cancel(); panel = null }
                    show()
                }
            } else submit(null)
        }
    }

    private fun finish(entry: SavedServer, result: Result<String>, withPin: Boolean, onSuccess: () -> Unit) {
        result.exceptionOrNull()?.let {
            val error = it.errorMessage(withPin)
            panel?.showError(error) ?: message(error)
            return
        }
        panel?.setOnDismissListener(null)
        panel?.dismiss()
        panel = null
        if (app.unlockSearchMember(entry)) onSuccess() else message(R.string.search_locked)
    }

    private fun Throwable.errorMessage(withPin: Boolean = false): Int = when {
        this !is HttpStatusException || code !in listOf(401, 403) -> R.string.plex_home_network_error
        withPin -> R.string.plex_home_pin_invalid
        else -> R.string.plex_home_auth_error
    }

    private fun message(id: Int) = Toast.makeText(context, id, Toast.LENGTH_SHORT).show()
}
