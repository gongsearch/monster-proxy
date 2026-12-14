package monster.mycontact.proxy

import monster.mycontact.android.api.ApiException
import monster.mycontact.android.e2e.Transport
import org.json.JSONException
import org.json.JSONObject
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.net.http.WebSocket
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage
import java.util.concurrent.ConcurrentHashMap

/**
 * The server, over HTTPS (plain HTTP only for a development server on this machine), as monster-business's Http: the
 * session cookie kept by hand (the server marks it Secure, which would keep it from a development server). Besides the
 * JSON POSTs: GET of sealed photos and the live channel (/api/ws) on the same session.
 */
class Server(baseUrl: String) : Transport {
    val base = baseUrl.trimEnd('/')
    private val client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(20)).followRedirects(HttpClient.Redirect.NEVER).build()
    private val cookies = ConcurrentHashMap<String, String>()

    init {
        val uri = URI.create(base)
        require(uri.scheme == "https" || (uri.scheme == "http" && local(uri.host))) { "The server must be reached over https: $base" }
    }

    override fun post(path: String, body: JSONObject): JSONObject {
        val request = builder(path).header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(body.toString())).build()
        val text = String(send(request), Charsets.UTF_8)
        return if (text.isBlank()) JSONObject() else JSONObject(text)
    }

    /** A GET on the session (sealed photo blobs). */
    fun get(path: String): ByteArray = send(builder(path).GET().build())

    /** Forgets the session (a new login follows). */
    fun reset() = cookies.clear()

    private fun cookieHeader(): String? = if (cookies.isEmpty()) null else cookies.entries.joinToString("; ") { it.key + "=" + it.value }

    private fun builder(path: String): HttpRequest.Builder {
        val b = HttpRequest.newBuilder(URI.create(base + path)).timeout(Duration.ofSeconds(60))
            .header("User-Agent", "monster-proxy/" + Main.VERSION).header("Accept", "application/json")
        cookieHeader()?.let { b.header("Cookie", it) }
        return b
    }

    private fun send(request: HttpRequest): ByteArray {
        var attempt = 0
        while (true) {
            val response = try {
                client.send(request, HttpResponse.BodyHandlers.ofByteArray())
            } catch (e: java.io.IOException) {
                if (++attempt >= 3) throw e
                Thread.sleep(1000L * attempt)
                continue
            }
            if ((response.statusCode() == 502 || response.statusCode() == 503) && ++attempt < 3) {
                Thread.sleep(2000L * attempt)
                continue
            }
            for (set in response.headers().allValues("Set-Cookie")) {
                val pair = set.substringBefore(';')
                val name = pair.substringBefore('=').trim()
                if (name.isNotEmpty() && pair.contains('=')) cookies[name] = pair.substringAfter('=').trim()
            }
            val status = response.statusCode()
            if (status >= 400) {
                val text = String(response.body(), Charsets.UTF_8)
                val json = try { JSONObject(text) } catch (e: JSONException) { null }
                throw ApiException(status, json?.optString("error")?.ifEmpty { null }, json)
            }
            return response.body()
        }
    }

    /**
     * Opens the live channel (/api/ws) on this session. It never carries data, only what to look at ({"type": "sync"},
     * "request", "delegate", "session"); [onMessage] gets the type, [onClosed] is called once when it ends.
     */
    fun live(onMessage: (String) -> Unit, onClosed: (Throwable?) -> Unit): WebSocket {
        val uri = URI.create(base.replaceFirst("https://", "wss://").replaceFirst("http://", "ws://") + "/api/ws")
        val b = client.newWebSocketBuilder().connectTimeout(Duration.ofSeconds(20))
            // the server takes only its own site's pages as origin (a development server: any)
            .header("Origin", "https://mycontact.monster")
            .header("User-Agent", "monster-proxy/" + Main.VERSION)
        cookieHeader()?.let { b.header("Cookie", it) }
        val closed = java.util.concurrent.atomic.AtomicBoolean(false)
        fun end(e: Throwable?) {
            if (closed.compareAndSet(false, true)) onClosed(e)
        }
        return b.buildAsync(uri, object : WebSocket.Listener {
            private val text = StringBuilder()
            override fun onText(webSocket: WebSocket, data: CharSequence, last: Boolean): CompletionStage<*>? {
                if (text.length + data.length <= 4096) text.append(data)
                if (last) {
                    val type = try { JSONObject(text.toString()).optString("type") } catch (_: JSONException) { "" }
                    text.setLength(0)
                    if (type.isNotEmpty()) onMessage(type)
                }
                webSocket.request(1)
                return null
            }

            override fun onClose(webSocket: WebSocket, statusCode: Int, reason: String?): CompletionStage<*>? {
                end(null)
                return CompletableFuture.completedFuture(null)
            }

            override fun onError(webSocket: WebSocket, error: Throwable) = end(error)
        }).join()
    }

    companion object {
        fun local(host: String?) = host == "localhost" || host == "127.0.0.1" || host == "[::1]" || host == "::1"
    }
}
