package com.am.kuaicun.core

import org.json.JSONObject

/** 内部测试用 JSONObject 取值助手：NULL/缺失统一成 "" */
internal fun JSONObject.str(key: String): String {
    val v = opt(key)
    return if (v == null || v == JSONObject.NULL) "" else v.toString()
}

/** 文件名清洗：去话题符与非法字符（对应脚本的 sane_name） */
fun saneName(text: String, limit: Int = 60): String {
    var t = Regex("[#＠@]\\S*").replace(text ?: "", "")
    t = Regex("\\s+").replace(t, " ").trim()
    t = Regex("[\\\\/:*?\"<>|\\r\\n\\t]+").replace(t, "_")
    t = t.trim(' ', '.', '_')
    return t.take(limit).ifEmpty { "kuaicun" }
}

fun unescapeHtml(s: String): String = s
    .replace("&amp;", "&")
    .replace("&quot;", "\"")
    .replace("&#39;", "'")
    .replace("&lt;", "<")
    .replace("&gt;", ">")