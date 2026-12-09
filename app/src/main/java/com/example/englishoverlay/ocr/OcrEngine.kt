package com.example.englishoverlay.ocr

import android.graphics.Bitmap
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * ML Kit 中文 OCR 封装（V4：中文识别器同时支持拉丁字母，
 * 一帧同时供英文流水线与背诵中文提取使用）。
 *
 * 线程安全：ML Kit recognizer 可并发调用，但调用方（ScreenCaptureService）
 * 已用 busy 标记串行化，避免帧堆积。
 * Bitmap 所有权归调用方，本类不回收。
 */
class OcrEngine {

    private val recognizer = TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())

    @Volatile
    private var closed = false

    /**
     * 识别 [bitmap] 中的全部文本，按 ML Kit 的块/行顺序以换行拼接。
     * 协程取消时不再回投结果（ML Kit Task 本身不可取消，识别会在后台跑完后被丢弃）。
     */
    suspend fun recognize(bitmap: Bitmap): String {
        check(!closed) { "OcrEngine already closed" }
        val image = InputImage.fromBitmap(bitmap, 0)
        return suspendCancellableCoroutine { cont ->
            recognizer.process(image)
                .addOnSuccessListener { visionText ->
                    if (cont.isActive) cont.resume(visionText.text)
                }
                .addOnFailureListener { e ->
                    if (cont.isActive) cont.resumeWithException(e)
                }
        }
    }

    /**
     * 识别并返回带坐标的文字行（V2 流水线输入）。
     * 坐标为输入 Bitmap 坐标系；置信度取行内元素均值。
     */
    suspend fun recognizeBlocks(bitmap: Bitmap): List<OcrTextBlock> {
        check(!closed) { "OcrEngine already closed" }
        val image = InputImage.fromBitmap(bitmap, 0)
        return suspendCancellableCoroutine { cont ->
            recognizer.process(image)
                .addOnSuccessListener { visionText ->
                    if (!cont.isActive) return@addOnSuccessListener
                    val blocks = mutableListOf<OcrTextBlock>()
                    for (block in visionText.textBlocks) {
                        for (line in block.lines) {
                            val box = line.boundingBox ?: continue
                            val confidences = line.elements.mapNotNull { it.confidence }
                            val confidence = if (confidences.isEmpty()) -1f
                                else confidences.average().toFloat()
                            blocks += OcrTextBlock(
                                text = line.text,
                                left = box.left, top = box.top,
                                right = box.right, bottom = box.bottom,
                                confidence = confidence
                            )
                        }
                    }
                    cont.resume(blocks)
                }
                .addOnFailureListener { e ->
                    if (cont.isActive) cont.resumeWithException(e)
                }
        }
    }

    /** 释放 ML Kit 识别器，之后不可再调用 [recognize]。 */
    fun close() {
        if (!closed) {
            closed = true
            recognizer.close()
        }
    }
}
