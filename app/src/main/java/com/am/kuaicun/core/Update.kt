package com.am.kuaicun.core

import org.json.JSONArray
import org.json.JSONObject

data class UpdateInfo(
    val version: String,
    val tag: String,
    val notes: String,
    val apkUrl: String,
    val pageUrl: String,
)

/** GitHub Release 检查更新：https://github.com/AMNB905/kuaicun */
object Update {
    const val REPO = "AMNB905/kuaicun"
    const val LATEST_API = "https://api.github.com/repos/$REPO/releases/latest"
    const val RELEASES_PAGE = "https://github.com/$REPO/releases/latest"

    fun normalizeVersion(s: String): String =
        s.trim().trimStart('v', 'V').trim()

    private fun parts(v: String): List<Int> =
        normalizeVersion(v).substringBefore('-').split('.').mapNotNull { it.toIntOrNull() }

    /** 返回 a 与 b 的版本比较：>0 表示 a 更新 */
    fun compare(a: String, b: String): Int {
        val pa = parts(a)
        val pb = parts(b)
        val n = maxOf(pa.size, pb.size)
        for (i in 0 until n) {
            val x = pa.getOrElse(i) { 0 }
            val y = pb.getOrElse(i) { 0 }
            if (x != y) return x.compareTo(y)
        }
        return 0
    }

    fun isNewer(latest: String, current: String): Boolean = compare(latest, current) > 0

    /** 从 GitHub API JSON 解析最新 Release；解析失败返回 null */
    fun parseRelease(json: String): UpdateInfo? {
        val o = try {
            JSONObject(json)
        } catch (e: Exception) {
            return null
        }
        val tag = o.str("tag_name")
        val name = o.str("name").ifEmpty { tag }
        val notes = o.str("body")
        var apk = ""
        val assets = o.optJSONArray("assets")
        if (assets != null) {
            for (i in 0 until assets.length()) {
                val a = assets.optJSONObject(i) ?: continue
                val n = a.str("name")
                if (n.endsWith(".apk", ignoreCase = true)) {
                    apk = a.str("browser_download_url")
                    if (apk.isNotEmpty()) break
                }
            }
        }
        val page = o.str("html_url").ifEmpty { RELEASES_PAGE }
        if (tag.isEmpty() && name.isEmpty()) return null
        val ver = normalizeVersion(tag.ifEmpty { name })
        if (ver.isEmpty()) return null
        return UpdateInfo(
            version = ver,
            tag = tag,
            notes = notes.trim(),
            apkUrl = apk.ifEmpty { page },
            pageUrl = page,
        )
    }

    /** 查询最新 Release；网络异常/非 200 返回 null */
    fun checkLatest(timeoutMs: Int = 12000): UpdateInfo? {
        val r = Http.request(
            LATEST_API,
            headers = mapOf(
                "User-Agent" to Ua.DESKTOP,
                "Accept" to "application/vnd.github+json",
            ),
            timeoutMs = timeoutMs,
        )
        if (r.status != 200) return null
        return parseRelease(r.text)
    }
}