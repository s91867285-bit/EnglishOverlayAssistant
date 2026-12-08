package com.example.englishoverlay.memory

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * 一次“记忆模式”会话。删除级联不在实体层用外键完成，
 * 而是由 [MemoryRepository] 在事务内显式删除子表，避免孤儿数据。
 */
@Entity(tableName = "memory_sessions")
data class MemorySession(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val startTime: Long,
    var endTime: Long? = null,
    var aiSummary: String? = null,
    var itemCount: Int = 0
)

@Entity(
    tableName = "memory_items",
    indices = [Index(value = ["sessionId"]), Index(value = ["status"])]
)
data class MemoryItem(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val sessionId: Long,
    val originalText: String,
    val correctedText: String = "",
    val translation: String = "",
    val createdAt: Long,
    val aiProcessed: Boolean = false,
    val status: String = STATUS_PENDING
) {
    companion object {
        const val STATUS_PENDING = "PENDING"
        const val STATUS_DONE = "DONE"
        const val STATUS_FAILED = "FAILED"
    }
}

@Entity(
    tableName = "review_records",
    indices = [Index(value = ["itemId"]), Index(value = ["correct"])]
)
data class ReviewRecord(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val itemId: Long,
    val question: String,
    val userAnswer: String,
    val correct: Boolean,
    val explanation: String = "",
    val createdAt: Long
)
