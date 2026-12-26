package com.am.kuaicun.core

import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.GZIPInputStream
import java.util.zip.Inflater
import kotlin.math.roundToLong

/**
 * 哔哩哔哩原片直链解析（参考 Bili23-Downloader 的接口与选流策略，Kotlin 独立实现）
 *
 *  - 普通投稿：BV / av / b23.tv 短链，支持分 P、多清晰度（8K/4K/HDR/杜比视界/1080P60 等，随登录态而定）
 *  - 番剧 / 影视：/bangumi/play/(ep|ss|md)…，选当前集，走 pgc 播放接口
 *  - 课程：/cheese/play/(ep|ss)…，走 pugv 播放接口
 *  - 音频：/audio/au…，走音频接口
 *  - 选流：DASH(fnval=4048) + 合并流(fnval=1) 双探；同画质优先 AVC > HEVC > AV1
 *  - DASH 分离流：视频轨 + 最佳 AAC 音轨，由下载器在手机端自动合成带声音的 MP4；Hi-Res/杜比音频单独列出
 *  - 附加素材：封面、B 站字幕（转 SRT）、弹幕（XML）自动全部抓取
 */
object Bili {
    const val REFERER = "https://www.bilibili.com/"
    private val MIXIN_KEY_ENC_TAB = intArrayOf(
        46, 47, 18, 2, 53, 8, 23, 32, 15, 50, 10, 31, 58, 3, 45, 35, 27, 43, 5, 49, 33, 9,
        42, 19, 29, 28, 14, 39, 12, 38, 41, 13, 37, 48, 7, 16, 24, 55, 40, 61, 26, 17, 0,
        1, 60, 51, 30, 4, 22, 25, 54, 21, 56, 59, 6, 63, 57, 62, 11, 36, 20, 34, 44, 52
    )
    val QN_NAME = mapOf(
        6 to "240P", 16 to "360P", 32 to "480P", 64 to "720P", 74 to "720P60", 80 to "1080P",
        82 to "1080P+", 100 to "智能修复", 112 to "1080P高码率", 116 to "1080P60", 120 to "4K",
        125 to "HDR", 126 to "杜比视界", 127 to "8K"
    )
    val AUDIO_QN_NAME = mapOf(
        30251 to "Hi-Res 无损", 30250 to "杜比全景声", 30280 to "192K", 30232 to "132K", 30216 to "64K"
    )
    private val AAC_AUDIO_QNS = setOf(30280, 30232, 30216)
    private val URL_RE = Regex("https?://[^\\s'\"<>，。；！？、）（]+", RegexOption.IGNORE_CASE)
    private val BV_RE = Regex("(BV[0-9A-Za-z]{10})")
    private val BV_ANY_RE = Regex("([Bb][Vv][0-9A-Za-z]{10})")
    private val PAGE_RE = Regex("[?&]p=(\\d+)")
    private val AV_RE = Regex("(?:/video/|aid=|av)(\\d{5,20})", RegexOption.IGNORE_CASE)
    private val PURE_AV_RE = Regex("(?:av|AV)\\d{5,20}")
    private val VIDEO_PATH_RE = Regex("bilibili\\.com/video/(BV[0-9A-Za-z]{10}|av\\d+)", RegexOption.IGNORE_CASE)
    private val BANGUMI_PATH_RE = Regex("bilibili\\.com/bangumi/(?:play|media)/(ep|ss|md)(\\d+)", RegexOption.IGNORE_CASE)
    private val CHEESE_PATH_RE = Regex("bilibili\\.com/cheese/play/(ep|ss)(\\d+)", RegexOption.IGNORE_CASE)
    private val AUDIO_PATH_RE = Regex("bilibili\\.com/audio/(au|am)(\\d+)", RegexOption.IGNORE_CASE)

    enum class LinkKind { VIDEO, BANGUMI, CHEESE, AUDIO }

    data class Target(val kind: LinkKind, val id: String, val page: Int = 1)

    data class Stream(
        val kind: String,          // video | audio | mp4
        val qn: Int,
        val width: Int = 0,
        val height: Int = 0,
        val codecs: String = "",
        val codecid: Int = 0,
        val bandwidth: Int = 0,
        val fps: String = "",
        val urls: List<String> = emptyList(),
        val size: Long = 0,
    ) {
        val label: String
            get() = "${QN_NAME[qn] ?: qn.toString()}${if (codecs.isNotEmpty()) " $codecs" else ""}"
    }

    data class Part(val cid: Long, val page: Int, val part: String)

    data class Info(
        val bvid: String = "",
        val aid: Long = 0,
        val cid: Long = 0,
        val title: String = "",
        val up: String = "",
        val upMid: Long = 0,
        val desc: String = "",
        val duration: Int = 0,
        val pubdate: String = "",
        val pic: String = "",
        val parts: List<Part> = emptyList(),
        val stats: Map<String, Long> = emptyMap(),
        val redirectUrl: String = "",
        val isSteinGate: Boolean = false,
    )

    // ------------------------------------------------------------------ 输入解析
    fun parseInput(raw: String): Pair<String, Int> {
        var page = 1
        PAGE_RE.find(raw)?.let { page = it.groupValues[1].toIntOrNull() ?: 1 }
        BV_RE.find(raw)?.let { return it.groupValues[1] to page }
        AV_RE.find(raw)?.let { return "av" + it.groupValues[1] to page }
        val s = raw.trim()
        if (PURE_AV_RE.matches(s)) {
            return (if (s.lowercase().startsWith("av")) "av" + s.substring(2) else "av" + s.substring(2)) to page
        }
        return "" to page
    }

    /** av 号转 BV 号（与 Bili23 / 社区算法一致） */
    fun aidToBvid(aid: Long): String {
        val xorCode = 23442827791579L
        val maxAid = 1L shl 51
        val alphabet = "FcwAPNKTMug3GV5Lj7EJnHpWsx4tb8haYeviqBz6rkCy12mUSDQX9RdoZf"
        val encodeMap = intArrayOf(8, 7, 0, 5, 1, 3, 2, 4, 6)
        val bvid = CharArray(9)
        var tmp = (maxAid or aid) xor xorCode
        for (i in encodeMap.indices) {
            bvid[encodeMap[i]] = alphabet[(tmp % alphabet.length).toInt()]
            tmp /= alphabet.length
        }
        return "BV1" + String(bvid)
    }

    fun classifyUrl(url: String): Target? {
        BANGUMI_PATH_RE.find(url)?.let { m ->
            return Target(LinkKind.BANGUMI, m.groupValues[1].lowercase() + m.groupValues[2])
        }
        CHEESE_PATH_RE.find(url)?.let { m ->
            return Target(LinkKind.CHEESE, m.groupValues[1].lowercase() + m.groupValues[2])
        }
        AUDIO_PATH_RE.find(url)?.let { m ->
            return Target(LinkKind.AUDIO, m.groupValues[1].lowercase() + m.groupValues[2])
        }
        VIDEO_PATH_RE.find(url)?.let { m ->
            val raw = m.groupValues[1]
            val id = if (raw.lowercase().startsWith("bv")) "BV" + raw.substring(2) else "av" + raw.substring(2)
            val page = PAGE_RE.find(url)?.groupValues?.get(1)?.toIntOrNull() ?: 1
            return Target(LinkKind.VIDEO, id, page)
        }
        return null
    }

    fun resolveTarget(raw: String): Target {
        val s = (raw ?: "").trim()
        var url = URL_RE.find(s)?.value
        if (url == null && (s.startsWith("http") || s.startsWith("//") || s.contains("b23.tv") || s.contains("bili2233"))) {
            url = s.split(Regex("\\s+")).firstOrNull { it.contains("http") || it.contains("b23.tv") || it.contains("bili2233") }
        }
        if (!url.isNullOrEmpty()) {
            if (url.startsWith("//")) url = "https:$url" else if (!url.startsWith("http")) url = "https://$url"
            if (url.contains("b23.tv") || url.contains("bili2233")) url = expandShort(url)
            classifyUrl(url)?.let { t ->
                val page = PAGE_RE.find(s)?.groupValues?.get(1)?.toIntOrNull()
                return if (t.kind == LinkKind.VIDEO && t.page == 1 && page != null && page > 1) t.copy(page = page) else t
            }
        }
        val (id, page) = parseInput(s)
        if (id.isNotEmpty()) return Target(LinkKind.VIDEO, id, page)
        throw ParseException("输入里没找到 BV/av 号、番剧/课程或链接")
    }

    private fun expandShort(url: String): String {
        val r = Http.request(url, headers = baseHeaders(), timeoutMs = 20000, followRedirects = true, maxRedirects = 6)
        var final = r.finalUrl
        if (final == url || final.contains("b23.tv") || final.contains("bili2233")) {
            val r1 = Http.request(url, headers = baseHeaders(), timeoutMs = 20000, followRedirects = false)
            var loc = r1.headers.firstValue("Location") ?: r1.finalUrl
            if (loc.isNotEmpty() && loc != url) {
                if (loc.startsWith("//")) loc = "https:$loc" else if (!loc.startsWith("http")) loc = "https://$loc"
                final = loc
            }
        }
        if (final.contains("b23.tv") || final.contains("bili2233")) {
            throw ParseException("短链解析失败或已过期：${final.take(100)}")
        }
        return final
    }

    /** 仅用于普通投稿视频的旧入口（保持兼容）；番剧/课程请直接走 parse */
    fun resolve(raw: String): Pair<String, Int> {
        val t = resolveTarget(raw)
        if (t.kind == LinkKind.VIDEO) return t.id to t.page
        throw ParseException("这不是普通投稿视频链接")
    }

    // ------------------------------------------------------------------ 基础请求
    private fun baseHeaders(): Map<String, String> = mapOf(
        "User-Agent" to Ua.DESKTOP,
        "Referer" to REFERER,
        "Origin" to "https://www.bilibili.com",
        "Accept" to "*/*",
    )

    private fun headersWithCookie(cookie: String): Map<String, String> {
        val h = baseHeaders().toMutableMap()
        if (cookie.isNotEmpty()) h["Cookie"] = cookie
        return h
    }

    fun getJson(url: String, cookie: String = ""): JSONObject {
        val r = Http.request(url, headers = headersWithCookie(cookie))
        return try {
            JSONObject(r.text)
        } catch (e: Exception) {
            JSONObject().put("code", if (r.status > 0) r.status else -1).put("message", "non-json (${r.status})")
        }
    }

    fun bootstrapCookie(): String {
        val j = getJson("https://api.bilibili.com/x/frontend/finger/spi")
        val d = j.optJSONObject("data") ?: return ""
        val parts = mutableListOf<String>()
        if (d.str("b_3").isNotEmpty()) parts.add("buvid3=${d.str("b_3")}")
        if (d.str("b_4").isNotEmpty()) parts.add("buvid4=${d.str("b_4")}")
        parts.add("b_nut=${System.currentTimeMillis() / 1000}")
        return parts.joinToString("; ")
    }

    /** 用户只填 SESSDATA 值或整段 Cookie 都兼容；统一整理成 Cookie 头 */
    fun normalizeCookie(input: String): String {
        val s = (input ?: "").trim().replace(Regex("[\\r\\n]+"), "; ")
        if (s.isEmpty()) return ""
        return if (s.contains("=")) s else "SESSDATA=$s"
    }

    private fun prepareCookie(sessdata: String): String {
        var c = normalizeCookie(sessdata)
        if (!c.contains("buvid3=")) {
            val b = try {
                bootstrapCookie()
            } catch (e: Exception) {
                ""
            }
            if (b.isNotEmpty()) c = if (c.isEmpty()) b else "$c; $b"
        }
        return c
    }

    // ------------------------------------------------------------------ WBI
    private fun keyFrom(url: String): String {
        val tail = url.substringAfterLast('/')
        return Regex("\\.[a-z0-9]+$").replace(tail, "")
    }

    fun mixinKey(imgKey: String, subKey: String): String {
        val raw = imgKey + subKey
        val sb = StringBuilder()
        for (i in MIXIN_KEY_ENC_TAB) {
            if (i < raw.length) sb.append(raw[i])
        }
        return sb.take(32).toString()
    }

    class Wbi(private val cookie: String) {
        var key: String = ""
            private set

        init {
            refresh()
        }

        fun refresh() {
            val data = getJson("https://api.bilibili.com/x/web-interface/nav", cookie).optJSONObject("data")
                ?: return
            val w = data.optJSONObject("wbi_img") ?: data.optJSONObject("wbi") ?: return
            val img = w.str("img_url")
            val sub = w.str("sub_url")
            if (img.isNotEmpty() && sub.isNotEmpty()) key = mixinKey(keyFrom(img), keyFrom(sub))
        }

        fun sign(params: Map<String, Any>): String {
            if (key.isEmpty()) refresh()
            val clean = LinkedHashMap<String, String>()
            for ((k, v) in params) clean[k] = v.toString()
            clean["wts"] = (System.currentTimeMillis() / 1000).toString()
            for (k in clean.keys.toList()) clean[k] = Regex("[!'()*]").replace(clean[k] ?: "", "")
            val query = clean.entries.sortedBy { it.key }
                .joinToString("&") { "${Http.enc(it.key)}=${Http.enc(it.value)}" }
            val wrid = Http.md5(query + key)
            return "$query&w_rid=$wrid"
        }
    }

    // ------------------------------------------------------------------ 元信息 / 播放地址
    fun fetchMeta(idq: String, wbi: Wbi, cookie: String): Info {
        val params: Map<String, Any> = if (idq.startsWith("av")) mapOf("aid" to idq.removePrefix("av")) else mapOf("bvid" to idq)
        var j = getJson("https://api.bilibili.com/x/web-interface/wbi/view?${wbi.sign(params)}", cookie)
        if (j.optInt("code") != 0) {
            val q = if (idq.startsWith("av")) "aid=${idq.removePrefix("av")}" else "bvid=$idq"
            val j2 = getJson("https://api.bilibili.com/x/web-interface/view?$q", cookie)
            if (j2.optInt("code") == 0) j = j2
        }
        if (j.optInt("code") != 0) {
            throw ParseException("view 接口失败：code=${j.optInt("code")} msg=${j.str("message")}")
        }
        val d = j.optJSONObject("data") ?: throw ParseException("view 接口没有返回数据")
        val owner = d.optJSONObject("owner")
        val parts = mutableListOf<Part>()
        d.optJSONArray("pages")?.let { arr ->
            for (i in 0 until arr.length()) {
                val p = arr.optJSONObject(i) ?: continue
                parts.add(Part(p.optLong("cid"), p.optInt("page", i + 1), p.str("part")))
            }
        }
        val stats = linkedMapOf<String, Long>()
        d.optJSONObject("stat")?.let { st ->
            for (k in listOf("view", "danmaku", "reply", "favorite", "coin", "share", "like")) {
                if (st.has(k)) stats[k] = st.optLong(k)
            }
        }
        val ts = d.optLong("pubdate")
        val pub = if (ts > 0) SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.CHINA).format(Date(ts * 1000)) else ""
        return Info(
            bvid = d.str("bvid"),
            aid = d.optLong("aid"),
            cid = d.optLong("cid"),
            title = d.str("title"),
            up = owner?.str("name") ?: "",
            upMid = owner?.optLong("mid") ?: 0,
            desc = d.str("desc").trim(),
            duration = d.optInt("duration"),
            pubdate = pub,
            pic = d.str("pic"),
            parts = parts,
            stats = stats,
            redirectUrl = d.str("redirect_url"),
            isSteinGate = d.optJSONObject("rights")?.optInt("is_stein_gate") == 1,
        )
    }

    fun fetchPlayurl(
        bvid: String, cid: Long, wbi: Wbi, cookie: String, qn: Int = 127, fnval: Int = 4048,
    ): JSONObject {
        val params = linkedMapOf<String, Any>(
            "bvid" to bvid, "cid" to cid, "qn" to qn, "fnval" to fnval, "fnver" to 0, "fourk" to 1,
        )
        repeat(2) {
            val qs = wbi.sign(params)
            val j = getJson("https://api.bilibili.com/x/player/wbi/playurl?$qs", cookie)
            if (j.optInt("code") == 0) return j.optJSONObject("data") ?: JSONObject()
            if (j.optInt("code") == -799 || j.str("message").lowercase().contains("wbi")) {
                wbi.refresh()
            } else {
                return JSONObject()
            }
        }
        return JSONObject()
    }

    fun parseStreams(data: JSONObject): List<Stream> {
        val out = mutableListOf<Stream>()
        val topQ = data.optInt("quality")
        val dash = data.optJSONObject("dash")
        fun urlsOf(o: JSONObject): List<String> {
            val urls = mutableListOf<String>()
            for (key in listOf("baseUrl", "base_url", "url")) {
                val v = o.opt(key)
                if (v is String && v.isNotEmpty()) urls.add(v)
                else if (v is JSONArray) {
                    for (j in 0 until v.length()) {
                        val u = v.optString(j)
                        if (u.isNotEmpty()) urls.add(u)
                    }
                }
            }
            for (key in listOf("backupUrl", "backup_url")) {
                val backups = o.optJSONArray(key) ?: continue
                for (j in 0 until backups.length()) {
                    val u = backups.optString(j)
                    if (u.isNotEmpty()) urls.add(u)
                }
            }
            return urls.distinct()
        }
        dash?.optJSONArray("video")?.let { arr ->
            for (i in 0 until arr.length()) {
                val v = arr.optJSONObject(i) ?: continue
                out.add(
                    Stream(
                        kind = "video", qn = v.optInt("id"), width = v.optInt("width"),
                        height = v.optInt("height"), codecs = v.str("codecs"), codecid = v.optInt("codecid"),
                        bandwidth = v.optInt("bandwidth"), fps = v.str("frameRate"),
                        urls = urlsOf(v), size = v.optLong("size"),
                    )
                )
            }
        }
        dash?.optJSONArray("audio")?.let { arr ->
            for (i in 0 until arr.length()) {
                val a = arr.optJSONObject(i) ?: continue
                out.add(
                    Stream(
                        kind = "audio", qn = a.optInt("id"), codecs = a.str("codecs"),
                        bandwidth = a.optInt("bandwidth"), urls = urlsOf(a), size = a.optLong("size"),
                    )
                )
            }
        }
        dash?.optJSONObject("flac")?.optJSONObject("audio")?.let { a ->
            val urls = urlsOf(a)
            if (urls.isNotEmpty()) {
                out.add(
                    Stream(
                        kind = "audio", qn = 30251, codecs = a.str("codecs").ifEmpty { "flac" },
                        bandwidth = a.optInt("bandwidth"), urls = urls, size = a.optLong("size"),
                    )
                )
            }
        }
        dash?.optJSONObject("dolby")?.optJSONArray("audio")?.let { arr ->
            for (i in 0 until arr.length()) {
                val a = arr.optJSONObject(i) ?: continue
                val urls = urlsOf(a)
                if (urls.isNotEmpty()) {
                    out.add(
                        Stream(
                            kind = "audio", qn = 30250, codecs = a.str("codecs").ifEmpty { "ec-3" },
                            bandwidth = a.optInt("bandwidth"), urls = urls, size = a.optLong("size"),
                        )
                    )
                }
            }
        }
        data.optJSONArray("durl")?.let { arr ->
            for (i in 0 until arr.length()) {
                val d = arr.optJSONObject(i) ?: continue
                val urls = mutableListOf<String>()
                val u = d.str("url")
                if (u.isNotEmpty()) urls.add(u)
                d.optJSONArray("backup_url")?.let { bu ->
                    for (j in 0 until bu.length()) {
                        val b = bu.optString(j)
                        if (b.isNotEmpty()) urls.add(b)
                    }
                }
                out.add(
                    Stream(
                        kind = "mp4", qn = if (topQ != 0) topQ else d.optInt("quality"),
                        urls = urls, size = d.optLong("size"), codecs = "mp4", codecid = 7,
                    )
                )
            }
        }
        return out
    }

    private fun codecRank(s: Stream): Int = when {
        s.codecid == 7 -> 0
        s.codecid == 12 -> 1
        s.codecid == 13 -> 2
        s.codecs.startsWith("avc", true) -> 0
        s.codecs.startsWith("hev", true) || s.codecs.startsWith("hvc", true) -> 1
        s.codecs.startsWith("av01", true) -> 2
        else -> 3
    }

    private fun codecName(s: Stream): String = when {
        s.codecid == 7 || s.codecs.startsWith("avc", true) -> "AVC"
        s.codecid == 12 || s.codecs.startsWith("hev", true) || s.codecs.startsWith("hvc", true) -> "HEVC"
        s.codecid == 13 || s.codecs.startsWith("av01", true) -> "AV1"
        s.codecs.isNotEmpty() -> s.codecs.substringBefore('.')
        else -> "MP4"
    }

    private fun pickBestVideo(videos: List<Stream>): Stream? =
        videos.filter { it.urls.isNotEmpty() }
            .maxWithOrNull(compareBy<Stream> { it.qn }.thenBy { -codecRank(it) }.thenBy { it.bandwidth }.thenBy { it.size })

    private fun pickMergedMp4(streams: List<Stream>): Stream? =
        streams.filter { it.kind == "mp4" && it.urls.isNotEmpty() }
            .maxWithOrNull(compareBy<Stream> { it.qn }.thenBy { it.size })

    private fun pickAac(audios: List<Stream>): Stream? =
        audios.filter { it.qn in AAC_AUDIO_QNS && it.urls.isNotEmpty() }
            .maxWithOrNull(compareBy<Stream> { it.qn }.thenBy { it.bandwidth })

    private fun pickBestAudio(audios: List<Stream>): Stream? {
        for (q in listOf(30251, 30250, 30280, 30232, 30216)) {
            audios.filter { it.qn == q && it.urls.isNotEmpty() }
                .maxByOrNull { it.bandwidth }?.let { return it }
        }
        return audios.filter { it.urls.isNotEmpty() }.maxByOrNull { it.bandwidth }
    }

    private fun qnName(qn: Int, height: Int): String =
        QN_NAME[qn] ?: if (height > 0) "${height}P" else "${qn}P"

    /**
     * 从 playurl 数据中挑出最终要展示/保存的素材：
     *  - 合并 mp4（仅后端返回单段 durl 时可用）与 DASH 最高画质比较，谁高用谁
     *  - DASH 时视频项带 audioUrl，保存时自动合成；Hi-Res / 杜比音频单独列出
     */
    fun chooseMedias(data: JSONObject, altData: JSONObject? = null): List<MediaItem> {
        val streams = parseStreams(data)
        val bestV = pickBestVideo(streams.filter { it.kind == "video" })
        val audios = streams.filter { it.kind == "audio" }
        val bestAac = pickAac(audios)
        val bestAudio = pickBestAudio(audios)
        val altStreams = altData?.let { parseStreams(it) } ?: emptyList()
        val altDurlCount = altData?.optJSONArray("durl")?.length() ?: 0
        val m4 = if (altDurlCount == 1) pickMergedMp4(altStreams) else null
        val out = mutableListOf<MediaItem>()
        if (m4 != null && m4.urls.isNotEmpty() && (bestV == null || m4.qn >= bestV.qn)) {
            out.add(
                MediaItem(
                    MediaKind.VIDEO, 1, m4.urls[0], variants = m4.urls,
                    label = "${qnName(m4.qn, 0)} MP4（含音频）", sizeBytes = m4.size,
                )
            )
        } else if (bestV != null && bestV.urls.isNotEmpty()) {
            val qnText = qnName(bestV.qn, bestV.height)
            val codec = codecName(bestV)
            if (bestAac != null && bestAac.urls.isNotEmpty()) {
                out.add(
                    MediaItem(
                        MediaKind.VIDEO, 1, bestV.urls[0], variants = bestV.urls,
                        label = "$qnText $codec ${bestV.width}x${bestV.height} · 保存时自动合成音轨",
                        sizeBytes = bestV.size + bestAac.size,
                        width = bestV.width, height = bestV.height,
                        audioUrl = bestAac.urls[0], audioVariants = bestAac.urls,
                    )
                )
            } else {
                out.add(
                    MediaItem(
                        MediaKind.VIDEO, 1, bestV.urls[0], variants = bestV.urls,
                        label = "$qnText $codec 仅视频轨", sizeBytes = bestV.size,
                        width = bestV.width, height = bestV.height,
                    )
                )
            }
            if (bestAudio != null && bestAudio.urls.isNotEmpty() && (bestAudio.qn == 30251 || bestAudio.qn == 30250)) {
                out.add(
                    MediaItem(
                        MediaKind.MUSIC, 2, bestAudio.urls[0], variants = bestAudio.urls,
                        label = if (bestAudio.qn == 30251) "Hi-Res 无损 FLAC" else "杜比全景声 EC-3",
                        sizeBytes = bestAudio.size,
                    )
                )
            }
        } else if (bestAudio != null && bestAudio.urls.isNotEmpty()) {
            val q = AUDIO_QN_NAME[bestAudio.qn] ?: bestAudio.qn.toString()
            out.add(
                MediaItem(
                    MediaKind.MUSIC, 1, bestAudio.urls[0], variants = bestAudio.urls,
                    label = "音频 $q", sizeBytes = bestAudio.size,
                )
            )
        } else {
            throw ParseException("没有拿到可用的播放地址（可能需要登录 Cookie、大会员或该视频受限）")
        }
        return out
    }

    // ------------------------------------------------------------------ 附加素材
    /** 字幕 JSON -> SRT 文本 */
    fun subtitleToSrt(json: JSONObject): String {
        val body = json.optJSONArray("body") ?: return ""
        val sb = StringBuilder()
        var n = 0
        for (i in 0 until body.length()) {
            val it = body.optJSONObject(i) ?: continue
            val from = it.optDouble("from", -1.0)
            val to = it.optDouble("to", -1.0)
            val content = it.optString("content", "")
            if (from < 0 || content.isEmpty()) continue
            n++
            sb.append(n).append('\n')
                .append(fmtSrt(from)).append(" --> ").append(fmtSrt(if (to > from) to else from + 1)).append('\n')
                .append(content).append("\n\n")
        }
        return sb.toString().trimEnd()
    }

    private fun fmtSrt(sec: Double): String {
        val ms = (sec * 1000).roundToLong().coerceAtLeast(0)
        val h = ms / 3600000
        val m = (ms % 3600000) / 60000
        val s = (ms % 60000) / 1000
        val milli = ms % 1000
        return String.format(Locale.US, "%02d:%02d:%02d,%03d", h, m, s, milli)
    }

    fun buildDanmakuItem(cid: Long, xml: String): MediaItem? {
        val clean = xml.trim()
        if (!clean.contains("<d p=")) return null
        val count = Regex("<d p=").findAll(clean).count()
        val url = "https://api.bilibili.com/x/v1/dm/list.so?oid=$cid"
        return MediaItem(
            MediaKind.DANMAKU, 1, url, label = "弹幕 XML（$count 条）",
            sizeBytes = clean.toByteArray(Charsets.UTF_8).size.toLong(), inlineText = clean,
        )
    }

    /** 哔哩哔哩弹幕接口即使请求 identity 也可能返回 Content-Encoding: deflate（raw deflate） */
    fun inflateText(bytes: ByteArray): String {
        if (bytes.isEmpty()) return ""
        if (bytes.size > 2 && bytes[0] == 0x1f.toByte() && bytes[1] == 0x8b.toByte()) {
            try {
                val out = ByteArrayOutputStream()
                GZIPInputStream(bytes.inputStream()).use { ins -> ins.copyTo(out) }
                val s = String(out.toByteArray(), Charsets.UTF_8)
                if (s.contains("<")) return s
            } catch (_: Exception) {
            }
        }
        for (nowrap in listOf(true, false)) {
            try {
                val inf = Inflater(nowrap)
                inf.setInput(bytes)
                val out = ByteArrayOutputStream()
                val buf = ByteArray(8192)
                var guard = 0
                while (!inf.finished() && guard < 10000) {
                    val n = inf.inflate(buf)
                    if (n > 0) {
                        out.write(buf, 0, n)
                    } else if (inf.needsInput() || inf.needsDictionary()) {
                        break
                    }
                    guard++
                }
                inf.end()
                val s = String(out.toByteArray(), Charsets.UTF_8)
                if (s.contains("<")) return s
            } catch (_: Exception) {
            }
        }
        return String(bytes, Charsets.UTF_8)
    }

    private fun appendDanmaku(medias: MutableList<MediaItem>, cid: Long, cookie: String, log: (String) -> Unit) {
        if (cid <= 0) return
        try {
            val r = Http.request(
                "https://api.bilibili.com/x/v1/dm/list.so?oid=$cid",
                headers = headersWithCookie(cookie), timeoutMs = 15000,
            )
            if (r.status !in 200..299) {
                log("弹幕获取失败（HTTP ${r.status}），已跳过")
                return
            }
            val enc = r.headers.firstValue("Content-Encoding")?.lowercase() ?: ""
            val rawText = r.text
            val text = if (enc.contains("deflate") || enc.contains("gzip") || !rawText.trimStart().startsWith("<")) {
                inflateText(r.body)
            } else {
                rawText
            }
            val item = buildDanmakuItem(cid, text)
            if (item != null) medias.add(item) else log("弹幕接口没有返回弹幕，已跳过")
        } catch (e: Exception) {
            log("弹幕获取失败：${e.message}，已跳过")
        }
    }

    private fun appendSubtitles(
        medias: MutableList<MediaItem>, bvid: String, cid: Long, aid: Long,
        wbi: Wbi, cookie: String, log: (String) -> Unit,
    ) {
        if (cid <= 0) return
        try {
            val params = linkedMapOf<String, Any>(
                "cid" to cid,
                "dm_img_list" to "[]",
                "dm_img_str" to "V2ViR0wgMS4wIChPcGVuR0wgRVMgMi4wIENocm9taXVtKQ",
                "dm_cover_img_str" to "QU5HTEUgKE5WSURJQSwgTlZJRElBIEdlRm9yY2UgUlRYIDQwNjAgTGFwdG9wIEdQVSAoMHgwMDAwMjhFMCkgRGlyZWN0M0QxMSB2c181XzAgcHNfNV8wLCBEM0QxMSlHb29nbGUgSW5jLiAoTlZJRElBKQ",
                "dm_img_inter" to "{\"ds\":[],\"wh\":[5231,6067,75],\"of\":[475,950,475]}",
            )
            if (bvid.isNotEmpty()) params["bvid"] = bvid else params["aid"] = aid
            var j = getJson("https://api.bilibili.com/x/player/wbi/v2?${wbi.sign(params)}", cookie)
            if (j.optInt("code") != 0) {
                val q = if (bvid.isNotEmpty()) "bvid=$bvid&cid=$cid" else "aid=$aid&cid=$cid"
                j = getJson("https://api.bilibili.com/x/player/v2?$q", cookie)
            }
            val arr = j.optJSONObject("data")?.optJSONObject("subtitle")?.optJSONArray("subtitles") ?: return
            var idx = 0
            for (i in 0 until arr.length()) {
                val s = arr.optJSONObject(i) ?: continue
                val surl = s.str("subtitle_url")
                if (surl.isEmpty()) continue
                val full = if (surl.startsWith("//")) "https:$surl" else if (surl.startsWith("http")) surl else "https://$surl"
                val sj = getJson(full, "")
                val srt = subtitleToSrt(sj)
                if (srt.isBlank()) continue
                idx++
                val lanDoc = s.str("lan_doc").ifEmpty { s.str("lan") }
                medias.add(
                    MediaItem(
                        MediaKind.SUBTITLE, idx, full, label = "$lanDoc SRT",
                        sizeBytes = srt.toByteArray(Charsets.UTF_8).size.toLong(), inlineText = srt,
                    )
                )
            }
        } catch (e: Exception) {
            log("字幕获取失败，已跳过")
        }
    }

    private fun httpsUrl(raw: String): String {
        val u = raw.trim()
        return if (u.startsWith("//")) "https:$u" else u.replaceFirst("http://", "https://")
    }

    private fun formatDate(ts: Long): String =
        if (ts > 0) SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.CHINA).format(Date(ts * 1000)) else ""

    private fun JSONArray.forEachObj(block: (JSONObject) -> Unit) {
        for (i in 0 until length()) {
            optJSONObject(i)?.let(block)
        }
    }

    // ------------------------------------------------------------------ 投稿视频
    private fun parseVideo(target: Target, sessdata: String, cookie: String, log: (String) -> Unit): Post {
        val wbi = Wbi(cookie)
        log("正在读取视频信息…")
        val b = fetchMeta(target.id, wbi, cookie)
        if (b.redirectUrl.isNotEmpty()) {
            log("视频已跳转，正在重新解析…")
            return parse(b.redirectUrl, sessdata, log)
        }
        val parts = b.parts.ifEmpty { listOf(Part(b.cid, 1, b.title)) }
        val part = parts[(target.page - 1).coerceIn(0, parts.size - 1)]
        val cid = if (part.cid != 0L) part.cid else b.cid
        if (b.isSteinGate) log("检测到互动视频，按当前分支剧集解析…")
        log("正在获取播放地址（WBI 签名）…")
        var data = fetchPlayurl(b.bvid, cid, wbi, cookie, qn = 127, fnval = 4048)
        if (data.length() == 0) data = fetchPlayurl(b.bvid, cid, wbi, cookie, qn = 127, fnval = 16)
        val alt = fetchPlayurl(b.bvid, cid, wbi, cookie, qn = 127, fnval = 1)
        val medias = chooseMedias(data, alt).toMutableList()
        if (b.pic.isNotEmpty()) {
            val pic = httpsUrl(b.pic)
            medias.add(MediaItem(kind = MediaKind.COVER, index = 1, url = pic, variants = listOf(pic)))
        }
        log("正在获取弹幕与字幕…")
        appendDanmaku(medias, cid, cookie, log)
        appendSubtitles(medias, b.bvid, cid, b.aid, wbi, cookie, log)
        val title = if (parts.size > 1) "${b.title} P${part.page} ${part.part}" else b.title
        val extra = linkedMapOf(
            "bvid" to b.bvid,
            "aid" to b.aid.toString(),
            "cid" to cid.toString(),
            "duration" to b.duration.toString(),
            "page" to part.page.toString(),
            "part" to part.part,
            "desc" to b.desc,
        )
        return Post(
            platform = Platform.BILIBILI,
            id = b.bvid,
            type = "video",
            title = title,
            author = b.up,
            createTime = b.pubdate,
            stats = b.stats.mapValues { it.value.toString() },
            medias = medias,
            source = "wbi",
            extra = extra,
        )
    }

    // ------------------------------------------------------------------ 番剧 / 影视
    private fun parseBangumi(target: Target, cookie: String, log: (String) -> Unit): Post {
        val t = target.id
        val param: String = when {
            t.startsWith("ep") -> "ep_id=${t.drop(2)}"
            t.startsWith("ss") -> "season_id=${t.drop(2)}"
            t.startsWith("md") -> {
                val mj = getJson("https://api.bilibili.com/pgc/review/user?media_id=${t.drop(2)}", cookie)
                val sid = mj.optJSONObject("result")?.optJSONObject("media")?.optLong("season_id") ?: 0
                if (sid <= 0) throw ParseException("番剧索引解析失败：${mj.str("message")}")
                "season_id=$sid"
            }
            else -> throw ParseException("无效的番剧链接")
        }
        log("正在读取番剧信息…")
        val j = getJson("https://api.bilibili.com/pgc/view/web/season?$param", cookie)
        if (j.optInt("code") != 0) throw ParseException("番剧接口失败：code=${j.optInt("code")} msg=${j.str("message")}")
        val r = j.optJSONObject("result") ?: throw ParseException("番剧接口没有返回数据")
        val eps = mutableListOf<JSONObject>()
        val seen = mutableSetOf<Long>()
        fun collect(arr: JSONArray?) {
            arr?.forEachObj { e ->
                val key = e.optLong("ep_id").let { if (it != 0L) it else e.optLong("id") }
                if (e.str("bvid").isNotEmpty() && e.optLong("cid") > 0 && seen.add(key)) eps.add(e)
            }
        }
        collect(r.optJSONArray("episodes"))
        r.optJSONArray("section")?.forEachObj { sec -> collect(sec.optJSONArray("episodes")) }
        if (eps.isEmpty()) throw ParseException("没有找到可播放的剧集（可能需要大会员或地区受限）")
        val wantEp = if (t.startsWith("ep")) t.drop(2).toLongOrNull() else null
        val ep = (if (wantEp != null) eps.firstOrNull { it.optLong("ep_id") == wantEp || it.optLong("id") == wantEp } else null)
            ?: eps.firstOrNull { it.str("badge") != "预告" } ?: eps[0]
        val bvid = ep.str("bvid")
        val cid = ep.optLong("cid")
        val aid = ep.optLong("aid")
        val epId = ep.optLong("ep_id").let { if (it != 0L) it else ep.optLong("id") }
        log("正在获取番剧播放地址…")
        val base = "https://api.bilibili.com/pgc/player/web/playurl?bvid=$bvid&cid=$cid&qn=127&fnver=0&fourk=1"
        val pr = getJson("$base&fnval=143312", cookie)
        val data = pr.optJSONObject("result") ?: pr.optJSONObject("data")
        if (pr.optInt("code") != 0 || data == null) {
            throw ParseException("番剧播放地址获取失败：${pr.str("message").ifEmpty { "code=${pr.optInt("code")}" }}")
        }
        val ar = getJson("$base&fnval=1", cookie)
        val alt = ar.optJSONObject("result") ?: ar.optJSONObject("data")
        val medias = chooseMedias(data, alt).toMutableList()
        val cover = httpsUrl(ep.str("cover").ifEmpty { r.str("cover") })
        if (cover.isNotEmpty()) medias.add(MediaItem(MediaKind.COVER, 1, cover, variants = listOf(cover)))
        log("正在获取弹幕与字幕…")
        appendDanmaku(medias, cid, cookie, log)
        val wbi = Wbi(cookie)
        appendSubtitles(medias, bvid, cid, aid, wbi, cookie, log)
        val series = r.str("title")
        val epNo = ep.str("title")
        val longTitle = ep.str("long_title")
        val title = listOf(
            series, if (epNo.isNotEmpty()) "第${epNo}话" else "", longTitle,
        ).filter { it.isNotBlank() }.joinToString(" ").trim()
        val stats = linkedMapOf<String, String>()
        r.optJSONObject("stat")?.let { st ->
            fun put(k: String, v: String) {
                val n = st.optLong(v)
                if (n > 0) stats[k] = n.toString()
            }
            put("view", "views")
            put("danmaku", "danmakus")
            put("favorite", "favorites")
            put("coin", "coins")
            put("like", "likes")
            put("reply", "reply")
            put("share", "share")
        }
        val author = r.optJSONObject("up_info")?.str("uname") ?: ""
        return Post(
            platform = Platform.BILIBILI,
            id = bvid.ifEmpty { "ep$epId" },
            type = "bangumi",
            title = title,
            author = author,
            createTime = formatDate(ep.optLong("pub_time")),
            stats = stats,
            medias = medias,
            source = "pgc",
            extra = linkedMapOf(
                "bvid" to bvid, "aid" to aid.toString(), "cid" to cid.toString(),
                "ep_id" to epId.toString(), "season_id" to r.optLong("season_id").toString(),
                "part" to (if (epNo.isNotEmpty()) "第${epNo}话" else "") + " " + longTitle,
                "desc" to r.str("evaluate"),
            ),
        )
    }

    // ------------------------------------------------------------------ 课程
    private fun parseCheese(target: Target, cookie: String, log: (String) -> Unit): Post {
        val t = target.id
        val param = when {
            t.startsWith("ep") -> "ep_id=${t.drop(2)}"
            t.startsWith("ss") -> "season_id=${t.drop(2)}"
            else -> throw ParseException("无效的课程链接")
        }
        log("正在读取课程信息…")
        val j = getJson("https://api.bilibili.com/pugv/view/web/season/v2?$param", cookie)
        if (j.optInt("code") != 0) throw ParseException("课程接口失败：code=${j.optInt("code")} msg=${j.str("message")}")
        val d = j.optJSONObject("data") ?: throw ParseException("课程接口没有返回数据")
        val eps = mutableListOf<JSONObject>()
        d.optJSONArray("sections")?.forEachObj { sec -> sec.optJSONArray("episodes")?.forEachObj { eps.add(it) } }
        if (eps.isEmpty()) d.optJSONArray("episodes")?.forEachObj { eps.add(it) }
        if (eps.isEmpty()) throw ParseException("没有找到可播放的课程课时")
        val wantEp = if (t.startsWith("ep")) t.drop(2).toLongOrNull() else null
        val ep = (if (wantEp != null) eps.firstOrNull { it.optLong("id") == wantEp || it.optLong("ep_id") == wantEp } else null) ?: eps[0]
        val epId = ep.optLong("id").let { if (it != 0L) it else ep.optLong("ep_id") }
        val aid = ep.optLong("aid")
        val cid = ep.optLong("cid")
        log("正在获取课程播放地址…")
        val base = "https://api.bilibili.com/pugv/player/web/playurl?avid=$aid&cid=$cid&ep_id=$epId&qn=0&fnver=0&fourk=1"
        var data: JSONObject? = null
        for (fnval in listOf(16, 4048, 1)) {
            val pr = getJson("$base&fnval=$fnval", cookie)
            val cand = pr.optJSONObject("data") ?: pr.optJSONObject("result")
            if (pr.optInt("code") == 0 && cand != null && cand.length() > 0) {
                data = cand
                break
            }
        }
        if (data == null) throw ParseException("课程播放地址获取失败（可能需要购买或登录 Cookie）")
        val medias = chooseMedias(data).toMutableList()
        val cover = httpsUrl(ep.str("cover").ifEmpty { d.str("cover") })
        if (cover.isNotEmpty()) medias.add(MediaItem(MediaKind.COVER, 1, cover, variants = listOf(cover)))
        appendDanmaku(medias, cid, cookie, log)
        val wbi = Wbi(cookie)
        appendSubtitles(medias, "", cid, aid, wbi, cookie, log)
        val courseTitle = d.str("title")
        val epTitle = ep.str("title")
        val title = listOf(courseTitle, epTitle).filter { it.isNotBlank() }.joinToString(" ")
        val author = d.optJSONObject("up_info")?.str("uname") ?: ""
        return Post(
            platform = Platform.BILIBILI,
            id = "ep$epId",
            type = "cheese",
            title = title,
            author = author,
            createTime = formatDate(ep.optLong("release_date")),
            medias = medias,
            source = "pugv",
            extra = linkedMapOf(
                "aid" to aid.toString(), "cid" to cid.toString(), "ep_id" to epId.toString(),
                "season_id" to d.optLong("season_id").toString(), "part" to epTitle,
                "desc" to d.str("subtitle"),
            ),
        )
    }

    // ------------------------------------------------------------------ 音频（au）
    private fun parseAudio(target: Target, cookie: String, log: (String) -> Unit): Post {
        if (!target.id.startsWith("au")) throw ParseException("暂不支持音频歌单（am），请粘贴单曲链接")
        val sid = target.id.drop(2)
        log("正在读取音频信息…")
        val j = getJson("https://www.bilibili.com/audio/music-service-c/web/song/info?sid=$sid", cookie)
        if (j.optInt("code") != 0) throw ParseException("音频信息获取失败：${j.str("msg").ifEmpty { j.str("message") }}")
        val d = j.optJSONObject("data") ?: throw ParseException("音频接口没有返回数据")
        log("正在获取音频地址…")
        val sj = getJson("https://www.bilibili.com/audio/music-service-c/web/url?sid=$sid&privilege=2&quality=2", cookie)
        val sd = sj.optJSONObject("data") ?: throw ParseException("音频地址获取失败：${sj.str("msg").ifEmpty { sj.str("message") }}")
        val urls = mutableListOf<String>()
        listOf("cdns", "backup_url", "backupUrl").forEach { key ->
            sd.optJSONArray(key)?.let { arr ->
                for (i in 0 until arr.length()) {
                    val u = arr.optString(i)
                    if (u.isNotEmpty()) urls.add(u)
                }
            }
        }
        listOf("url", "cdn").forEach { key ->
            val u = sd.str(key)
            if (u.isNotEmpty()) urls.add(u)
        }
        val distinct = urls.distinct()
        if (distinct.isEmpty()) throw ParseException("没有拿到可用的音频直链")
        val medias = mutableListOf(
            MediaItem(MediaKind.MUSIC, 1, distinct[0], variants = distinct, label = "音频 ${SaverExt.m4aOrFlac(distinct[0])}")
        )
        val cover = httpsUrl(d.str("cover"))
        if (cover.isNotEmpty()) medias.add(MediaItem(MediaKind.COVER, 1, cover, variants = listOf(cover)))
        return Post(
            platform = Platform.BILIBILI,
            id = "au$sid",
            type = "audio",
            title = d.str("title"),
            author = d.str("author"),
            createTime = formatDate(d.optLong("passtime")),
            medias = medias,
            source = "audio",
            extra = linkedMapOf("sid" to sid, "duration" to d.optInt("duration").toString()),
        )
    }

    private object SaverExt {
        fun m4aOrFlac(url: String): String {
            val p = url.substringBefore('?').lowercase()
            return when {
                p.endsWith(".flac") -> "FLAC"
                p.endsWith(".mp3") -> "MP3"
                else -> "M4A"
            }
        }
    }

    // ------------------------------------------------------------------ 入口
    fun parse(raw: String, sessdata: String = "", log: (String) -> Unit = {}): Post {
        val t = resolveTarget(raw)
        val cookie = prepareCookie(sessdata)
        return when (t.kind) {
            LinkKind.VIDEO -> parseVideo(t, sessdata, cookie, log)
            LinkKind.BANGUMI -> parseBangumi(t, cookie, log)
            LinkKind.CHEESE -> parseCheese(t, cookie, log)
            LinkKind.AUDIO -> parseAudio(t, cookie, log)
        }
    }
}