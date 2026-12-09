package com.example.englishoverlay.memory

import com.example.englishoverlay.common.applyLiquidGlassPress

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.text.Editable
import android.text.TextWatcher
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.example.englishoverlay.R
import com.example.englishoverlay.ai.AIService
import com.example.englishoverlay.translation.TranslationService
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.launch

class MemoryLibraryActivity : AppCompatActivity() {

    private lateinit var rvSessions: RecyclerView
    private lateinit var tvEmpty: TextView
    private lateinit var tvLibraryStatus: TextView
    private lateinit var btnReprocessPending: Button
    private val adapter = SessionAdapter()

    private var sessions: List<MemorySession> = emptyList()
    private var itemsBySession: Map<Long, List<MemoryItem>> = emptyMap()
    private val expandedIds = mutableSetOf<Long>()
    private var expansionInitialized = false
    private var busy = false
    private var searchQuery = ""
    /** AI 是否可用（补全 pending 前提），onCreate/onResume 刷新。 */
    private var aiAvailable = false
    private var autoCheckInFlight = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_memory_library)
        applyLiquidGlassPress()

        rvSessions = findViewById(R.id.rvSessions)
        tvEmpty = findViewById(R.id.tvEmpty)
        tvLibraryStatus = findViewById(R.id.tvLibraryStatus)
        btnReprocessPending = findViewById(R.id.btnReprocessPending)

        rvSessions.layoutManager = LinearLayoutManager(this)
        rvSessions.adapter = adapter

        findViewById<Button>(R.id.btnClearAll).setOnClickListener {
            if (sessions.isEmpty()) {
                toast("记忆库已经是空的")
            } else {
                confirm("全部清空", "将删除全部会话与条目，且无法恢复。确定清空？") {
                    lifecycleScope.launch {
                        runCatching { MemoryRepository.clearAll() }
                            .onSuccess { toast("已清空记忆库") }
                            .onFailure { toast("清空失败：${it.message}") }
                    }
                }
            }
        }
        btnReprocessPending.setOnClickListener { reprocessAllPending() }
        findViewById<EditText>(R.id.etSearch).addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                searchQuery = s?.toString()?.trim().orEmpty()
                rebuild()
            }
        })

        lifecycleScope.launch {
            MemoryRepository.sessions().collect { list ->
                sessions = list
                if (!expansionInitialized && list.isNotEmpty()) {
                    expandedIds += list.first().id
                    expansionInitialized = true
                }
                expandedIds.retainAll(list.map { it.id }.toSet())
                rebuild()
            }
        }
        lifecycleScope.launch {
            MemoryRepository.allItemsFlow().collect { items ->
                itemsBySession = items.groupBy { it.sessionId }
                    .mapValues { (_, v) -> v.sortedBy { it.createdAt } }
                rebuild()
            }
        }
        refreshAiAvailable()
        // V4.3 进记忆库自动补全旧 pending（中文未存上的记录），AI 未启用只提示。
        autoReprocessPending()
    }

    private fun rebuild() {
        val rows = mutableListOf<Row>()
        val query = searchQuery.lowercase()
        for (session in sessions) {
            val all = itemsBySession[session.id].orEmpty()
            val items = if (query.isEmpty()) all else all.filter {
                it.translation.lowercase().contains(query) ||
                    it.chineseAlias.lowercase().contains(query) ||
                    it.originalText.lowercase().contains(query) ||
                    it.correctedText.lowercase().contains(query)
            }
            if (query.isNotEmpty() && items.isEmpty()) continue
            // 搜索时自动展开命中的会话，直接看到中英文对应。
            val expanded = query.isNotEmpty() || session.id in expandedIds
            rows += Row.Header(session, items.size, expanded)
            if (expanded) items.forEach { rows += Row.Item(it) }
        }
        adapter.submit(rows)
        tvEmpty.visibility = if (rows.isEmpty()) View.VISIBLE else View.GONE
        rvSessions.visibility = if (rows.isEmpty()) View.GONE else View.VISIBLE
        if (rows.isEmpty() && searchQuery.isNotEmpty()) {
            tvEmpty.text = "没有找到与「$searchQuery」匹配的中英文对应。"
        }
        val totalItems = itemsBySession.values.sumOf { it.size }
        val pending = itemsBySession.values.flatten()
            .count { it.status != MemoryItem.STATUS_DONE || it.translation.isBlank() }
        tvLibraryStatus.text =
            "共 ${sessions.size} 个会话、$totalItems 条记录" +
                if (pending > 0) {
                    "，其中 $pending 条待补全" +
                        if (aiAvailable) "（将自动补翻译）"
                        else "。AI 未启用：启用 AI 后自动补全，或点「修改」手动补中文"
                } else {
                    ""
                }
    }

    override fun onResume() {
        super.onResume()
        refreshAiAvailable()
        rebuild()
        // 从 AI 设置页启用回来，自动补全待处理记录。
        autoReprocessPending()
    }

    private fun refreshAiAvailable() {
        aiAvailable = runCatching {
            val config = AIService.config()
            config.enabled && config.apiKey.isNotBlank()
        }.getOrDefault(false)
    }

    /** 有待补全且 AI 可用才自动跑；AI 未启用时靠顶部提示引导，不静默失败。 */
    private fun autoReprocessPending() {
        if (busy || !aiAvailable || autoCheckInFlight) return
        autoCheckInFlight = true
        lifecycleScope.launch {
            try {
                val pending = runCatching { MemoryRepository.pendingItems() }
                    .getOrDefault(emptyList())
                if (pending.isNotEmpty() && !busy) reprocessAllPending(auto = true)
            } finally {
                autoCheckInFlight = false
            }
        }
    }

    // ---- 操作 ----

    private fun toggleSession(sessionId: Long) {
        if (!expandedIds.remove(sessionId)) expandedIds += sessionId
        rebuild()
    }

    private fun deleteSession(session: MemorySession) {
        confirm(
            "删除整组",
            "将删除该会话及其全部条目，且无法恢复。确定删除？"
        ) {
            lifecycleScope.launch {
                runCatching { MemoryRepository.deleteSession(session.id) }
                    .onSuccess { toast("已删除该组") }
                    .onFailure { toast("删除失败：${it.message}") }
            }
        }
    }

    /** 修改中英文对应：保存后背诵检索立即按新内容匹配/朗读。 */
    private fun editItem(item: MemoryItem) {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 24, 48, 8)
        }
        val etEnglish = EditText(this).apply {
            hint = "英文原文"
            setText(item.correctedText.ifBlank { item.originalText })
        }
        val etChinese = EditText(this).apply {
            hint = "中文（页面中文优先）"
            setText(item.translation)
        }
        val etAlias = EditText(this).apply {
            hint = "AI 别名（可空）"
            setText(item.chineseAlias)
        }
        container.addView(etEnglish)
        container.addView(etChinese)
        container.addView(etAlias)
        AlertDialog.Builder(this)
            .setTitle("修改中英文对应")
            .setView(container)
            .setNegativeButton("取消", null)
            .setPositiveButton("保存") { _, _ ->
                val english = etEnglish.text.toString().trim()
                val chinese = etChinese.text.toString().trim()
                val alias = etAlias.text.toString().trim()
                if (english.isEmpty() || chinese.isEmpty()) {
                    toast("英文和中文都不能为空")
                    return@setPositiveButton
                }
                lifecycleScope.launch {
                    runCatching {
                        MemoryRepository.updateItemPair(item.id, english, chinese, alias)
                    }
                        .onSuccess { toast("已保存，背诵检索立即生效") }
                        .onFailure { toast("保存失败：${it.message}") }
                }
            }
            .show()
    }

    private fun deleteItem(item: MemoryItem) {
        confirm("删除此条", "确定删除这条记忆？") {
            lifecycleScope.launch {
                runCatching { MemoryRepository.deleteItem(item.id) }
                    .onSuccess { toast("已删除") }
                    .onFailure { toast("删除失败：${it.message}") }
            }
        }
    }

    /**
     * AI 整理 / 重新整理：只把摘要写入 session.aiSummary，
     * 条目的原文、修正、翻译一概不改动。
     */
    private fun organizeSession(session: MemorySession) {
        val items = itemsBySession[session.id].orEmpty()
        if (items.isEmpty()) {
            toast("该会话没有条目，无可整理")
            return
        }
        if (busy) return
        busy = true
        tvLibraryStatus.text = "AI 整理中…（原文不会被改动）"
        lifecycleScope.launch {
            val texts = items.map { it.correctedText.ifBlank { it.originalText } }
            val summary = runCatching { TranslationService.organize(texts) }.getOrNull()
            busy = false
            if (summary.isNullOrBlank()) {
                toast("整理失败：AI 未启用、未配置 Key 或网络异常。原文未被改动。")
                rebuild()
            } else {
                runCatching { MemoryRepository.updateSessionSummary(session.id, summary) }
                    .onSuccess {
                        expandedIds += session.id
                        toast("整理完成")
                    }
                    .onFailure { toast("保存摘要失败：${it.message}") }
            }
        }
    }

    private fun reprocessItem(item: MemoryItem) {
        if (busy) return
        if (!aiAvailable) {
            toast("AI 未启用：启用 AI 后自动补全，或点「修改」手动补中文")
            return
        }
        busy = true
        tvLibraryStatus.text = "补翻译中…"
        lifecycleScope.launch {
            val ok = processOne(item)
            busy = false
            toast(if (ok) "补全完成" else "补全失败，可稍后再试或手动修改补中文")
            rebuild()
        }
    }

    private fun reprocessAllPending(auto: Boolean = false) {
        if (busy) return
        busy = true
        btnReprocessPending.isEnabled = false
        lifecycleScope.launch {
            val pending = runCatching { MemoryRepository.pendingItems() }
                .getOrElse {
                    busy = false
                    btnReprocessPending.isEnabled = true
                    toast("读取待补全条目失败：${it.message}")
                    return@launch
                }
            if (pending.isEmpty()) {
                busy = false
                btnReprocessPending.isEnabled = true
                if (!auto) toast("没有待补全条目")
                return@launch
            }
            if (auto) toast("正在自动补全 ${pending.size} 条待处理记录…")
            var done = 0
            pending.forEachIndexed { index, item ->
                tvLibraryStatus.text = "补翻译中 ${index + 1}/${pending.size}…"
                if (processOne(item)) done++
            }
            busy = false
            btnReprocessPending.isEnabled = true
            toast("补全完成：成功 $done/${pending.size} 条")
            rebuild()
        }
    }

    /**
     * 成功返回 true。V4.3：只有真 AI 译文才算补全（本地粗译不入库）；
     * 已有页面中文时 AI 译文只作别名，不覆盖页面中文。失败保留原文/中文。
     */
    private suspend fun processOne(item: MemoryItem): Boolean {
        val processed = runCatching {
            TranslationService.process(listOf(item.originalText))
        }.getOrNull()
        val aiText = if (processed?.aiUsed == true) processed.translation.trim() else ""
        return if (aiText.isNotEmpty()) {
            val corrected = processed!!.corrected.ifBlank { item.correctedText }
            val chinese = item.translation.ifBlank { aiText }
            val alias = when {
                item.translation.isBlank() -> item.chineseAlias
                SavePairing.sameChinese(item.translation, aiText) -> item.chineseAlias
                else -> aiText
            }
            runCatching {
                MemoryRepository.updateItemAi(
                    item.id, corrected, chinese, alias, MemoryItem.STATUS_DONE
                )
            }.isSuccess
        } else {
            runCatching {
                MemoryRepository.updateItemAi(
                    item.id,
                    item.correctedText,
                    item.translation,
                    item.chineseAlias,
                    MemoryItem.STATUS_FAILED
                )
            }
            false
        }
    }

    private fun confirm(title: String, message: String, onOk: () -> Unit) {
        AlertDialog.Builder(this)
            .setTitle(title)
            .setMessage(message)
            .setNegativeButton("取消", null)
            .setPositiveButton("确定") { _, _ -> onOk() }
            .show()
    }

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
    }

    // ---- RecyclerView ----

    private sealed class Row {
        data class Header(
            val session: MemorySession,
            val itemCount: Int,
            val expanded: Boolean
        ) : Row()

        data class Item(val item: MemoryItem) : Row()
    }

    private inner class SessionAdapter : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

        private var rows: List<Row> = emptyList()

        fun submit(newRows: List<Row>) {
            rows = newRows
            notifyDataSetChanged()
        }

        override fun getItemViewType(position: Int): Int =
            if (rows[position] is Row.Header) VIEW_HEADER else VIEW_ITEM

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            val inflater = LayoutInflater.from(parent.context)
            return if (viewType == VIEW_HEADER) {
                HeaderHolder(inflater.inflate(R.layout.item_memory_session, parent, false))
            } else {
                ItemHolder(inflater.inflate(R.layout.item_memory_item, parent, false))
            }
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            when (val row = rows[position]) {
                is Row.Header -> (holder as HeaderHolder).bind(row)
                is Row.Item -> (holder as ItemHolder).bind(row.item)
            }
        }

        override fun getItemCount(): Int = rows.size

        private inner class HeaderHolder(view: View) : RecyclerView.ViewHolder(view) {
            private val tvTitle: TextView = view.findViewById(R.id.tvSessionTitle)
            private val tvMeta: TextView = view.findViewById(R.id.tvSessionMeta)
            private val tvSummary: TextView = view.findViewById(R.id.tvSessionSummary)
            private val btnToggle: Button = view.findViewById(R.id.btnToggleSession)
            private val btnOrganize: Button = view.findViewById(R.id.btnOrganizeSession)
            private val btnDelete: Button = view.findViewById(R.id.btnDeleteSession)

            fun bind(row: Row.Header) {
                val session = row.session
                tvTitle.text = formatDate(session.startTime) + " 的记忆"
                tvMeta.text = buildString {
                    append("开始 ").append(formatTime(session.startTime))
                    append(" · 结束 ")
                    append(session.endTime?.let { formatTime(it) } ?: "进行中")
                    append(" · 时长 ").append(formatDuration(session))
                    append(" · ").append(row.itemCount).append(" 条")
                }
                val summary = session.aiSummary
                if (summary.isNullOrBlank()) {
                    tvSummary.visibility = View.GONE
                    btnOrganize.text = "AI 整理"
                } else {
                    tvSummary.visibility = View.VISIBLE
                    tvSummary.text = "AI 整理：\n$summary"
                    btnOrganize.text = "重新整理"
                }
                btnToggle.text = if (row.expanded) "收起" else "展开"
                btnToggle.setOnClickListener { toggleSession(session.id) }
                btnOrganize.setOnClickListener { organizeSession(session) }
                btnDelete.setOnClickListener { deleteSession(session) }
            }
        }

        private inner class ItemHolder(view: View) : RecyclerView.ViewHolder(view) {
            private val tvStatus: TextView = view.findViewById(R.id.tvItemStatus)
            private val tvOriginal: TextView = view.findViewById(R.id.tvItemOriginal)
            private val tvCorrected: TextView = view.findViewById(R.id.tvItemCorrected)
            private val tvTranslation: TextView = view.findViewById(R.id.tvItemTranslation)
            private val btnReprocess: Button = view.findViewById(R.id.btnReprocessItem)
            private val btnEdit: Button = view.findViewById(R.id.btnEditItem)
            private val btnDelete: Button = view.findViewById(R.id.btnDeleteItem)

            fun bind(item: MemoryItem) {
                tvStatus.text = when (item.status) {
                    MemoryItem.STATUS_DONE -> "已完成 · ${formatTime(item.createdAt)}"
                    MemoryItem.STATUS_FAILED -> "处理失败 · ${formatTime(item.createdAt)}"
                    else -> "待处理 · ${formatTime(item.createdAt)}"
                }
                tvOriginal.text = "英文：${item.originalText}"
                tvCorrected.text =
                    if (item.correctedText.isBlank()) "修正：—" else "修正：${item.correctedText}"
                tvTranslation.text = buildString {
                    append(if (item.translation.isBlank()) "中文：—" else "中文：${item.translation}")
                    if (item.chineseAlias.isNotBlank()) {
                        append("\nAI别名：").append(item.chineseAlias)
                    }
                }
                btnReprocess.visibility =
                    if (item.status == MemoryItem.STATUS_DONE) View.GONE else View.VISIBLE
                btnReprocess.setOnClickListener { reprocessItem(item) }
                btnEdit.setOnClickListener { editItem(item) }
                btnDelete.setOnClickListener { deleteItem(item) }
            }
        }
    }

    private fun formatDate(time: Long): String =
        SimpleDateFormat("yyyy-MM-dd", Locale.CHINA).format(Date(time))

    private fun formatTime(time: Long): String =
        SimpleDateFormat("HH:mm:ss", Locale.CHINA).format(Date(time))

    private fun formatDuration(session: MemorySession): String {
        val end = session.endTime ?: System.currentTimeMillis()
        val totalSec = ((end - session.startTime) / 1000).coerceAtLeast(0)
        val h = totalSec / 3600
        val m = (totalSec % 3600) / 60
        val s = totalSec % 60
        return if (h > 0) {
            String.format(Locale.US, "%d:%02d:%02d", h, m, s)
        } else {
            String.format(Locale.US, "%02d:%02d", m, s)
        }
    }

    private companion object {
        const val VIEW_HEADER = 0
        const val VIEW_ITEM = 1
    }
}
