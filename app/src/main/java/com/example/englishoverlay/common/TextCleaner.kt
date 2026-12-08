package com.example.englishoverlay.common
object TextCleaner {
 private val uiNoise=listOf("English assistant","开始记忆","结束记忆","朗读并记忆","AI状态","收起","关闭")
 fun extractEnglishLines(raw:String):List<String> = raw.lines().map { it.replace(Regex("[\\u200B-\\u200D\\uFEFF]"),"").trim() }
  .filter { line -> line.any { it in 'A'..'Z' || it in 'a'..'z' } && line.none { it in '\u3400'..'\u9fff' } }
  .filterNot { line -> uiNoise.any { line.contains(it,true) } }
  .filterNot { it.matches(Regex("^[^A-Za-z]*$")) }
  .map { it.replace(Regex("\\s+")," ") }
 fun dedupe(lines:List<String>):List<String> { val seen=LinkedHashSet<String>(); lines.forEach { val s=it.trim(); if(s.isNotBlank()) seen.add(s.lowercase()) }; return seen.toList().map { key -> lines.first { it.trim().equals(key,true) } } }
 fun segment(lines:List<String>):List<String> {
  val out=mutableListOf<String>(); var cur=""
  for(line in lines) { if(cur.isBlank()) cur=line else if(!cur.trimEnd().matches(Regex(".*[.!?…:]$")) && line.firstOrNull()?.isLowerCase()==true) cur += " "+line else { out+=cur; cur=line } }
  if(cur.isNotBlank()) out+=cur
  return out
 }
 fun clean(raw:String)=segment(dedupe(extractEnglishLines(raw)))
 fun isMostlyEnglish(s:String):Boolean { val letters=s.count { it.isLetter() }; val english=s.count { it in 'a'..'z'||it in 'A'..'Z' }; return letters>0 && english.toDouble()/letters>=0.65 }
}
