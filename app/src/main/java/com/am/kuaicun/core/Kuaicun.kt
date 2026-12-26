package com.am.kuaicun.core

/** 统一入口：自动识别平台并分发到对应解析器 */
object Kuaicun {
    private val BV_RE = Regex("\\bBV[0-9A-Za-z]{10}\\b")
    private val AV_SHORT_RE = Regex("(?i)(?<![a-z0-9])(?:/video/|aid=|av)\\d{5,20}")
    private val PURE_AV_RE = Regex("(?i)\\bav\\d{5,20}\\b")
    private val NUM19_RE = Regex("\\b\\d{19}\\b")

    fun detect(raw: String): Platform? {
        val s = raw.lowercase()
        if (s.contains("douyin.com") || s.contains("iesdouyin") || s.contains("抖音")) return Platform.DOUYIN
        if (s.contains("bilibili.com") || s.contains("b23.tv") || s.contains("哔哩哔哩") || s.contains("bili2233")) {
            return Platform.BILIBILI
        }
        if (BV_RE.containsMatchIn(raw) || PURE_AV_RE.containsMatchIn(raw)) return Platform.BILIBILI
        if (s.contains("/video/av") || s.contains("aid=") && AV_SHORT_RE.containsMatchIn(raw)) return Platform.BILIBILI
        if (NUM19_RE.containsMatchIn(raw)) return Platform.DOUYIN
        return null
    }

    fun parse(
        raw: String,
        sessdata: String = "",
        render: ((String) -> String?)? = null,
        log: (String) -> Unit = {},
    ): Post {
        val text = raw.trim()
        if (text.isEmpty()) throw ParseException("请先粘贴分享文案或链接")
        return when (detect(text)) {
            Platform.DOUYIN -> Douyin.parse(text, render, log)
            Platform.BILIBILI -> Bili.parse(text, sessdata, log)
            null -> throw ParseException("没识别到抖音或哔哩哔哩链接，请粘贴 App 里复制的分享文案")
        }
    }
}