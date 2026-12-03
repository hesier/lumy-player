package com.hesier.lumy.data

import com.hesier.lumy.net.HttpProxyAddress
import com.hesier.lumy.net.NetworkProxyConfig
import com.hesier.lumy.net.ProxyLogin
import com.hesier.lumy.net.ProxyType
import org.json.JSONObject

internal data class RecentServerProxy(val type: ProxyType, val address: HttpProxyAddress)

internal class ServerProxy(val enabled: Boolean = false, val config: NetworkProxyConfig? = null) {
    val activeConfig get() = config?.takeIf { enabled }

    fun encode(): String = JSONObject().put("enabled", enabled)
        .putOpt("type", config?.type?.name).putOpt("address", config?.address?.authority)
        .putOpt("username", config?.username).putOpt("password", config?.password).toString()
}
internal fun decodeNetworkProxy(stored: String): NetworkProxyConfig? = runCatching {
    val config = JSONObject(stored)
    val type = ProxyType.valueOf(config.getString("type"))
    val address = HttpProxyAddress.parse(config.getString("address")) ?: return null
    val login = if (config.has("username")) {
        ProxyLogin.create(type, config.getString("username"), config.getString("password")) ?: return null
    } else null
    NetworkProxyConfig(type, address, login)
}.getOrNull()
