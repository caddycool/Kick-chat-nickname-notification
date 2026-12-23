package com.kickmention.notifier

import android.util.Base64
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.min
import kotlin.math.pow
import kotlin.random.Random

data class ChatMessage(
    val id: String,
    val sender: String,
    val content: String,
    val createdAt: String
)

sealed class RealtimeEndpoint {
    data class Centrifugo(val url: String, val token: String?) : RealtimeEndpoint()
    data class Pusher(val cluster: String, val appKey: String) : RealtimeEndpoint()
}

interface KickRealtimeListener {
    fun onStatus(state: ConnectionState, detail: String)
    fun onChatMessage(message: ChatMessage)
}

enum class ConnectionState {
    IDLE,
    CONNECTING,
    CONNECTED,
    RECONNECTING,
    ERROR
}

/**
 * Kick'in Ekim 2026 itibarıyla geçtiği Centrifugo gerçek zamanlı sohbet protokolünü
 * (ve gerekirse geriye dönük Pusher yedeğini) kullanan WebSocket istemcisi.
 */
class KickRealtimeClient(
    private val scope: CoroutineScope,
    private val listener: KickRealtimeListener
) {
    companion object {
        private const val USER_AGENT =
            "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"
        private const val DEFAULT_CENTRIFUGO_URL =
            "wss://realtime.us-west-2.platform.kick.com/connection/websocket"
        private const val NEGOTIATION_URL =
            "https://web.kick.com/api/v1/realtime/connection"
        private const val AUTH_TOKEN_URL =
            "https://web.kick.com/api/v1/realtime/auth/connection"
        private const val DEFAULT_TOKEN_REFRESH_MS = 35L * 60L * 1000L
        private const val MIN_TOKEN_REFRESH_MS = 5L * 60L * 1000L
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    }

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS) // WebSocket için sınırsız okuma
        .writeTimeout(15, TimeUnit.SECONDS)
        .pingInterval(25, TimeUnit.SECONDS)
        .build()

    private val running = AtomicBoolean(false)
    private val commandIdGen = AtomicInteger(0)

    @Volatile private var activeSocket: WebSocket? = null
    @Volatile private var activeChatroomId: Long? = null
    @Volatile private var activeSlug: String = ""
    @Volatile private var connectJob: Job? = null
    @Volatile private var reconnectJob: Job? = null
    @Volatile private var tokenRefreshJob: Job? = null
    @Volatile private var retryAttempt = 0
    @Volatile private var connectCmdId = -1
    @Volatile private var subscribeCmdId = -1
    @Volatile private var usingPusher = false

    fun start(channelSlug: String, manualChatroomId: Long?) {
        stopInternal(emitIdle = false)
        running.set(true)
        activeSlug = channelSlug
        activeChatroomId = manualChatroomId
        retryAttempt = 0
        launchConnectCycle(isReconnect = false)
    }

    fun stop() {
        stopInternal(emitIdle = true)
    }

    private fun stopInternal(emitIdle: Boolean) {
        running.set(false)
        connectJob?.cancel()
        connectJob = null
        reconnectJob?.cancel()
        reconnectJob = null
        tokenRefreshJob?.cancel()
        tokenRefreshJob = null
        activeSocket?.cancel()
        activeSocket = null
        if (emitIdle) {
            listener.onStatus(ConnectionState.IDLE, "Takip durduruldu")
        }
    }

    private fun launchConnectCycle(isReconnect: Boolean) {
        if (!running.get()) return
        connectJob?.cancel()
        tokenRefreshJob?.cancel()
        activeSocket?.cancel()
        activeSocket = null

        connectJob = scope.launch(Dispatchers.IO) {
            try {
                listener.onStatus(
                    if (isReconnect) ConnectionState.RECONNECTING else ConnectionState.CONNECTING,
                    if (isReconnect) "Yeniden bağlanılıyor..." else "Kanal bilgileri alınıyor..."
                )

                val chatroomId = activeChatroomId ?: fetchChatroomId(activeSlug).also {
                    activeChatroomId = it
                }

                if (!running.get()) return@launch

                listener.onStatus(
                    if (isReconnect) ConnectionState.RECONNECTING else ConnectionState.CONNECTING,
                    "Sohbet sunucusu belirleniyor..."
                )

                val endpoint = negotiateEndpoint()
                if (!running.get()) return@launch

                when (endpoint) {
                    is RealtimeEndpoint.Centrifugo -> {
                        val token = endpoint.token ?: fetchAnonymousCentrifugoToken()
                        if (!running.get()) return@launch
                        usingPusher = false
                        openCentrifugoSocket(endpoint.url, token, chatroomId)
                    }
                    is RealtimeEndpoint.Pusher -> {
                        usingPusher = true
                        openPusherSocket(endpoint.cluster, endpoint.appKey, chatroomId)
                    }
                }
            } catch (e: PermanentKickException) {
                listener.onStatus(ConnectionState.ERROR, e.message ?: "Bağlantı hatası")
                running.set(false)
            } catch (e: Exception) {
                if (running.get()) {
                    scheduleReconnect(e.message ?: "Ağ hatası oluştu")
                }
            }
        }
    }

    private suspend fun fetchChatroomId(slug: String): Long = withContext(Dispatchers.IO) {
        val url = "https://kick.com/api/v2/channels/$slug"
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", USER_AGENT)
            .header("Accept", "application/json")
            .header("Referer", "https://kick.com/$slug")
            .build()

        httpClient.newCall(request).execute().use { resp ->
            val bodyStr = resp.body?.string().orEmpty()
            if (resp.code == 404) {
                throw PermanentKickException("Kanal bulunamadı: $slug")
            }
            if (resp.code == 403 || bodyStr.contains("Just a moment", ignoreCase = true)) {
                throw PermanentKickException(
                    "Kick API Cloudflare engeline takıldı (403). Lütfen Chatroom ID alanını doldurun."
                )
            }
            if (!resp.isSuccessful) {
                throw IllegalStateException("Kanal bilgisi alınamadı (HTTP ${resp.code})")
            }

            val json = JSONObject(bodyStr)
            val chatroomId = json.optJSONObject("chatroom")?.optLong("id", -1L) ?: -1L
            if (chatroomId <= 0L) {
                throw IllegalStateException("Yanıtta geçerli chatroom ID bulunamadı")
            }
            chatroomId
        }
    }

    private suspend fun negotiateEndpoint(): RealtimeEndpoint = withContext(Dispatchers.IO) {
        val payload = JSONObject().apply {
            put("client", JSONObject().apply {
                put("id", UUID.randomUUID().toString())
                put("type", "web")
            })
            put("capabilities", JSONObject().apply {
                put("accepted_providers", JSONArray().apply {
                    put(JSONObject().put("provider", "centrifugo"))
                    put(JSONObject().put("provider", "pusher"))
                })
            })
        }

        val request = Request.Builder()
            .url(NEGOTIATION_URL)
            .post(payload.toString().toRequestBody(JSON_MEDIA_TYPE))
            .header("User-Agent", USER_AGENT)
            .header("Accept", "application/json")
            .header("Content-Type", "application/json")
            .header("Origin", "https://kick.com")
            .header("Referer", "https://kick.com/")
            .build()

        try {
            httpClient.newCall(request).execute().use { resp ->
                if (!resp.isSuccessful) {
                    return@withContext RealtimeEndpoint.Centrifugo(DEFAULT_CENTRIFUGO_URL, null)
                }
                val body = resp.body?.string().orEmpty()
                parseNegotiationResponse(body)
                    ?: RealtimeEndpoint.Centrifugo(DEFAULT_CENTRIFUGO_URL, null)
            }
        } catch (_: Exception) {
            RealtimeEndpoint.Centrifugo(DEFAULT_CENTRIFUGO_URL, null)
        }
    }

    private fun parseNegotiationResponse(body: String): RealtimeEndpoint? {
        return try {
            val root = JSONObject(body)
            val data = root.optJSONObject("data") ?: root

            // Format A: data.connections[]
            val connections = data.optJSONArray("connections")
            if (connections != null) {
                for (i in 0 until connections.length()) {
                    val conn = connections.optJSONObject(i) ?: continue
                    val provider = conn.optString("provider").lowercase()
                    val creds = conn.optJSONObject("credentials") ?: continue
                    if (provider == "centrifugo") {
                        val url = creds.optString("url")
                        if (url.startsWith("wss://")) {
                            val token = creds.optString("token").takeIf { it.isNotBlank() }
                            return RealtimeEndpoint.Centrifugo(url, token)
                        }
                    } else if (provider == "pusher") {
                        val key = creds.optString("key").ifBlank { creds.optString("app_key") }
                        val cluster = creds.optString("cluster", "us2")
                        if (key.isNotBlank()) {
                            return RealtimeEndpoint.Pusher(cluster, key)
                        }
                    }
                }
            }

            // Format B: data.provider + data.centrifugo / data.pusher
            val provider = data.optString("provider").lowercase()
            if (provider == "centrifugo" || data.has("centrifugo")) {
                val obj = data.optJSONObject("centrifugo")
                val url = obj?.optString("url").orEmpty()
                if (url.startsWith("wss://")) {
                    val token = obj?.optString("token")?.takeIf { it.isNotBlank() }
                    return RealtimeEndpoint.Centrifugo(url, token)
                }
            }
            if (provider == "pusher" || data.has("pusher")) {
                val obj = data.optJSONObject("pusher")
                val key = obj?.optString("key")?.ifBlank { obj.optString("app_key") }.orEmpty()
                val cluster = obj?.optString("cluster", "us2").orEmpty().ifBlank { "us2" }
                if (key.isNotBlank()) {
                    return RealtimeEndpoint.Pusher(cluster, key)
                }
            }
            null
        } catch (_: Exception) {
            null
        }
    }

    private suspend fun fetchAnonymousCentrifugoToken(): String = withContext(Dispatchers.IO) {
        val bodyJson = JSONObject().put("client_id", "").toString()
        val request = Request.Builder()
            .url(AUTH_TOKEN_URL)
            .post(bodyJson.toRequestBody(JSON_MEDIA_TYPE))
            .header("User-Agent", USER_AGENT)
            .header("Accept", "application/json")
            .header("Content-Type", "application/json")
            .header("Origin", "https://kick.com")
            .header("Referer", "https://kick.com/")
            .build()

        httpClient.newCall(request).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                throw IllegalStateException("Sohbet token'ı alınamadı (HTTP ${resp.code})")
            }
            val root = JSONObject(body)
            val token = root.optJSONObject("data")?.optString("token").orEmpty()
                .ifBlank { root.optString("token") }
            if (token.isBlank()) {
                throw IllegalStateException("Boş sohbet token'ı döndü")
            }
            token
        }
    }

    private fun openCentrifugoSocket(url: String, token: String, chatroomId: Long) {
        commandIdGen.set(0)
        connectCmdId = commandIdGen.incrementAndGet()
        subscribeCmdId = commandIdGen.incrementAndGet()

        val request = Request.Builder()
            .url(url)
            .header("User-Agent", USER_AGENT)
            .header("Origin", "https://kick.com")
            .build()

        listener.onStatus(ConnectionState.CONNECTING, "Centrifugo bağlantısı kuruluyor...")

        activeSocket = httpClient.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (webSocket !== activeSocket) return
                val connectFrame = JSONObject().apply {
                    put("id", connectCmdId)
                    put("connect", JSONObject().apply {
                        put("token", token)
                        put("name", "js")
                    })
                }
                webSocket.send(connectFrame.toString())
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (webSocket !== activeSocket) return
                handleCentrifugoFrame(webSocket, text, chatroomId, token)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (webSocket !== activeSocket) return
                if (running.get()) {
                    val codeInfo = response?.code?.let { " (HTTP $it)" }.orEmpty()
                    scheduleReconnect("${t.message ?: "WebSocket koptu"}$codeInfo")
                }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (webSocket !== activeSocket) return
                if (running.get()) {
                    scheduleReconnect("Bağlantı kapandı ($code)")
                }
            }
        })
    }

    private fun handleCentrifugoFrame(
        webSocket: WebSocket,
        rawText: String,
        chatroomId: Long,
        token: String
    ) {
        val lines = rawText.split('\n')
        for (rawLine in lines) {
            val line = rawLine.trim()
            if (line.isEmpty()) continue

            // Centrifugo boş JSON ping frame -> boş JSON pong yanıtı
            if (line == "{}") {
                webSocket.send("{}")
                continue
            }

            try {
                val obj = JSONObject(line)
                val id = obj.optInt("id", 0)

                // Sunucu error döndüyse
                if (obj.has("error")) {
                    val err = obj.optJSONObject("error")
                    val code = err?.optInt("code", -1) ?: -1
                    val msg = err?.optString("message").orEmpty()
                    val temporary = err?.optBoolean("temporary", true) ?: true
                    if (!temporary && code in 100..199 && code != 109) {
                        listener.onStatus(ConnectionState.ERROR, "Sunucu reddetti ($code): $msg")
                        stopInternal(emitIdle = false)
                        return
                    }
                    scheduleReconnect("Sohbet hatası ($code): $msg")
                    return
                }

                // Connect yanıtı -> Chatroom kanalına abone ol
                if (id == connectCmdId && obj.has("connect")) {
                    val subFrame = JSONObject().apply {
                        put("id", subscribeCmdId)
                        put("subscribe", JSONObject().apply {
                            put("channel", "chatrooms.$chatroomId.v2")
                            put("flag", 1)
                        })
                    }
                    webSocket.send(subFrame.toString())
                    scheduleTokenRenewal(token)
                    continue
                }

                // Subscribe yanıtı -> Başarıyla dinliyor
                if (id == subscribeCmdId && obj.has("subscribe")) {
                    retryAttempt = 0
                    listener.onStatus(
                        ConnectionState.CONNECTED,
                        "Dinleniyor: $activeSlug (oda #$chatroomId)"
                    )
                    continue
                }

                // Disconnect push
                val pushObj = obj.optJSONObject("push") ?: obj
                if (pushObj.has("disconnect")) {
                    val disc = pushObj.optJSONObject("disconnect")
                    val reconnect = disc?.optBoolean("reconnect", true) ?: true
                    if (reconnect) {
                        scheduleReconnect("Sunucu yeniden bağlanmayı istedi")
                    } else {
                        listener.onStatus(
                            ConnectionState.ERROR,
                            "Sunucu bağlantıyı sonlandırdı: ${disc?.optString("reason")}"
                        )
                        stopInternal(emitIdle = false)
                    }
                    return
                }

                // Chat mesajı publication
                val pub = pushObj.optJSONObject("pub") ?: continue
                val pubData = pub.opt("data") ?: continue
                parsePublicationPayload(pubData)
            } catch (_: Exception) {
                // Tekil bozuk satır bağlantıyı düşürmesin
            }
        }
    }

    private fun openPusherSocket(cluster: String, appKey: String, chatroomId: Long) {
        val wsUrl = "wss://ws-$cluster.pusher.com/app/$appKey?protocol=7&client=js&version=8.4.0-rc2&flash=false"
        val request = Request.Builder()
            .url(wsUrl)
            .header("User-Agent", USER_AGENT)
            .header("Origin", "https://kick.com")
            .build()

        listener.onStatus(ConnectionState.CONNECTING, "Pusher bağlantısı kuruluyor...")

        activeSocket = httpClient.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (webSocket !== activeSocket) return
                val sub = JSONObject().apply {
                    put("event", "pusher:subscribe")
                    put("data", JSONObject().apply {
                        put("auth", "")
                        put("channel", "chatrooms.$chatroomId.v2")
                    })
                }
                webSocket.send(sub.toString())
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (webSocket !== activeSocket) return
                try {
                    val obj = JSONObject(text)
                    when (val event = obj.optString("event")) {
                        "pusher:ping" -> {
                            val pong = JSONObject()
                                .put("event", "pusher:pong")
                                .put("data", JSONObject())
                                .toString()
                            webSocket.send(pong)
                        }
                        "pusher_internal:subscription_succeeded" -> {
                            retryAttempt = 0
                            listener.onStatus(
                                ConnectionState.CONNECTED,
                                "Dinleniyor: $activeSlug (oda #$chatroomId)"
                            )
                        }
                        "pusher:error" -> {
                            val dataObj = parseEmbeddedJson(obj.opt("data"))
                            val code = dataObj?.optInt("code", -1) ?: -1
                            scheduleReconnect("Pusher hatası ($code)")
                        }
                        else -> {
                            if (event.contains("ChatMessageEvent")) {
                                parseChatEventData(obj.opt("data"))
                            }
                        }
                    }
                } catch (_: Exception) {
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (webSocket !== activeSocket) return
                if (running.get()) scheduleReconnect(t.message ?: "WebSocket koptu")
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (webSocket !== activeSocket) return
                if (running.get()) scheduleReconnect("Bağlantı kapandı ($code)")
            }
        })
    }

    private fun parsePublicationPayload(pubData: Any) {
        val obj = parseEmbeddedJson(pubData) ?: return
        if (obj.has("event")) {
            val eventName = obj.optString("event")
            if (eventName.contains("ChatMessageEvent")) {
                parseChatEventData(obj.opt("data"))
            }
            return
        }
        // Bazı Centrifugo yayınlarında doğrudan mesaj nesnesi gelebilir
        if (obj.has("content") && obj.has("sender")) {
            emitChatObject(obj)
        }
    }

    private fun parseChatEventData(rawData: Any?) {
        val chatObj = parseEmbeddedJson(rawData) ?: return
        emitChatObject(chatObj)
    }

    private fun emitChatObject(chatObj: JSONObject) {
        val content = chatObj.optString("content", "")
        if (content.isBlank()) return
        val senderObj = chatObj.optJSONObject("sender")
        val sender = senderObj?.optString("username").orEmpty().ifBlank { "Bilinmeyen" }
        val id = chatObj.optString("id").ifBlank { "${System.currentTimeMillis()}_${sender.hashCode()}" }
        val createdAt = chatObj.optString("created_at", "")
        listener.onChatMessage(ChatMessage(id = id, sender = sender, content = content, createdAt = createdAt))
    }

    private fun parseEmbeddedJson(raw: Any?): JSONObject? {
        return when (raw) {
            is JSONObject -> raw
            is String -> {
                val trimmed = raw.trim()
                if (trimmed.startsWith("{")) {
                    try { JSONObject(trimmed) } catch (_: Exception) { null }
                } else null
            }
            else -> null
        }
    }

    private fun scheduleTokenRenewal(token: String) {
        tokenRefreshJob?.cancel()
        val delayMs = computeTokenRefreshDelayMs(token)
        tokenRefreshJob = scope.launch {
            delay(delayMs)
            if (running.get() && !usingPusher) {
                launchConnectCycle(isReconnect = true)
            }
        }
    }

    private fun computeTokenRefreshDelayMs(jwt: String): Long {
        return try {
            val parts = jwt.split('.')
            if (parts.size < 2) return DEFAULT_TOKEN_REFRESH_MS
            val decoded = String(
                Base64.decode(parts[1], Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING),
                Charsets.UTF_8
            )
            val expSec = JSONObject(decoded).optLong("exp", 0L)
            if (expSec <= 0L) return DEFAULT_TOKEN_REFRESH_MS
            val remainingMs = (expSec * 1000L) - System.currentTimeMillis() - (5L * 60L * 1000L)
            remainingMs.coerceIn(MIN_TOKEN_REFRESH_MS, 50L * 60L * 1000L)
        } catch (_: Exception) {
            DEFAULT_TOKEN_REFRESH_MS
        }
    }

    private fun scheduleReconnect(reason: String) {
        if (!running.get()) return
        reconnectJob?.cancel()
        activeSocket?.cancel()
        activeSocket = null
        tokenRefreshJob?.cancel()

        retryAttempt += 1
        // Kick aynı IP'den sık bağlantı denemesini kısıtlayabildiği için kademeli backoff
        val baseDelaySec = min(60.0, 5.0 * 1.8.pow((retryAttempt - 1).coerceAtMost(5).toDouble())).toLong()
        val jitterMs = Random.nextLong(500L, 2500L)
        val totalMs = baseDelaySec * 1000L + jitterMs

        listener.onStatus(
            ConnectionState.RECONNECTING,
            "$reason • ${baseDelaySec} sn içinde tekrar denenecek"
        )

        reconnectJob = scope.launch {
            delay(totalMs)
            if (running.get()) {
                launchConnectCycle(isReconnect = true)
            }
        }
    }

    private class PermanentKickException(message: String) : Exception(message)
}
