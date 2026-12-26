package com.am.kuaicun.core

enum class Platform(val label: String) {
    DOUYIN("抖音"),
    BILIBILI("哔哩哔哩"),
}

enum class MediaKind(val tagName: String, val label: String) {
    IMAGE("image", "图片"),
    LIVE("live", "动图"),
    VIDEO("video", "视频"),
    MUSIC("music", "音频"),
    COVER("cover", "封面"),
    SUBTITLE("subtitle", "字幕"),
    DANMAKU("danmaku", "弹幕"),
}

data class MediaItem(
    val kind: MediaKind,
    val index: Int,
    val url: String,
    val variants: List<String> = emptyList(),
    val label: String = "",
    val sizeBytes: Long = 0,
    val durationMs: Int = 0,
    val width: Int = 0,
    val height: Int = 0,
    /** B 站 DASH 视频分离音轨：保存时下载并合成为带声音的 MP4 */
    val audioUrl: String = "",
    val audioVariants: List<String> = emptyList(),
    /** 字幕 SRT / 弹幕 XML 等文本类素材，解析时已生成完整内容，保存时直接写入 */
    val inlineText: String = "",
) {
    val key: String get() = "${kind.name}-$index"
}

data class Post(
    val platform: Platform,
    val id: String,
    val type: String = "video",
    val title: String = "",
    val author: String = "",
    val createTime: String = "",
    val stats: Map<String, String> = emptyMap(),
    val medias: List<MediaItem> = emptyList(),
    val source: String = "",
    val extra: Map<String, String> = emptyMap(),
) {
    val sourceLabel: String
        get() = when (source) {
            "http-ssr" -> "分享页直连"
            "http-api" -> "旧版接口"
            "browser" -> "浏览器渲染"
            "wbi" -> "WBI 签名接口"
            "pgc" -> "番剧接口"
            "pugv" -> "课程接口"
            "audio" -> "音频接口"
            else -> source
        }
}