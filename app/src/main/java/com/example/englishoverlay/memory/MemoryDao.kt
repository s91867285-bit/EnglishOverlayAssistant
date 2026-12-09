package com.example.englishoverlay.memory

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
interface MemoryDao {

    // ---- Sessions ----

    @Insert
    suspend fun insertSession(session: MemorySession): Long

    @Query("SELECT * FROM memory_sessions ORDER BY startTime DESC")
    fun observeSessions(): Flow<List<MemorySession>>

    @Query("SELECT * FROM memory_sessions WHERE id = :id LIMIT 1")
    suspend fun getSession(id: Long): MemorySession?

    @Query("UPDATE memory_sessions SET endTime = :endTime WHERE id = :id AND endTime IS NULL")
    suspend fun endSession(id: Long, endTime: Long)

    @Query("UPDATE memory_sessions SET aiSummary = :summary WHERE id = :id")
    suspend fun updateSessionSummary(id: Long, summary: String)

    @Query(
        "UPDATE memory_sessions SET itemCount = " +
            "(SELECT COUNT(*) FROM memory_items WHERE sessionId = :sessionId) WHERE id = :sessionId"
    )
    suspend fun recountSessionItems(sessionId: Long)

    @Query("DELETE FROM memory_sessions WHERE id = :id")
    suspend fun deleteSessionRow(id: Long)

    @Query("DELETE FROM memory_sessions")
    suspend fun deleteAllSessions()

    // ---- Items ----

    @Insert
    suspend fun insertItem(item: MemoryItem): Long

    @Query("SELECT * FROM memory_items WHERE sessionId = :sessionId ORDER BY createdAt ASC, id ASC")
    fun observeItemsOf(sessionId: Long): Flow<List<MemoryItem>>

    @Query("SELECT * FROM memory_items ORDER BY createdAt DESC, id DESC")
    fun observeAllItems(): Flow<List<MemoryItem>>

    @Query("SELECT * FROM memory_items ORDER BY createdAt DESC, id DESC")
    suspend fun getAllItems(): List<MemoryItem>

    @Query(
        "SELECT * FROM memory_items WHERE status = :pending OR status = :failed " +
            "ORDER BY createdAt ASC, id ASC"
    )
    suspend fun getPendingItems(pending: String, failed: String): List<MemoryItem>

    @Query("SELECT * FROM memory_items WHERE id = :id LIMIT 1")
    suspend fun getItem(id: Long): MemoryItem?

    @Query(
        "UPDATE memory_items SET correctedText = :corrected, translation = :translation, " +
            "status = :status, aiProcessed = CASE WHEN :status = 'DONE' THEN 1 ELSE 0 END " +
            "WHERE id = :id"
    )
    suspend fun updateItemAi(id: Long, corrected: String, translation: String, status: String)

    /** V4 记忆库编辑：修改中英文对应，立即影响中文检索。 */
    @Query(
        "UPDATE memory_items SET originalText = :english, correctedText = :english, " +
            "translation = :chinese, status = 'DONE' WHERE id = :id"
    )
    suspend fun updateItemPair(id: Long, english: String, chinese: String)

    @Query("DELETE FROM memory_items WHERE id = :id")
    suspend fun deleteItemRow(id: Long)

    @Query("DELETE FROM memory_items WHERE sessionId = :sessionId")
    suspend fun deleteItemsOfSession(sessionId: Long)

    @Query("DELETE FROM memory_items")
    suspend fun deleteAllItems()

}
