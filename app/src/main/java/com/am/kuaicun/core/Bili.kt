package com.am.kuaicun.core

import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 哔哩哔哩原片直链解析（移植自 bili_dl.py）
 *
 *  1) /x/web-interface/view          标题/UP/分P/cid/封面/统计
 *  2) /x/player/wbi/playurl          WBI 签名；fnval=4048 拿 DASH，fnval=1 拿合并 mp4
 *  3) 未登录 DASH 最高 480P，而合并流能给 720P：两条都探取高的，单文件无需合并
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
        82 to "1080P+", 100 to "1080P4K", 112 to "1080P高码率", 116 to "1080P60", 120 to "4K",
        125 to "HDR", 126 to "杜比视界", 127 to "8K"
    )
    private val URL_RE = Regex("https?://[^\\s'\"<>，。；！？、）（]+", RegexOption.IGNORE_CASE)
    private val BV_RE = Regex("(BV[0-9A-Za-z]{10})")
    private val PAGE_RE = Regex("[?&]p=(\\d+)")
    private val AV_RE = Regex("(?:/video/|aid=|av)(\\d{5,20})", RegexOption.IGNORE_CASE)
    private val PURE_AV_RE = Regex("av?\\d{5,20}", RegexOption.IGNORE_CASE)

    data class Stream(
        val kind: String,          // video | audio | mp4
        val qn: Int,
        val width: Int = 0,
        val height: Int = 0,
        val codecs: String = "",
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
    )

    // ------------------------------------------------------------------ 输入解析
    fun parseInput(raw: String): Pair<String, Int> {
        var page = 1
        PAGE_RE.find(raw)?.let { page = it.groupValues[1].toIntOrNull() ?: 1 }
        BV_RE.find(raw)?.let { return it.groupValues[1] to page }
        AV_RE.find(raw)?.let { return "av" + it.groupValues[1] to page }
        val s = raw.trim()
        if (PURE_AV_RE.matches(s)) {
            return (if (s.lowercase().startsWith("av")) s else "av" + s.substring(2)) to page
        }
        return "" to page
    }

    fun resolve(raw: String): Pair<String, Int> {
        val (direct, page) = parseInput(raw)
        if (direct.isNotEmpty()) return direct to page
        var url = URL_RE.find(raw ?: "")?.value
        if (url == null && (raw.trim().startsWith("http") || raw.trim().startsWith("//"))) {
            url = raw.trim()
        }
        if (url.isNullOrEmpty()) throw ParseException("输入里没找到 BV/av 号或链接")
        if (url.startsWith("//")) url = "https:$url"
        val h = baseHeaders()
        val r1 = Http.request(url, headers = h, followRedirects = false)
        var loc = r1.headers.firstValue("Location") ?: r1.finalUrl
        if (loc.isNotEmpty() && loc != url) {
            val r2 = Http.request(loc, headers = h, followRedirects = false)
            val loc2 = r2.headers.firstValue("Location")
            if (!loc2.isNullOrEmpty() && loc2 != loc) loc = loc2
        }
        val (bv, p2) = parseInput(loc)
        if (bv.isEmpty()) throw ParseException("短链解析后没拿到 BV 号：${loc.take(120)}")
        return bv to (if (page > 1) page else p2)
    }

    // ------------------------------------------------------------------ 基础请求
    private fun baseHeaders(): Map<String, String> = mapOf(
        "User-Agent" to Ua.DESKTOP,
        "Referer" to REFERER,
        "Origin" to "https://www.bilibili.com",
        "Accept" to "*/*",
    )

    fun getJson(url: String, cookie: String = ""): JSONObject {
        val h = baseHeaders().toMutableMap()
        if (cookie.isNotEmpty()) h["Cookie"] = cookie
        val r = Http.request(url, headers = h)
        return try {
            JSONObject(r.text)
        } catch (e: Exception) {
            JSONObject().put("code", r.status).put("message", "non-json (${r.status})")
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
    fun fetchMeta(idq: String, cookie: String): Info {
        val q = if (idq.startsWith("BV")) "bvid=$idq" else "aid=" + idq.removePrefix("av")
        val j = getJson("https://api.bilibili.com/x/web-interface/view?$q", cookie)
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
        )
    }

    fun fetchPlayurl(
        bvid: String, cid: Long, wbi: Wbi, cookie: String, qn: Int = 127, fnval: Int = 4048,
    ): JSONObject {
        val params = linkedMapOf<String, Any>(
            "bvid" to bvid, "cid" to cid, "qn" to qn, "fnval" to fnval, "fnver" to 0,
            "fourk" to 1, "platform" to "web", "high_quality" to 1, "voice_balance" to 1,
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
            val base = o.str("baseUrl").ifEmpty { o.str("base_url") }
            if (base.isNotEmpty()) urls.add(base)
            val backups = o.optJSONArray("backupUrl") ?: o.optJSONArray("backup_url")
            if (backups != null) {
                for (j in 0 until backups.length()) {
                    val u = backups.optString(j)
                    if (u.isNotEmpty()) urls.add(u)
                }
            }
            return urls
        }
        dash?.optJSONArray("video")?.let { arr ->
            for (i in 0 until arr.length()) {
                val v = arr.optJSONObject(i) ?: continue
                out.add(
                    Stream(
                        kind = "video", qn = v.optInt("id"), width = v.optInt("width"),
                        height = v.optInt("height"), codecs = v.str("codecs"),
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
                        urls = urls, size = d.optLong("size"), codecs = "mp4",
                    )
                )
            }
        }
        return out
    }

    private fun pickBest(streams: List<Stream>, kind: String): Stream? =
        streams.filter { it.kind == kind }
            .maxWithOrNull(compareBy<Stream> { it.qn }.thenBy { it.bandwidth }.thenBy { it.size })

    // ------------------------------------------------------------------ 入口
    fun parse(raw: String, sessdata: String = "", log: (String) -> Unit = {}): Post {
        val (idq, startPage) = resolve(raw)
        var cookie = if (sessdata.isNotBlank()) {
            val s = sessdata.trim()
            if (s.contains("=")) s else "SESSDATA=$s"
        } else ""
        if (!cookie.contains("buvid3=")) {
            val b = bootstrapCookie()
            cookie = if (cookie.isEmpty()) b else "$cookie; $b"
        }
        log("正在读取视频信息…")
        val b = fetchMeta(idq, cookie)
        val parts = b.parts.ifEmpty { listOf(Part(b.cid, 1, b.title)) }
        val part = parts[(startPage - 1).coerceIn(0, parts.size - 1)]
        val cid = if (part.cid != 0L) part.cid else b.cid
        val wbi = Wbi(cookie)
        log("正在获取播放地址（WBI 签名）…")
        var data = fetchPlayurl(b.bvid, cid, wbi, cookie, qn = 127, fnval = 4048)
        if (data.length() == 0) data = fetchPlayurl(b.bvid, cid, wbi, cookie, qn = 16, fnval = 1)
        val streams = parseStreams(data)
        val bestV = pickBest(streams, "video")
        var bestM4 = pickBest(streams, "mp4")
        // 合并流（fnval=1）单独再探一次：未登录 DASH 只给 480P，而合并 mp4 能给 720P
        val alt = fetchPlayurl(b.bvid, cid, wbi, cookie, qn = 127, fnval = 1)
        val altM4 = pickBest(parseStreams(alt), "mp4")
        if (altM4 != null && altM4.urls.isNotEmpty() && (bestV == null || altM4.qn > bestV.qn)) {
            bestM4 = altM4
        }
        val m4 = bestM4
        val medias = mutableListOf<MediaItem>()
        if (m4 != null && m4.urls.isNotEmpty() && (bestV == null || m4.qn >= bestV.qn)) {
            val qName = QN_NAME[m4.qn] ?: "${m4.qn}P"
            medias.add(
                MediaItem(
                    kind = MediaKind.VIDEO, index = 1, url = m4.urls[0],
                    variants = m4.urls, label = "$qName mp4", sizeBytes = m4.size,
                )
            )
        } else if (bestV != null && bestV.urls.isNotEmpty()) {
            // 只有 DASH 分离流时也给出视频直链（提示用户无音轨）
            medias.add(
                MediaItem(
                    kind = MediaKind.VIDEO, index = 1, url = bestV.urls[0],
                    variants = bestV.urls, label = "${bestV.label} 仅视频轨", sizeBytes = bestV.size,
                )
            )
        } else {
            throw ParseException("没有拿到可用的播放地址（可能需要登录 Cookie 或该视频受限）")
        }
        if (b.pic.isNotEmpty()) {
            val pic = b.pic.replace("http://", "https://")
            medias.add(MediaItem(kind = MediaKind.COVER, index = 1, url = pic, variants = listOf(pic)))
        }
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
            title = b.title,
            author = b.up,
            createTime = b.pubdate,
            stats = b.stats.mapValues { it.value.toString() },
            medias = medias,
            source = "wbi",
            extra = extra,
        )
    }
}