package com.am.kuaicun.core

enum class Platform(val label: String) {
    DOUYIN("抖音"),
    BILIBILI("哔哩哔哩"),
}

enum class MediaKind(val tagName: String, val label: String) {
    IMAGE("image", "图片"),
    LIVE("live", "动图"),
    VIDEO("video", "视频"),
    MUSIC("music", "原声"),
    COVER("cover", "封面"),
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
            else -> source
        }
}