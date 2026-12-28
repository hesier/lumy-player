package com.hesier.lumy.ui.search

import android.content.Context
import android.util.Base64
import android.view.View
import com.hesier.lumy.LumyApp
import com.hesier.lumy.R
import com.hesier.lumy.core.Hub
import com.hesier.lumy.data.SavedServer
import com.hesier.lumy.databinding.FragmentSearchBinding
import com.hesier.lumy.plex.PlexAccount
import com.hesier.lumy.ui.label
import com.hesier.lumy.ui.widget.Option
import com.hesier.lumy.ui.widget.OptionsPanel
import com.hesier.lumy.ui.widget.displayTitle
import com.hesier.lumy.sourceStamp
import java.security.MessageDigest
import kotlinx.coroutines.CoroutineScope

/** Scope consent is tied to the saved accounts, including the active Plex Home member. */
internal class SearchSources(private val binding: FragmentSearchBinding, scope: CoroutineScope) {
    private val app = LumyApp.instance
    private val context: Context get() = binding.root.context
    private val currentId = app.currentEntry?.id.orEmpty()
    var entries = app.store.servers.sortedByDescending { it.id == currentId }
        private set
    private var identities = entries.map { it.sourceStamp() }.sorted()
    private var accounts = accountHash(identities)
    private var labels = buildLabels(entries)
    private val unlock = PlexSearchUnlock(context, scope)
    private var panel: OptionsPanel? = null
    private var statusPanel: OptionsPanel? = null
    var all = entries.size > 1 && app.settings.searchesAllServers(currentId, accounts)
        private set

    fun bind(onChange: () -> Unit) {
        if (entries.size < 2) return
        binding.phoneSearch.nextFocusLeftId = binding.searchScopeButton.id
        binding.searchScopeButton.apply {
            visibility = View.VISIBLE
            setText(scopeTitle())
            setOnClickListener { chooseScope(onChange) }
        }
    }

    private fun accountHash(stamps: List<String>): String = stamps.joinToString().let {
        Base64.encodeToString(MessageDigest.getInstance("SHA-256").digest(it.toByteArray()), Base64.NO_WRAP)
    }

    private fun buildLabels(list: List<SavedServer>): Map<String, String> = list.associate { entry ->
        val account = entry.plexHome?.userName ?: entry.userName
        val name = listOfNotNull(entry.displayName, entry.kind.label(context), account).joinToString(" · ")
        entry.id to name
    }

    /** Refresh cached source metadata and keep multi-server consent after an in-place re-login. */
    fun refreshEntries() {
        entries = app.store.servers.sortedByDescending { it.id == currentId }
        identities = entries.map { it.sourceStamp() }.sorted()
        accounts = accountHash(identities)
        labels = buildLabels(entries)
        if (all) app.settings.setSearchScope(currentId, accounts)
    }

    private fun title(entry: SavedServer): String {
        val label = labels.getValue(entry.id)
        return if (labels.values.count { it == label } == 1) label else "$label · ${entries.indexOf(entry) + 1}"
    }

    private fun scopeTitle() = if (all) R.string.search_all_servers else R.string.search_current_server

    private fun chooseScope(onChange: () -> Unit) {
        val allServersIndex = 1
        val options = listOf(
            Option(context.getString(R.string.search_current_server), title(entries.first()), !all),
            Option(context.getString(R.string.search_all_servers), entries.joinToString("\n", transform = ::title), all),
        )
        panel = OptionsPanel(
            context, context.getString(R.string.search_scope_title), options,
            hint = context.getString(R.string.search_scope_notice),
        ) { position ->
            val selected = position == allServersIndex
            if (all != selected && app.store.servers.map { it.sourceStamp() }.sorted() == identities) {
                all = selected
                app.settings.setSearchScope(currentId, accounts.takeIf { all })
                binding.searchScopeButton.setText(scopeTitle())
                onChange()
            }
        }.withMultilineDetail(allServersIndex).also { it.show() }
    }

    fun close() {
        unlock.close()
        statusPanel?.dismiss()
        statusPanel = null
        panel?.dismiss()
        panel = null
    }

    private fun plexAccount(entry: SavedServer) = app.serverNetwork(entry.id)?.plexAccount ?: app.plexAccount

    fun showStatus(
        coordinator: SearchCoordinator,
        onJump: (SearchCoordinator.Slot) -> Unit,
        onRelogin: (SearchCoordinator.Slot) -> Unit = {},
        accountFor: (SavedServer) -> PlexAccount = ::plexAccount,
    ) {
        unlock.close()
        val slots = coordinator.slots
        val options = slots.map { Option(title(it.entry), context.getString(it.status)) }
        statusPanel = OptionsPanel(context, context.getString(R.string.search_sources), options) {
            val slot = slots[it]
            when {
                slot.canUnlock -> unlock.start(slot.entry, accountFor(slot.entry)) { coordinator.retry(slot) }
                slot.canRelogin -> onRelogin(slot)
                slot.retryable -> coordinator.retry(slot)
                else -> onJump(slot)
            }
        }.withSelectionFilter { index ->
            val slot = slots[index]
            !slot.pending && (slot.canUnlock || slot.canRelogin || slot.retryable || slot.rows.isNotEmpty())
        }.also { it.show() }
    }

    fun renderStatus(slots: List<SearchCoordinator.Slot>, query: String) {
        statusPanel?.takeIf { it.isShowing }?.updateDetails(slots.map { context.getString(it.status) })
        val completed = slots.count { !it.pending }
        val unavailable = slots.count { it.error != null }
        val noRows = slots.all { it.rows.isEmpty() }
        binding.searchStatus.text = if (unavailable > 0) {
            context.getString(R.string.search_status_error, completed, slots.size, unavailable)
        } else {
            context.getString(R.string.search_status, completed, slots.size)
        }
        binding.searchStatus.visibility = View.VISIBLE
        binding.progress.visibility = if (noRows && completed < slots.size) View.VISIBLE else View.GONE
        binding.empty.visibility = if (noRows && completed == slots.size) View.VISIBLE else View.GONE
        binding.empty.text = if (unavailable > 0) context.getString(R.string.search_unavailable)
        else context.getString(R.string.search_empty, query)
    }

    fun rows(slots: List<SearchCoordinator.Slot>): List<Hub> = slots.flatMap { slot ->
        slot.rows.map { hub ->
            hub.copy(
                id = "${slot.key}:${hub.id}",
                title = "${title(slot.entry)} · ${hub.displayTitle(context)}",
                label = null,
            )
        }
    }
}
