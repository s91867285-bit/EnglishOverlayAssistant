package com.example.englishoverlay.memory

import android.content.Context
import androidx.room.withTransaction
import kotlinx.coroutines.flow.Flow

/**
 * 记忆库数据入口。所有写操作均为 suspend（Room 在其查询执行器上运行，不阻塞主线程）；
 * 删除级联（条目 → 会话）在本对象内用事务完成，保证不留孤儿数据。
 */
object MemoryRepository {

    @Volatile
    private var database: AppDatabase? = null

    private val db: AppDatabase
        get() = database ?: error("MemoryRepository 未初始化：请先在 EnglishApp 中调用 init(context)")

    private val dao: MemoryDao
        get() = db.memoryDao()

    fun init(context: Context) {
        if (database == null) {
            synchronized(this) {
                if (database == null) database = AppDatabase.get(context)
            }
        }
    }

    suspend fun startSession(): Long =
        dao.insertSession(MemorySession(startTime = System.currentTimeMillis()))

    suspend fun endSession(id: Long) {
        dao.endSession(id, System.currentTimeMillis())
    }

    suspend fun addItem(
        sessionId: Long,
        original: String,
        corrected: String,
        translation: String,
        chineseAlias: String = "",
        aiProcessed: Boolean,
        status: String
    ): Long = db.withTransaction {
        val itemId = dao.insertItem(
            MemoryItem(
                sessionId = sessionId,
                originalText = original,
                correctedText = corrected,
                translation = translation,
                chineseAlias = chineseAlias,
                createdAt = System.currentTimeMillis(),
                aiProcessed = aiProcessed,
                status = status
            )
        )
        dao.recountSessionItems(sessionId)
        itemId
    }

    fun sessions(): Flow<List<MemorySession>> = dao.observeSessions()

    fun itemsOf(sessionId: Long): Flow<List<MemoryItem>> = dao.observeItemsOf(sessionId)

    /** 记忆库 UI 分组展示用：一次性观察全部条目，避免为每个 session 单独收集 Flow。 */
    fun allItemsFlow(): Flow<List<MemoryItem>> = dao.observeAllItems()

    suspend fun deleteItem(id: Long) {
        db.withTransaction {
            val item = dao.getItem(id) ?: return@withTransaction
            dao.deleteItemRow(id)
            dao.recountSessionItems(item.sessionId)
        }
    }

    suspend fun deleteSession(id: Long) {
        db.withTransaction {
            dao.deleteItemsOfSession(id)
            dao.deleteSessionRow(id)
        }
    }

    suspend fun clearAll() {
        db.withTransaction {
            dao.deleteAllItems()
            dao.deleteAllSessions()
        }
    }

    suspend fun updateSessionSummary(id: Long, summary: String) {
        dao.updateSessionSummary(id, summary)
    }

    /** 只更新 AI 修正/翻译/别名与状态，绝不改动 originalText。 */
    suspend fun updateItemAi(
        id: Long, corrected: String, translation: String, chineseAlias: String, status: String
    ) {
        dao.updateItemAi(id, corrected, translation, chineseAlias, status)
    }

    /** 保存后补 AI 中文别名。 */
    suspend fun updateItemAlias(id: Long, chineseAlias: String) {
        dao.updateItemAlias(id, chineseAlias.trim())
    }

    /** 同会话同英文同中文的已有记录（防重复保存）。 */
    suspend fun findDuplicate(sessionId: Long, english: String, chinese: String): MemoryItem? =
        dao.findDuplicate(sessionId, english.trim(), chinese.trim())

    suspend fun allItems(): List<MemoryItem> = dao.getAllItems()

    /**
     * V4.3 背诵检索数据源：有效中英文对应。chinese 为首选中文
     * （页面中文优先），chineseAlias 为 AI 翻译别名，两者都参与匹配；
     * 任一中文非空即可（旧记录补全后中文在 translation）。
     */
    suspend fun pairs(): List<MemoryPair> = dao.getAllItems().mapNotNull { item ->
        val english = item.correctedText.ifBlank { item.originalText }.trim()
        val chinese = item.translation.trim()
        val alias = item.chineseAlias.trim()
        if (english.isEmpty() || (chinese.isEmpty() && alias.isEmpty())) null
        else MemoryPair(item.id, english, chinese, item.sessionId, item.createdAt, alias)
    }

    /** 修改一条中英文对应，背诵检索下一次查询即生效。 */
    suspend fun updateItemPair(id: Long, english: String, chinese: String, chineseAlias: String) {
        dao.updateItemPair(id, english.trim(), chinese.trim(), chineseAlias.trim())
    }

    /** 待补全 = PENDING + FAILED + 中文为空，供自动/手动补翻译。 */
    suspend fun pendingItems(): List<MemoryItem> = dao.getPendingItems(MemoryItem.STATUS_PENDING, MemoryItem.STATUS_FAILED)
}
