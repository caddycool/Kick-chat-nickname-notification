package com.kickmention.notifier

import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.LinkedHashSet

data class MonitorUiState(
    val isRunning: Boolean = false,
    val connectionState: ConnectionState = ConnectionState.IDLE,
    val statusMessage: String = "Hazır • Başlatılmadı",
    val channelSlug: String = "revanch",
    val processedMessages: Int = 0,
    val mentionCount: Int = 0,
    val mentions: List<MentionRecord> = emptyList()
)

class MonitorService : Service(), KickRealtimeListener {
    companion object {
        const val ACTION_START = "com.kickmention.notifier.START"
        const val ACTION_STOP = "com.kickmention.notifier.STOP"
        const val ACTION_TEST = "com.kickmention.notifier.TEST"

        private val _uiState = MutableStateFlow(MonitorUiState())
        val uiState: StateFlow<MonitorUiState> = _uiState.asStateFlow()

        fun refreshHistoryFromPrefs(context: Context) {
            val history = AppPrefs.loadHistory(context)
            _uiState.value = _uiState.value.copy(
                mentions = history,
                mentionCount = history.size
            )
        }
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var realtimeClient: KickRealtimeClient

    private var currentConfig: MonitorConfig? = null
    private var activeKeywords: List<String> = emptyList()
    private val seenIds = LinkedHashSet<String>()
    private var lastNotificationUpdateMs = 0L
    private var lastMentionNotifyMs = 0L

    override fun onCreate() {
        super.onCreate()
        NotificationHelper.ensureChannels(this)
        realtimeClient = KickRealtimeClient(serviceScope, this)
        refreshHistoryFromPrefs(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopMonitoring()
                return START_NOT_STICKY
            }
            ACTION_TEST -> {
                val cfg = AppPrefs.loadConfig(this)
                val kw = MentionMatcher.parseKeywords(cfg.keywordsRaw).firstOrNull() ?: "örnek"
                NotificationHelper.showMentionNotification(
                    context = this,
                    channelSlug = cfg.channelSlug.ifBlank { "revanch" },
                    sender = "TestKullanici",
                    message = "Selam @$kw, bildirimlerin sorunsuz çalışıyor!",
                    matchedKeyword = kw
                )
                return START_NOT_STICKY
            }
            else -> {
                startMonitoring()
                return START_STICKY
            }
        }
    }

    private fun startMonitoring() {
        val cfg = AppPrefs.loadConfig(this)
        val slug = cfg.channelSlug
        val keywords = MentionMatcher.parseKeywords(cfg.keywordsRaw)

        if (slug.isBlank() || keywords.isEmpty()) {
            _uiState.value = _uiState.value.copy(
                isRunning = false,
                connectionState = ConnectionState.ERROR,
                statusMessage = "Kanal adı ve en az 1 isim/kelime girin"
            )
            stopSelf()
            return
        }

        currentConfig = cfg
        activeKeywords = keywords
        seenIds.clear()

        val initialNotification = NotificationHelper.buildStatusNotification(
            this,
            "Kick Takibi: $slug",
            "Bağlanıyor..."
        )

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NotificationHelper.STATUS_NOTIFICATION_ID,
                initialNotification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            startForeground(NotificationHelper.STATUS_NOTIFICATION_ID, initialNotification)
        }

        _uiState.value = _uiState.value.copy(
            isRunning = true,
            connectionState = ConnectionState.CONNECTING,
            statusMessage = "Bağlanıyor: $slug...",
            channelSlug = slug,
            processedMessages = 0
        )

        val manualRoomId = cfg.manualChatroomId.toLongOrNull()?.takeIf { it > 0L }
        realtimeClient.start(slug, manualRoomId)
    }

    private fun stopMonitoring() {
        realtimeClient.stop()
        _uiState.value = _uiState.value.copy(
            isRunning = false,
            connectionState = ConnectionState.IDLE,
            statusMessage = "Takip durduruldu"
        )
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onStatus(state: ConnectionState, detail: String) {
        val stillRunning = state != ConnectionState.IDLE && state != ConnectionState.ERROR
        _uiState.value = _uiState.value.copy(
            isRunning = stillRunning,
            connectionState = state,
            statusMessage = detail
        )
        updateStatusNotification(force = true, detail = detail)
    }

    override fun onChatMessage(message: ChatMessage) {
        val cfg = currentConfig ?: return
        synchronized(seenIds) {
            if (!seenIds.add(message.id)) return
            if (seenIds.size > 250) {
                val it = seenIds.iterator()
                if (it.hasNext()) {
                    it.next()
                    it.remove()
                }
            }
        }

        val currentCount = _uiState.value.processedMessages + 1
        _uiState.value = _uiState.value.copy(processedMessages = currentCount)

        if (_uiState.value.connectionState == ConnectionState.CONNECTED) {
            updateStatusNotification(
                force = false,
                detail = "$currentCount mesaj izlendi • ${activeKeywords.joinToString(", ")}"
            )
        }

        val match = MentionMatcher.findMatch(
            senderUsername = message.sender,
            rawContent = message.content,
            keywords = activeKeywords,
            wholeWordOnly = cfg.wholeWordOnly,
            selfUsername = cfg.selfUsername
        ) ?: return

        val now = System.currentTimeMillis()
        val cooldownMs = cfg.cooldownSeconds * 1000L
        if (cooldownMs > 0L && (now - lastMentionNotifyMs) < cooldownMs) {
            return
        }
        lastMentionNotifyMs = now

        val record = MentionRecord(
            id = message.id,
            channelSlug = cfg.channelSlug,
            sender = message.sender,
            content = match.displayContent,
            matchedKeyword = match.keyword,
            timestampMs = now
        )
        val updatedHistory = AppPrefs.appendHistory(this, record)
        _uiState.value = _uiState.value.copy(
            mentions = updatedHistory,
            mentionCount = updatedHistory.size
        )

        NotificationHelper.showMentionNotification(
            context = this,
            channelSlug = cfg.channelSlug,
            sender = message.sender,
            message = match.displayContent,
            matchedKeyword = match.keyword
        )
    }

    private fun updateStatusNotification(force: Boolean, detail: String) {
        val now = System.currentTimeMillis()
        if (!force && (now - lastNotificationUpdateMs) < 3000L) return
        lastNotificationUpdateMs = now

        val slug = currentConfig?.channelSlug ?: "revanch"
        val notification = NotificationHelper.buildStatusNotification(
            this,
            "Kick Takibi: $slug",
            detail
        )
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.notify(NotificationHelper.STATUS_NOTIFICATION_ID, notification)
    }

    override fun onDestroy() {
        realtimeClient.stop()
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
