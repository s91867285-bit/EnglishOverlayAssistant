package com.example.englishoverlay.review

import com.example.englishoverlay.common.applyLiquidGlassPress

import android.os.Bundle
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.example.englishoverlay.R
import com.example.englishoverlay.ai.AIRequest
import com.example.englishoverlay.ai.AIResultParser
import com.example.englishoverlay.ai.AIService
import com.example.englishoverlay.memory.MemoryItem
import com.example.englishoverlay.memory.MemoryRepository
import com.example.englishoverlay.memory.ReviewRecord
import kotlin.random.Random
import kotlinx.coroutines.launch

/**
* 基于记忆库出题：AI 可用（已启用且配置 Key）时由 AI 出题并给讲解，
* AI 不可用或出题失败时自动退回本地出题；答题结果写入 ReviewRecord。
*/
class ReviewActivity: AppCompatActivity() {

private enum class ReviewType(val label: String) {
ZH_TO_EN("中译英"),
EN_TO_ZH("英译中"),
CHOICE("选择题"),
GRAMMAR("语法题（填空）")
}

private data class Question(
val item: MemoryItem,
val type: ReviewType,
val prompt: String,
val expectedAnswer: String,
val options: List<String> = emptyList(),
val explanation: String = "",
val fromAi: Boolean = false
)

private lateinit var tvQuestion: TextView
private lateinit var etAnswer: EditText
private lateinit var btnSubmitAnswer: Button
private lateinit var btnNextQuestion: Button
private lateinit var tvReviewFeedback: TextView
private lateinit var tvReviewStats: TextView
private lateinit var tvWrongList: TextView
private lateinit var spinnerReviewType: Spinner
private lateinit var layoutOptions: LinearLayout
private lateinit var optionButtons: List<Button>

private val types = ReviewType.values().toList()
private var current: Question? = null
private var submitted = false
private var busy = false
private var lastItemId: Long? = null
private var firstTypeSelection = true

override fun onCreate(savedInstanceState: Bundle?) {
super.onCreate(savedInstanceState)
setContentView(R.layout.activity_review)
        applyLiquidGlassPress()

tvQuestion = findViewById(R.id.tvQuestion)
etAnswer = findViewById(R.id.etAnswer)
btnSubmitAnswer = findViewById(R.id.btnSubmitAnswer)
btnNextQuestion = findViewById(R.id.btnNextQuestion)
tvReviewFeedback = findViewById(R.id.tvReviewFeedback)
tvReviewStats = findViewById(R.id.tvReviewStats)
tvWrongList = findViewById(R.id.tvWrongList)
spinnerReviewType = findViewById(R.id.spinnerReviewType)
layoutOptions = findViewById(R.id.layoutOptions)
optionButtons = listOf(
findViewById(R.id.btnOptionA),
findViewById(R.id.btnOptionB),
findViewById(R.id.btnOptionC),
findViewById(R.id.btnOptionD)
)
optionButtons.forEachIndexed { index, button ->
button.setOnClickListener {
etAnswer.setText(('A' + index).toString())
etAnswer.setSelection(etAnswer.text.length)
}
}

spinnerReviewType.adapter = ArrayAdapter(
this,
android.R.layout.simple_spinner_dropdown_item,
types.map { it.label}
)
spinnerReviewType.onItemSelectedListener = object: AdapterView.OnItemSelectedListener {
override fun onItemSelected(
parent: AdapterView<*>?, view: View?, position: Int, id: Long
) {
if (firstTypeSelection) {
firstTypeSelection = false
return
}
generateQuestion()
}

override fun onNothingSelected(parent: AdapterView<*>?) = Unit
}

btnSubmitAnswer.setOnClickListener { submitAnswer()}
btnNextQuestion.setOnClickListener { generateQuestion()}

refreshStats()
generateQuestion()
}

private fun currentType(): ReviewType =
types[spinnerReviewType.selectedItemPosition.coerceIn(0, types.lastIndex)]

private fun aiAvailable(): Boolean {
val config = runCatching { AIService.config()}.getOrNull()?: return false
return config.enabled && config.apiKey.isNotBlank() && config.model.isNotBlank()
}

// ---- 出题 ----

private fun generateQuestion() {
if (busy) return
busy = true
setButtonsEnabled(false)
tvReviewFeedback.text = ""
etAnswer.setText("")
tvQuestion.text = "出题中…"
layoutOptions.visibility = View.GONE

lifecycleScope.launch {
val items = runCatching { MemoryRepository.allItems()}.getOrElse {
busy = false
showMessage("读取记忆库失败：${it.message}")
return@launch
}
if (items.isEmpty()) {
busy = false
current = null
showMessage(
"记忆库为空，无法出题。\n请先启动悬浮窗，在面板中点「开始记忆」并「朗读并记忆」保存一些英文，再回来复习。"
)
refreshStats()
return@launch
}

val type = currentType()
val usable = items.filter { isUsable(it, type)}
if (usable.isEmpty()) {
busy = false
current = null
showMessage(
"记忆库中有 ${items.size} 条记录，但没有适合「${type.label}」的条目" +
"（该题型需要条目同时有英文与中文翻译）。请换一种题型，或在记忆库中对条目重新处理。"
)
return@launch
}

val pool = usable.filter { it.id!= lastItemId}.ifEmpty { usable}
val item = pool[Random.nextInt(pool.size)]

var aiFailed = false
var question: Question? = null
if (aiAvailable()) {
question = runCatching { generateWithAi(item, type)}.getOrNull()
if (question == null) aiFailed = true
}
if (question == null) {
question = generateLocally(item, type, items)
}

busy = false
if (question == null) {
current = null
showMessage(
"当前条目不足以生成「${type.label}」" +
if (type == ReviewType.CHOICE) "（选择题本地出题至少需要 4 条带翻译的记录，或配置 AI 后由 AI 出题）。" else "。"
)
return@launch
}
showQuestion(question, aiFailed)
}
}

private fun isUsable(item: MemoryItem, type: ReviewType): Boolean {
val english = englishOf(item)
if (english.isBlank()) return false
return when (type) {
ReviewType.ZH_TO_EN, ReviewType.EN_TO_ZH, ReviewType.CHOICE ->
item.translation.isNotBlank()
ReviewType.GRAMMAR -> english.split(Regex("\\s+")).count { it.isNotBlank()} >= 3
}
}

private fun englishOf(item: MemoryItem): String =
item.correctedText.ifBlank { item.originalText}.trim()

private suspend fun generateWithAi(item: MemoryItem, type: ReviewType): Question? {
val english = englishOf(item)
val typeInstruction = when (type) {
ReviewType.ZH_TO_EN ->
"中译英：question 给出中文句子让学生译成英文，answer 为参考英文译文，options 为空数组。"
ReviewType.EN_TO_ZH ->
"英译中：question 给出英文句子让学生译成中文，answer 为参考中文译文，options 为空数组。"
ReviewType.CHOICE ->
"选择题：question 为题干（考查该句中某个词/短语的含义或正确译法），" +
"options 为恰好 4 个互不相同的选项字符串，answer 必须与其中一个选项完全一致。"
ReviewType.GRAMMAR ->
"语法填空：question 为把原句中一个关键语法词（介词/助动词/冠词/动词形式等）" +
"替换为 ____ 的句子，answer 为被挖掉的词，options 为空数组。"
}
val request = AIRequest(
systemPrompt = "你是一名英语教师，基于学生记忆库中的句子出复习题。" +
"只输出 JSON，不要输出 markdown 围栏或任何解释文字。" +
"JSON 格式：{\"question\":\"题干\",\"answer\":\"标准答案\"," +
"\"options\":[\"选项1\"],\"explanation\":\"中文讲解，说明考点与易错点\"}",
userPrompt = "记忆条目英文：$english\n中文翻译：${item.translation}\n题型要求：$typeInstruction",
jsonMode = true
)
val response = AIService.chat(request).getOrElse { return null}
val json = AIResultParser.extractJson(response.text)?: return null
val prompt = json.optString("question").trim()
val answer = json.optString("answer").trim()
if (prompt.isBlank() || answer.isBlank()) return null
val options = mutableListOf<String>()
val array = json.optJSONArray("options")
if (array!= null) {
for (i in 0 until array.length()) {
val option = array.optString(i).trim()
if (option.isNotBlank() && option!in options) options += option
}
}
if (type == ReviewType.CHOICE) {
if (answer!in options) options.add(0, answer)
if (options.size < 2) return null
// 打乱选项顺序，避免正确答案总在固定位置。
val shuffled = options.shuffled()
return Question(
item, type, prompt, answer, shuffled.take(4),
json.optString("explanation").trim(), fromAi = true
)
}
return Question(
item, type, prompt, answer, emptyList(),
json.optString("explanation").trim(), fromAi = true
)
}

private fun generateLocally(
item: MemoryItem,
type: ReviewType,
allItems: List<MemoryItem>
): Question? {
val english = englishOf(item)
return when (type) {
ReviewType.ZH_TO_EN -> Question(
item, type,
prompt = "请把下面这句中文译成英文：\n${item.translation}",
expectedAnswer = english,
explanation = "原文：$english\n译文：${item.translation}"
)

ReviewType.EN_TO_ZH -> Question(
item, type,
prompt = "请把下面这句英文译成中文：\n$english",
expectedAnswer = item.translation,
explanation = "原文：$english\n译文：${item.translation}"
)

ReviewType.CHOICE -> {
val distractors = allItems
.filter { it.id!= item.id && it.translation.isNotBlank()}
.map { it.translation.trim()}
.distinct()
.filter { it!= item.translation.trim()}
.shuffled()
.take(3)
if (distractors.size < 3) {
null
} else {
Question(
item, type,
prompt = "下面这句英文的正确中文翻译是？\n$english",
expectedAnswer = item.translation.trim(),
options = (distractors + item.translation.trim()).shuffled(),
explanation = "原文：$english\n译文：${item.translation}"
)
}
}

ReviewType.GRAMMAR -> {
val blanked = blankOutWord(english)?: return null
Question(
item, type,
prompt = "填入空缺处正确的词：\n${blanked.first}",
expectedAnswer = blanked.second,
explanation = "完整句子：$english" +
if (item.translation.isNotBlank()) "\n译文：${item.translation}" else ""
)
}
}
}

/** 优先挖掉介词/助动词/冠词等语法词；没有时挖掉中间一个实词。返回（挖空句, 答案词）。 */
private fun blankOutWord(sentence: String): Pair<String, String>? {
val grammarWords = setOf(
"a", "an", "the", "is", "are", "was", "were", "be", "been", "am",
"do", "does", "did", "have", "has", "had", "will", "would", "can",
"could", "should", "may", "might", "must", "in", "on", "at", "to",
"for", "with", "of", "from", "by", "about", "into", "over", "after",
"before", "and", "but", "or", "if", "when", "because", "than", "as"
)
val matches = Regex("[A-Za-z']+").findAll(sentence).toList()
.filter { it.value.length >= 2}
if (matches.size < 3) return null
val candidates = matches.filter { it.value.lowercase() in grammarWords}
.ifEmpty { matches.drop(1).dropLast(1).ifEmpty { matches}}
val target = candidates[Random.nextInt(candidates.size)]
val blanked = sentence.replaceRange(target.range, "____")
return blanked to target.value
}

private fun showQuestion(question: Question, aiFailed: Boolean) {
current = question
submitted = false
lastItemId = question.item.id
tvQuestion.text = buildString {
append("")
append(if (question.fromAi) " AI 出题" else " 本地出题")
append('\n').append(question.prompt)
}
if (question.options.isNotEmpty()) {
layoutOptions.visibility = View.VISIBLE
optionButtons.forEachIndexed { index, button ->
val option = question.options.getOrNull(index)
button.visibility = if (option == null) View.GONE else View.VISIBLE
if (option!= null) button.text = "${'A' + index}. $option"
}
} else {
layoutOptions.visibility = View.GONE
}
if (aiFailed) {
tvReviewFeedback.text = "AI 出题失败，已自动切换为本地出题。"
}
setButtonsEnabled(true)
}

private fun showMessage(message: String) {
tvQuestion.text = message
layoutOptions.visibility = View.GONE
btnSubmitAnswer.isEnabled = false
btnNextQuestion.isEnabled = true
}

private fun setButtonsEnabled(enabled: Boolean) {
btnSubmitAnswer.isEnabled = enabled
btnNextQuestion.isEnabled = enabled
}

// ---- 答题与判题 ----

private fun submitAnswer() {
val question = current
if (question == null) {
Toast.makeText(this, "当前没有题目，请先点「下一题」", Toast.LENGTH_SHORT).show()
return
}
if (submitted) {
Toast.makeText(this, "本题已提交，点「下一题」继续", Toast.LENGTH_SHORT).show()
return
}
val userAnswer = etAnswer.text.toString().trim()
if (userAnswer.isBlank()) {
Toast.makeText(this, "请先填写答案", Toast.LENGTH_SHORT).show()
return
}
if (busy) return
busy = true
setButtonsEnabled(false)
tvReviewFeedback.text = "判题中…"

lifecycleScope.launch {
var correct = checkLocally(question, userAnswer)
var explanation = question.explanation
// 翻译题本地判错时，若 AI 可用再请 AI 复核，避免把意思正确但措辞不同的答案判错。
if (!correct && aiAvailable() &&
(question.type == ReviewType.ZH_TO_EN || question.type == ReviewType.EN_TO_ZH)
) {
val aiVerdict = runCatching { gradeWithAi(question, userAnswer)}.getOrNull()
if (aiVerdict!= null) {
correct = aiVerdict.first
if (aiVerdict.second.isNotBlank()) explanation = aiVerdict.second
}
}

val record = ReviewRecord(
itemId = question.item.id,
question = buildString {
append(question.prompt)
question.options.forEachIndexed { index, option ->
append('\n').append('A' + index).append(". ").append(option)
}
},
userAnswer = userAnswer,
correct = correct,
explanation = explanation,
createdAt = System.currentTimeMillis()
)
val saved = runCatching { MemoryRepository.addReview(record)}.isSuccess

busy = false
submitted = true
btnSubmitAnswer.isEnabled = false
btnNextQuestion.isEnabled = true
tvReviewFeedback.text = buildString {
append(if (correct) "✓ 回答正确！" else "✗ 回答错误。")
append("\n参考答案：").append(question.expectedAnswer)
if (explanation.isNotBlank()) append("\n讲解：").append(explanation)
if (!saved) append("\n（注意：本次记录保存失败）")
}
refreshStats()
}
}

private suspend fun gradeWithAi(question: Question, userAnswer: String): Pair<Boolean, String>? {
val request = AIRequest(
systemPrompt = "你是一名英语教师，判断学生译文意思是否正确（措辞不同但意思一致也算正确）。" +
"只输出 JSON：{\"correct\":true或false,\"explanation\":\"中文简短讲解\"}",
userPrompt = "题目：${question.prompt}\n参考答案：${question.expectedAnswer}\n学生答案：$userAnswer",
jsonMode = true
)
val response = AIService.chat(request).getOrElse { return null}
val json = AIResultParser.extractJson(response.text)?: return null
if (!json.has("correct")) return null
return json.optBoolean("correct") to json.optString("explanation").trim()
}

private fun checkLocally(question: Question, userAnswer: String): Boolean {
return when (question.type) {
ReviewType.CHOICE -> {
val trimmed = userAnswer.trim()
val byLetter = if (trimmed.length == 1 && trimmed[0].uppercaseChar() in 'A'..'D') {
question.options.getOrNull(trimmed[0].uppercaseChar() - 'A')
} else {
null
}
val chosen = byLetter?: trimmed
normalize(chosen) == normalize(question.expectedAnswer)
}

ReviewType.GRAMMAR ->
normalize(userAnswer) == normalize(question.expectedAnswer)

ReviewType.ZH_TO_EN -> {
val user = normalizeEnglish(userAnswer)
val expected = normalizeEnglish(question.expectedAnswer)
user == expected || user.contains(expected) ||
wordOverlap(user, expected) >= 0.8
}

ReviewType.EN_TO_ZH -> {
val user = normalizeChinese(userAnswer)
val expected = normalizeChinese(question.expectedAnswer)
user == expected ||
(expected.length >= 4 && user.contains(expected)) ||
(user.length >= 4 && expected.contains(user)) ||
charOverlap(user, expected) >= 0.7
}
}
}

private fun normalize(text: String): String =
text.trim().lowercase().replace(Regex("[\\s，。！？、；：,.!?;:'\"“”‘’()（）]+"), "")

private fun normalizeEnglish(text: String): String =
text.lowercase().replace(Regex("[^a-z0-9']"), " ")
.replace(Regex("\\s+"), " ").trim()

private fun normalizeChinese(text: String): String =
text.replace(Regex("[\\s，。！？、；：,.!?;:'\"“”‘’()（）\\[\\]]+"), "")

private fun wordOverlap(user: String, expected: String): Double {
val expectedWords = expected.split(' ').filter { it.isNotBlank()}.toSet()
if (expectedWords.isEmpty()) return 0.0
val userWords = user.split(' ').filter { it.isNotBlank()}.toSet()
return expectedWords.count { it in userWords}.toDouble() / expectedWords.size
}

private fun charOverlap(user: String, expected: String): Double {
val expectedChars = expected.toSet()
if (expectedChars.isEmpty()) return 0.0
val userChars = user.toSet()
return expectedChars.count { it in userChars}.toDouble() / expectedChars.size
}

// ---- 统计与错题 ----

private fun refreshStats() {
lifecycleScope.launch {
val stats = runCatching { MemoryRepository.reviewStats()}.getOrNull()
if (stats == null) {
tvReviewStats.text = "统计读取失败"
return@launch
}
val (total, correct, wrong) = stats
val rate = if (total == 0) "—" else "${correct * 100 / total}%"
tvReviewStats.text = "已答 $total 题 · 答对 $correct · 错题 $wrong · 正确率 $rate"

val wrongRecords = runCatching { MemoryRepository.wrongReviews(5)}
.getOrDefault(emptyList())
tvWrongList.text = if (wrongRecords.isEmpty()) {
""
} else {
buildString {
append("最近错题：")
wrongRecords.forEach { record ->
append("\n· ").append(record.question.lineSequence().firstOrNull().orEmpty())
append("\n 你的答案：").append(record.userAnswer)
}
}
}
}
}
}
