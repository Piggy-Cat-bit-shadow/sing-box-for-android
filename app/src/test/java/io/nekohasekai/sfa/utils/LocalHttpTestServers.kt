package io.nekohasekai.sfa.utils

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.KeyStore
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

/** A real TCP HTTP origin (pure java.net) with an exact request counter. */
class CountingHttpServer(
    private val body: String = "DIRECT-BODY",
    private val status: Int = 200,
    requestedPort: Int = 0,
) : AutoCloseable {
    val requests = AtomicInteger()
    val userAgents = CopyOnWriteArrayList<String>()
    val requestLines = CopyOnWriteArrayList<String>()
    val authorizationHeaders = CopyOnWriteArrayList<String>()
    val proxyAuthorizationHeaders = CopyOnWriteArrayList<String>()

    /** When set, any path other than `.../final` gets a 302 pointing at this location. */
    @Volatile var redirectLocation: String? = null
    private val serverSocket = ServerSocket(requestedPort, 50, InetAddress.getByName("127.0.0.1"))
    private val pool = Executors.newCachedThreadPool()
    @Volatile private var closed = false
    private val acceptThread =
        Thread {
            while (!closed) {
                val socket =
                    try {
                        serverSocket.accept()
                    } catch (_: IOException) {
                        break
                    }
                pool.execute { handle(socket) }
            }
        }.apply {
            isDaemon = true
            start()
        }

    val port: Int get() = serverSocket.localPort
    val url: String get() = "http://127.0.0.1:$port/sub"

    private fun handle(socket: Socket) {
        socket.use { connection ->
            val input = BufferedInputStream(connection.getInputStream())
            val output = BufferedOutputStream(connection.getOutputStream())
            val requestLine = readLine(input) ?: return
            requestLines += requestLine
            val headers = LinkedHashMap<String, String>()
            while (true) {
                val line = readLine(input) ?: break
                if (line.isEmpty()) break
                val colon = line.indexOf(':')
                if (colon > 0) headers[line.substring(0, colon).trim().lowercase()] = line.substring(colon + 1).trim()
            }
            requests.incrementAndGet()
            headers["user-agent"]?.let { userAgents += it }
            headers["authorization"]?.let { authorizationHeaders += it }
            headers["proxy-authorization"]?.let { proxyAuthorizationHeaders += it }
            val target = requestLine.split(" ").getOrNull(1).orEmpty()
            val redirect = redirectLocation
            if (redirect != null && !target.endsWith("/final")) {
                output.write(
                    ("HTTP/1.1 302 Found\r\nLocation: $redirect\r\nContent-Length: 0\r\nConnection: close\r\n\r\n")
                        .toByteArray(),
                )
                output.flush()
                return
            }
            val bytes = body.toByteArray()
            val reason = if (status == 200) "OK" else "Test"
            output.write(
                ("HTTP/1.1 $status $reason\r\nContent-Type: text/plain\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n" +
                    body).toByteArray(),
            )
            output.flush()
        }
    }

    private fun readLine(input: BufferedInputStream): String? {
        val builder = StringBuilder()
        while (true) {
            val byte = input.read()
            if (byte == -1) return if (builder.isEmpty()) null else builder.toString()
            if (byte == '\n'.code) return builder.toString().trimEnd('\r')
            builder.append(byte.toChar())
        }
    }

    override fun close() {
        closed = true
        runCatching { serverSocket.close() }
        pool.shutdownNow()
    }
}

/**
 * A real TCP "test node exit" for the kernel's HTTP outbound: sing-box's http outbound sends
 * CONNECT host:port and then the tunnelled HTTP request. This small server answers the CONNECT
 * with 200 Connection Established, reads the tunnelled request and answers the node-exit body.
 * A plain absolute-form HTTP proxy request is answered too. Every served request is counted.
 */
class CountingConnectExit(
    requestedPort: Int,
    private val body: String = "PROXY-EXIT",
) : AutoCloseable {
    val requests = AtomicInteger()
    val connectRequests = AtomicInteger()
    val requestLines = CopyOnWriteArrayList<String>()
    private val serverSocket = ServerSocket(requestedPort, 50, InetAddress.getByName("127.0.0.1"))
    private val pool = Executors.newCachedThreadPool()
    @Volatile private var closed = false

    init {
        Thread {
            while (!closed) {
                val socket =
                    try {
                        serverSocket.accept()
                    } catch (_: IOException) {
                        break
                    }
                pool.execute { handle(socket) }
            }
        }.apply {
            isDaemon = true
            start()
        }
    }

    val port: Int get() = serverSocket.localPort

    private fun handle(socket: Socket) {
        socket.use { connection ->
            val input = BufferedInputStream(connection.getInputStream())
            val output = BufferedOutputStream(connection.getOutputStream())
            val firstLine = readLine(input) ?: return
            consumeHeaders(input)
            if (firstLine.startsWith("CONNECT ", ignoreCase = true)) {
                connectRequests.incrementAndGet()
                output.write("HTTP/1.1 200 Connection Established\r\n\r\n".toByteArray())
                output.flush()
                val innerLine = readLine(input) ?: return
                consumeHeaders(input)
                requestLines += innerLine
            } else {
                requestLines += firstLine
            }
            requests.incrementAndGet()
            val bytes = body.toByteArray()
            output.write(
                ("HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n" + body)
                    .toByteArray(),
            )
            output.flush()
        }
    }

    private fun consumeHeaders(input: BufferedInputStream) {
        while (true) {
            val line = readLine(input) ?: return
            if (line.isEmpty()) return
        }
    }

    private fun readLine(input: BufferedInputStream): String? {
        val builder = StringBuilder()
        while (true) {
            val byte = input.read()
            if (byte == -1) return if (builder.isEmpty()) null else builder.toString()
            if (byte == '\n'.code) return builder.toString().trimEnd('\r')
            builder.append(byte.toChar())
        }
    }

    override fun close() {
        closed = true
        runCatching { serverSocket.close() }
        pool.shutdownNow()
    }
}

/**
 * A real TCP HTTP proxy for tests. It checks Proxy-Authorization, counts accepted/authorized/407
 * requests, records the User-Agent, and can behave as a normal exit, answer a fixed status, drop
 * the connection, hang, redirect, or tunnel CONNECT.
 */
class TestHttpProxy(
    private val username: String? = null,
    password: String? = null,
    body: String = "PROXY-BODY",
    private val mode: Mode = Mode.NORMAL,
    private val status: Int = 200,
) : AutoCloseable {
    enum class Mode { NORMAL, CLOSE, HANG, HANG_BODY, TRUNCATE_BODY, GARBAGE }

    @Volatile var expectedPassword: String? = password

    @Volatile var body: String = body

    /** Optional per-authenticated-request body override (1-based authenticated count). */
    @Volatile var bodyFor: ((Int) -> String)? = null

    /** Invoked after a request was authenticated, before its response is written. */
    @Volatile var onRequest: (() -> Unit)? = null

    /** Invoked after the request headers were read, BEFORE the Proxy-Authorization check. */
    @Volatile var beforeAuth: (() -> Unit)? = null

    /** Invoked immediately after a 407 challenge response was written. */
    @Volatile var onRejected: (() -> Unit)? = null

    /** Non-200 values make CONNECT fail with that HTTP status (explicit proxy rejection). */
    @Volatile var connectStatus: Int = 200

    /** When set, HTTP requests are forwarded (without Proxy-Authorization) to this local target port. */
    @Volatile var forwardToPort: Int? = null

    val accepted = AtomicInteger()
    val authenticated = AtomicInteger()
    val rejected407 = AtomicInteger()
    val requests = AtomicInteger()
    val methods = CopyOnWriteArrayList<String>()
    val userAgents = CopyOnWriteArrayList<String>()
    val targets = CopyOnWriteArrayList<String>()
    val proxyAuthorizationValues = CopyOnWriteArrayList<String>()

    @Volatile var redirectTo: String? = null

    private val serverSocket = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
    private val pool = Executors.newCachedThreadPool()
    @Volatile private var closed = false
    private val acceptThread =
        Thread {
            while (!closed) {
                val socket =
                    try {
                        serverSocket.accept()
                    } catch (_: IOException) {
                        break
                    }
                accepted.incrementAndGet()
                pool.execute { handle(socket) }
            }
        }.apply {
            isDaemon = true
            start()
        }

    val port: Int get() = serverSocket.localPort

    private fun handle(socket: Socket) {
        socket.use { connection ->
            if (mode == Mode.HANG) {
                try {
                    Thread.sleep(60_000)
                } catch (_: InterruptedException) {
                }
                return
            }
            if (mode == Mode.CLOSE) {
                return
            }
            val input = BufferedInputStream(connection.getInputStream())
            val output = BufferedOutputStream(connection.getOutputStream())
            val requestLine = readLine(input) ?: return
            val parts = requestLine.split(" ")
            if (parts.size < 2) return
            val method = parts[0]
            val target = parts[1]
            val headers = LinkedHashMap<String, String>()
            while (true) {
                val line = readLine(input) ?: break
                if (line.isEmpty()) break
                val colon = line.indexOf(':')
                if (colon > 0) {
                    headers[line.substring(0, colon).trim().lowercase()] = line.substring(colon + 1).trim()
                }
            }
            methods += method
            targets += target
            headers["user-agent"]?.let { userAgents += it }
            beforeAuth?.invoke()
            val auth = headers["proxy-authorization"]
            if (auth != null) proxyAuthorizationValues += auth

            if (username != null) {
                val expected =
                    "Basic " + Base64.getEncoder().encodeToString("$username:${expectedPassword.orEmpty()}".toByteArray())
                if (auth != expected) {
                    rejected407.incrementAndGet()
                    writeResponse(
                        output,
                        "HTTP/1.1 407 Proxy Authentication Required",
                        "Proxy-Authenticate: Basic realm=\"s-a-test\"\r\nContent-Length: 0\r\nConnection: close\r\n",
                        "",
                    )
                    onRejected?.invoke()
                    return
                }
            }
            authenticated.incrementAndGet()
            onRequest?.invoke()

            if (method.equals("CONNECT", ignoreCase = true)) {
                if (connectStatus != 200) {
                    writeResponse(
                        output,
                        "HTTP/1.1 $connectStatus Connection Rejected",
                        "Content-Length: 0\r\nConnection: close\r\n",
                        "",
                    )
                    return
                }
                val colon = target.lastIndexOf(':')
                val host = target.substring(0, colon)
                val port = target.substring(colon + 1).toInt()
                val upstream =
                    try {
                        Socket(host, port)
                    } catch (_: Exception) {
                        writeResponse(
                            output,
                            "HTTP/1.1 502 Bad Gateway",
                            "Content-Length: 0\r\nConnection: close\r\n",
                            "",
                        )
                        return
                    }
                output.write("HTTP/1.1 200 Connection Established\r\n\r\n".toByteArray())
                output.flush()
                val pipe =
                    Thread {
                        try {
                            val buffer = ByteArray(8192)
                            val source = upstream.getInputStream()
                            while (true) {
                                val read = source.read(buffer)
                                if (read < 0) break
                                output.write(buffer, 0, read)
                                output.flush()
                            }
                            output.flush()
                        } catch (_: IOException) {
                        } finally {
                            runCatching { upstream.close() }
                        }
                    }.apply { isDaemon = true; start() }
                try {
                    val buffer = ByteArray(8192)
                    val target = upstream.getOutputStream()
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        target.write(buffer, 0, read)
                        target.flush()
                    }
                    upstream.getOutputStream().flush()
                } catch (_: IOException) {
                } finally {
                    runCatching { upstream.close() }
                    pipe.interrupt()
                }
                return
            }

            requests.incrementAndGet()
            if (mode == Mode.GARBAGE) {
                output.write("this is not an HTTP response\r\n\r\n".toByteArray())
                output.flush()
                return
            }
            val forwardPort = forwardToPort
            if (forwardPort != null) {
                forwardToLocalTarget(output, target, headers, forwardPort)
                return
            }
            if (mode == Mode.HANG_BODY) {
                output.write(
                    "HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\nContent-Length: 100\r\nConnection: close\r\n\r\nPARTIAL".toByteArray(),
                )
                output.flush()
                try {
                    Thread.sleep(60_000)
                } catch (_: InterruptedException) {
                }
                return
            }
            if (mode == Mode.TRUNCATE_BODY) {
                output.write(
                    "HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\nContent-Length: 100\r\nConnection: close\r\n\r\nPARTIAL".toByteArray(),
                )
                output.flush()
                return
            }
            val responseBody = bodyFor?.invoke(authenticated.get()) ?: body
            val location = redirectTo
            if (location != null && !target.endsWith("/final")) {
                writeResponse(
                    output,
                    "HTTP/1.1 302 Found",
                    "Location: $location\r\nContent-Length: 0\r\nConnection: close\r\n",
                    "",
                )
                return
            }
            if (status != 200) {
                writeResponse(
                    output,
                    "HTTP/1.1 $status Test",
                    "Content-Length: ${responseBody.toByteArray().size}\r\nConnection: close\r\n",
                    responseBody,
                )
                return
            }
            writeResponse(
                output,
                "HTTP/1.1 200 OK",
                "Content-Type: text/plain\r\nContent-Length: ${responseBody.toByteArray().size}\r\nConnection: close\r\n",
                responseBody,
            )
        }
    }

    /** Minimal HTTP forward proxy hop: strips Proxy-Authorization, keeps Host/User-Agent/Authorization. */
    private fun forwardToLocalTarget(
        output: BufferedOutputStream,
        target: String,
        headers: Map<String, String>,
        port: Int,
    ) {
        val path: String
        val hostHeader: String
        if (target.startsWith("http://", ignoreCase = true) || target.startsWith("https://", ignoreCase = true)) {
            val uri = java.net.URI(target)
            path = (uri.rawPath.ifEmpty { "/" }) + (uri.rawQuery?.let { "?$it" } ?: "")
            hostHeader = headers["host"] ?: uri.host ?: "target"
        } else {
            path = target
            hostHeader = headers["host"] ?: "target"
        }
        Socket("127.0.0.1", port).use { upstream ->
            val request = StringBuilder()
            request.append("GET ").append(path).append(" HTTP/1.1\r\n")
            request.append("Host: ").append(hostHeader).append("\r\n")
            headers["user-agent"]?.let { request.append("User-Agent: ").append(it).append("\r\n") }
            headers["authorization"]?.let { request.append("Authorization: ").append(it).append("\r\n") }
            request.append("Connection: close\r\n\r\n")
            upstream.getOutputStream().write(request.toString().toByteArray())
            upstream.getOutputStream().flush()
            upstream.getInputStream().copyTo(output)
            output.flush()
        }
    }

    private fun writeResponse(output: BufferedOutputStream, statusLine: String, headers: String, body: String) {
        output.write((statusLine + "\r\n" + headers + "\r\n" + body).toByteArray())
        output.flush()
    }

    private fun readLine(input: BufferedInputStream): String? {
        val builder = StringBuilder()
        while (true) {
            val byte = input.read()
            if (byte == -1) return if (builder.isEmpty()) null else builder.toString()
            if (byte == '\n'.code) return builder.toString().trimEnd('\r')
            builder.append(byte.toChar())
        }
    }

    override fun close() {
        closed = true
        runCatching { serverSocket.close() }
        pool.shutdownNow()
    }
}

/**
 * A real TLS origin server for the S-03 credential leak probes. It records request headers exactly
 * as they arrive over the TLS stream, so a `Proxy-Authorization` header sent through a CONNECT
 * tunnel is visible here (it must never be).
 */
class TlsRecordingServer(
    keystoreStream: java.io.InputStream,
    keystorePassword: String = "changeit",
    private val body: String = "TLS-OK",
) : AutoCloseable {
    val requests = AtomicInteger()
    val requestLines = CopyOnWriteArrayList<String>()
    val headers = CopyOnWriteArrayList<Map<String, String>>()

    private val keyStore =
        KeyStore.getInstance("PKCS12").apply { load(keystoreStream, keystorePassword.toCharArray()) }
    private val keyManagerFactory =
        KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply {
            init(keyStore, keystorePassword.toCharArray())
        }
    private val trustManagerFactory =
        TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(keyStore) }
    val sslContext: SSLContext =
        SSLContext.getInstance("TLS").apply {
            init(keyManagerFactory.keyManagers, trustManagerFactory.trustManagers, null)
        }
    val sslSocketFactory: SSLSocketFactory get() = sslContext.socketFactory
    val trustManager: X509TrustManager
        get() = trustManagerFactory.trustManagers.filterIsInstance<X509TrustManager>().first()

    private val serverSocket =
        sslContext.serverSocketFactory.createServerSocket(0, 50, InetAddress.getByName("127.0.0.1")) as SSLServerSocket
    private val pool = Executors.newCachedThreadPool()
    @Volatile private var closed = false

    init {
        Thread {
            while (!closed) {
                val socket =
                    try {
                        serverSocket.accept() as SSLSocket
                    } catch (_: IOException) {
                        break
                    }
                pool.execute { handle(socket) }
            }
        }.apply {
            isDaemon = true
            start()
        }
    }

    val port: Int get() = serverSocket.localPort

    private fun handle(socket: SSLSocket) {
        try {
            socket.use { connection ->
                connection.startHandshake()
                val input = BufferedInputStream(connection.getInputStream())
                val output = BufferedOutputStream(connection.getOutputStream())
                val requestLine = readLine(input) ?: return
                requestLines += requestLine
                val map = LinkedHashMap<String, String>()
                while (true) {
                    val line = readLine(input) ?: break
                    if (line.isEmpty()) break
                    val colon = line.indexOf(':')
                    if (colon > 0) map[line.substring(0, colon).trim().lowercase()] = line.substring(colon + 1).trim()
                }
                headers += map
                requests.incrementAndGet()
                val bytes = body.toByteArray()
                output.write(
                    ("HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n" + body)
                        .toByteArray(),
                )
                output.flush()
            }
        } catch (_: Exception) {
            // TLS handshake failure of a probe connection: not counted as a served request.
        }
    }

    private fun readLine(input: BufferedInputStream): String? {
        val builder = StringBuilder()
        while (true) {
            val byte = input.read()
            if (byte == -1) return if (builder.isEmpty()) null else builder.toString()
            if (byte == '\n'.code) return builder.toString().trimEnd('\r')
            builder.append(byte.toChar())
        }
    }

    override fun close() {
        closed = true
        runCatching { serverSocket.close() }
        pool.shutdownNow()
    }
}
