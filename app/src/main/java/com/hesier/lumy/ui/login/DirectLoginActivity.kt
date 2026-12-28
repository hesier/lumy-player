package com.hesier.lumy.ui.login

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.app.AlertDialog
import androidx.core.widget.doAfterTextChanged
import android.view.View
import android.view.inputmethod.EditorInfo
import com.hesier.lumy.ui.ThemedActivity
import androidx.lifecycle.lifecycleScope
import com.hesier.lumy.core.HttpStatusException
import com.hesier.lumy.core.ServerKind
import com.hesier.lumy.core.ServerSession
import com.hesier.lumy.fnos.FnOsConnector
import com.hesier.lumy.jellyfin.JellyfinConnector
import com.hesier.lumy.jellyfin.QuickConnectException
import com.hesier.lumy.LumyApp
import com.hesier.lumy.R
import com.hesier.lumy.databinding.ActivityDirectLoginBinding
import com.hesier.lumy.data.ServerProxy
import com.hesier.lumy.ui.settings.NetworkProxyForm
import com.hesier.lumy.ui.settings.summary
import com.hesier.lumy.ui.home.HomeActivity
import com.hesier.lumy.ui.label
import com.hesier.lumy.ui.widget.attempt
import com.hesier.lumy.ui.widget.enableDpadNavigation
import com.hesier.lumy.ui.widget.readableMessage
import kotlinx.coroutines.launch
import kotlinx.coroutines.Job

/**
 * Jellyfin / Emby：输入地址、用户名、密码登录。
 * 先探测地址（顺便确认实际是哪种服务器），再用用户名密码换 token。
 */
class DirectLoginActivity : ThemedActivity() {

    private lateinit var binding: ActivityDirectLoginBinding
    private val app get() = LumyApp.instance
    private var busy = false
    private var quickJob: Job? = null
    private var quickDialog: AlertDialog? = null
    private var quickServer: JellyfinConnector.Server? = null
    private var phoneInput: PhoneInputPanel? = null
    private val kind by lazy {
        runCatching { ServerKind.valueOf(intent.getStringExtra(EXTRA_KIND)!!) }.getOrDefault(ServerKind.JELLYFIN)
    }
    private val replaceId get() = intent.getStringExtra(EXTRA_REPLACE_ID)
    private val keepCurrent get() = intent.getBooleanExtra(EXTRA_KEEP_CURRENT, false)

    private var proxyDraft: ServerProxyDraft? = null
    private val jellyfinConnector get() = proxyDraft?.network?.jellyfinConnector
        ?: app.serverNetwork(replaceId)?.jellyfinConnector ?: app.jellyfinConnector
    private val fnosConnector get() = proxyDraft?.network?.fnosConnector
        ?: app.serverNetwork(replaceId)?.fnosConnector ?: app.fnosConnector

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        proxyDraft = ServerProxyDraft.resolve(this)
        if (isFinishing) return
        binding = ActivityDirectLoginBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.title.text = getString(R.string.direct_login_title, kind.label(this))
        if (kind == ServerKind.FNOS) {
            binding.title.maxLines = 2
            binding.hint.setText(R.string.direct_login_fnos_hint)
            binding.address.setHint(R.string.direct_login_fnos_address_hint)
        } else if (kind == ServerKind.JELLYFIN) {
            binding.hint.setText(R.string.direct_login_jellyfin_hint)
        }
        setupQuickConnect()
        setupInputNavigation()
        binding.name.setOnEditorActionListener { _, action, _ ->
            if (action == EditorInfo.IME_ACTION_DONE) connect()
            false
        }
        binding.connect.setOnClickListener { connect() }
        binding.proxy.text = proxyPolicy().summary(this)
        binding.proxy.setOnClickListener { openProxy() }
        phoneInput = PhoneInputPanel(this, kind) { input ->
            if (busy) return@PhoneInputPanel
            binding.address.setText(input.address)
            binding.username.setText(input.username)
            binding.password.setText(input.password)
            binding.name.setText(input.name)
            input.proxy?.let { proxy ->
                val config = proxy.config
                applyProxy(if (config != null) ServerProxy(true, config) else ServerProxy(config = proxyPolicy().config))
            }
            showStatus(getString(R.string.phone_input_received), binding.connect)
        }
        binding.phoneInput.refresh.setOnClickListener {
            if (!busy) phoneInput?.start(binding.phoneInput)
        }
        val existing = replaceId?.let { id -> app.store.servers.firstOrNull { it.id == id } }
        if (existing != null) {
            binding.address.setText(existing.session.baseUrl)
            binding.username.setText(existing.userName.orEmpty())
            binding.name.setText(existing.customName.orEmpty())
            val focusTarget = if (existing.userName.isNullOrBlank()) binding.username else binding.password
            focusTarget.requestFocus()
        } else {
            binding.address.requestFocus()
        }
    }

    private fun proxyPolicy(): ServerProxy = proxyDraft?.policy
        ?: replaceId?.let { app.settings.serverProxy(it) } ?: ServerProxy()

    private fun openProxy() {
        if (busy) return
        NetworkProxyForm(this, proxyPolicy()) { policy ->
            applyProxy(policy)
            binding.connect.requestFocus()
        }.show()
    }

    private fun applyProxy(policy: ServerProxy) {
        proxyDraft = ServerProxyDraft.save(this, policy)
        quickServer = null
        binding.proxy.text = policy.summary(this)
    }

    private fun setupInputNavigation() {
        val fields = listOf(binding.address, binding.username, binding.password, binding.name)
        val hasQuick = kind == ServerKind.JELLYFIN
        fields.forEachIndexed { index, field ->
            field.enableDpadNavigation { direction ->
                when (direction) {
                    View.FOCUS_UP -> fields.getOrNull(index - 1)
                    View.FOCUS_DOWN -> fields.getOrNull(index + 1) ?: binding.connect
                    View.FOCUS_LEFT -> if (hasQuick && index == 0) binding.quickConnect else binding.phoneInput.refresh
                    else -> null
                }
            }
        }
        binding.phoneInput.refresh.apply {
            nextFocusRightId = R.id.address
            nextFocusLeftId = R.id.refresh
            nextFocusUpId = if (hasQuick) R.id.quick_connect else R.id.refresh
            nextFocusDownId = R.id.refresh
        }
        if (hasQuick) {
            binding.quickConnect.apply {
                nextFocusUpId = R.id.quick_connect
                nextFocusDownId = R.id.refresh
                nextFocusLeftId = R.id.quick_connect
                nextFocusRightId = R.id.address
            }
        }
        binding.connect.nextFocusUpId = R.id.name
        binding.connect.nextFocusLeftId = R.id.refresh
        binding.connect.nextFocusRightId = R.id.proxy
        binding.proxy.nextFocusLeftId = R.id.connect
        binding.proxy.nextFocusUpId = R.id.name
        binding.proxy.nextFocusRightId = R.id.proxy
        binding.proxy.nextFocusDownId = R.id.proxy
        binding.connect.nextFocusDownId = R.id.connect
    }

    override fun onStart() {
        super.onStart()
        phoneInput?.start(binding.phoneInput)
    }

    override fun onStop() {
        phoneInput?.close()
        quickJob?.cancel()
        quickDialog?.dismiss()
        quickDialog = null
        super.onStop()
    }

    private fun setupQuickConnect() {
        if (kind != ServerKind.JELLYFIN) {
            binding.quickConnect.visibility = View.GONE
            return
        }
        binding.quickConnect.visibility = View.VISIBLE
        binding.address.doAfterTextChanged {
            quickServer = null
        }
        binding.quickConnect.setOnClickListener {
            if (!busy) startQuickConnect()
        }
    }

    private fun startQuickConnect() {
        val address = binding.address.text.toString().trim()
        val normalized = JellyfinConnector.normalizeAddress(address)
        if (normalized == null) {
            showStatus(getString(R.string.direct_login_bad_address), binding.address)
            binding.address.requestFocus()
            return
        }
        busy = true
        setQuickFieldsEnabled(false)
        phoneInput?.close()
        binding.progress.visibility = View.VISIBLE
        showStatus(getString(R.string.direct_login_probing), null)
        quickJob = lifecycleScope.launch {
            try {
                val server = quickServer ?: jellyfinConnector.probe(normalized)
                if (server.kind != ServerKind.JELLYFIN) {
                    showStatus(getString(R.string.quick_connect_jellyfin_only), binding.connect)
                    return@launch
                }
                quickServer = server
                pairQuickConnect(server)
            } catch (error: kotlinx.coroutines.CancellationException) {
                throw error
            } catch (error: Exception) {
                val message = when ((error as? QuickConnectException)?.reason) {
                    QuickConnectException.Reason.DISABLED -> getString(R.string.quick_connect_disabled)
                    QuickConnectException.Reason.EXPIRED -> getString(R.string.quick_connect_expired)
                    null -> getString(R.string.direct_login_failed, error.readableMessage())
                }
                showStatus(message, binding.quickConnect)
            } finally {
                quickDialog?.dismiss()
                quickDialog = null
                busy = false
                setQuickFieldsEnabled(true)
                binding.progress.visibility = View.GONE
                if (lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)) {
                    phoneInput?.start(binding.phoneInput)
                }
            }
        }
    }

    private fun setQuickFieldsEnabled(enabled: Boolean) {
        listOf(binding.address, binding.username, binding.password, binding.name).forEach { it.isEnabled = enabled }
    }

    private suspend fun pairQuickConnect(server: JellyfinConnector.Server) {
        val connector = jellyfinConnector.quickConnect(server)
        val pairing = connector.initiate()
        quickDialog = AlertDialog.Builder(this)
            .setTitle(R.string.quick_connect_login)
            .setMessage(getString(R.string.quick_connect_code, pairing.code))
            .setNegativeButton(R.string.quick_connect_cancel) { _, _ -> quickJob?.cancel() }
            .setOnCancelListener { quickJob?.cancel() }
            .show()
        val login = connector.awaitLogin(pairing)
        completeLogin(login.session, login.username)
    }

    private fun completeLogin(session: ServerSession, username: String?) {
        val targetId = replaceId
        val customName = binding.name.text.toString()
        if (targetId != null) {
            app.replaceServerWithProxy(
                targetId, session, accountToken = null, plexHome = null, proxyDraft = proxyDraft,
                userName = username, customName = customName, keepCustomName = false, switch = !keepCurrent,
            )
            if (keepCurrent) {
                setResult(RESULT_OK)
                finish()
                return
            }
        } else {
            app.addServerWithProxy(session, userName = username, customName = customName, proxyDraft = proxyDraft)
        }
        HomeActivity.restart(this)
        finish()
    }

    private fun connect() {
        if (busy) return
        val address = binding.address.text.toString()
        val username = binding.username.text.toString().trim()
        val password = binding.password.text.toString()
        val normalized = if (kind == ServerKind.FNOS) FnOsConnector.normalizeAddress(address)
            else JellyfinConnector.normalizeAddress(address)
        if (normalized == null) return showStatus(getString(R.string.direct_login_bad_address), binding.address)
        if (username.isEmpty()) return showStatus(getString(R.string.direct_login_need_username), binding.username)

        busy = true
        phoneInput?.close()
        binding.progress.visibility = View.VISIBLE
        showStatus(getString(R.string.direct_login_probing), null)
        lifecycleScope.launch {
            val result = run {
                val server = attempt { probe(address) }.getOrElse {
                    return@run getString(R.string.direct_login_unreachable, it.readableMessage()) to binding.address
                }
                // 用户可能在地址栏里只写了 IP，显示补全后的地址，方便确认
                binding.address.setText(server.baseUrl)
                showStatus(getString(R.string.direct_login_signing_in, server.name.ifBlank { server.baseUrl }), null)
                val session = attempt { server.signIn(username, password) }.getOrElse {
                    val wrong = it is HttpStatusException && (it.code == 401 || it.code == 403)
                    return@run getString(if (wrong) R.string.direct_login_wrong_password else R.string.direct_login_failed, it.readableMessage()) to
                        if (wrong) binding.password else binding.connect
                }
                completeLogin(session, username)
                null
            }
            busy = false
            binding.progress.visibility = View.GONE
            result?.let { (message, focus) ->
                phoneInput?.start(binding.phoneInput)
                showStatus(message, focus)
            }
        }
    }

    private suspend fun probe(address: String): LoginServer {
        val fnosAddress = if (kind == ServerKind.FNOS) address else {
            val server = jellyfinConnector.probe(address)
            if (server.kind != ServerKind.FNOS) {
                return LoginServer(server.baseUrl, server.info.serverName) { username, password ->
                    jellyfinConnector.signIn(server, username, password)
                }
            }
            server.baseUrl
        }
        val server = fnosConnector.probe(fnosAddress)
        // Preserve automatic detection when a different server type was selected.
        if (!server.info.operatingSystem.equals("fnOS", ignoreCase = true)) {
            val detected = jellyfinConnector.probe(server.baseUrl)
            return LoginServer(detected.baseUrl, detected.info.serverName) { username, password ->
                jellyfinConnector.signIn(detected, username, password)
            }
        }
        return LoginServer(server.baseUrl, server.info.serverName) { username, password ->
            fnosConnector.signIn(server, username, password)
        }
    }

    private data class LoginServer(
        val baseUrl: String,
        val name: String,
        val signIn: suspend (String, String) -> ServerSession,
    )

    private fun showStatus(text: String, focus: View?) {
        binding.status.visibility = View.VISIBLE
        binding.status.text = text
        focus?.requestFocus()
    }

    companion object {
        private const val EXTRA_KIND = "kind"
        private const val EXTRA_REPLACE_ID = "replace_id"
        private const val EXTRA_KEEP_CURRENT = "keep_current"

        fun intent(context: Context, kind: ServerKind, replaceId: String? = null, keepCurrent: Boolean = false): Intent =
            Intent(context, DirectLoginActivity::class.java)
                .putExtra(EXTRA_KIND, kind.name)
                .putExtra(EXTRA_REPLACE_ID, replaceId)
                .putExtra(EXTRA_KEEP_CURRENT, keepCurrent)
    }
}
