package com.example.englishoverlay.app

import com.example.englishoverlay.common.applyLiquidGlassPress

import android.Manifest
import android.app.Activity
import android.app.StatusBarManager
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.drawable.Icon
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.example.englishoverlay.R
import com.example.englishoverlay.ai.AIService
import com.example.englishoverlay.common.AppState
import com.example.englishoverlay.common.HighRefresh
import com.example.englishoverlay.memory.MemoryLibraryActivity
import com.example.englishoverlay.ocr.ScreenCaptureService
import com.example.englishoverlay.overlay.OverlayService
import com.example.englishoverlay.overlay.OverlayTileService
import java.util.function.Consumer
import com.example.englishoverlay.settings.AiSettingsActivity
import com.example.englishoverlay.speech.SpeechHub
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private lateinit var tvMainStatus: TextView

    /** 用户已点启动、正在等某一步权限结果，拿到后继续走启动流程。 */
    private var pendingStart = false

    private val overlayPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            if (Settings.canDrawOverlays(this)) {
                if (pendingStart) continueStartFlow()
            } else {
                pendingStart = false
                toast("未授予悬浮窗权限，无法显示悬浮球。可在系统设置中为本应用开启「显示在其他应用上层」。")
            }
            refreshStatus()
        }

    private val notificationPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (!granted) {
                toast("未授予通知权限：前台服务通知可能不显示，但识别仍可运行。")
            }
            if (pendingStart) continueStartFlow()
            refreshStatus()
        }

    private val mediaProjectionLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            pendingStart = false
            val data = result.data
            if (result.resultCode == Activity.RESULT_OK && data != null) {
                startServices(result.resultCode, data)
            } else {
                toast("未允许屏幕录制，识别未启动。悬浮窗需要识别服务配合才能读取屏幕英文。")
            }
            refreshStatus()
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 144 帧优化：主界面窗口投高刷票（min(144, 设备最高刷新率)），
        // 玻璃按压动效在高刷屏上逐帧跟随；最终刷新率由系统决定。
        window.attributes = window.attributes.apply {
            HighRefresh.applyPreferredRefreshRate(this, this@MainActivity)
        }
        setContentView(R.layout.activity_main)
        applyLiquidGlassPress()

        tvMainStatus = findViewById(R.id.tvMainStatus)

        findViewById<Button>(R.id.btnStartOverlay).setOnClickListener {
            pendingStart = true
            continueStartFlow()
        }
        findViewById<Button>(R.id.btnStopAll).setOnClickListener { stopAll() }
        findViewById<Button>(R.id.btnMemoryLibrary).setOnClickListener {
            startActivity(Intent(this, MemoryLibraryActivity::class.java))
        }
        findViewById<Button>(R.id.btnAiSettings).setOnClickListener {
            startActivity(Intent(this, AiSettingsActivity::class.java))
        }
        findViewById<Button>(R.id.btnAddTile).setOnClickListener { requestAddTile() }

        observeState()
        refreshStatus()
        handleTileStartIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleTileStartIntent(intent)
    }

    /** 控制中心磁贴拉起：缺授权时自动走悬浮窗→通知→录屏授权启动流程。 */
    private fun handleTileStartIntent(intent: Intent?) {
        if (intent?.getBooleanExtra(OverlayTileService.EXTRA_START_FROM_TILE, false) == true) {
            // 消费掉标记，避免旋转/重建时重复弹授权。
            intent.removeExtra(OverlayTileService.EXTRA_START_FROM_TILE)
            if (AppState.overlayRunning.value && AppState.isScanning.value) {
                toast("英语助手悬浮窗已在运行")
                return
            }
            pendingStart = true
            continueStartFlow()
        }
    }

    /**
     * 「添加到控制中心」：Android 13+ 用 StatusBarManager.requestAddTileService
     * 弹系统确认框；低版本或 vivo 等机型不支持时提示手动添加路径。
     */
    private fun requestAddTile() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            toast(TILE_MANUAL_HINT)
            return
        }
        val statusBar = getSystemService(StatusBarManager::class.java)
        if (statusBar == null) {
            toast(TILE_MANUAL_HINT)
            return
        }
        runCatching {
            statusBar.requestAddTileService(
                ComponentName(this, OverlayTileService::class.java),
                OverlayTileService.TILE_LABEL,
                Icon.createWithResource(this, R.drawable.ic_tile_overlay),
                mainExecutor,
                Consumer<Int> { result ->
                    runOnUiThread {
                        toast(
                            when (result) {
                                StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ADDED ->
                                    "已添加到控制中心：下拉即可点「英语助手悬浮窗」开关"
                                StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED ->
                                    "控制中心已有「英语助手悬浮窗」快捷开关"
                                else -> TILE_MANUAL_HINT
                            }
                        )
                    }
                }
            )
        }.onFailure { toast(TILE_MANUAL_HINT) }
    }

    override fun onResume() {
        super.onResume()
        refreshStatus()
    }

    /**
     * 启动顺序：悬浮窗权限 → 通知权限（Android 13+）→ MediaProjection 系统授权 → 启动两个服务。
     * Android 14+ 要求每次启动录屏都重新走系统授权弹窗，且授权结果只能用一次，
     * 因此 resultCode/data 直接交给 ScreenCaptureService，不缓存复用。
     */
    private fun continueStartFlow() {
        if (!Settings.canDrawOverlays(this)) {
            toast("请先授予悬浮窗权限")
            val intent = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:$packageName")
            )
            runCatching { overlayPermissionLauncher.launch(intent) }
                .onFailure {
                    pendingStart = false
                    toast("无法打开悬浮窗权限设置页：${it.message}")
                }
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            return
        }
        val projectionManager =
            getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        runCatching { mediaProjectionLauncher.launch(projectionManager.createScreenCaptureIntent()) }
            .onFailure {
                pendingStart = false
                toast("无法打开屏幕录制授权：${it.message}")
            }
    }

    private fun startServices(resultCode: Int, data: Intent) {
        // 先启动录屏前台服务（其内部用授权结果创建 MediaProjection 并 startForeground），
        // 再启动悬浮窗，避免悬浮面板先出现被识别进画面。
        runCatching { ScreenCaptureService.start(this, resultCode, data) }
            .onFailure {
                toast("屏幕识别服务启动失败：${it.message}")
                return
            }
        runCatching { OverlayService.start(this) }
            .onFailure {
                ScreenCaptureService.stop(this, notifyRevoked = false)
                toast("悬浮窗启动失败：${it.message}")
                return
            }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            OverlayTileService.requestUpdate(this)
        }
        toast("已启动：切到其他 App 即可看到悬浮球")
        refreshStatus()
    }

    private fun stopAll() {
        runCatching { OverlayService.stop(this) }
        runCatching { ScreenCaptureService.stop(this, notifyRevoked = false) }
        runCatching { AIService.cancelAll() }
        runCatching { SpeechHub.manager.stop() }
        AppState.isScanning.value = false
        AppState.captureRevoked.value = false
        AppState.recitationMode.value = false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            OverlayTileService.requestUpdate(this)
        }
        toast("已停止悬浮窗、屏幕识别与朗读")
        refreshStatus()
    }

    private fun observeState() {
        lifecycleScope.launch {
            AppState.isScanning.collect { refreshStatus() }
        }
        lifecycleScope.launch {
            AppState.aiStatus.collect { refreshStatus() }
        }
        lifecycleScope.launch {
            AppState.memoryMode.collect { refreshStatus() }
        }
        lifecycleScope.launch {
            AppState.recitationMode.collect { refreshStatus() }
        }
        lifecycleScope.launch {
            AppState.lastError.collect { error ->
                if (!error.isNullOrBlank()) refreshStatus()
            }
        }
    }

    private fun refreshStatus() {
        if (!::tvMainStatus.isInitialized) return
        val overlayGranted = Settings.canDrawOverlays(this)
        val notificationGranted =
            Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
                ContextCompat.checkSelfPermission(
                    this, Manifest.permission.POST_NOTIFICATIONS
                ) == PackageManager.PERMISSION_GRANTED
        val aiConfig = runCatching { AIService.config() }.getOrNull()
        val aiText = when {
            aiConfig == null -> "AI：状态未知"
            !aiConfig.enabled -> "AI：未启用（本地词典粗译）"
            aiConfig.apiKey.isBlank() -> "AI：已启用但未配置 API Key"
            else -> "AI：${aiConfig.provider.displayName} / ${aiConfig.model.ifBlank { "未填模型" }}"
        }
        val error = AppState.lastError.value
        tvMainStatus.text = buildString {
            append("悬浮窗权限：").append(if (overlayGranted) "已授予" else "未授予").append('\n')
            append("通知权限：").append(if (notificationGranted) "已授予" else "未授予").append('\n')
            append("屏幕识别：").append(if (AppState.isScanning.value) "运行中" else "未运行").append('\n')
            if (AppState.captureRevoked.value) {
                append("录屏授权：已被系统停止，点悬浮球或控制中心磁贴重新授权\n")
            }
            append("记忆模式：").append(if (AppState.memoryMode.value) "进行中" else "未开启").append('\n')
            append("背诵辅助：").append(if (AppState.recitationMode.value) "进行中" else "未开启").append('\n')
            append("AI 状态：").append(AppState.aiStatus.value.name).append('\n')
            append(aiText)
            if (!error.isNullOrBlank()) append("\n最近错误：").append(error)
        }
    }

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
    }

    companion object {
        /** vivo OriginOS 手动添加磁贴路径（低版本/系统弹窗不支持时）。 */
        private const val TILE_MANUAL_HINT =
            "请手动添加：下拉控制中心 → 编辑/自定义 → 在应用快捷功能区找到" +
                "「英语助手悬浮窗」，长按拖入控制中心"
    }
}
