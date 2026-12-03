package com.hesier.lumy.net

import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.net.SocketAddress
import java.net.SocketException
import javax.net.SocketFactory
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.SSLSocketFactory

internal interface ConfiguredProxySocket {
    val config: NetworkProxyConfig
}

internal class ProxySocketFactory(
    private val tlsFactory: SSLSocketFactory?,
    private val proxyVerifier: HostnameVerifier,
    private val config: () -> NetworkProxyConfig?,
) : SocketFactory() {
    override fun createSocket(): Socket {
        val selected = config()
        return when (selected?.type) {
            ProxyType.SOCKS5 -> SocksProxySocket(selected)
            ProxyType.HTTPS -> HttpsProxySocket(
                selected, tlsFactory ?: throw SocketException("HTTPS proxy requires TLS support"), proxyVerifier,
            )
            else -> Socket(Proxy.NO_PROXY)
        }
    }

    override fun createSocket(host: String, port: Int): Socket =
        open(InetSocketAddress.createUnresolved(host, port))

    override fun createSocket(host: String, port: Int, localHost: InetAddress, localPort: Int): Socket =
        open(InetSocketAddress.createUnresolved(host, port), InetSocketAddress(localHost, localPort))

    override fun createSocket(host: InetAddress, port: Int): Socket = open(InetSocketAddress(host, port))

    override fun createSocket(host: InetAddress, port: Int, localHost: InetAddress, localPort: Int): Socket =
        open(InetSocketAddress(host, port), InetSocketAddress(localHost, localPort))

    private fun open(remote: InetSocketAddress, local: InetSocketAddress? = null): Socket {
        val socket = createSocket()
        try {
            if (local != null) socket.bind(local)
            socket.connect(if (socket is SocksProxySocket) remote else InetSocketAddress(remote.hostString, remote.port))
            return socket
        } catch (error: Exception) {
            runCatching { socket.close() }
            throw error
        }
    }
}

internal class SocksProxySocket(override val config: NetworkProxyConfig) :
    Socket(Proxy.NO_PROXY), ConfiguredProxySocket {
    override fun connect(endpoint: SocketAddress, timeout: Int) {
        val target = endpoint as InetSocketAddress
        val previousTimeout = soTimeout
        try {
            super.connect(InetSocketAddress(config.address.host, config.address.port), timeout)
            soTimeout = when {
                timeout == 0 -> previousTimeout
                previousTimeout == 0 -> timeout
                else -> minOf(previousTimeout, timeout)
            }
            val incoming = DataInputStream(getInputStream())
            val outgoing = DataOutputStream(getOutputStream())
            authenticate(incoming, outgoing)
            connectTarget(target, incoming, outgoing)
            soTimeout = previousTimeout
        } catch (error: Exception) {
            runCatching { close() }
            throw error
        }
    }

    private fun authenticate(incoming: DataInputStream, outgoing: DataOutputStream) {
        val login = config.login
        val method = if (login == null) NO_AUTH else USER_PASSWORD
        outgoing.write(byteArrayOf(SOCKS_VERSION, 1, method.toByte()))
        outgoing.flush()
        if (incoming.readUnsignedByte() != SOCKS_VERSION.toInt() || incoming.readUnsignedByte() != method) {
            throw SocketException("SOCKS5 proxy rejected the configured authentication method")
        }
        if (login == null) return
        outgoing.writeByte(1)
        outgoing.writeSized(login.username.toByteArray(Charsets.UTF_8))
        outgoing.writeSized(login.password.toByteArray(Charsets.UTF_8))
        outgoing.flush()
        if (incoming.readUnsignedByte() != 1 || incoming.readUnsignedByte() != 0) {
            throw SocketException("SOCKS5 proxy authentication failed")
        }
    }

    private fun connectTarget(target: InetSocketAddress, incoming: DataInputStream, outgoing: DataOutputStream) {
        outgoing.write(byteArrayOf(SOCKS_VERSION, 1, 0))
        val host = target.hostString
        if (':' in host) {
            val address = InetAddress.getByName(host).address
            outgoing.writeByte(if (address.size == 4) 1 else 4)
            outgoing.write(address)
        } else {
            outgoing.writeByte(DOMAIN.toInt())
            outgoing.writeSized(host.toByteArray(Charsets.US_ASCII))
        }
        outgoing.writeShort(target.port)
        outgoing.flush()

        if (incoming.readUnsignedByte() != SOCKS_VERSION.toInt() || incoming.readUnsignedByte() != 0 ||
            incoming.readUnsignedByte() != 0
        ) throw SocketException("SOCKS5 proxy could not connect to the destination")
        val size = when (incoming.readUnsignedByte()) {
            1 -> 4
            DOMAIN.toInt() -> incoming.readUnsignedByte()
            4 -> 16
            else -> throw SocketException("Invalid SOCKS5 reply address")
        }
        incoming.readFully(ByteArray(size + 2)) // Skip the bound address and port.
    }

    private fun DataOutputStream.writeSized(bytes: ByteArray) {
        if (bytes.size !in 1..255) throw SocketException("Invalid SOCKS5 field length")
        writeByte(bytes.size)
        write(bytes)
    }

    private companion object {
        const val SOCKS_VERSION: Byte = 5
        const val NO_AUTH = 0
        const val USER_PASSWORD = 2
        const val DOMAIN: Byte = 3
    }
}

internal class ProxyTlsSocketFactory(
    private val delegate: javax.net.ssl.SSLSocketFactory,
    private val onTunnel: (Socket, NetworkProxyConfig) -> Unit,
) : javax.net.ssl.SSLSocketFactory() {
    override fun getDefaultCipherSuites(): Array<String> = delegate.defaultCipherSuites
    override fun getSupportedCipherSuites(): Array<String> = delegate.supportedCipherSuites
    override fun createSocket(): Socket = delegate.createSocket()
    override fun createSocket(host: String, port: Int): Socket = delegate.createSocket(host, port)
    override fun createSocket(host: InetAddress, port: Int): Socket = delegate.createSocket(host, port)
    override fun createSocket(host: String, port: Int, localHost: InetAddress, localPort: Int): Socket =
        delegate.createSocket(host, port, localHost, localPort)
    override fun createSocket(host: InetAddress, port: Int, localHost: InetAddress, localPort: Int): Socket =
        delegate.createSocket(host, port, localHost, localPort)

    override fun createSocket(socket: Socket, host: String, port: Int, autoClose: Boolean): Socket {
        return delegate.createSocket(socket, host, port, autoClose).also { tls ->
            if (socket is ConfiguredProxySocket) onTunnel(tls, socket.config)
        }
    }
}
