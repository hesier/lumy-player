package com.hesier.lumy.net

import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.Proxy
import java.net.Socket
import java.net.SocketAddress
import java.net.SocketException
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.SSLPeerUnverifiedException
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/** Exposes the encrypted proxy connection as the transport for OkHttp's HTTP or CONNECT exchange. */
internal class HttpsProxySocket(
    override val config: NetworkProxyConfig,
    private val factory: SSLSocketFactory,
    private val verifier: HostnameVerifier,
) : Socket(Proxy.NO_PROXY), ConfiguredProxySocket {
    private val tcp = Socket(Proxy.NO_PROXY)
    @Volatile private var tls: SSLSocket? = null

    override fun connect(endpoint: SocketAddress, timeout: Int) {
        if (tcp.isConnected) throw SocketException("HTTPS proxy socket already connected")
        val readTimeout = tcp.soTimeout
        try {
            tcp.connect(endpoint, timeout)
            tcp.soTimeout = listOf(timeout, readTimeout).filter { it > 0 }.minOrNull() ?: 0
            val address = config.address
            val session = (factory.createSocket(tcp, address.host, address.port, true) as SSLSocket)
                .also { tls = it }
            session.startHandshake()
            if (!verifier.verify(address.host, session.session)) {
                throw SSLPeerUnverifiedException("HTTPS proxy certificate does not match its hostname")
            }
            session.soTimeout = readTimeout
        } catch (error: Exception) {
            runCatching { close() }
            throw error
        }
    }

    override fun bind(bindpoint: SocketAddress?) = tcp.bind(bindpoint)
    override fun getInputStream(): InputStream = connectedTls().inputStream
    override fun getOutputStream(): OutputStream = connectedTls().outputStream
    override fun getInetAddress(): InetAddress? = tcp.inetAddress
    override fun getLocalAddress(): InetAddress = tcp.localAddress
    override fun getPort(): Int = tcp.port
    override fun getLocalPort(): Int = tcp.localPort
    override fun getRemoteSocketAddress(): SocketAddress? = tcp.remoteSocketAddress
    override fun getLocalSocketAddress(): SocketAddress? = tcp.localSocketAddress
    override fun isConnected(): Boolean = tls != null && tcp.isConnected
    override fun isBound(): Boolean = tcp.isBound
    override fun isClosed(): Boolean = tcp.isClosed
    override fun isInputShutdown(): Boolean = tcp.isInputShutdown
    override fun isOutputShutdown(): Boolean = tcp.isOutputShutdown
    override fun shutdownInput() = connectedTls().shutdownInput()
    override fun shutdownOutput() = connectedTls().shutdownOutput()
    override fun getSoTimeout(): Int = tls?.soTimeout ?: tcp.soTimeout
    override fun setSoTimeout(timeout: Int) { (tls ?: tcp).soTimeout = timeout }
    override fun getTcpNoDelay(): Boolean = tcp.tcpNoDelay
    override fun setTcpNoDelay(on: Boolean) { tcp.tcpNoDelay = on }
    override fun getReceiveBufferSize(): Int = tcp.receiveBufferSize
    override fun setReceiveBufferSize(size: Int) { tcp.receiveBufferSize = size }
    override fun getSendBufferSize(): Int = tcp.sendBufferSize
    override fun setSendBufferSize(size: Int) { tcp.sendBufferSize = size }

    override fun close() {
        // Closing TCP first also unblocks cancellation during the proxy handshake.
        try {
            tcp.close()
        } finally {
            tls?.close()
        }
    }

    private fun connectedTls(): SSLSocket = tls ?: throw SocketException("HTTPS proxy socket is disconnected")
}
