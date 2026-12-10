package com.example.englishoverlay.app

import android.app.Application
import android.util.Log
import com.example.englishoverlay.ai.AIService
import com.example.englishoverlay.common.AppSettings
import com.example.englishoverlay.common.AppState
import com.example.englishoverlay.common.ThemeAccent
import com.example.englishoverlay.memory.MemoryRepository
import com.example.englishoverlay.speech.SpeechHub

class EnglishApp : Application() {

    override fun onCreate() {
        super.onCreate()
        // 任一模块初始化失败不应拖垮整个 App；失败原因记日志，功能入口处再给出提示。
        AppState.ocrDebugEnabled.value =
            getSharedPreferences("debug", MODE_PRIVATE).getBoolean("ocr_debug", false)
        // 统一设置存储 + 主题色匹配源初始化（设置页改色后全应用即时换色）。
        runCatching {
            AppSettings.init(this)
            ThemeAccent.init(AppSettings.current.accentColor)
        }.onFailure { Log.e(TAG, "AppSettings 初始化失败", it) }
        runCatching { AIService.init(this) }
            .onFailure { Log.e(TAG, "AIService 初始化失败", it) }
        runCatching { SpeechHub.init(this) }
            .onFailure { Log.e(TAG, "SpeechHub 初始化失败", it) }
        runCatching { MemoryRepository.init(this) }
            .onFailure { Log.e(TAG, "MemoryRepository 初始化失败", it) }
    }

    private companion object {
        const val TAG = "EnglishApp"
    }
}
