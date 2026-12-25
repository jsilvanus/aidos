package dev.aidos.git

import dev.aidos.http.EgressSecurityPolicy
import dev.aidos.http.EgressValidationResult
import dev.aidos.kernel.CapabilityScope
import org.eclipse.jgit.transport.http.HttpConnection
import org.eclipse.jgit.transport.http.HttpConnectionFactory
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.Closeable
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.security.KeyManagementException
import java.security.NoSuchAlgorithmException
import java.security.SecureRandom
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.KeyManager
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManager
import javax.net.ssl.HostnameVerifier

internal class ValidatingHttpConnectionFactory(
    private val policy: EgressSecurityPolicy,
    private val scope: CapabilityScope.Network,
    private val httpsOnly: Boolean,
) : HttpConnectionFactory {
    private val connections = ConcurrentHashMap.newKeySet<ValidatingHttpConnection>()
    private val cancelled = AtomicBoolean(false)

    override fun create(url: URL): HttpConnection = create(url, Proxy.NO_PROXY)

    override fun create(url: URL, proxy: Proxy): HttpConnection {
        if (cancelled.get()) throw IOException("Clone transport was cancelled")
        if (proxy.type() != Proxy.Type.DIRECT) {
            throw IOException("Proxy transport is not permitted for project clones")
        }
        if (url.userInfo != null) {
            throw IOException("Credentials in repository URLs are not permitted")
        }
        if (httpsOnly && !url.protocol.equals("https", ignoreCase = true)) {
            throw IOException("Only HTTPS repository URLs are permitted")
        }
        val validation = policy.validateDestination(
            url.toExternalForm(),
            scope,
        )
        val allowed = validation as? EgressValidationResult.Allowed
            ?: throw IOException("Repository transport destination is not permitted")
        val connection = url.openConnection(Proxy.NO_PROXY) as HttpURLConnection
        connection.instanceFollowRedirects = false
        if (connection is HttpsURLConnection) {
            connection.sslSocketFactory = PinnedSslSocketFactory(
                delegate = HttpsURLConnection.getDefaultSSLSocketFactory(),
                host = allowed.uri.host,
                addresses = allowed.resolvedAddresses,
            )
        }
        return ValidatingHttpConnection(connection, allowed.resolvedAddresses, allowed.uri.host).also {
            connections += it
            if (cancelled.get()) {
                it.disconnect()
                connections -= it
                throw IOException("Clone transport was cancelled")
            }
        }
    }

    fun cancel() {
        cancelled.set(true)
        connections.forEach(ValidatingHttpConnection::disconnect)
    }
}

private class ValidatingHttpConnection(
    private val connection: HttpURLConnection,
    private val addresses: List<InetAddress>,
    private val host: String,
) : HttpConnection {
    private val activeStreams = ConcurrentHashMap.newKeySet<Closeable>()

    override fun getResponseCode(): Int = connection.responseCode
    override fun getURL(): URL = connection.url
    override fun getResponseMessage(): String? = connection.responseMessage
    override fun getHeaderFields(): MutableMap<String, MutableList<String>> =
        connection.headerFields.mapValues { it.value.toMutableList() }.toMutableMap()
    override fun setRequestProperty(name: String, value: String) = connection.setRequestProperty(name, value)
    override fun setRequestMethod(method: String) {
        connection.requestMethod = method
    }
    override fun setUseCaches(useCaches: Boolean) {
        connection.useCaches = useCaches
    }
    override fun setConnectTimeout(timeout: Int) {
        connection.connectTimeout = timeout
    }
    override fun setReadTimeout(timeout: Int) {
        connection.readTimeout = timeout
    }
    override fun getContentType(): String? = connection.contentType
    override fun getInputStream(): InputStream = connection.inputStream.also {
        activeStreams += it
    }
    override fun getHeaderField(name: String): String? = connection.getHeaderField(name)
    override fun getHeaderFields(name: String): MutableList<String> =
        connection.headerFields.entries
            .firstOrNull { it.key.equals(name, ignoreCase = true) }
            ?.value
            .orEmpty()
            .toMutableList()
    override fun getContentLength(): Int = connection.contentLength
    override fun setInstanceFollowRedirects(followRedirects: Boolean) {
        connection.instanceFollowRedirects = false
    }
    override fun setDoOutput(doOutput: Boolean) {
        connection.doOutput = doOutput
    }
    override fun setFixedLengthStreamingMode(length: Int) = connection.setFixedLengthStreamingMode(length)
    override fun getOutputStream(): OutputStream = connection.outputStream.also {
        activeStreams += it
    }
    override fun setChunkedStreamingMode(chunkLength: Int) = connection.setChunkedStreamingMode(chunkLength)
    override fun getRequestMethod(): String = connection.requestMethod
    override fun usingProxy(): Boolean = connection.usingProxy()
    override fun connect() = connection.connect()

    @Throws(NoSuchAlgorithmException::class, KeyManagementException::class)
    override fun configure(
        keyManagers: Array<out KeyManager>?,
        trustManagers: Array<out TrustManager>?,
        random: SecureRandom?,
    ) {
        val https = connection as? HttpsURLConnection ?: return
        val context = SSLContext.getInstance("TLS")
        context.init(keyManagers, trustManagers, random)
        https.sslSocketFactory = PinnedSslSocketFactory(context.socketFactory, host, addresses)
    }

    @Throws(NoSuchAlgorithmException::class, KeyManagementException::class)
    override fun setHostnameVerifier(verifier: HostnameVerifier) {
        (connection as? HttpsURLConnection)?.hostnameVerifier = verifier
    }

    fun disconnect() {
        activeStreams.forEach { runCatching { it.close() } }
        connection.disconnect()
    }
}

private class PinnedSslSocketFactory(
    private val delegate: SSLSocketFactory,
    private val host: String,
    private val addresses: List<InetAddress>,
) : SSLSocketFactory() {
    override fun getDefaultCipherSuites(): Array<String> = delegate.defaultCipherSuites
    override fun getSupportedCipherSuites(): Array<String> = delegate.supportedCipherSuites

    override fun createSocket(): Socket =
        throw IOException("Unbound TLS sockets are not permitted for project clones")

    override fun createSocket(host: String, port: Int): Socket =
        if (host.equals(this.host, ignoreCase = true)) connectPinned(port)
        else throw IOException("TLS hostname changed after destination validation")

    override fun createSocket(host: String, port: Int, localHost: InetAddress, localPort: Int): Socket =
        if (host.equals(this.host, ignoreCase = true)) connectPinned(port, localHost, localPort)
        else throw IOException("TLS hostname changed after destination validation")

    override fun createSocket(address: InetAddress, port: Int): Socket {
        if (addresses.none(address::equals)) throw IOException("Unvalidated TLS destination")
        return connectPinned(port)
    }

    override fun createSocket(
        address: InetAddress,
        port: Int,
        localAddress: InetAddress,
        localPort: Int,
    ): Socket {
        if (addresses.none(address::equals)) throw IOException("Unvalidated TLS destination")
        return connectPinned(port, localAddress, localPort)
    }

    override fun createSocket(socket: Socket, host: String, port: Int, autoClose: Boolean): Socket =
        if (host.equals(this.host, ignoreCase = true)) {
            delegate.createSocket(socket, host, port, autoClose)
        } else {
            socket.close()
            throw IOException("TLS hostname changed after destination validation")
        }

    private fun connectPinned(
        port: Int,
        localAddress: InetAddress? = null,
        localPort: Int = 0,
    ): SSLSocket {
        var failure: IOException? = null
        for (address in addresses) {
            val raw = Socket()
            try {
                if (localAddress != null) raw.bind(InetSocketAddress(localAddress, localPort))
                raw.connect(InetSocketAddress(address, port), CONNECT_TIMEOUT_MILLIS)
                return delegate.createSocket(raw, host, port, true) as SSLSocket
            } catch (t: Throwable) {
                runCatching { raw.close() }
                if (t is IOException) failure = t else throw t
            }
        }
        throw failure ?: IOException("No validated TLS destination connected")
    }

    companion object {
        private const val CONNECT_TIMEOUT_MILLIS = 15_000
    }
}
