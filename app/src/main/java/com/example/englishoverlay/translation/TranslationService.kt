package com.example.englishoverlay.translation
import com.example.englishoverlay.ai.*
import java.util.Locale
object TranslationService {
 private val dictionary=mapOf("hello" to "你好","world" to "世界","good" to "好的","morning" to "早晨","afternoon" to "下午","evening" to "晚上","thank" to "感谢","you" to "你","we" to "我们","they" to "他们","he" to "他","she" to "她","it" to "它","this" to "这","that" to "那","is" to "是","are" to "是","was" to "是","were" to "是","am" to "是","have" to "有","has" to "有","the" to "这/那","a" to "一个","an" to "一个","i" to "我","my" to "我的","your" to "你的","name" to "名字","what" to "什么","where" to "哪里","when" to "何时","why" to "为什么","how" to "怎样","love" to "爱","like" to "喜欢","learn" to "学习","study" to "学习","english" to "英语","school" to "学校","student" to "学生","teacher" to "老师","book" to "书","read" to "阅读","write" to "写","play" to "玩","go" to "去","come" to "来","can" to "能够","will" to "将会","not" to "不","and" to "和","but" to "但是","because" to "因为","for" to "为了","with" to "和/用","in" to "在……里面","on" to "在……上","at" to "在","to" to "到","from" to "从","of" to "……的","beautiful" to "美丽的","important" to "重要的","time" to "时间","people" to "人们","today" to "今天","yesterday" to "昨天","tomorrow" to "明天","happy" to "快乐的","goodbye" to "再见")
 suspend fun process(segments:List<String>):ProcessedText {
  val original=segments.joinToString("\n")
  if(runCatching{AIService.config().enabled && AIService.config().apiKey.isNotBlank()}.getOrDefault(false)) {
   val result=AIService.chat(AIPrompts.correctionTranslation(segments)).getOrNull()
   val json=result?.let{AIResultParser.extractJson(it.text)}
   if(json!=null) {
    val words=mutableListOf<WordNote>(); val arr=json.optJSONArray("keyWords")
    if(arr!=null) for(i in 0 until arr.length()){val o=arr.optJSONObject(i)?:continue; words+=WordNote(o.optString("word"),o.optString("meaning"),o.optString("partOfSpeech"))}
    val uncertain=mutableListOf<String>(); val ua=json.optJSONArray("uncertainParts"); if(ua!=null)for(i in 0 until ua.length())uncertain+=ua.optString(i)
    return ProcessedText(original,json.optString("corrected",original),json.optString("translation"),uncertain,words)
   }
  }
  return ProcessedText(original,original,roughTranslate(original))
 }
 private fun roughTranslate(text:String):String = text.split(Regex("(?<=[.!?])\\s+|\\n")).joinToString("\n"){ sentence ->
  val tokens=Regex("[A-Za-z']+|[^A-Za-z']+").findAll(sentence).map{m-> if(m.value.firstOrNull()?.isLetter()==true) dictionary[m.value.lowercase()]?:m.value else m.value}.joinToString("")
  if(tokens==sentence) "" else tokens
 }.trim()
 suspend fun explainWord(word:String,context:String):String = AIService.chat(AIPrompts.wordExplanation(word,context)).getOrNull()?.text ?: "$word：${dictionary[word.lowercase()] ?: "暂未收录本地释义"}"
 suspend fun explainSentence(sentence:String):String = AIService.chat(AIPrompts.sentenceExplanation(sentence)).getOrNull()?.text ?: "句子：$sentence\n可在 AI 设置中配置服务以获得详细句子讲解。"
 suspend fun organize(items:List<String>):String = AIService.chat(AIPrompts.organize(items)).getOrNull()?.text ?: "本地整理：共 ${items.size} 条记录。\n"+items.distinct().joinToString("\n")
}
