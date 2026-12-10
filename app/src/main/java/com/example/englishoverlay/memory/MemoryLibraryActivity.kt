package com.example.englishoverlay.memory

import com.example.englishoverlay.common.AppSettings
import com.example.englishoverlay.common.applyKeepScreenOnSetting
import com.example.englishoverlay.common.ThemeAccent
import com.example.englishoverlay.common.applyStatusBarTopInset
import com.example.englishoverlay.common.hapticIfEnabled
import com.example.englishoverlay.common.attachLiquidPress

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.text.Editable
import android.text.TextWatcher
import android.view.MotionEvent
import android.widget.Button
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.example.englishoverlay.R
import androidx.core.content.ContextCompat
import com.example.englishoverlay.ai.AIService
import com.example.englishoverlay.speech.SpeechManager
import com.example.englishoverlay.translation.TranslationService
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/**
 * 薄壳：独立打开时 setContentView 原布局并创建 [MemoryLibraryController]，
 * 行为与改造前一致；主界面内嵌时直接 inflate 同一布局创建控制器即可。
 */
class MemoryLibraryActivity : AppCompatActivity() {

    private var controller: MemoryLibraryController? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_memory_library)
        // 独立打开时标题避开状态栏；内嵌时由主界面给容器加同一 inset，不叠加。
        findViewById<View>(android.R.id.content).applyStatusBarTopInset()
        controller = MemoryLibraryController(
            this,
            findViewById(android.R.id.content),
            showBackButton = true
        ) { finish() }
        AppSettings.init(this)
        ThemeAccent.applyToTree(
            findViewById(android.R.id.content), AppSettings.current.accentColor
        )
    }

    override fun onResume() {
        super.onResume()
        applyKeepScreenOnSetting()
        controller?.onResume()
        AppSettings.init(this)
        ThemeAccent.applyToTree(
            findViewById(android.R.id.content), AppSettings.current.accentColor
        )
    }

    override fun onDestroy() {
        controller?.onDestroy()
        controller = null
        super.onDestroy()
    }
}

/**
 * 记忆库控制器（可内嵌）：构造时完成原 MemoryLibraryActivity.onCreate 的全部初始化。
 * @param activity 宿主 Activity（上下文 / lifecycleScope 来源）
 * @param root 已 inflate 的 activity_memory_library 根视图（或其祖先容器）
 * @param showBackButton 是否显示返回箭头：内嵌同级 Tab 时 false（大标题与主控/工具/说明同级，
 * 系统返回键由主界面处理回主控）；独立 Activity 打开时 true（二级页）。
 * @param onBack 返回动作（独立打开时为 finish()，内嵌时由主界面切回）
 */
class MemoryLibraryController(
    private val activity: AppCompatActivity,
    private val root: View,
    private val showBackButton: Boolean = false,
    private val onBack: () -> Unit
) {

    private lateinit var rvSessions: RecyclerView
    private lateinit var tvEmpty: TextView
    private lateinit var llEmpty: View
    private lateinit var tvEmptySteps: TextView
    private var speech: SpeechManager? = null
    private lateinit var tvLibraryStatus: TextView
    private lateinit var btnReprocessPending: Button
    private lateinit var btnClearAll: Button
    /** 最近一次 rebuild 的记录/待补全数，驱动顶部操作按钮可用状态。 */
    private var lastTotalItems = 0
    private var lastPendingCount = 0
    private val adapter = SessionAdapter()

    private var sessions: List<MemorySession> = emptyList()
    private var itemsBySession: Map<Long, List<MemoryItem>> = emptyMap()
    private val expandedIds = mutableSetOf<Long>()
    private var expansionInitialized = false
    private var busy = false
    private var searchQuery = ""
    /** AI 是否可用（补全 pending 前提），构造/onResume 刷新。 */
    private var aiAvailable = false
    private var autoCheckInFlight = false

    /**
     * 本次进入期间自动补全已尝试过的条目 id：自动补全只补未尝试的
     * （FAILED 项不每次 onResume 全量重试，手动点「补全待补全条目」/
     * 单条「补翻译」才重试失败项）。
     */
    private val autoAttemptedIds = mutableSetOf<Long>()

    /** V5.9 销毁后禁止 rebuild/onResume/Toast，避免快速切页+退出时回调改写已销毁视图。 */
    private var destroyed = false

    /** V5.9 rebuild 合并：重入时只标记待重建，当前轮结束后补跑一次。 */
    private var rebuilding = false
    private var rebuildPending = false

    init {
        // 原 applyLiquidGlassPress()：遍历 root 内所有 Button 挂按压反馈。
        attachLiquidPressToButtons(root)

        rvSessions = root.findViewById(R.id.rvSessions)
        tvEmpty = root.findViewById(R.id.tvEmpty)
        llEmpty = root.findViewById(R.id.llEmpty)
        tvEmptySteps = root.findViewById(R.id.tvEmptySteps)
        root.findViewById<ImageButton>(R.id.btnBackLibrary).apply {
            visibility = if (showBackButton) View.VISIBLE else View.GONE
            attachPressScale()
            setOnClickListener { onBack() }
        }
        // 内嵌时标题贴齐左边缘与其它 Tab 大标题同位置；独立打开时与返回箭头留 2dp 间距。
        root.findViewById<View>(R.id.llLibraryTitle).let { title ->
            (title.layoutParams as? ViewGroup.MarginLayoutParams)?.let { lp ->
                lp.marginStart =
                    if (showBackButton) (2 * activity.resources.displayMetrics.density).toInt() else 0
                title.layoutParams = lp
            }
        }
        tvLibraryStatus = root.findViewById(R.id.tvLibraryStatus)
        btnReprocessPending = root.findViewById(R.id.btnReprocessPending)
        btnClearAll = root.findViewById(R.id.btnClearAll)
        // 数据未加载前先禁用，避免空状态下危险操作可点；首轮 rebuild 后按真实数据刷新。
        refreshActionStates()

        rvSessions.layoutManager = LinearLayoutManager(activity)
        rvSessions.adapter = adapter

        btnClearAll.setOnClickListener {
            if (sessions.isEmpty()) {
                toast("记忆库已经是空的")
            } else {
                val total = itemsBySession.values.sumOf { it.size }
                confirm(
                    "全部清空",
                    "将删除 ${sessions.size} 个会话、共 $total 条记录，且无法恢复。确定清空？"
                ) {
                    activity.lifecycleScope.launch {
                        runCatchingCancellable { MemoryRepository.clearAll() }
                            .onSuccess { toast("已清空记忆库") }
                            .onFailure { toast("清空失败，请重试") }
                    }
                }
            }
        }
        btnReprocessPending.setOnClickListener { reprocessAllPending() }
        val etSearch = root.findViewById<EditText>(R.id.etSearch)
        val btnClearSearch = root.findViewById<ImageButton>(R.id.btnClearSearch)
        btnClearSearch.setOnClickListener {
            etSearch.setText("")
            etSearch.requestFocus()
        }
        etSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                searchQuery = s?.toString()?.trim().orEmpty()
                btnClearSearch.visibility =
                    if (s.isNullOrEmpty()) View.GONE else View.VISIBLE
                rebuild()
            }
        })

        activity.lifecycleScope.launch {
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
        activity.lifecycleScope.launch {
            MemoryRepository.allItemsFlow().collect { items ->
                itemsBySession = items.groupBy { it.sessionId }
                    .mapValues { (_, v) -> v.sortedBy { it.createdAt } }
                rebuild()
            }
        }
        refreshAiAvailable()
        // 不在构造时自动补全：主界面会预加载本页（用户还没真正进入），
        // 预加载就跑 AI 补全会白耗额度/流量。自动补全只在 onResume
        // （真正进入本页；独立打开时 Activity onResume 同样触发）时跑。
    }

    private fun rebuild() {
        if (destroyed || !::rvSessions.isInitialized) return
        if (rebuilding) {
            rebuildPending = true
            return
        }
        rebuilding = true
        try {
            rebuildNow()
        } finally {
            rebuilding = false
        }
        if (rebuildPending && !destroyed) {
            rebuildPending = false
            rebuild()
        }
    }

    private fun rebuildNow() {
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
        llEmpty.visibility = if (rows.isEmpty()) View.VISIBLE else View.GONE
        rvSessions.visibility = if (rows.isEmpty()) View.GONE else View.VISIBLE
        if (rows.isEmpty() && searchQuery.isNotEmpty()) {
            tvEmpty.text = "没有找到与「$searchQuery」匹配的中英文对应"
            tvEmptySteps.visibility = View.GONE
        } else if (rows.isEmpty()) {
            tvEmpty.text = "记忆库还是空的"
            tvEmptySteps.visibility = View.VISIBLE
        }
        val totalItems = itemsBySession.values.sumOf { it.size }
        val pending = itemsBySession.values.flatten()
            .count { it.status != MemoryItem.STATUS_DONE || it.translation.isBlank() }
        lastTotalItems = totalItems
        lastPendingCount = pending
        refreshActionStates()
        val allFailed = pending > 0 && itemsBySession.values.flatten()
            .filter { it.status != MemoryItem.STATUS_DONE || it.translation.isBlank() }
            .all { it.status == MemoryItem.STATUS_FAILED }
        tvLibraryStatus.text =
            "共 ${sessions.size} 个会话、$totalItems 条记录" +
                if (pending > 0) {
                    "，其中 $pending 条待补全" +
                        when {
                            // 失败项不自动重试，引导手动点按钮。
                            aiAvailable && allFailed -> "（点「补全待补全条目」重试）"
                            aiAvailable -> "（将自动补全）"
                            else -> "。AI 未启用：启用 AI 后自动补全，或点「修改」手动补中文"
                        }
                } else {
                    ""
                }
    }

    /**
     * 顶部操作按钮可用状态随数据实时更新：无待补全时「补全待补全条目」置灰不可点，
     * 无任何记录时「全部清空」置灰不可点；忙碌（补全/整理中）时两者都禁用防并发。
     * 样式无禁用态配色，用 alpha 置灰表达。
     */
    private fun refreshActionStates() {
        if (!::btnReprocessPending.isInitialized || !::btnClearAll.isInitialized) return
        val canReprocess = !busy && lastPendingCount > 0
        btnReprocessPending.isEnabled = canReprocess
        btnReprocessPending.alpha = if (canReprocess) 1f else 0.35f
        val canClear = !busy && lastTotalItems > 0
        btnClearAll.isEnabled = canClear
        btnClearAll.alpha = if (canClear) 1f else 0.35f
    }

    /** 原 Activity onResume：刷新 AI 可用性、重建列表、自动补全 pending。内嵌时由宿主在切到本页时调用。 */
    fun onResume() {
        if (destroyed) return
        refreshAiAvailable()
        rebuild()
        // 真正进入本页（或从 AI设置 页启用回来）才自动补全待补全记录；
        // FAILED 项不在自动重试之列，见 autoAttemptedIds。
        autoReprocessPending()
    }

    private fun refreshAiAvailable() {
        aiAvailable = runCatching {
            val config = AIService.config()
            config.enabled && config.apiKey.isNotBlank()
        }.getOrDefault(false)
    }

    /** 自动补全资格：未尝试过且不是已失败项（失败项只手动重试）。 */
    private fun autoEligible(item: MemoryItem): Boolean =
        item.status != MemoryItem.STATUS_FAILED && item.id !in autoAttemptedIds

    /** 有待补全且 AI 可用才自动跑；AI 未启用时靠顶部提示引导，不静默失败。 */
    private fun autoReprocessPending() {
        if (destroyed || busy || !aiAvailable || autoCheckInFlight) return
        autoCheckInFlight = true
        activity.lifecycleScope.launch {
            try {
                val pending = runCatchingCancellable { MemoryRepository.pendingItems() }
                    .getOrDefault(emptyList())
                if (pending.any { autoEligible(it) } && !busy) {
                    reprocessAllPending(auto = true)
                }
            } finally {
                autoCheckInFlight = false
            }
        }
    }

    /**
     * runCatching 但重抛 CancellationException：协程取消（页面销毁等）
     * 不是业务失败，绝不能被吞掉后继续写库/弹 Toast/把条目标 FAILED。
     */
    private suspend inline fun <T> runCatchingCancellable(
        block: suspend () -> T
    ): Result<T> = try {
        Result.success(block())
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        Result.failure(e)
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
            activity.lifecycleScope.launch {
                runCatchingCancellable { MemoryRepository.deleteSession(session.id) }
                    .onSuccess { toast("已删除该组") }
                    .onFailure { toast("删除失败，请重试") }
            }
        }
    }

    /** 修改中英文对应：保存后背诵检索立即按新内容匹配/朗读。 */
    private fun editItem(item: MemoryItem) {
        val dp = activity.resources.displayMetrics.density
        fun dialogLabel(text: String) = TextView(activity).apply {
            this.text = text
            setTextColor(ContextCompat.getColor(activity, R.color.text_2))
            textSize = 13f
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = (14 * dp).toInt() }
        }
        fun dialogInput(hintText: String, value: String) = EditText(activity).apply {
            hint = hintText
            setText(value)
            background = ContextCompat.getDrawable(
                activity, R.drawable.bg_input_selector
            )
            setTextColor(ContextCompat.getColor(activity, R.color.text_1))
            setHintTextColor(ContextCompat.getColor(activity, R.color.text_3))
            textSize = 15f
            minHeight = (48 * dp).toInt()
            setPadding((14 * dp).toInt(), (12 * dp).toInt(), (14 * dp).toInt(), (12 * dp).toInt())
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = (6 * dp).toInt() }
        }
        val container = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((24 * dp).toInt(), (8 * dp).toInt(), (24 * dp).toInt(), (4 * dp).toInt())
        }
        // 固定标签（不只靠 hint，填了内容也知道每栏是什么）。
        val etEnglish = dialogInput("请输入英文", item.correctedText.ifBlank { item.originalText })
        val etChinese = dialogInput("页面中文优先", item.translation)
        val etAlias = dialogInput("可空，背诵时另一种说法也能匹配", item.chineseAlias)
        container.addView(dialogLabel("英文"))
        container.addView(etEnglish)
        container.addView(dialogLabel("中文"))
        container.addView(etChinese)
        container.addView(dialogLabel("另一种说法（可空）"))
        container.addView(etAlias)
        val dialog = AlertDialog.Builder(activity)
            .setTitle("修改中英文对应")
            .setView(container)
            .setNegativeButton("取消", null)
            // 先占位，show 后接管点击：校验失败不关闭、不丢输入。
            .setPositiveButton("保存", null)
            .show()
        dialog.window?.decorView?.let {
            ThemeAccent.applyToTree(it, AppSettings.current.accentColor)
        }
        dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.setOnClickListener { button ->
            val english = etEnglish.text.toString().trim()
            val chinese = etChinese.text.toString().trim()
            val alias = etAlias.text.toString().trim()
            etEnglish.error = if (english.isEmpty()) "英文不能为空" else null
            etChinese.error = if (chinese.isEmpty()) "中文不能为空" else null
            when {
                english.isEmpty() -> etEnglish.requestFocus()
                chinese.isEmpty() -> etChinese.requestFocus()
                else -> {
                    button.isEnabled = false
                    activity.lifecycleScope.launch {
                        val result = runCatchingCancellable {
                            MemoryRepository.updateItemPair(item.id, english, chinese, alias)
                        }
                        button.isEnabled = true
                        result
                            .onSuccess {
                                toast("已保存，背诵检索立即生效")
                                dialog.dismiss()
                            }
                            // 保存失败保留弹窗与输入，可改后重试。
                            .onFailure { toast("保存失败，请重试") }
                    }
                }
            }
        }
    }

    private fun deleteItem(item: MemoryItem) {
        confirm("删除此条", "确定删除这条记忆？") {
            activity.lifecycleScope.launch {
                runCatchingCancellable { MemoryRepository.deleteItem(item.id) }
                    .onSuccess { toast("已删除") }
                    .onFailure { toast("删除失败，请重试") }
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
        refreshActionStates()
        tvLibraryStatus.text = "AI 整理中…（原文不会被改动）"
        activity.lifecycleScope.launch {
            try {
                val texts = items.map { it.correctedText.ifBlank { it.originalText } }
                val summary = runCatchingCancellable {
                    TranslationService.organize(texts)
                }.getOrNull()
                if (summary.isNullOrBlank()) {
                    toast("整理失败：AI 未启用、未配置 Key 或网络异常。原文未被改动。")
                    rebuild()
                } else {
                    runCatchingCancellable {
                        MemoryRepository.updateSessionSummary(session.id, summary)
                    }
                        .onSuccess {
                            expandedIds += session.id
                            toast("整理完成")
                        }
                        .onFailure { toast("保存摘要失败，请重试") }
                }
            } finally {
                busy = false
                refreshActionStates()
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
        refreshActionStates()
        tvLibraryStatus.text = "补翻译中…"
        activity.lifecycleScope.launch {
            try {
                val ok = processOne(item)
                toast(if (ok) "补全完成" else "补全失败，可稍后再试或手动修改补中文")
                rebuild()
            } finally {
                busy = false
                refreshActionStates()
            }
        }
    }

    /**
     * 补全全部待补全条目。auto=true（进入本页自动触发）只补未尝试且
     * 非 FAILED 的条目，失败项不反复自动重试；手动触发（auto=false）
     * 含 FAILED 项一并重试。
     */
    private fun reprocessAllPending(auto: Boolean = false) {
        if (busy) return
        busy = true
        refreshActionStates()
        activity.lifecycleScope.launch {
            try {
                val allPending = runCatchingCancellable {
                    MemoryRepository.pendingItems()
                }.getOrElse {
                    toast("读取待补全条目失败，请重试")
                    return@launch
                }
                val pending = if (auto) {
                    allPending.filter { autoEligible(it) }
                } else {
                    allPending
                }
                if (pending.isEmpty()) {
                    if (!auto) toast("没有待补全条目")
                    return@launch
                }
                if (auto) {
                    autoAttemptedIds += pending.map { it.id }
                    toast("正在自动补全 ${pending.size} 条待补全记录…")
                }
                var done = 0
                pending.forEachIndexed { index, item ->
                    tvLibraryStatus.text = "补翻译中 ${index + 1}/${pending.size}…"
                    if (processOne(item)) done++
                }
                toast("补全完成：成功 $done/${pending.size} 条")
                rebuild()
            } finally {
                busy = false
                refreshActionStates()
            }
        }
    }

    /**
     * 成功返回 true。V4.3：只有真 AI 译文才算补全（本地粗译不入库）；
     * 已有页面中文时 AI 译文只作别名，不覆盖页面中文。失败保留原文/中文。
     */
    private suspend fun processOne(item: MemoryItem): Boolean {
        val processed = runCatchingCancellable {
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
            runCatchingCancellable {
                MemoryRepository.updateItemAi(
                    item.id, corrected, chinese, alias, MemoryItem.STATUS_DONE
                )
            }.isSuccess
        } else {
            runCatchingCancellable {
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
        val dialog = AlertDialog.Builder(activity)
            .setTitle(title)
            .setMessage(message)
            .setNegativeButton("取消", null)
            .setPositiveButton("确定") { _, _ -> onOk() }
            .show()
        dialog.window?.decorView?.let {
            ThemeAccent.applyToTree(it, AppSettings.current.accentColor)
        }
        dialog.getButton(AlertDialog.BUTTON_POSITIVE)
            ?.setTextColor(ContextCompat.getColor(activity, R.color.danger))
        dialog.getButton(AlertDialog.BUTTON_NEGATIVE)
            ?.setTextColor(ContextCompat.getColor(activity, R.color.text_2))
    }

    /** 按下轻缩 0.98、松手回弹，不消费触摸（点击照常触发）。 */
    private fun View.attachPressScale() {
        setOnTouchListener { view, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN ->
                    view.animate().scaleX(0.98f).scaleY(0.98f).setDuration(90).start()
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL ->
                    view.animate().scaleX(1f).scaleY(1f).setDuration(160).start()
            }
            false
        }
    }

    private fun speakItem(item: MemoryItem) {
        val text = item.correctedText.ifBlank { item.originalText }.trim()
        if (text.isEmpty()) return
        val manager = speech ?: SpeechManager(activity.applicationContext).also { speech = it }
        manager.speak(text)
    }

    /** 原 Activity onDestroy：停 TTS。幂等，重复调用安全。 */
    fun onDestroy() {
        if (destroyed) return
        destroyed = true
        rebuildPending = false
        speech?.shutdown()
        speech = null
    }

    /** 与原 Activity.applyLiquidGlassPress 相同语义：只给 Button 挂 attachLiquidPress。 */
    private fun attachLiquidPressToButtons(view: View) {
        if (view is Button) view.attachLiquidPress()
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) attachLiquidPressToButtons(view.getChildAt(i))
        }
    }

    private fun toast(message: String) {
        if (destroyed || activity.isDestroyed) return
        Toast.makeText(activity, message, Toast.LENGTH_LONG).show()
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
            // V5.9：快速切页时可见性翻转与 Flow 刷新可能撞上
            // RecyclerView 布局计算期，此时 notify 会抛
            // IllegalStateException（Cannot call this method while
            // RecyclerView is computing a layout）。延后到布局结束再通知，
            // rows 已先更新，延后通知不丢数据。
            if (::rvSessions.isInitialized && rvSessions.isComputingLayout) {
                rvSessions.post {
                    if (!destroyed) notifyDataSetChanged()
                }
            } else {
                notifyDataSetChanged()
            }
        }

        override fun getItemViewType(position: Int): Int =
            if (rows.getOrNull(position) is Row.Header) VIEW_HEADER else VIEW_ITEM

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            val inflater = LayoutInflater.from(parent.context)
            return if (viewType == VIEW_HEADER) {
                HeaderHolder(inflater.inflate(R.layout.item_memory_session, parent, false))
            } else {
                ItemHolder(inflater.inflate(R.layout.item_memory_item, parent, false))
            }
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            // 数据在快速刷新中收缩时旧 position 可能越界，守卫跳过。
            when (val row = rows.getOrNull(position) ?: return) {
                is Row.Header -> (holder as HeaderHolder).bind(row)
                is Row.Item -> (holder as ItemHolder).bind(row.item)
            }
            // 新 inflate/回收复用的列表项带资源默认黄铜（或旧主题色），
            // 绑定后立即按当前主题色补换，滚动不露黄铜。
            ThemeAccent.applyToTree(holder.itemView, AppSettings.current.accentColor)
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
                tvTitle.text = formatGroupTitle(session.startTime) +
                    " · " + row.itemCount + " 条"
                tvMeta.text = buildString {
                    append("开始 ").append(formatTime(session.startTime))
                    append(" · 结束 ")
                    append(session.endTime?.let { formatTime(it) } ?: "进行中")
                    append(" · 时长 ").append(formatDuration(session))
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
                btnToggle.contentDescription =
                    if (row.expanded) "收起本组" else "展开本组"
                expandTouchTarget(btnToggle)
                btnToggle.setOnClickListener { toggleSession(session.id) }
                itemView.setOnClickListener { toggleSession(session.id) }
                btnOrganize.setOnClickListener { organizeSession(session) }
                btnDelete.setOnClickListener { deleteSession(session) }
            }
        }

        private inner class ItemHolder(view: View) : RecyclerView.ViewHolder(view) {
            private val tvStatus: TextView = view.findViewById(R.id.tvItemStatus)
            private val ivDot: ImageView = view.findViewById(R.id.ivItemDot)
            private val tvTime: TextView = view.findViewById(R.id.tvItemTime)
            private val tvOriginal: TextView = view.findViewById(R.id.tvItemOriginal)
            private val tvCorrected: TextView = view.findViewById(R.id.tvItemCorrected)
            private val tvTranslation: TextView = view.findViewById(R.id.tvItemTranslation)
            private val tvAlias: TextView = view.findViewById(R.id.tvItemAlias)
            private val btnPlay: ImageButton = view.findViewById(R.id.btnPlayItem)
            private val btnReprocess: Button = view.findViewById(R.id.btnReprocessItem)
            private val btnEdit: Button = view.findViewById(R.id.btnEditItem)
            private val btnDelete: Button = view.findViewById(R.id.btnDeleteItem)

            fun bind(item: MemoryItem) {
                val pending = item.status != MemoryItem.STATUS_DONE ||
                    item.translation.isBlank()
                tvStatus.text = when {
                    item.status == MemoryItem.STATUS_FAILED -> "补全失败"
                    pending -> "待补全"
                    else -> "可背诵"
                }
                ivDot.setImageResource(
                    when {
                        item.status == MemoryItem.STATUS_FAILED -> R.drawable.dot_danger
                        pending -> R.drawable.dot_accent
                        else -> R.drawable.dot_mint
                    }
                )
                tvTime.text = formatTime(item.createdAt)
                tvOriginal.text = item.originalText
                val corrected = item.correctedText.trim()
                if (corrected.isNotBlank() && corrected != item.originalText.trim()) {
                    tvCorrected.visibility = View.VISIBLE
                    tvCorrected.text = "修正：$corrected"
                } else {
                    tvCorrected.visibility = View.GONE
                }
                tvTranslation.text =
                    if (item.translation.isBlank()) "中文待补全" else item.translation
                tvTranslation.setTextColor(
                    ContextCompat.getColor(
                        itemView.context,
                        if (item.translation.isBlank()) R.color.text_3 else R.color.ice
                    )
                )
                if (item.chineseAlias.isNotBlank()) {
                    tvAlias.visibility = View.VISIBLE
                    tvAlias.text = "另一种说法：${item.chineseAlias}"
                } else {
                    tvAlias.visibility = View.GONE
                }
                btnPlay.attachPressScale()
                btnPlay.setOnClickListener {
                    it.hapticIfEnabled()
                    speakItem(item)
                }
                btnReprocess.visibility =
                    if (item.status == MemoryItem.STATUS_DONE) View.GONE else View.VISIBLE
                btnReprocess.setOnClickListener { reprocessItem(item) }
                btnEdit.setOnClickListener { editItem(item) }
                btnDelete.setOnClickListener { deleteItem(item) }
            }
        }
    }

    /**
     * 把控件触摸热区扩到至少 48dp 高（视觉尺寸不变）：在父容器上装
     * TouchDelegate，布局完成后按控件实际位置算扩展矩形。父容器自身
     * 高度不足 48dp 时扩展部分落在父容器外收不到触摸，故只用于
     * 父容器足够高的场景（会话卡片行）。
     */
    private fun expandTouchTarget(view: View) {
        val parent = view.parent as? View ?: return
        parent.post {
            val minPx = (48 * activity.resources.displayMetrics.density).toInt()
            if (view.height >= minPx) return@post
            val expand = (minPx - view.height) / 2
            val rect = android.graphics.Rect()
            view.getHitRect(rect)
            rect.top -= expand
            rect.bottom += expand
            parent.touchDelegate = android.view.TouchDelegate(rect, view)
        }
    }

    private fun formatGroupTitle(time: Long): String =
        SimpleDateFormat("M月d日 · HH:mm", Locale.CHINA).format(Date(time))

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
