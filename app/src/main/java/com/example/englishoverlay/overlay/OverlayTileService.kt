package com.example.englishoverlay.overlay

import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import android.os.Build
import android.provider.Settings
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.util.Log
import androidx.annotation.RequiresApi
import com.example.englishoverlay.R
import com.example.englishoverlay.app.CaptureAuthActivity
import com.example.englishoverlay.common.AppState
import com.example.englishoverlay.ocr.ScreenCaptureService
import com.example.englishoverlay.speech.SpeechHub

/**
 * vivo OriginOS 控制中心快捷开关「英语助手悬浮窗」（QuickSettings Tile）。
 *
 * 添加路径：下拉控制中心 → 编辑/自定义 → 在应用快捷功能区找到
 * 「英语助手悬浮窗」长按拖入；或在应用内点「添加到控制中心」
 * （Android 13+ 弹系统确认框，低版本/不支持的机型手动拖入）。
 *
 * 点击行为（V4.2）：
 * - 悬浮窗+识别都在跑：直接关闭两者（磁贴变未激活），不弹界面。
 * - 识别服务在跑、悬浮窗没在（录屏授权仍有效）：直接拉起悬浮窗，无需再授权。
 * - 缺录屏授权/悬浮窗权限：拉起透明跳板 CaptureAuthActivity，只弹
 *   系统录屏确认，成功/取消都立即 finish 回之前的前台应用，不进
 *   主界面。Android 14+ 录屏授权每次启动都必须用户在系统弹窗确认、
 *   授权结果只能用一次，这是系统限制，磁贴无法绕过。
 *
 * 磁贴状态与悬浮窗开关同步：onStartListening/onClick 后按
 * [AppState.overlayRunning] + [AppState.isScanning] 刷新；服务启停时
 * 通过 [requestUpdate] 通知系统重新绑定磁贴刷新状态。
 */
@RequiresApi(Build.VERSION_CODES.N)
class OverlayTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        updateTileState()
    }

    override fun onTileAdded() {
        super.onTileAdded()
        updateTileState()
    }

    override fun onClick() {
        super.onClick()
        if (isLocked) {
            // 锁屏时先解锁再执行，避免在锁屏界面拉起授权流程。
            unlockAndRun { toggle() }
        } else {
            toggle()
        }
    }

    private fun toggle() {
        val overlayOn = AppState.overlayRunning.value
        val scanning = AppState.isScanning.value
        when {
            overlayOn && scanning -> {
                // 都在跑：直接关（主动关闭，不弹撤销提示）。
                runCatching { SpeechHub.manager.stop() }
                AppState.recitationMode.value = false
                OverlayService.stop(this)
                ScreenCaptureService.stop(this, notifyRevoked = false)
                AppState.isScanning.value = false
                AppState.captureRevoked.value = false
                Log.i(TAG, "Tile: stopped overlay + capture")
            }
            scanning && !overlayOn && Settings.canDrawOverlays(this) -> {
                // 录屏授权仍有效、只缺悬浮窗：直接启，不用再授权。
                OverlayService.start(this)
                Log.i(TAG, "Tile: capture already running, started overlay directly")
            }
            else -> {
                // 缺授权：透明跳板只弹系统录屏确认，完成后回之前的前台
                // 应用，不进主界面；悬浮球还在（授权被撤销）则授权后展开面板。
                launchAuthTrampoline(expandPanel = overlayOn)
                Log.i(TAG, "Tile: launching transparent auth trampoline")
            }
        }
        updateTileState()
    }

    private fun launchAuthTrampoline(expandPanel: Boolean) {
        val intent = Intent(this, CaptureAuthActivity::class.java)
            .addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP
            )
            .putExtra(CaptureAuthActivity.EXTRA_EXPAND_PANEL, expandPanel)
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                // Android 14+ 必须用 PendingIntent 版 startActivityAndCollapse。
                val pending = PendingIntent.getActivity(
                    this, 0, intent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
                startActivityAndCollapse(pending)
            } else {
                @Suppress("DEPRECATION")
                startActivityAndCollapse(intent)
            }
        }.onFailure { Log.e(TAG, "launch CaptureAuthActivity from tile failed", it) }
    }

    /** 磁贴状态 = 悬浮窗与识别是否都在跑；副标题写清当前状态。 */
    private fun updateTileState() {
        val tile = qsTile ?: return
        val running = AppState.overlayRunning.value && AppState.isScanning.value
        tile.state = if (running) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.label = TILE_LABEL
        tile.icon = Icon.createWithResource(this, R.drawable.ic_tile_overlay)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.subtitle = if (running) "运行中，点按关闭" else "未启动，点按开启"
        }
        tile.updateTile()
    }

    companion object {
        private const val TAG = "OverlayTileService"
        const val TILE_LABEL = "英语助手悬浮窗"
        const val EXTRA_START_FROM_TILE = "extra_start_from_tile"

        /** 服务启停后通知系统刷新磁贴状态（API 24+；低版本无磁贴直接跳过）。 */
        fun requestUpdate(ctx: Context) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return
            runCatching {
                TileService.requestListeningState(
                    ctx,
                    ComponentName(ctx, OverlayTileService::class.java)
                )
            }.onFailure { Log.w(TAG, "requestListeningState failed", it) }
        }
    }
}
