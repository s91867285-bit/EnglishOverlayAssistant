package com.example.englishoverlay.speech

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import com.example.englishoverlay.common.AppSettings
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Locale

/**
 * Android 系统 TTS 封装（美式英语）。
 *
 * - 长文本按句切分后逐句入队，utterance 回调推进句索引；
 * - [pause] = 停止当前发声并记住句索引，[resume] 从该句重新朗读；
 * - TTS 尚未初始化完成时调用 [speak] 会暂存，初始化成功后自动播放；
 * - 所有可变状态都在 [lock] 内修改，回调来自 TTS 内部线程也不会竞态。
 */
class SpeechManager(context: Context) {

    private val appContext = context.applicationContext
    private val lock = Any()

    private var tts: TextToSpeech? = null
    private var ready = false
    private var shutdownDone = false

    /** TTS 初始化失败后置 true：speak 直接复位状态返回，不卡「播放中」。 */
    @Volatile
    private var initFailed = false

    private var audioFocusRequest: AudioFocusRequest? = null
    private var audioFocusHeld = false

    /** 基础语速：设置页语速为准，[setRate] 亦可改；单词朗读在此基础上放慢。 */
    private var baseRate = AppSettings.current.speechRate

    /** 基础音调：设置页音调为准，[setPitch] 亦可改；每次入队朗读前应用。 */
    private var basePitch = AppSettings.current.speechPitch

    /**
     * 朗读前同步设置页语速/音调：工具页、记忆库、背诵辅助、悬浮窗
     * 所有朗读入口统一生效，不依赖悬浮窗是否运行过。
     */
    private fun syncSettings() {
        val settings = AppSettings.current
        synchronized(lock) {
            baseRate = settings.speechRate
            basePitch = settings.speechPitch
        }
    }

    /** 当前朗读队列（已展开 repeat），[currentIndex] 为正在/将要朗读的句子下标。 */
    private var sentences: List<String> = emptyList()
    private var currentIndex = 0

    /**
     * 每次 speak/stop/pause 自增。utteranceId 里带上代次，
     * 旧队列被 stop 后迟到的 onDone/onError/onStop 回调会被直接忽略。
     */
    private var generation = 0

    /** TTS 未就绪时暂存的待播请求。 */
    private var pendingSpeak: (() -> Unit)? = null

    private val _isSpeaking = MutableStateFlow(false)
    val isSpeaking: StateFlow<Boolean> = _isSpeaking.asStateFlow()

    private val _isPaused = MutableStateFlow(false)
    val isPaused: StateFlow<Boolean> = _isPaused.asStateFlow()

    /** TTS 初始化失败（无引擎/引擎异常），UI 可据此提示而非假装播放中。 */
    private val _isFailed = MutableStateFlow(false)
    val isFailed: StateFlow<Boolean> = _isFailed.asStateFlow()

    init {
        try {
            tts = createTts()
        } catch (e: Exception) {
            Log.e(TAG, "TextToSpeech create failed", e)
            synchronized(lock) { markFailedLocked() }
        }
    }

    private fun createTts(): TextToSpeech =
        TextToSpeech(appContext) { status ->
            synchronized(lock) {
                if (shutdownDone) return@synchronized
                if (status == TextToSpeech.SUCCESS) {
                    val engine = tts ?: return@synchronized
                    // 美式英语优先，设备缺美式语音包时退到通用英语。
                    val langResult = engine.setLanguage(Locale.US)
                    if (langResult == TextToSpeech.LANG_MISSING_DATA ||
                        langResult == TextToSpeech.LANG_NOT_SUPPORTED
                    ) {
                        val fallback = engine.setLanguage(Locale.ENGLISH)
                        if (fallback == TextToSpeech.LANG_MISSING_DATA ||
                            fallback == TextToSpeech.LANG_NOT_SUPPORTED
                        ) {
                            Log.w(TAG, "No English TTS voice available on this device")
                            markFailedLocked()
                            return@synchronized
                        }
                    }
                    engine.setSpeechRate(baseRate)
                    engine.setPitch(basePitch)
                    engine.setOnUtteranceProgressListener(utteranceListener)
                    ready = true
                    val pending = pendingSpeak
                    pendingSpeak = null
                    pending?.invoke()
                } else {
                    Log.e(TAG, "TextToSpeech init failed: status=$status")
                    markFailedLocked()
                }
            }
        }

    /** 调用方须持有 [lock]。进入 failed 状态并复位播放状态，绝不卡「播放中」。 */
    private fun markFailedLocked() {
        initFailed = true
        ready = false
        _isFailed.value = true
        pendingSpeak = null
        sentences = emptyList()
        currentIndex = 0
        _isSpeaking.value = false
        _isPaused.value = false
        abandonAudioFocusLocked()
    }

    private val utteranceListener = object : UtteranceProgressListener() {
        override fun onStart(utteranceId: String?) {
            // 状态已在入队时置为 speaking，这里无需处理。
        }

        override fun onDone(utteranceId: String?) = advance(utteranceId)

        @Deprecated("Deprecated in Java")
        override fun onError(utteranceId: String?) = advance(utteranceId)

        override fun onError(utteranceId: String?, errorCode: Int) = advance(utteranceId)

        override fun onStop(utteranceId: String?, interrupted: Boolean) {
            // pause()/stop() 主动打断时 generation 已变化，advance 会忽略；
            // 若是系统打断（来电等）且代次未变，则视为暂停，可 resume。
            synchronized(lock) {
                val (gen, _) = parseUtteranceId(utteranceId) ?: return
                if (gen != generation || shutdownDone) return
                if (_isSpeaking.value) {
                    _isSpeaking.value = false
                    _isPaused.value = sentences.isNotEmpty() && currentIndex < sentences.size
                    abandonAudioFocusLocked()
                }
            }
        }

        /** 一句播完（或出错跳过）后推进；全部播完则复位状态。 */
        private fun advance(utteranceId: String?) {
            synchronized(lock) {
                val (gen, index) = parseUtteranceId(utteranceId) ?: return
                if (gen != generation || shutdownDone) return
                if (index >= sentences.lastIndex) {
                    sentences = emptyList()
                    currentIndex = 0
                    _isSpeaking.value = false
                    _isPaused.value = false
                    abandonAudioFocusLocked()
                    // 单词朗读临时改过语速，播完恢复基础语速。
                    if (ready) tts?.setSpeechRate(baseRate)
                } else {
                    // 下一句已在队列中（QUEUE_ADD），只需推进索引供 pause 使用。
                    currentIndex = index + 1
                }
            }
        }
    }

    /** 朗读整段文本，[repeat] 为整段重复次数（至少 1）。会打断当前朗读。 */
    fun speak(text: String, repeat: Int = 1) {
        syncSettings()
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return
        val parts = splitSentences(trimmed)
        if (parts.isEmpty()) return
        // 注意：参数名 repeat 会遮蔽 stdlib repeat()，这里用 for 循环展开。
        val times = repeat.coerceAtLeast(1)
        val queue = ArrayList<String>(parts.size * times)
        for (i in 0 until times) queue.addAll(parts)
        startQueue(queue, rate = baseRate)
    }

    /** 朗读单个单词，语速放慢便于听清发音。会打断当前朗读。 */
    fun speakWord(word: String) {
        syncSettings()
        val trimmed = word.trim()
        if (trimmed.isEmpty()) return
        startQueue(listOf(trimmed), rate = (baseRate * 0.8f).coerceIn(0.4f, 2.0f))
    }

    /**
     * 暂停：停止发声并记住当前句索引，[resume] 从该句开头继续。
     * 未在朗读时调用无效果。
     */
    fun pause() {
        synchronized(lock) {
            if (!_isSpeaking.value) return
            generation++ // 让 stop() 触发的迟到回调失效
            tts?.stop()
            abandonAudioFocusLocked()
            _isSpeaking.value = false
            _isPaused.value = sentences.isNotEmpty() && currentIndex < sentences.size
            if (!_isPaused.value) {
                sentences = emptyList()
                currentIndex = 0
            }
        }
    }

    /** 从暂停处（当前句开头）继续朗读。未暂停时调用无效果。 */
    fun resume() {
        syncSettings()
        synchronized(lock) {
            if (!_isPaused.value || sentences.isEmpty()) return
            val remaining = sentences.subList(currentIndex, sentences.size).toList()
            // startQueue 内部会重置索引，这里直接以剩余句子为新队列。
            startQueueLocked(remaining, rate = baseRate)
        }
    }

    /** 彻底停止并清空队列。 */
    fun stop() {
        synchronized(lock) {
            generation++
            pendingSpeak = null
            sentences = emptyList()
            currentIndex = 0
            _isSpeaking.value = false
            _isPaused.value = false
            abandonAudioFocusLocked()
            if (ready) {
                tts?.stop()
                tts?.setSpeechRate(baseRate)
            }
        }
    }

    /** 设置语速，范围钳制在 0.5~2.0，立即对后续句子生效。 */
    fun setRate(rate: Float) {
        synchronized(lock) {
            baseRate = rate.coerceIn(0.5f, 2.0f)
            if (ready && !_isSpeaking.value) tts?.setSpeechRate(baseRate)
            // 正在朗读时不打断当前句，下一段 speak 时 startQueue 会应用新语速。
        }
    }

    /** 设置音调，范围钳制在 0.5~2.0，立即对后续句子生效（不打断当前句）。 */
    fun setPitch(pitch: Float) {
        synchronized(lock) {
            basePitch = pitch.coerceIn(0.5f, 2.0f)
            if (ready && !_isSpeaking.value) tts?.setPitch(basePitch)
        }
    }

    /** 释放 TTS 引擎。调用后本实例不可再用（SpeechHub 重新 init 会新建）。 */
    fun shutdown() {
        synchronized(lock) {
            if (shutdownDone) return
            shutdownDone = true
            generation++
            pendingSpeak = null
            sentences = emptyList()
            currentIndex = 0
            _isSpeaking.value = false
            _isPaused.value = false
            abandonAudioFocusLocked()
            ready = false
            tts?.stop()
            tts?.shutdown()
            tts = null
        }
    }

    private fun startQueue(queue: List<String>, rate: Float) {
        synchronized(lock) { startQueueLocked(queue, rate) }
    }

    /** 调用方必须持有 [lock]。 */
    private fun startQueueLocked(queue: List<String>, rate: Float) {
        if (shutdownDone) return
        if (initFailed) {
            // TTS 已失败：不置播放中，直接复位，UI 显示失败而非卡住。
            sentences = emptyList()
            currentIndex = 0
            _isSpeaking.value = false
            _isPaused.value = false
            return
        }
        generation++
        val gen = generation
        sentences = queue
        currentIndex = 0
        _isPaused.value = false
        _isSpeaking.value = true

        if (!ready) {
            // TTS 还在初始化：暂存，onInit 成功后执行（届时校验代次未过期）。
            pendingSpeak = {
                synchronized(lock) {
                    if (!shutdownDone && gen == generation) enqueueLocked(gen, rate)
                }
            }
            return
        }
        enqueueLocked(gen, rate)
    }

    /** 调用方必须持有 [lock] 且 TTS 已就绪。 */
    private fun enqueueLocked(gen: Int, rate: Float) {
        val engine = tts
        if (engine == null || initFailed) {
            resetSpeakingLocked()
            return
        }
        requestAudioFocusLocked()
        var failed = false
        try {
            engine.setSpeechRate(rate)
            engine.setPitch(basePitch)
            sentences.forEachIndexed { index, sentence ->
                val params = Bundle().apply {
                    putString(TextToSpeech.Engine.KEY_PARAM_UTTERANCE_ID, "$gen:$index")
                }
                val mode = if (index == 0) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD
                val result = engine.speak(sentence, mode, params, "$gen:$index")
                if (result == TextToSpeech.ERROR) {
                    Log.w(TAG, "tts.speak failed at index=$index")
                    failed = true
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "tts.speak threw", e)
            failed = true
        }
        if (failed) {
            // 任一句入队失败都可能等不到回调而卡「播放中」：整段复位。
            // 代次自增让已入队句子的迟到回调失效。
            generation++
            runCatching { engine.stop() }
            resetSpeakingLocked()
        }
    }

    /** 调用方须持有 [lock]。复位播放状态并释放音频焦点。 */
    private fun resetSpeakingLocked() {
        sentences = emptyList()
        currentIndex = 0
        _isSpeaking.value = false
        _isPaused.value = false
        abandonAudioFocusLocked()
    }

    /** 朗读前请求 transient 音频焦点（其他音频自动降低/暂停），失败不阻断朗读。 */
    private fun requestAudioFocusLocked() {
        if (audioFocusHeld) return
        runCatching {
            val am = appContext.getSystemService(AudioManager::class.java) ?: return
            val result = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build()
                    )
                    .setOnAudioFocusChangeListener { /* 焦点丢失由 TTS onStop 兜底 */ }
                    .build()
                audioFocusRequest = request
                am.requestAudioFocus(request)
            } else {
                @Suppress("DEPRECATION")
                am.requestAudioFocus(
                    null, AudioManager.STREAM_MUSIC,
                    AudioManager.AUDIOFOCUS_GAIN_TRANSIENT
                )
            }
            audioFocusHeld = result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        }.onFailure { Log.w(TAG, "requestAudioFocus failed", it) }
    }

    private fun abandonAudioFocusLocked() {
        if (!audioFocusHeld && audioFocusRequest == null) return
        runCatching {
            val am = appContext.getSystemService(AudioManager::class.java) ?: return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                audioFocusRequest?.let { am.abandonAudioFocusRequest(it) }
            } else {
                @Suppress("DEPRECATION")
                am.abandonAudioFocus(null)
            }
        }.onFailure { Log.w(TAG, "abandonAudioFocus failed", it) }
        audioFocusHeld = false
        audioFocusRequest = null
    }

    private fun parseUtteranceId(utteranceId: String?): Pair<Int, Int>? {
        if (utteranceId.isNullOrEmpty()) return null
        val parts = utteranceId.split(":")
        if (parts.size != 2) return null
        val gen = parts[0].toIntOrNull() ?: return null
        val index = parts[1].toIntOrNull() ?: return null
        return gen to index
    }

    companion object {
        private const val TAG = "SpeechManager"

        /** TTS 单次 utterance 有长度上限（约 4000 字符），保守切到 300 以内。 */
        private const val MAX_CHUNK = 300

        private val WHITESPACE_REGEX = Regex("\\s+")
        private val SENTENCE_SPLIT_REGEX = Regex("(?<=[.!?。！？])\\s+")

        /**
         * 按句末标点切分；超长句再按逗号/分号/空格切，保证每块不超过 [MAX_CHUNK]。
         */
        internal fun splitSentences(text: String): List<String> {
            val raw = text.replace(WHITESPACE_REGEX, " ").trim()
            if (raw.isEmpty()) return emptyList()
            val sentences = raw.split(SENTENCE_SPLIT_REGEX)
                .map { it.trim() }
                .filter { it.isNotEmpty() }
            val result = ArrayList<String>()
            for (sentence in sentences) {
                if (sentence.length <= MAX_CHUNK) {
                    result.add(sentence)
                } else {
                    result.addAll(splitLong(sentence))
                }
            }
            return result
        }

        private fun splitLong(text: String): List<String> {
            val result = ArrayList<String>()
            var rest = text
            while (rest.length > MAX_CHUNK) {
                val window = rest.substring(0, MAX_CHUNK)
                // 优先在逗号/分号处断，其次空格，最后硬切。
                var cut = maxOf(window.lastIndexOf(','), window.lastIndexOf(';'))
                if (cut < MAX_CHUNK / 3) cut = window.lastIndexOf(' ')
                if (cut <= 0) cut = MAX_CHUNK - 1
                result.add(rest.substring(0, cut + 1).trim())
                rest = rest.substring(cut + 1).trim()
            }
            if (rest.isNotEmpty()) result.add(rest)
            return result.filter { it.isNotEmpty() }
        }
    }
}

/**
 * 全局单例入口，Application 启动时 [init] 一次即可，重复 init 无效果
 * （已有实例 TTS 初始化失败时，init 会重建，给引擎恢复机会）。
 *
 * 访问方式：优先 [managerOrNull] 安全访问（未初始化返回 null，不崩）；
 * [manager] 保留非空签名兼容既有调用方，未初始化时抛 IllegalStateException。
 */
object SpeechHub {

    @Volatile
    private var instance: SpeechManager? = null

    /** 安全访问：未初始化返回 null，调用方用 ?. 即可，绝不崩。 */
    val managerOrNull: SpeechManager?
        get() = instance

    /** 兼容既有非空调用方；未初始化抛 IllegalStateException（可 runCatching）。 */
    val manager: SpeechManager
        get() = instance ?: throw IllegalStateException("SpeechHub 未初始化")

    @Synchronized
    fun init(ctx: Context) {
        val existing = instance
        if (existing != null && !existing.isFailed.value) return
        existing?.shutdown()
        instance = SpeechManager(ctx.applicationContext)
    }
}
