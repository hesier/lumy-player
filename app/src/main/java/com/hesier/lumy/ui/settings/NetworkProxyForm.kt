package com.hesier.lumy.ui.settings

import android.app.Dialog
import android.os.Bundle
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.lifecycleScope
import com.hesier.lumy.LumyApp
import com.hesier.lumy.R
import com.hesier.lumy.data.ServerProxy
import com.hesier.lumy.databinding.ViewNetworkProxyFormBinding
import com.hesier.lumy.net.HttpProxyAddress
import com.hesier.lumy.net.NetworkProxyConfig
import com.hesier.lumy.net.ProxyLogin
import com.hesier.lumy.net.ProxyType
import com.hesier.lumy.ui.ThemedActivity
import com.hesier.lumy.ui.widget.attempt
import com.hesier.lumy.ui.widget.enableDpadNavigation
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

internal class NetworkProxyForm(
    private val activity: ThemedActivity,
    private val initial: ServerProxy,
    private val testConnection: (suspend (ServerProxy) -> Boolean)? = null,
    private val onSave: (ServerProxy) -> Unit,
) : Dialog(activity, R.style.Theme_Lumy_Panel) {
    private lateinit var binding: ViewNetworkProxyFormBinding
    private var testJob: Job? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ViewNetworkProxyFormBinding.inflate(LayoutInflater.from(context))
        setContentView(binding.root)
        window?.apply {
            setLayout((440 * context.resources.displayMetrics.density).toInt(), WindowManager.LayoutParams.MATCH_PARENT)
            setGravity(Gravity.END)
            setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_HIDDEN or WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        }
        populate()
        with(binding) {
            listOf(host, port, username, password).forEach { field ->
                field.doAfterTextChanged { invalidateTest() }
            }
        }
        setupNavigation()
        binding.save.setOnClickListener { save() }
        binding.password.setOnEditorActionListener { _, action, _ ->
            if (action != EditorInfo.IME_ACTION_DONE) false else {
                save()
                true
            }
        }
        binding.testConnection.setOnClickListener { test() }
        binding.proxyEnabled.setOnCheckedChangeListener { _, _ -> updateFields() }
        binding.auth.setOnCheckedChangeListener { _, _ -> updateFields() }
        updateFields()
        binding.proxyEnabled.requestFocus()
    }

    private fun populate() = with(binding) {
        val config = initial.config
        val recent = LumyApp.instance.settings.recentServerProxy
        val address = config?.address ?: recent?.address
        title.setText(R.string.server_proxy_title)
        proxyEnabled.isChecked = initial.enabled
        host.setText(address?.host)
        port.setText(address?.port?.toString())
        username.setText(config?.username)
        password.setText(config?.password)
        protocol.check(when (config?.type ?: recent?.type) {
            ProxyType.HTTPS -> protocolHttps.id
            ProxyType.SOCKS5 -> protocolSocks.id
            else -> protocolHttp.id
        })
        auth.isChecked = config?.username != null
    }

    private fun setupNavigation() = with(binding) {
        listOf(host, port, username, password).forEach { field ->
            field.enableDpadNavigation { direction ->
                when (direction) {
                    View.FOCUS_UP -> field.focusSearch(View.FOCUS_UP)
                    View.FOCUS_DOWN -> field.focusSearch(View.FOCUS_DOWN)
                    else -> null
                }
            }
        }
        val choices = listOf(protocolHttp, protocolHttps, protocolSocks)
        choices.forEachIndexed { i, choice ->
            choice.nextFocusUpId = proxyEnabled.id
            choice.nextFocusDownId = host.id
            choice.nextFocusLeftId = choices.getOrElse(i - 1) { choice }.id
            choice.nextFocusRightId = choices.getOrElse(i + 1) { choice }.id
        }
        protocol.setOnCheckedChangeListener { _, _ -> invalidateTest(); updateProtocolFocus() }
        host.nextFocusDownId = port.id
        port.nextFocusUpId = host.id
        port.nextFocusDownId = auth.id
        auth.nextFocusUpId = port.id
        username.nextFocusUpId = auth.id
        username.nextFocusDownId = password.id
        password.nextFocusUpId = username.id
        password.nextFocusDownId = save.id
        testConnection.nextFocusLeftId = save.id
    }

    private fun updateProtocolFocus() = with(binding) {
        val selected = protocol.checkedRadioButtonId
        proxyEnabled.nextFocusDownId = if (proxyEnabled.isChecked) selected else save.id
        host.nextFocusUpId = selected
    }

    private fun updateFields() = with(binding) {
        val enabled = proxyEnabled.isChecked
        val showLogin = enabled && auth.isChecked
        listOf(protocol, host, port, auth).forEach { it.isVisible = enabled }
        username.isVisible = showLogin
        password.isVisible = showLogin

        testConnection.isVisible = enabled && this@NetworkProxyForm.testConnection != null
        val lastField = when {
            showLogin -> password
            enabled -> auth
            else -> proxyEnabled
        }
        auth.nextFocusDownId = if (showLogin) username.id else save.id
        save.nextFocusUpId = lastField.id
        save.nextFocusRightId = if (testConnection.isVisible) testConnection.id else save.id
        testConnection.nextFocusUpId = lastField.id
        updateProtocolFocus()
        invalidateTest()
    }

    private fun invalidateTest() {
        testJob?.cancel()
        binding.error.isVisible = false
    }

    private fun save() {
        val policy = readPolicy() ?: return
        dismiss()
        onSave(policy)
    }

    private fun readPolicy(): ServerProxy? = with(binding) {
        val enabled = proxyEnabled.isChecked
        val type = when (protocol.checkedRadioButtonId) {
            protocolHttps.id -> ProxyType.HTTPS
            protocolSocks.id -> ProxyType.SOCKS5
            else -> ProxyType.HTTP
        }
        val address = port.text.toString().toIntOrNull()?.let { HttpProxyAddress.of(host.text.toString(), it) }
        if (address == null) return if (enabled) invalid(R.string.http_proxy_invalid) else ServerProxy(config = initial.config)
        val login = if (auth.isChecked) ProxyLogin.create(type, username.text.toString(), password.text.toString()) else null
        if (auth.isChecked && login == null) {
            if (!enabled) return ServerProxy(config = initial.config)
            return invalid(if (type == ProxyType.SOCKS5) R.string.proxy_invalid_socks_login else R.string.proxy_invalid_http_login)
        }
        ServerProxy(enabled, NetworkProxyConfig(type, address, login))
    }

    private fun test() {
        val probe = testConnection ?: return
        if (!binding.proxyEnabled.isChecked || testJob?.isActive == true) return
        val policy = readPolicy() ?: return
        showStatus(R.string.http_proxy_testing)
        testJob = activity.lifecycleScope.launch {
            val ok = attempt { probe(policy) }.getOrDefault(false)
            if (isActive) showStatus(if (ok) R.string.http_proxy_test_passed else R.string.http_proxy_test_failed)
        }
    }

    private fun invalid(message: Int): Nothing? {
        showStatus(message)
        return null
    }

    private fun showStatus(message: Int) {
        binding.error.setText(message)
        binding.error.isVisible = true
    }

    override fun onStop() {
        testJob?.cancel()
        super.onStop()
    }
}
