package io.nekohasekai.sfa.utils

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/** A real TCP HTTP origin (pure java.net) with an exact request counter. */
class CountingHttpServer(
    private val body: String = "DIRECT-BODY",
    private val status: Int = 200,
    requestedPort: Int = 0,
) : AutoCloseable {
    val requests = AtomicInteger()
    val userAgents = CopyOnWriteArrayList<String>()
    val requestLines = CopyOnWriteArrayList<String>()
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
    private val password: String? = null,
    private val body: String = "PROXY-BODY",
    private val mode: Mode = Mode.NORMAL,
    private val status: Int = 200,
) : AutoCloseable {
    enum class Mode { NORMAL, CLOSE, HANG }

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
            val auth = headers["proxy-authorization"]
            if (auth != null) proxyAuthorizationValues += auth

            if (username != null) {
                val expected =
                    "Basic " + Base64.getEncoder().encodeToString("$username:${password.orEmpty()}".toByteArray())
                if (auth != expected) {
                    rejected407.incrementAndGet()
                    writeResponse(
                        output,
                        "HTTP/1.1 407 Proxy Authentication Required",
                        "Proxy-Authenticate: Basic realm=\"s-a-test\"\r\nContent-Length: 0\r\nConnection: close\r\n",
                        "",
                    )
                    return
                }
            }
            authenticated.incrementAndGet()

            if (method.equals("CONNECT", ignoreCase = true)) {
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
                            upstream.getInputStream().copyTo(output)
                            output.flush()
                        } catch (_: IOException) {
                        } finally {
                            runCatching { upstream.close() }
                        }
                    }.apply { isDaemon = true; start() }
                try {
                    input.copyTo(upstream.getOutputStream())
                    upstream.getOutputStream().flush()
                } catch (_: IOException) {
                } finally {
                    runCatching { upstream.close() }
                    pipe.interrupt()
                }
                return
            }

            requests.incrementAndGet()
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
                    "Content-Length: ${body.toByteArray().size}\r\nConnection: close\r\n",
                    body,
                )
                return
            }
            writeResponse(
                output,
                "HTTP/1.1 200 OK",
                "Content-Type: text/plain\r\nContent-Length: ${body.toByteArray().size}\r\nConnection: close\r\n",
                body,
            )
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
