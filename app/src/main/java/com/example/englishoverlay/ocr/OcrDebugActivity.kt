package com.example.englishoverlay.ocr

import com.example.englishoverlay.common.applyLiquidGlassPress

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.Bundle
import android.widget.Button
import android.widget.ImageView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.example.englishoverlay.R
import com.example.englishoverlay.common.AppSettings
import com.example.englishoverlay.common.applyKeepScreenOnSetting
import com.example.englishoverlay.common.AppState
import com.example.englishoverlay.common.ThemeAccent

/**
* OCR 调试页（V2 新增）：展示最近一帧流水线全过程。
* 仅在设置中开启调试后才保留截图；截图只在本地内存处理，不上传。
*/
class OcrDebugActivity: AppCompatActivity() {

override fun onCreate(savedInstanceState: Bundle?) {
super.onCreate(savedInstanceState)
setContentView(R.layout.activity_ocr_debug)
AppSettings.init(this)
ThemeAccent.applyToTree(findViewById(android.R.id.content), AppSettings.current.accentColor)
        applyLiquidGlassPress()
findViewById<Button>(R.id.btnRefreshDebug).setOnClickListener { render()}
render()
}

override fun onResume() {
super.onResume()
applyKeepScreenOnSetting()
render()
}

private fun render() {
val detail = findViewById<TextView>(R.id.tvDebugDetail)
val image = findViewById<ImageView>(R.id.ivDebugShot)
val result = AppState.ocrDebugResult.value
if (result == null) {
detail.text = "暂无识别结果：请先在设置中开启 OCR 调试，再启动悬浮窗识别，回到本页刷新。"
image.setImageBitmap(null)
return
}

// 截图上画框：绿=接受，红=过滤，黄=低分未确认。
val shot = AppState.ocrDebugBitmap
if (shot!= null &&!shot.isRecycled) {
image.setImageBitmap(annotate(shot, result))
} else {
image.setImageBitmap(null)
}

val sb = StringBuilder()
val rec = AppState.recitationDebug.value
sb.appendLine("【背诵辅助 V4】模式：${if (AppState.recitationMode.value) "开" else "关"}")
sb.appendLine("识别中文：${rec.recognizedChinese.ifBlank { "（无）" }}")
sb.appendLine("匹配记录中文：${rec.matchedChinese.ifBlank { "（无）" }}（条目ID ${rec.matchedItemId}）")
sb.appendLine("命中来源：${rec.matchedSource.ifBlank { "（无）" }}（页面中文/AI别名）")
sb.appendLine("当前页面中文：${AppState.pageChineseText.value.ifBlank { "（无）" }}")
sb.appendLine("所选英文：${rec.selectedEnglish.ifBlank { "（无）" }}")
sb.appendLine("匹配置信度：${(rec.confidence * 100).toInt()}% 级别：${rec.level} 方式：${rec.method}")
sb.appendLine("是否触发朗读：${if (rec.spoken) "是" else "否"} 待确认：${rec.pendingConfirm}")
sb.appendLine("原因：${rec.reason}")
sb.appendLine("检索耗时：${rec.elapsedMs} ms")
sb.appendLine()
sb.appendLine("识别区域：${result.regionDescription}")
sb.appendLine("图像尺寸：${result.imageWidth} x ${result.imageHeight}")
sb.appendLine("识别耗时：${result.elapsedMs} ms")
sb.appendLine("调试开关：${if (AppState.ocrDebugEnabled.value) "开" else "关（截图未保留）"}")
sb.appendLine()
sb.appendLine("")
if (result.segments.isEmpty()) {
sb.appendLine("（未识别到可靠的英语学习内容）")
} else {
result.segments.forEach { sb.appendLine("• $it")}
}
sb.appendLine()
sb.appendLine("")
sb.appendLine(result.beforeAiText.ifBlank { "（无）"})
sb.appendLine("")
sb.appendLine(result.afterAiText.ifBlank { "（尚未修正或 AI 未启用）"})
sb.appendLine()
sb.appendLine("")
result.scored.forEach { s ->
val b = s.block
val mark = if (s.accepted) "✓接受" else "✗过滤"
sb.appendLine(
"$mark [${s.category.label}] 评分${s.score} " +
"(${b.left},${b.top})-(${b.right},${b.bottom}) " +
"置信度${if (b.confidence >= 0) "%.2f".format(b.confidence) else "未知"}"
)
sb.appendLine(" 原文：${b.text}")
if (s.extractedText!= b.text.trim()) sb.appendLine(" 提取：${s.extractedText}")
sb.appendLine(" 原因：${s.reason}")
}
sb.appendLine()
sb.appendLine("")
sb.appendLine(result.rawText.ifBlank { "（空）"})
detail.text = sb.toString()
}

private fun annotate(source: Bitmap, result: OcrPipelineResult): Bitmap {
val bitmap = source.copy(Bitmap.Config.ARGB_8888, true)?: return source
val canvas = Canvas(bitmap)
val scaleX = bitmap.width.toFloat() / result.imageWidth.coerceAtLeast(1)
val scaleY = bitmap.height.toFloat() / result.imageHeight.coerceAtLeast(1)
val paint = Paint().apply {
style = Paint.Style.STROKE
strokeWidth = 4f
isAntiAlias = true
}
result.scored.forEach { s ->
paint.color = when {
s.accepted -> Color.GREEN
s.score >= 35 -> Color.YELLOW
else -> Color.RED
}
val b = s.block
canvas.drawRect(
b.left * scaleX, b.top * scaleY,
b.right * scaleX, b.bottom * scaleY, paint
)
}
return bitmap
}
}
