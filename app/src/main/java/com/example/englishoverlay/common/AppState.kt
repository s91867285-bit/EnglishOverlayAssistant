package com.example.englishoverlay.common
import android.graphics.Bitmap
import com.example.englishoverlay.ocr.OcrPipelineResult
import kotlinx.coroutines.flow.MutableStateFlow
object AppState {
 val rawOcrText=MutableStateFlow("")
 val segments=MutableStateFlow<List<String>>(emptyList())
 val correctedText=MutableStateFlow("")
 val translationText=MutableStateFlow("")
 val aiStatus=MutableStateFlow(AiStatus.IDLE)
 val isScanning=MutableStateFlow(false)
 val memoryMode=MutableStateFlow(false)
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
