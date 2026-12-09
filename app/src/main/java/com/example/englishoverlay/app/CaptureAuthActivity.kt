package com.example.englishoverlay.app

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.util.Log
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import com.example.englishoverlay.common.AppState
import com.example.englishoverlay.ocr.ScreenCaptureService
import com.example.englishoverlay.overlay.OverlayService
import com.example.englishoverlay.overlay.OverlayTileService

/**
 * V4.2 透明跳板 Activity：控制中心磁贴 / 悬浮球重新授权专用。
 *
 * 无界面（透明主题、excludeFromRecents、独立 taskAffinity），只负责：
 * 1. 缺悬浮窗权限时先去系统设置页，回来再继续；
 * 2. 弹系统录屏授权确认（Android 14+ 每次启动必须确认，无法绕过）；
 * 3. 成功后启动捕获 + 悬浮窗服务，立即 moveTaskToBack + finish，
 *    回到之前的前台应用（如班级小管家），不停留在本应用主界面；
 *    用户取消同样立即 finish 回原应用。
 *
 * 已在运行时直接 finish（按需展开面板），不弹任何界面。
 */
class CaptureAuthActivity : AppCompatActivity() {

    private var flowStarted = false
    private var expandAfterAuth = false

    private val overlayPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            if (Settings.canDrawOverlays(this)) {
                requestProjection()
            } else {
                toast("未授予悬浮窗权限，无法显示悬浮球")
                finishToPreviousApp()
            }
        }

    private val mediaProjectionLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            val data = result.data
            if (result.resultCode == Activity.RESULT_OK && data != null) {
                startServices(result.resultCode, data)
            } else {
                toast("未允许屏幕录制，识别未启动")
            }
            finishToPreviousApp()
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 不 setContentView：透明无界面，用户只看到系统授权弹窗。
        expandAfterAuth = intent?.getBooleanExtra(EXTRA_EXPAND_PANEL, false) == true
        if (savedInstanceState != null) {
            // 旋转/重建时授权流程已在进行（launcher 结果会回调），不重复发起。
            flowStarted = savedInstanceState.getBoolean(KEY_FLOW_STARTED, false)
            if (flowStarted) return
        }
        flowStarted = true
        when {
            AppState.isScanning.value && AppState.overlayRunning.value -> {
                // 已授权且在跑：不弹界面，按需展开面板后直接回去。
                if (expandAfterAuth) OverlayService.requestExpandPanel()
                finishToPreviousApp()
            }
            AppState.isScanning.value && Settings.canDrawOverlays(this) -> {
                // 录屏授权仍有效、只缺悬浮窗：直接拉起，不再授权。
                OverlayService.start(this)
                if (expandAfterAuth) OverlayService.requestExpandPanel()
                finishToPreviousApp()
            }
            !Settings.canDrawOverlays(this) -> {
                toast("请先授予悬浮窗权限")
                val intent = Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:$packageName")
                )
                runCatching { overlayPermissionLauncher.launch(intent) }
                    .onFailure {
                        toast("无法打开悬浮窗权限设置页：${it.message}")
                        finishToPreviousApp()
                    }
            }
            else -> requestProjection()
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(KEY_FLOW_STARTED, flowStarted)
    }

    private fun requestProjection() {
        val manager = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        runCatching { mediaProjectionLauncher.launch(manager.createScreenCaptureIntent()) }
            .onFailure {
                Log.e(TAG, "launch screen capture intent failed", it)
                toast("无法打开屏幕录制授权：${it.message}")
                finishToPreviousApp()
            }
    }

    private fun startServices(resultCode: Int, data: Intent) {
        // 先启动录屏前台服务，再启动悬浮窗（与主界面启动顺序一致）。
        runCatching { ScreenCaptureService.start(this, resultCode, data) }
            .onFailure {
                toast("屏幕识别服务启动失败：${it.message}")
                return
            }
        AppState.captureRevoked.value = false
        runCatching { OverlayService.start(this) }
            .onFailure {
                ScreenCaptureService.stop(this, notifyRevoked = false)
                toast("悬浮窗启动失败：${it.message}")
                return
            }
        if (expandAfterAuth) OverlayService.requestExpandPanel()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            OverlayTileService.requestUpdate(this)
        }
        toast("已启动：悬浮球已就绪")
    }

    /** 把本跳板任务退到后台并结束，露出之前的前台应用。 */
    private fun finishToPreviousApp() {
        runCatching { moveTaskToBack(true) }
        finish()
        @Suppress("DEPRECATION")
        overridePendingTransition(0, 0)
    }

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    companion object {
        private const val TAG = "CaptureAuthActivity"
        private const val KEY_FLOW_STARTED = "flow_started"
        const val EXTRA_EXPAND_PANEL = "extra_expand_panel"

        /** 从磁贴/悬浮球服务上下文拉起跳板（新任务，透明无界面）。 */
        fun launch(ctx: Context, expandPanel: Boolean) {
            val intent = Intent(ctx, CaptureAuthActivity::class.java).apply {
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP
                )
                putExtra(EXTRA_EXPAND_PANEL, expandPanel)
            }
            runCatching { ctx.startActivity(intent) }
                .onFailure { Log.e(TAG, "launch CaptureAuthActivity failed", it) }
        }
    }
}
