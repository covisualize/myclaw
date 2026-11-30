package ai.myclaw.android.auth

import ai.myclaw.android.BuildConfig

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import java.io.BufferedReader
import java.io.Closeable
import java.io.IOException
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.BindException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

/**
 * On-phone OAuth loopback receiver for `http://localhost:<port><path>` redirects.
 *
 * Why this is not a single `ServerSocket.accept()`:
 * - Chrome opens speculative pre-connections and requests `/favicon.ico`; a one-shot accept
 *   would consume the wrong socket and never see `?code=`. Every connection is served on its
 *   own thread and only a request to [callbackPath] carrying `code`/`error` completes the wait.
 * - Coroutine cancellation does not interrupt a blocking `accept()`; [close] closes the sockets
 *   so the port is released immediately and a retry never hits `BindException`.
 * - `localhost` may resolve to `::1` first in the browser, so both loopback families are bound.
 */
class LoopbackOAuthServer private constructor(
    val port: Int,
    private val callbackPath: String,
    private val sockets: List<ServerSocket>
) : Closeable {

    private val result = CompletableDeferred<String>()
    private val clients = CopyOnWriteArrayList<Socket>()

    @Volatile
    private var closed = false

    private fun startAcceptLoops() {
        sockets.forEach { server ->
            thread(name = "myclaw-oauth-accept-$port", isDaemon = true) {
                while (!closed) {
                    val client = try {
                        server.accept()
                    } catch (_: IOException) {
                        break
                    }
                    clients += client
                    thread(name = "myclaw-oauth-conn-$port", isDaemon = true) {
                        try {
                            handle(client)
                        } catch (_: Throwable) {
                            // Speculative/aborted browser connections are expected; keep listening.
                        } finally {
                            clients -= client
                            runCatching { client.close() }
                        }
                    }
                }
            }
        }
    }

    private fun handle(client: Socket) {
        client.soTimeout = CLIENT_READ_TIMEOUT_MS
        val reader = BufferedReader(InputStreamReader(client.getInputStream(), StandardCharsets.UTF_8))
        val requestLine = reader.readLine() ?: return // speculative pre-connect closed without a request
        // Drain headers so the browser sees a well-formed exchange.
        while (true) {
            val header = reader.readLine() ?: break
            if (header.isEmpty()) break
        }
        val parts = requestLine.split(' ')
        val method = parts.getOrNull(0).orEmpty().uppercase()
        val target = parts.getOrNull(1).orEmpty().ifEmpty { "/" }
        val out = client.getOutputStream()

        if (method != "GET" && method != "HEAD") {
            writeResponse(out, 405, "text/plain; charset=utf-8", "Method not allowed", method == "HEAD")
            return
        }
        val path = target.substringBefore('?')
        if (callbackPath != "*" && path != callbackPath) {
            writeResponse(out, 404, "text/plain; charset=utf-8", "Not found", method == "HEAD")
            return
        }
        val params = parseQuery(target.substringAfter('?', ""))
        val error = params["error"].orEmpty()
        val code = params["code"].orEmpty()
        if (method == "HEAD" || (code.isEmpty() && error.isEmpty())) {
            writeResponse(out, 200, "text/html; charset=utf-8", pageHtml(success = true, detail = "Waiting for sign-in…", final = false), method == "HEAD")
            return
        }
        val html = if (error.isNotEmpty()) {
            pageHtml(success = false, detail = params["error_description"]?.ifBlank { null } ?: error, final = true)
        } else {
            pageHtml(success = true, detail = "Sign-in received. Returning you to MyClaw…", final = true)
        }
        writeResponse(out, 200, "text/html; charset=utf-8", html, headOnly = false)
        result.complete("http://localhost:$port$target")
    }

    /** Suspends until the provider redirects to the callback path, or returns null on timeout. */
    suspend fun awaitCallbackUrl(timeoutMs: Long): String? =
        withTimeoutOrNull(timeoutMs) { result.await() }

    /** Lets a manual paste (fallback) settle the same wait so only one exchange runs. */
    fun completeManually(urlOrCode: String) {
        result.complete(urlOrCode)
    }

    override fun close() {
        if (closed) return
        closed = true
        sockets.forEach { runCatching { it.close() } }
        clients.forEach { runCatching { it.close() } }
        active.remove(port, this)
        result.cancel()
    }

    val isClosed: Boolean get() = closed

    companion object {
        private const val CLIENT_READ_TIMEOUT_MS = 15_000
        val APP_RETURN_URI = "${BuildConfig.OAUTH_RETURN_SCHEME}://oauth/callback"
        private val APP_INTENT_URI =
            "intent://oauth/callback#Intent;scheme=${BuildConfig.OAUTH_RETURN_SCHEME};package=${BuildConfig.APPLICATION_ID};end"

        private val active = ConcurrentHashMap<Int, LoopbackOAuthServer>()

        /**
         * Binds synchronously (call before opening the browser). Any previous listener on the
         * same port owned by this process is closed first so retries never leak the port.
         */
        @Throws(IOException::class)
        fun start(port: Int, callbackPath: String): LoopbackOAuthServer {
            active.remove(port)?.close()
            val sockets = mutableListOf<ServerSocket>()
            var lastError: IOException? = null
            // IPv4 loopback is mandatory; IPv6 loopback is best-effort (some devices disable it).
            val ipv4 = InetAddress.getByName("127.0.0.1")
            repeat(10) { attempt ->
                if (sockets.isNotEmpty()) return@repeat
                try {
                    sockets += bindLoopback(ipv4, port)
                } catch (e: IOException) {
                    lastError = e
                    Thread.sleep(150L * (attempt + 1))
                }
            }
            if (sockets.isEmpty()) {
                val cause = lastError
                throw BindException(
                    "Could not listen on localhost:$port for the sign-in callback " +
                        "(${cause?.message ?: "port busy"}). Close other apps using this port and retry."
                ).apply { if (cause != null) initCause(cause) }
            }
            runCatching { sockets += bindLoopback(InetAddress.getByName("::1"), port) }
            val server = LoopbackOAuthServer(port, callbackPath, sockets)
            active[port] = server
            server.startAcceptLoops()
            return server
        }

        private fun bindLoopback(addr: InetAddress, port: Int): ServerSocket {
            val socket = ServerSocket()
            try {
                socket.reuseAddress = true // must be set before bind() to take effect
                socket.bind(InetSocketAddress(addr, port), 16)
            } catch (e: IOException) {
                runCatching { socket.close() }
                throw e
            }
            return socket
        }

        private fun writeResponse(out: OutputStream, status: Int, contentType: String, body: String, headOnly: Boolean) {
            val bytes = body.toByteArray(StandardCharsets.UTF_8)
            val reason = when (status) {
                200 -> "OK"
                404 -> "Not Found"
                405 -> "Method Not Allowed"
                else -> "OK"
            }
            val headers = "HTTP/1.1 $status $reason\r\n" +
                "Content-Type: $contentType\r\n" +
                "Content-Length: ${bytes.size}\r\n" +
                "Cache-Control: no-store\r\n" +
                "Connection: close\r\n\r\n"
            out.write(headers.toByteArray(StandardCharsets.UTF_8))
            if (!headOnly) out.write(bytes)
            out.flush()
        }

        private fun parseQuery(raw: String): Map<String, String> {
            if (raw.isBlank()) return emptyMap()
            return raw.split('&').mapNotNull { pair ->
                val idx = pair.indexOf('=')
                if (idx <= 0) return@mapNotNull null
                runCatching {
                    URLDecoder.decode(pair.substring(0, idx), "UTF-8") to
                        URLDecoder.decode(pair.substring(idx + 1), "UTF-8")
                }.getOrNull()
            }.toMap()
        }

        private fun escapeHtml(s: String): String = s
            .replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")

        internal fun pageHtml(success: Boolean, detail: String, final: Boolean): String {
            val title = if (success) "✓ Signed in" else "Sign-in failed"
            val color = if (success) "#4ade80" else "#fca5a5"
            val autoReturn = if (final) {
                "<script>setTimeout(function(){try{location.replace('$APP_INTENT_URI')}catch(e){}},400);</script>"
            } else ""
            return """
                <!doctype html><html><head><meta charset="utf-8">
                <meta name="viewport" content="width=device-width,initial-scale=1">
                <title>MyClaw</title>
                <style>body{background:#0f172a;color:#f8fafc;font-family:system-ui,sans-serif;padding:28px;text-align:center}
                .card{background:#1e293b;border-radius:16px;padding:24px;max-width:420px;margin:24px auto}
                h2{color:$color;margin-top:0}a.btn{display:block;margin-top:20px;padding:16px;border-radius:12px;
                background:#ff8a65;color:#0f172a;font-weight:700;text-decoration:none;font-size:18px}</style></head>
                <body><div class="card"><h2>$title</h2><p>${escapeHtml(detail)}</p>
                <a class="btn" href="$APP_RETURN_URI">Return to MyClaw</a></div>$autoReturn</body></html>
            """.trimIndent()
        }
    }
}
