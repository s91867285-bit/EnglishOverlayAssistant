package com.example.englishoverlay.app

import android.Manifest
import android.app.Activity
import android.app.StatusBarManager
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.Icon
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.SpannableString
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.lifecycle.lifecycleScope
import com.example.englishoverlay.R
import com.example.englishoverlay.ai.AIService
import com.example.englishoverlay.common.AppState
import com.example.englishoverlay.common.HighRefresh
import com.example.englishoverlay.common.applyPressFeedback
import com.example.englishoverlay.memory.MemoryLibraryActivity
import com.example.englishoverlay.memory.MemoryRepository
import com.example.englishoverlay.ocr.ScreenCaptureService
import com.example.englishoverlay.overlay.OverlayService
import com.example.englishoverlay.overlay.OverlayTileService
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.snackbar.Snackbar
import java.util.function.Consumer
import com.example.englishoverlay.settings.AiSettingsActivity
import com.example.englishoverlay.speech.SpeechHub
import com.example.englishoverlay.update.AppUpdater
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private lateinit var tvMainStatus: TextView
    private var usageExpanded = true
    private var memorySessionCount: Int? = null
    private var memoryItemCount: Int? = null
    private var windowBottomInset = 0

    /** 用户已点启动、正在等某一步权限结果，拿到后继续走启动流程。 */
    private var pendingStart = false

    /** 应用内更新：检查防重入、下载任务、等安装授权回来后继续安装的 APK。 */
    private var updateCheckInFlight = false
    private var updateDownloadJob: Job? = null
    private var pendingInstallFile: File? = null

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
        // 按压动效在高刷屏上逐帧跟随；最终刷新率由系统决定。
        window.attributes = window.attributes.apply {
            HighRefresh.applyPreferredRefreshRate(this, this@MainActivity)
        }
        setContentView(R.layout.activity_main)
        applyWindowInsets()

        tvMainStatus = findViewById(R.id.tvMainStatus)

        val btnStart = findViewById<Button>(R.id.btnStartOverlay)
        val btnStop = findViewById<Button>(R.id.btnStopAll)
        btnStart.setOnClickListener {
            pendingStart = true
            continueStartFlow()
        }
        btnStop.setOnClickListener { stopAll() }
        // 功能行容器沿用原按钮 ID，点击逻辑不变。
        findViewById<View>(R.id.btnMemoryLibrary).setOnClickListener {
            startActivity(Intent(this, MemoryLibraryActivity::class.java))
            applySharedAxisTransition()
        }
        findViewById<View>(R.id.btnAiSettings).setOnClickListener {
            startActivity(Intent(this, AiSettingsActivity::class.java))
            applySharedAxisTransition()
        }
        findViewById<View>(R.id.btnAddTile).setOnClickListener { showTileBottomSheet() }
        findViewById<TextView>(R.id.tvCheckUpdateSubtitle).text =
            "当前 ${AppUpdater.currentVersionName}"
        findViewById<View>(R.id.btnCheckUpdate).setOnClickListener {
            checkForUpdate(manual = true)
        }

        // 权限格「去授权」：走原有授权入口，但不进入启动流程（pendingStart 保持 false）。
        findViewById<View>(R.id.btnOverlayPermAction).setOnClickListener {
            requestOverlayPermission(fromStartFlow = false)
        }
        findViewById<View>(R.id.btnNotificationPermAction).setOnClickListener {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }

        setupUsageSection()
        highlightQuotedButtons(
            R.id.tvStep1Desc, R.id.tvStep2Desc, R.id.tvStep3Desc,
            R.id.tvStep4Desc, R.id.tvStep5Desc, R.id.tvStep6Desc
        )

        // 深夜词典按下反馈：scale 0.98 + 提亮，120ms（替代原玻璃风按压）。
        btnStart.applyPressFeedback(cornerRadiusDp = 14f)
        btnStop.applyPressFeedback(cornerRadiusDp = 14f)
        findViewById<View>(R.id.btnMemoryLibrary).applyPressFeedback()
        findViewById<View>(R.id.btnAiSettings).applyPressFeedback()
        findViewById<View>(R.id.btnAddTile).applyPressFeedback()
        findViewById<View>(R.id.btnCheckUpdate).applyPressFeedback()
        findViewById<View>(R.id.rowUsageHeader).applyPressFeedback()

        observeState()
        observeMemoryCounts()
        refreshStatus()
        handleTileStartIntent(intent)
        // 启动时静默检查更新一次（每进程一次）：有新版才弹窗，无新版/失败不打扰。
        if (!silentUpdateChecked) {
            silentUpdateChecked = true
            checkForUpdate(manual = false)
        }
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
     * 「添加到控制中心」点击先出 3 步指引 BottomSheet；
     * 点「通过系统弹窗添加」走原 requestAddTile 系统弹窗逻辑，不变。
     */
    private fun showTileBottomSheet() {
        val dialog = BottomSheetDialog(this)
        val sheet = layoutInflater.inflate(R.layout.layout_bottom_sheet_tile, null)
        dialog.setContentView(sheet)
        highlightQuotedButtonsIn(sheet, R.id.tvTileStep1Desc, R.id.tvTileStep2Desc, R.id.tvTileStep3Desc)
        sheet.findViewById<Button>(R.id.btnTileSheetAdd).apply {
            applyPressFeedback(cornerRadiusDp = 14f)
            setOnClickListener {
                dialog.dismiss()
                requestAddTile()
            }
        }
        sheet.findViewById<Button>(R.id.btnTileSheetClose).apply {
            applyPressFeedback(cornerRadiusDp = 14f)
            setOnClickListener { dialog.dismiss() }
        }
        dialog.show()
    }

    /**
     * 「添加到控制中心」：Android 13+ 用 StatusBarManager.requestAddTileService
     * 弹系统确认框；低版本或 vivo 等机型不支持时提示手动添加路径。
     */
    private fun requestAddTile() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            showCapsuleSnackbar(TILE_MANUAL_HINT)
            return
        }
        val statusBar = getSystemService(StatusBarManager::class.java)
        if (statusBar == null) {
            showCapsuleSnackbar(TILE_MANUAL_HINT)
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
                        when (result) {
                            StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ADDED ->
                                toast("已添加到控制中心：下拉即可点「英语助手悬浮窗」开关")
                            StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED ->
                                toast("控制中心已有「英语助手悬浮窗」快捷开关")
                            else -> showCapsuleSnackbar(TILE_MANUAL_HINT)
                        }
                    }
                }
            )
        }.onFailure { showCapsuleSnackbar(TILE_MANUAL_HINT) }
    }

    override fun onResume() {
        super.onResume()
        refreshStatus()
        // 从「安装未知应用」设置页回来且已授权：继续刚才的安装。
        val pending = pendingInstallFile
        if (pending != null && AppUpdater.canInstallPackages(this)) {
            pendingInstallFile = null
            installUpdate(pending)
        }
    }

    // ---- 应用内更新（GitHub Releases） ----

    private fun checkForUpdate(manual: Boolean) {
        if (updateCheckInFlight) {
            if (manual) toast("正在检查更新，请稍候")
            return
        }
        updateCheckInFlight = true
        if (manual) {
            findViewById<TextView>(R.id.tvCheckUpdateSubtitle).text = "正在检查更新…"
        }
        lifecycleScope.launch {
            val result = runCatching { AppUpdater.checkForUpdate() }
                .getOrElse { AppUpdater.CheckResult.Failed("检查更新失败，请稍后再试") }
            updateCheckInFlight = false
            findViewById<TextView>(R.id.tvCheckUpdateSubtitle)?.text =
                "当前 ${AppUpdater.currentVersionName}"
            if (isFinishing || isDestroyed) return@launch
            when (result) {
                is AppUpdater.CheckResult.UpdateAvailable ->
                    showUpdateDialog(result.info)
                is AppUpdater.CheckResult.UpToDate ->
                    if (manual) toast("已是最新版本（当前 ${AppUpdater.currentVersionName}）")
                is AppUpdater.CheckResult.Failed ->
                    if (manual) toast(result.message)
            }
        }
    }

    private fun showUpdateDialog(info: AppUpdater.ReleaseInfo) {
        val view = layoutInflater.inflate(R.layout.dialog_update_available, null)
        view.findViewById<TextView>(R.id.tvUpdateVersion).text =
            "${info.tagName} · 当前 ${AppUpdater.currentVersionName}"
        view.findViewById<TextView>(R.id.tvUpdateNotes).text =
            info.notes.ifBlank { "本次更新未附说明，点「立即更新」下载安装新版。" }
        val dialog = AlertDialog.Builder(this).setView(view).create()
        view.findViewById<Button>(R.id.btnUpdateLater).apply {
            applyPressFeedback(cornerRadiusDp = 14f)
            setOnClickListener { dialog.dismiss() }
        }
        view.findViewById<Button>(R.id.btnUpdateNow).apply {
            applyPressFeedback(cornerRadiusDp = 14f)
            setOnClickListener {
                dialog.dismiss()
                startUpdateDownload(info)
            }
        }
        dialog.show()
    }

    private fun startUpdateDownload(info: AppUpdater.ReleaseInfo) {
        if (updateDownloadJob?.isActive == true) {
            toast("更新正在下载中")
            return
        }
        val view = layoutInflater.inflate(R.layout.dialog_update_progress, null)
        val progressBar = view.findViewById<ProgressBar>(R.id.pbUpdateProgress)
        val progressText = view.findViewById<TextView>(R.id.tvUpdateProgressText)
        view.findViewById<TextView>(R.id.tvUpdateProgressTitle).text =
            "正在下载 ${info.tagName}"
        val dialog = AlertDialog.Builder(this).setView(view).create()
        dialog.setCanceledOnTouchOutside(false)
        dialog.setCancelable(false)
        view.findViewById<Button>(R.id.btnUpdateCancel).apply {
            applyPressFeedback(cornerRadiusDp = 14f)
            setOnClickListener {
                AppUpdater.cancelDownload()
                updateDownloadJob?.cancel()
            }
        }
        dialog.show()

        updateDownloadJob = lifecycleScope.launch {
            try {
                val apk = AppUpdater.downloadApk(this@MainActivity, info) { downloaded, total ->
                    runOnUiThread {
                        if (total > 0) {
                            val percent = (downloaded * 100 / total).toInt().coerceIn(0, 100)
                            progressBar.isIndeterminate = false
                            progressBar.progress = percent
                            progressText.text =
                                "$percent% · ${formatMb(downloaded)} / ${formatMb(total)}"
                        } else {
                            progressBar.isIndeterminate = true
                            progressText.text = "已下载 ${formatMb(downloaded)}"
                        }
                    }
                }
                dialog.dismiss()
                if (!isFinishing && !isDestroyed) installOrGuide(apk)
            } catch (e: CancellationException) {
                dialog.dismiss()
                if (!isFinishing && !isDestroyed) toast("已取消下载更新")
            } catch (e: Exception) {
                dialog.dismiss()
                if (!isFinishing && !isDestroyed) {
                    toast(e.message ?: "下载更新失败，请稍后再试")
                }
            }
        }
    }

    private fun formatMb(bytes: Long): String =
        String.format("%.1f MB", bytes / 1024.0 / 1024.0)

    /** 已授权直接拉起安装器；未授权先说明并引导去系统设置，回来自动继续。 */
    private fun installOrGuide(apk: File) {
        if (AppUpdater.canInstallPackages(this)) {
            installUpdate(apk)
            return
        }
        pendingInstallFile = apk
        val dialog = AlertDialog.Builder(this)
            .setTitle("需要安装权限")
            .setMessage(
                "新版已下载完成。首次在应用内更新需要允许本应用「安装未知应用」，" +
                    "点「去设置」开启后返回本页，会自动继续安装。"
            )
            .setNegativeButton("稍后") { _, _ -> pendingInstallFile = null }
            .setPositiveButton("去设置") { _, _ ->
                if (!AppUpdater.openInstallPermissionSettings(this)) {
                    pendingInstallFile = null
                    toast("无法打开安装权限设置页，请到系统设置中手动允许本应用安装未知应用")
                }
            }
            .show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE)
            ?.setTextColor(ContextCompat.getColor(this, R.color.accent))
        dialog.getButton(AlertDialog.BUTTON_NEGATIVE)
            ?.setTextColor(ContextCompat.getColor(this, R.color.text_2))
    }

    private fun installUpdate(apk: File) {
        runCatching { AppUpdater.installApk(this, apk) }
            .onFailure { toast(it.message ?: "无法拉起系统安装器，请稍后再试") }
    }

    /**
     * 启动顺序：悬浮窗权限 → 通知权限（Android 13+）→ MediaProjection 系统授权 → 启动两个服务。
     * Android 14+ 要求每次启动录屏都重新走系统授权弹窗，且授权结果只能用一次，
     * 因此 resultCode/data 直接交给 ScreenCaptureService，不缓存复用。
     */
    private fun continueStartFlow() {
        if (!Settings.canDrawOverlays(this)) {
            requestOverlayPermission(fromStartFlow = true)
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

    /** 原启动流程的悬浮窗权限入口，抽出供权限格「去授权」复用；逻辑与原内联代码一致。 */
    private fun requestOverlayPermission(fromStartFlow: Boolean) {
        if (fromStartFlow) toast("请先授予悬浮窗权限")
        val intent = Intent(
            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
            Uri.parse("package:$packageName")
        )
        runCatching { overlayPermissionLauncher.launch(intent) }
            .onFailure {
                pendingStart = false
                toast("无法打开悬浮窗权限设置页：${it.message}")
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
            AppState.overlayRunning.collect { refreshStatus() }
        }
        lifecycleScope.launch {
            AppState.captureRevoked.collect { refreshStatus() }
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

    /** 记忆库行副标题：轻量收集会话/记录数，读不到时保留 XML 默认文案。 */
    private fun observeMemoryCounts() {
        runCatching {
            lifecycleScope.launch {
                runCatching {
                    MemoryRepository.sessions().collect { sessions ->
                        memorySessionCount = sessions.size
                        refreshMemorySubtitle()
                    }
                }
            }
            lifecycleScope.launch {
                runCatching {
                    MemoryRepository.allItemsFlow().collect { items ->
                        memoryItemCount = items.size
                        refreshMemorySubtitle()
                    }
                }
            }
        }
    }

    private fun refreshMemorySubtitle() {
        val sessions = memorySessionCount ?: return
        val items = memoryItemCount ?: return
        findViewById<TextView>(R.id.tvMemoryLibrarySubtitle)?.text =
            "$sessions 个会话 · $items 条记录"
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
        val aiReady = aiConfig != null && aiConfig.enabled && aiConfig.apiKey.isNotBlank()
        val running = AppState.isScanning.value || AppState.overlayRunning.value

        // 顶栏副标题 + 主控卡大字 + 状态联动按钮显隐
        tvMainStatus.text = if (running) {
            "运行中 · ${if (aiReady) "AI" else "本地词典"}"
        } else {
            "未启动"
        }
        findViewById<TextView>(R.id.tvRunState).text = if (running) "运行中" else "未启动"
        findViewById<View>(R.id.dotRunState).setBackgroundResource(
            if (running) R.drawable.dot_mint else R.drawable.dot_gray
        )
        findViewById<View>(R.id.btnStartOverlay).visibility =
            if (running) View.GONE else View.VISIBLE
        findViewById<View>(R.id.btnStopAll).visibility =
            if (running) View.VISIBLE else View.GONE

        // 录屏授权被停 / 最近错误
        val note = buildString {
            if (AppState.captureRevoked.value) {
                append("录屏授权已被系统停止，点悬浮球或控制中心磁贴重新授权")
            }
            val error = AppState.lastError.value
            if (!error.isNullOrBlank()) {
                if (isNotEmpty()) append('\n')
                append("最近错误：").append(error)
            }
        }
        findViewById<TextView>(R.id.tvRunNote).apply {
            text = note
            visibility = if (note.isEmpty()) View.GONE else View.VISIBLE
            setTextColor(
                ContextCompat.getColor(
                    this@MainActivity,
                    if (AppState.lastError.value.isNullOrBlank()) R.color.accent else R.color.danger
                )
            )
        }

        // 状态网格
        bindPermissionCell(
            cellId = R.id.cellOverlayPerm,
            dotId = R.id.dotOverlayPerm,
            valueId = R.id.tvOverlayPermValue,
            actionId = R.id.btnOverlayPermAction,
            granted = overlayGranted
        )
        bindPermissionCell(
            cellId = R.id.cellNotificationPerm,
            dotId = R.id.dotNotificationPerm,
            valueId = R.id.tvNotificationPermValue,
            actionId = R.id.btnNotificationPermAction,
            granted = notificationGranted
        )
        bindStatusCell(
            dotId = R.id.dotScanning,
            valueId = R.id.tvScanningValue,
            dotRes = when {
                AppState.captureRevoked.value -> R.drawable.dot_danger
                AppState.isScanning.value -> R.drawable.dot_mint
                else -> R.drawable.dot_gray
            },
            value = when {
                AppState.captureRevoked.value -> "授权已停止"
                AppState.isScanning.value -> "运行中"
                else -> "未运行"
            }
        )
        bindStatusCell(
            dotId = R.id.dotMemoryMode,
            valueId = R.id.tvMemoryModeValue,
            dotRes = if (AppState.memoryMode.value) R.drawable.dot_mint else R.drawable.dot_gray,
            value = if (AppState.memoryMode.value) "进行中" else "未开启"
        )
        bindStatusCell(
            dotId = R.id.dotRecitationMode,
            valueId = R.id.tvRecitationModeValue,
            dotRes = if (AppState.recitationMode.value) R.drawable.dot_ice else R.drawable.dot_gray,
            value = if (AppState.recitationMode.value) "进行中" else "未开启"
        )

        // AI 跨两列格 + AI 设置行副标题（服务商 · 状态）
        val aiStatusText = aiStatusLabel(AppState.aiStatus.value.name)
        val aiValue = when {
            aiConfig == null -> "状态未知"
            !aiConfig.enabled -> "未启用 · 本地词典粗译"
            aiConfig.apiKey.isBlank() -> "已启用 · 未配置 API Key"
            else -> "${aiConfig.provider.displayName} / " +
                "${aiConfig.model.ifBlank { "未填模型" }} · $aiStatusText"
        }
        val aiSubtitle = when {
            aiConfig == null -> "状态未知"
            !aiConfig.enabled -> "未启用 · 本地词典粗译"
            aiConfig.apiKey.isBlank() -> "${aiConfig.provider.displayName} · 未配置 API Key"
            else -> "${aiConfig.provider.displayName} · $aiStatusText"
        }
        bindStatusCell(
            dotId = R.id.dotAi,
            valueId = R.id.tvAiValue,
            dotRes = when {
                aiConfig == null || !aiConfig.enabled -> R.drawable.dot_gray
                aiConfig.apiKey.isBlank() -> R.drawable.dot_accent
                AppState.aiStatus.value.name == "FAILED" -> R.drawable.dot_danger
                AppState.aiStatus.value.name in
                    setOf("ANALYZING", "TRANSLATING", "WAITING_NETWORK") -> R.drawable.dot_ice
                else -> R.drawable.dot_mint
            },
            value = aiValue
        )
        findViewById<TextView>(R.id.tvAiSettingsSubtitle).text = aiSubtitle
    }

    /** AiStatus 枚举 → 中文；未知值原样显示。 */
    private fun aiStatusLabel(name: String): String = when (name) {
        "DISABLED" -> "未启用"
        "IDLE" -> "空闲"
        "ANALYZING" -> "分析中"
        "TRANSLATING" -> "翻译中"
        "DONE" -> "已完成"
        "WAITING_NETWORK" -> "等待网络"
        "FAILED" -> "失败"
        else -> name
    }

    private fun bindStatusCell(dotId: Int, valueId: Int, dotRes: Int, value: String) {
        findViewById<View>(dotId).setBackgroundResource(dotRes)
        findViewById<TextView>(valueId).text = value
    }

    /** 权限格：未授予时 accent_soft 底 + 「去授权」，已授予恢复 surface_2。 */
    private fun bindPermissionCell(
        cellId: Int,
        dotId: Int,
        valueId: Int,
        actionId: Int,
        granted: Boolean
    ) {
        findViewById<View>(cellId).setBackgroundResource(
            if (granted) R.drawable.bg_surface2 else R.drawable.bg_accent_soft
        )
        bindStatusCell(
            dotId = dotId,
            valueId = valueId,
            dotRes = if (granted) R.drawable.dot_mint else R.drawable.dot_accent,
            value = if (granted) "已授予" else "未授予"
        )
        findViewById<View>(actionId).visibility = if (granted) View.GONE else View.VISIBLE
    }

    // ---- 使用说明折叠（首次默认展开，之后记住选择；首次之后默认折叠） ----

    private fun setupUsageSection() {
        val prefs = getSharedPreferences(PREFS_MAIN_UI, MODE_PRIVATE)
        usageExpanded = if (prefs.contains(KEY_USAGE_EXPANDED)) {
            prefs.getBoolean(KEY_USAGE_EXPANDED, false)
        } else {
            // 首次展开展示，落盘为折叠：下次进入默认折叠，除非用户手动改过。
            prefs.edit().putBoolean(KEY_USAGE_EXPANDED, false).apply()
            true
        }
        applyUsageExpanded(animateChevron = false)
        findViewById<View>(R.id.rowUsageHeader).setOnClickListener {
            usageExpanded = !usageExpanded
            prefs.edit().putBoolean(KEY_USAGE_EXPANDED, usageExpanded).apply()
            applyUsageExpanded(animateChevron = true)
        }
    }

    private fun applyUsageExpanded(animateChevron: Boolean) {
        findViewById<View>(R.id.tvUsage).visibility =
            if (usageExpanded) View.VISIBLE else View.GONE
        val chevron = findViewById<ImageView>(R.id.ivUsageChevron)
        val target = if (usageExpanded) 180f else 0f
        if (animateChevron) {
            chevron.animate().rotation(target).setDuration(200).start()
        } else {
            chevron.rotation = target
        }
    }

    // ---- 视觉小工具 ----

    /** 状态栏/手势条 inset：内容不被遮挡。 */
    private fun applyWindowInsets() {
        val content = findViewById<View>(R.id.contentRoot)
        val baseTop = content.paddingTop
        val baseBottom = content.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(content) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            windowBottomInset = bars.bottom
            view.updatePadding(top = baseTop + bars.top, bottom = baseBottom + bars.bottom)
            insets
        }
    }

    /** 页面切换 shared-axis：位移约 30dp + 淡入，250ms。 */
    private fun applySharedAxisTransition() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            overrideActivityTransition(
                OVERRIDE_TRANSITION_OPEN,
                R.anim.slide_in_right,
                R.anim.slide_out_left
            )
        } else {
            @Suppress("DEPRECATION")
            overridePendingTransition(R.anim.slide_in_right, R.anim.slide_out_left)
        }
    }

    /** 步骤说明中「按钮名」accent 色 + 加粗。 */
    private fun highlightQuotedButtons(vararg ids: Int) =
        highlightQuotedButtonsIn(window.decorView, *ids)

    private fun highlightQuotedButtonsIn(root: View, vararg ids: Int) {
        val accent = ContextCompat.getColor(this, R.color.accent)
        for (id in ids) {
            val textView = root.findViewById<TextView>(id) ?: continue
            val raw = textView.text?.toString() ?: continue
            val spannable = SpannableString(raw)
            var from = 0
            while (true) {
                val open = raw.indexOf('「', from)
                if (open < 0) break
                val close = raw.indexOf('」', open)
                if (close < 0) break
                spannable.setSpan(
                    ForegroundColorSpan(accent), open, close + 1,
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                )
                spannable.setSpan(
                    StyleSpan(Typeface.BOLD), open, close + 1,
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                )
                from = close + 1
            }
            textView.text = spannable
        }
    }

    /** 底部胶囊 Snackbar：surface_2 底 + outline 描边，替代手动添加磁贴的长 Toast。 */
    private fun showCapsuleSnackbar(message: String) {
        val root = findViewById<View>(R.id.rootScroll)
        val snackbar = Snackbar.make(root, message, 6000)
        val density = resources.displayMetrics.density
        val capsule = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 999f * density
            setColor(ContextCompat.getColor(this@MainActivity, R.color.surface_2))
            setStroke(
                (1f * density).toInt().coerceAtLeast(1),
                ContextCompat.getColor(this@MainActivity, R.color.outline)
            )
        }
        snackbar.view.background = capsule
        snackbar.setTextColor(ContextCompat.getColor(this, R.color.text_1))
        snackbar.view.findViewById<TextView>(
            com.google.android.material.R.id.snackbar_text
        )?.maxLines = 4
        (snackbar.view.layoutParams as? ViewGroup.MarginLayoutParams)?.let { params ->
            val margin = (16f * density).toInt()
            params.setMargins(margin, margin, margin, margin + windowBottomInset)
            if (params is FrameLayout.LayoutParams) params.gravity = Gravity.BOTTOM
            snackbar.view.layoutParams = params
        }
        snackbar.show()
    }

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
    }

    companion object {
        /** 静默检查每进程只跑一次，避免旋转重建重复弹窗。 */
        private var silentUpdateChecked = false

        private const val PREFS_MAIN_UI = "main_ui"
        private const val KEY_USAGE_EXPANDED = "usage_expanded"

        /** vivo OriginOS 手动添加磁贴路径（低版本/系统弹窗不支持时）。 */
        private const val TILE_MANUAL_HINT =
            "请手动添加：下拉控制中心 → 编辑/自定义 → 在应用快捷功能区找到" +
                "「英语助手悬浮窗」，长按拖入控制中心"
    }
}
