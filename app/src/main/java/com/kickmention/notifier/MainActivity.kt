package com.kickmention.notifier

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.view.View
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import com.kickmention.notifier.databinding.ActivityMainBinding
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private val adapter = MentionAdapter()

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            startMonitorService()
        } else {
            Toast.makeText(
                this,
                "Bildirim alabilmek için bildirim iznine izin vermelisiniz.",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        ViewCompat.setOnApplyWindowInsetsListener(binding.mainRoot) { view, insets ->
            val systemBars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            view.setPadding(systemBars.left, systemBars.top, systemBars.right, systemBars.bottom)
            insets
        }

        NotificationHelper.ensureChannels(this)
        MonitorService.refreshHistoryFromPrefs(this)

        setupUi()
        loadSavedConfig()
        observeMonitorState()
    }

    private fun setupUi() {
        binding.rvMentions.layoutManager = LinearLayoutManager(this)
        binding.rvMentions.adapter = adapter
        binding.rvMentions.isNestedScrollingEnabled = false

        binding.btnToggle.setOnClickListener {
            if (MonitorService.uiState.value.isRunning) {
                stopMonitorService()
            } else {
                if (!validateAndSaveInputs()) return@setOnClickListener
                ensureNotificationPermissionAndStart()
            }
        }

        binding.btnTest.setOnClickListener {
            validateAndSaveInputs()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                return@setOnClickListener
            }
            val intent = Intent(this, MonitorService::class.java).apply {
                action = MonitorService.ACTION_TEST
            }
            startService(intent)
            Toast.makeText(this, "Test bildirimi gönderildi", Toast.LENGTH_SHORT).show()
        }

        binding.btnBattery.setOnClickListener {
            openBatterySettings()
        }

        binding.btnOpenKick.setOnClickListener {
            val slug = AppPrefs.extractChannelSlug(binding.etChannel.text?.toString().orEmpty())
                .ifBlank { "revanch" }
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://kick.com/$slug")))
        }

        binding.btnClearHistory.setOnClickListener {
            AppPrefs.clearHistory(this)
            MonitorService.refreshHistoryFromPrefs(this)
            Toast.makeText(this, "Geçmiş temizlendi", Toast.LENGTH_SHORT).show()
        }
    }

    private fun loadSavedConfig() {
        val cfg = AppPrefs.loadConfig(this)
        binding.etChannel.setText(cfg.channelSlug.ifBlank { "revanch" })
        binding.etKeywords.setText(cfg.keywordsRaw)
        binding.etSelfUser.setText(cfg.selfUsername)
        binding.etChatroomId.setText(cfg.manualChatroomId)
        binding.switchWholeWord.isChecked = cfg.wholeWordOnly
        binding.etCooldown.setText(cfg.cooldownSeconds.toString())
    }

    private fun validateAndSaveInputs(): Boolean {
        val rawChannel = binding.etChannel.text?.toString().orEmpty()
        val slug = AppPrefs.extractChannelSlug(rawChannel)
        val keywordsRaw = binding.etKeywords.text?.toString().orEmpty().trim()
        val selfUser = binding.etSelfUser.text?.toString().orEmpty().trim()
        val chatroomId = binding.etChatroomId.text?.toString().orEmpty().trim()
        val cooldown = binding.etCooldown.text?.toString()?.toIntOrNull() ?: 0

        if (slug.isBlank()) {
            binding.tilChannel.error = "Geçerli bir Kick kanal adı girin (ör. revanch)"
            return false
        }
        binding.tilChannel.error = null

        if (MentionMatcher.parseKeywords(keywordsRaw).isEmpty()) {
            binding.tilKeywords.error = "En az bir isim veya kelime girin"
            return false
        }
        binding.tilKeywords.error = null

        if (chatroomId.isNotEmpty() && chatroomId.toLongOrNull() == null) {
            binding.tilChatroomId.error = "Chatroom ID yalnızca rakam olmalıdır"
            return false
        }
        binding.tilChatroomId.error = null

        AppPrefs.saveConfig(
            this,
            MonitorConfig(
                channelInput = rawChannel,
                channelSlug = slug,
                keywordsRaw = keywordsRaw,
                selfUsername = selfUser,
                manualChatroomId = chatroomId,
                wholeWordOnly = binding.switchWholeWord.isChecked,
                cooldownSeconds = cooldown.coerceIn(0, 300)
            )
        )
        binding.etChannel.setText(slug)
        return true
    }

    private fun ensureNotificationPermissionAndStart() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                return
            }
        }
        startMonitorService()
    }

    private fun startMonitorService() {
        val intent = Intent(this, MonitorService::class.java).apply {
            action = MonitorService.ACTION_START
        }
        ContextCompat.startForegroundService(this, intent)
    }

    private fun stopMonitorService() {
        val intent = Intent(this, MonitorService::class.java).apply {
            action = MonitorService.ACTION_STOP
        }
        startService(intent)
    }

    private fun observeMonitorState() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                MonitorService.uiState.collect { state ->
                    val statusColor = when (state.connectionState) {
                        ConnectionState.CONNECTED -> ContextCompat.getColor(this@MainActivity, R.color.kick_green)
                        ConnectionState.CONNECTING, ConnectionState.RECONNECTING ->
                            ContextCompat.getColor(this@MainActivity, R.color.status_amber)
                        ConnectionState.ERROR -> ContextCompat.getColor(this@MainActivity, R.color.status_red)
                        ConnectionState.IDLE -> ContextCompat.getColor(this@MainActivity, R.color.text_muted)
                    }

                    binding.statusDot.backgroundTintList = ColorStateList.valueOf(statusColor)
                    binding.tvStatus.text = state.statusMessage
                    binding.tvStats.text = "İzlenen: ${state.processedMessages}  •  Yakalanan: ${state.mentionCount}"

                    if (state.isRunning) {
                        binding.btnToggle.text = "Takibi Durdur"
                        binding.btnToggle.backgroundTintList = ColorStateList.valueOf(
                            ContextCompat.getColor(this@MainActivity, R.color.status_red)
                        )
                        binding.btnToggle.setTextColor(
                            ContextCompat.getColor(this@MainActivity, R.color.white)
                        )
                    } else {
                        binding.btnToggle.text = "Takibi Başlat"
                        binding.btnToggle.backgroundTintList = ColorStateList.valueOf(
                            ContextCompat.getColor(this@MainActivity, R.color.kick_green)
                        )
                        binding.btnToggle.setTextColor(
                            ContextCompat.getColor(this@MainActivity, R.color.bg_dark)
                        )
                    }

                    adapter.submitList(state.mentions)
                    binding.tvEmptyHistory.visibility = if (state.mentions.isEmpty()) View.VISIBLE else View.GONE
                    binding.rvMentions.visibility = if (state.mentions.isEmpty()) View.GONE else View.VISIBLE
                }
            }
        }
    }

    private fun openBatterySettings() {
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        if (pm.isIgnoringBatteryOptimizations(packageName)) {
            Toast.makeText(this, "Pil optimizasyonu zaten devre dışı.", Toast.LENGTH_SHORT).show()
            return
        }
        try {
            val intent = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
            startActivity(intent)
        } catch (_: Exception) {
            Toast.makeText(
                this,
                "Ayarlar > Uygulamalar > Kick Bildirim > Pil > Kısıtlanmamış yolunu seçin.",
                Toast.LENGTH_LONG
            ).show()
        }
    }
}
