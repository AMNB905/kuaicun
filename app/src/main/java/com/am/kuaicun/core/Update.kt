package com.am.kuaicun.core

import java.io.File
import java.security.MessageDigest
import org.json.JSONArray
import org.json.JSONObject

data class UpdateInfo(
    val version: String,
    val tag: String,
    val notes: String,
    val apkUrl: String,
    val pageUrl: String,
    val apkSize: Long = 0L,
    val apkSha256: String = "",
    /** GitHub API 资产地址（Accept: application/octet-stream 可下载），不依赖 github.com 网页域名 */
    val apkApiUrl: String = "",
) {
    /** 是否提供了可直接下载的 APK 资源（而不是只有 Release 页面） */
    val hasApk: Boolean
        get() = apkUrl.contains(".apk", ignoreCase = true) && apkUrl != pageUrl
}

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

    /** 本地缓存安装包文件名，例如 Kuaicun-1.4.0.apk */
    fun apkFileName(version: String): String = "Kuaicun-${normalizeVersion(version)}.apk"

    /**
     * 按优先级返回可尝试的安装包下载地址：
     * 1) api.github.com 的 release asset 地址（返回 302 到 release-assets.githubusercontent.com）；
     * 2) browser_download_url（github.com 直链）；
     * 3) ghproxy.net 加速镜像（国内网络 GitHub 下载受限时兜底）。
     * 每个地址下载后都会用 Release API 返回的 size 与 SHA-256 digest 校验，镜像无法篡改安装包。
     */
    fun apkDownloadUrls(info: UpdateInfo): List<String> {
        if (!info.hasApk) return emptyList()
        val out = ArrayList<String>(3)
        if (info.apkApiUrl.isNotBlank()) out.add(info.apkApiUrl)
        if (info.apkUrl.isNotBlank() && info.apkUrl !in out) out.add(info.apkUrl)
        if (info.apkUrl.isNotBlank()) {
            val mirror = "https://ghproxy.net/" + info.apkUrl
            if (mirror !in out) out.add(mirror)
        }
        return out
    }

    /** 计算文件 SHA-256（小写十六进制），用于校验下载的安装包是否与 Release 一致 */
    fun sha256Hex(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(1 shl 15)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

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
        val ver = normalizeVersion(tag.ifEmpty { name })
        if (tag.isEmpty() && name.isEmpty()) return null
        if (ver.isEmpty()) return null

        var apk = ""
        var apkApi = ""
        var apkSize = 0L
        var apkSha = ""
        val assets = o.optJSONArray("assets") ?: JSONArray()
        val wantName = apkFileName(ver)
        var chosen: JSONObject? = null
        for (i in 0 until assets.length()) {
            val a = assets.optJSONObject(i) ?: continue
            val n = a.str("name")
            if (!n.endsWith(".apk", ignoreCase = true)) continue
            if (n.equals(wantName, ignoreCase = true)) {
                chosen = a
                break
            }
            if (chosen == null) chosen = a
        }
        chosen?.let { a ->
            apk = a.str("browser_download_url")
            apkApi = a.str("url")
            apkSize = a.optLong("size", 0L)
            val digest = a.str("digest")
            if (digest.startsWith("sha256:", ignoreCase = true)) {
                apkSha = digest.substringAfter(':').trim().lowercase()
            }
        }

        val page = o.str("html_url").ifEmpty { RELEASES_PAGE }
        return UpdateInfo(
            version = ver,
            tag = tag,
            notes = notes.trim(),
            apkUrl = apk.ifEmpty { page },
            pageUrl = page,
            apkSize = if (apk.isNotEmpty()) apkSize else 0L,
            apkSha256 = if (apk.isNotEmpty()) apkSha else "",
            apkApiUrl = if (apk.isNotEmpty()) apkApi else "",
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