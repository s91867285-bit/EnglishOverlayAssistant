package com.example.englishoverlay.common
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
}
enum class AiStatus { IDLE, ANALYZING, TRANSLATING, DONE, WAITING_NETWORK, FAILED, DISABLED }
