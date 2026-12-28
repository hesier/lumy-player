package com.hesier.lumy.ui.search

import com.hesier.lumy.MediaSourceSession
import com.hesier.lumy.R
import com.hesier.lumy.core.HttpStatusException
import com.hesier.lumy.core.Hub
import com.hesier.lumy.core.MediaServer
import com.hesier.lumy.data.SavedServer
import java.net.SocketTimeoutException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull

/** One snapshot per query. Result slots follow saved order, never completion order. */
internal class SearchCoordinator(
    parent: CoroutineScope,
    entries: List<SavedServer>,
    private val query: String,
    private val onUpdate: () -> Unit,
) {
    class Slot(var entry: SavedServer) {
        val key = "${entry.id.length}:${entry.id}"
        var source: MediaSourceSession? = null
        var boundServer: MediaServer? = null
        var observer: Job? = null
        var rows: List<Hub> = emptyList()
        var error: Int? = null
        var pending = true

        val canUnlock get() = error == R.string.search_locked && entry.plexHome != null
        val canRelogin get() = error == R.string.search_session_expired
        val retryable get() = error == R.string.search_failed_retry || error == R.string.search_timeout
        val status get() = when {
            pending -> R.string.search_pending
            canUnlock -> R.string.search_unlock
            rows.isEmpty() -> error ?: R.string.search_no_matches
            else -> R.string.search_has_results
        }
    }

    val slots = entries.map(::Slot)
    private val job = SupervisorJob(parent.coroutineContext[Job])
    private val scope = CoroutineScope(parent.coroutineContext + job)
    private val permits = Semaphore(MAX_IN_FLIGHT)

    fun start() {
        onUpdate()
        slots.forEach { load(it) }
    }

    fun cancel() = job.cancel()

    fun retry(slot: Slot) {
        if (job.isActive && (slot.retryable || slot.canUnlock)) {
            slot.error = null
            slot.pending = true
            onUpdate()
            load(slot)
        }
    }

    fun retryWithUpdatedEntry(slot: Slot, updated: SavedServer) {
        if (!job.isActive) return
        slot.entry = updated
        slot.observer?.cancel()
        slot.source = null
        slot.boundServer = null
        slot.error = null
        slot.pending = true
        onUpdate()
        load(slot)
    }

    fun sourceFor(server: MediaServer): MediaSourceSession? =
        slots.firstOrNull { it.boundServer === server }?.source?.takeIf { job.isActive && it.isValid() }

    fun refresh(server: MediaServer) {
        val source = sourceFor(server) ?: return
        val slot = slots.firstOrNull { it.source === source } ?: return
        if (!job.isActive || slot.pending) return
        slot.pending = true
        onUpdate()
        load(slot)
    }

    fun checkAccess() {
        val invalid = slots.filter { it.source?.isValid() == false }
        invalid.forEach { it.lock() }
        if (invalid.isNotEmpty()) onUpdate()
    }

    private fun Slot.lock() {
        observer?.cancel()
        source = null
        rows = emptyList()
        error = R.string.search_locked
    }

    private fun load(slot: Slot) {
        scope.launch {
            permits.withPermit {
                try {
                    fetch(slot)
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    slot.error = errorLabel(error)
                    slot.rows = emptyList()
                }
                ensureActive()
                slot.pending = false
                onUpdate()
            }
        }
    }

    private suspend fun fetch(slot: Slot) {
        val source = MediaSourceSession.forEntry(slot.entry) ?: return slot.lock()
        if (slot.source !== source) {
            slot.source = source
            slot.observer?.cancel()
            slot.boundServer = source.server
            slot.observer = scope.launch {
                source.changes.collect { server ->
                    if (slot.boundServer !== server) {
                        slot.boundServer = server
                        if (slot.rows.isNotEmpty()) onUpdate()
                    }
                }
            }
        }
        val rows = withTimeoutOrNull(REQUEST_TIMEOUT_MS) { source.withReconnect { it.search(query) } }
        if (slot.source !== source || !source.isValid()) return slot.lock()
        slot.error = if (rows == null) R.string.search_timeout else null
        slot.boundServer = source.server
        slot.rows = rows.orEmpty()
    }

    private fun errorLabel(error: Throwable): Int = when {
        error is SocketTimeoutException -> R.string.search_timeout
        error is HttpStatusException && error.code in listOf(401, 403) -> R.string.search_session_expired
        else -> R.string.search_failed_retry
    }

    private companion object {
        const val MAX_IN_FLIGHT = 3
        const val REQUEST_TIMEOUT_MS = 12_000L
    }
}
