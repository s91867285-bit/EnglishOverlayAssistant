package com.example.englishoverlay.common
import android.graphics.Bitmap
import com.example.englishoverlay.memory.RecitationDebug
import com.example.englishoverlay.ocr.OcrPipelineResult
import kotlinx.coroutines.flow.MutableStateFlow
object AppState {
 val rawOcrText=MutableStateFlow("")
 val segments=MutableStateFlow<List<String>>(emptyList())
 val correctedText=MutableStateFlow("")
 val translationText=MutableStateFlow("")
 /** V4.3 同屏班级小管家页面中文（记忆配对首选，背诵页同源提取）。 */
 val pageChineseText=MutableStateFlow("")
 val aiStatus=MutableStateFlow(AiStatus.IDLE)
 val isScanning=MutableStateFlow(false)
 /** V4.2 录屏授权被系统/用户停止（录屏抢占等）：悬浮球保留，点击走重新授权，不留僵尸面板。 */
 val captureRevoked=MutableStateFlow(false)
 /** 悬浮窗服务是否在跑（控制中心磁贴状态同步用）。 */
 val overlayRunning=MutableStateFlow(false)
 val memoryMode=MutableStateFlow(false)
 /** V4 背诵辅助模式：识别中文→本地记忆库匹配英文→自动朗读，与记忆模式互斥。 */
 val recitationMode=MutableStateFlow(false)
 /** 背诵辅助最近一次识别/匹配/朗读调试信息（面板与调试页展示）。 */
 val recitationDebug=MutableStateFlow(RecitationDebug())
 /** 用户已确认朗读的中等置信候选键（itemId:标准化中文），避免反复提示确认。 */
 @Volatile var recitationConfirmedKey: String = ""
 val currentSessionId=MutableStateFlow<Long?>(null)
 val lastError=MutableStateFlow<String?>(null)
 /** OCR 调试开关（设置页控制，默认关，持久化在 SharedPreferences）。 */
 val ocrDebugEnabled=MutableStateFlow(false)
 /** 最近一次 OCR 流水线完整结果（调试页展示，含过滤原因与评分）。 */
 val ocrDebugResult=MutableStateFlow<OcrPipelineResult?>(null)
 /** 调试开启时保留的最近一帧截图（仅本地内存，不上传）；关闭调试时清空。 */
 @Volatile var ocrDebugBitmap: Bitmap? = null
 /** 悬浮球归一化位置 [cx, cy, radius/屏宽]，供 OCR 排除自身区域。 */
 @Volatile var ballNorm: FloatArray? = null
 /** 展开面板归一化矩形 [left, top, right, bottom]，OCR 排除面板自身区域实现实时识别。 */
 @Volatile var panelRectNorm: FloatArray? = null
 /** 每完成一帧 OCR 自增，供实时识别判断是否需要强制触发新帧。 */
 val ocrFrameSeq=MutableStateFlow(0L)
 @Volatile var lastOcrAtMs: Long = 0L
}
enum class AiStatus { IDLE, ANALYZING, TRANSLATING, DONE, WAITING_NETWORK, FAILED, DISABLED }
