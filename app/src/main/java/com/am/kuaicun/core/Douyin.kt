package com.am.kuaicun.core

import org.json.JSONArray
import org.json.JSONObject
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 抖音图文 / 视频 / 动图（实况照片）无水印解析（移植自 douyin_dl.py）
 *
 * 链路：
 *  1) 短链 302 -> aweme_id
 *  2) HTTP 直连：iesdouyin 分享页 SSR(window._ROUTER_DATA) -> iteminfo / slidesinfo 兜底
 *  3) 浏览器渲染兜底（App 内 WebView 取 DOM，解析 React Flight 状态）
 *
 * 动图：图文贴每张图对象里带 `"video":{...}` 子对象（实况小视频，2~4 秒），
 * 只存在于浏览器渲染状态里，SSR 只有静图；解析到图文贴后需再用浏览器补全一次。
 */
object Douyin {
    private val URL_RE = Regex("https?://[^\\s'\"<>，。；！？、）（]+", RegexOption.IGNORE_CASE)
    private val ID_RE = Regex("\\b(7\\d{18}|\\d{19})\\b")
    private val ROUTER_RE = Regex(
        "window\\._ROUTER_DATA\\s*=\\s*(\\{.*?\\})\\s*</script>", RegexOption.DOT_MATCHES_ALL
    )
    private val ID_PATH_RE = Regex("/(?:share/)?(?:video|slides|note|pic|ugc|aweme)/(?:modal/)?(\\d{15,20})")
    private val ID_QUERY_RE = Regex("[?&](?:modal_id|aweme_id|item_id|vid|group_id)=(\\d{15,20})")

    data class Target(val awemeId: String, val cookies: Map<String, String>, val realUrl: String)

    fun extractUrl(raw: String): String? = URL_RE.find(raw ?: "")?.value

    fun extractId(text: String): String? {
        ID_PATH_RE.find(text ?: "")?.let { return it.groupValues[1] }
        ID_QUERY_RE.find(text ?: "")?.let { return it.groupValues[1] }
        return ID_RE.find(text ?: "")?.groupValues?.get(1)
    }

    fun shareUrls(awemeId: String): List<String> = listOf(
        "https://www.iesdouyin.com/share/slides/$awemeId/?from_ssr=1&aid=1128",
        "https://www.iesdouyin.com/share/video/$awemeId/?from_ssr=1&aid=1128",
        "https://www.douyin.com/note/$awemeId",
        "https://www.douyin.com/video/$awemeId",
    )

    fun resolveShort(url: String): Triple<String, String, Map<String, String>> {
        val r = Http.request(url, headers = mapOf("User-Agent" to Ua.MOBILE), followRedirects = false)
        val loc = r.headers.firstValue("Location") ?: ""
        val real = if (r.status in 300..399 && loc.isNotEmpty()) {
            try {
                URL(URL(url), loc).toString()
            } catch (e: Exception) {
                loc
            }
        } else {
            r.finalUrl.ifEmpty { url }
        }
        val cookies = cookieMap(r.headers)
        val id = extractId(real) ?: extractId(url) ?: ""
        return Triple(real, id, cookies)
    }

    fun resolveTarget(raw: String): Target {
        val url = extractUrl(raw) ?: ""
        var cookies: Map<String, String> = emptyMap()
        var real = url
        var aid: String?
        if (url.isNotEmpty() && Regex("v\\.douyin\\.com|iesdouyin\\.com|douyin\\.com", RegexOption.IGNORE_CASE)
                .containsMatchIn(url)
        ) {
            if (url.contains("v.douyin.com")) {
                val (r, id, c) = resolveShort(url)
                real = r
                aid = id
                cookies = c
            } else {
                aid = extractId(url)
            }
        } else {
            aid = extractId(raw)
        }
        if (aid.isNullOrEmpty()) throw ParseException("没能从输入里解析出抖音 aweme_id")
        return Target(aid, cookies, real)
    }

    // ------------------------------------------------------------------ 入口
    fun parse(raw: String, render: ((String) -> String?)? = null, log: (String) -> Unit = {}): Post {
        val target = resolveTarget(raw)
        log("aweme_id = ${target.awemeId}")
        var post: Post? = null
        try {
            log("正在请求抖音分享页…")
            post = tryHttp(target.awemeId, target.cookies)
        } catch (e: Exception) {
            log("HTTP 链路异常：${e.message}")
        }
        if (post == null && render != null) {
            log("分享页被风控，改用应用内浏览器渲染（可能需要十几秒）…")
            post = parseViaBrowser(target.awemeId, render)
        }
        if (post == null) {
            throw ParseException("解析失败：抖音分享页返回空内容，可稍后重试或换一条链接")
        }
        return post.copy(id = target.awemeId)
    }

    // ------------------------------------------------------------------ HTTP
    fun tryHttp(awemeId: String, cookies: Map<String, String>): Post? {
        val cookie = cookies.entries.joinToString("; ") { "${it.key}=${it.value}" }
        for (url in shareUrls(awemeId).take(2)) {
            val h = mutableMapOf(
                "User-Agent" to Ua.MOBILE,
                "Referer" to "https://www.douyin.com/",
            )
            if (cookie.isNotEmpty()) h["Cookie"] = cookie
            val r = Http.request(url, headers = h)
            if (r.status != 200) continue
            val rd = parseRouterData(r.text) ?: continue
            val p = postFromRouter(awemeId, rd) ?: continue
            if (p.medias.isNotEmpty() || p.title.isNotEmpty()) return p.copy(source = "http-ssr")
        }
        // 旧接口兜底
        for ((path, params) in listOf(
            "/web/api/v2/aweme/iteminfo/" to listOf("item_ids" to awemeId, "aid" to "1128"),
            "/web/api/v2/aweme/slidesinfo/" to listOf(
                "aweme_ids" to awemeId, "aid" to "1128", "aweme_type" to "68",
                "request_source" to "200"
            ),
        )) {
            val qs = params.joinToString("&") { "${Http.enc(it.first)}=${Http.enc(it.second)}" }
            val h = mutableMapOf("User-Agent" to Ua.MOBILE, "Referer" to "https://www.iesdouyin.com/")
            if (cookie.isNotEmpty()) h["Cookie"] = cookie
            val r = Http.request("https://www.iesdouyin.com$path?$qs", headers = h)
            if (r.status != 200) continue
            val data = try {
                JSONObject(r.text)
            } catch (e: Exception) {
                continue
            }
            val details = data.optJSONArray("item_list") ?: data.optJSONArray("aweme_details") ?: continue
            if (details.length() == 0) continue
            val aw = details.optJSONObject(0) ?: continue
            val p = postFromAweme(awemeId, aw)
            if (p.medias.isNotEmpty() || p.title.isNotEmpty()) return p.copy(source = "http-api")
        }
        return null
    }

    fun parseRouterData(page: String): JSONObject? {
        val m = ROUTER_RE.find(page) ?: return null
        return try {
            JSONObject(m.groupValues[1])
        } catch (e: Exception) {
            null
        }
    }

    fun postFromRouter(awemeId: String, rd: JSONObject): Post? {
        val loader = rd.optJSONObject("loaderData") ?: return null
        for (key in loader.keys()) {
            val page = loader.optJSONObject(key) ?: continue
            var aw: JSONObject? = page.optJSONObject("aweme_detail")
            if (aw == null) {
                val vir = page.optJSONObject("videoInfoRes")
                if (vir != null) aw = vir.optJSONArray("item_list")?.optJSONObject(0)
            }
            if (aw != null && aw.str("aweme_id").isNotEmpty()) return postFromAweme(awemeId, aw)
            for (k in listOf("slides", "itemList", "list")) {
                val arr = page.optJSONArray(k)
                if (arr != null && arr.length() > 0) {
                    val first = arr.optJSONObject(0) ?: continue
                    return postFromAweme(awemeId, first)
                }
            }
        }
        return null
    }

    // ------------------------------------------------------------------ aweme 对象
    private fun cleanUrl(u: String): String =
        unescapeHtml(u.replace("\\u0026", "&").replace("\\/", "/").trim())
            .replace(Regex("[\\\\]+$"), "")

    private fun urlsOf(obj: Any?, out: MutableList<String> = mutableListOf()): List<String> {
        when (obj) {
            is JSONObject -> {
                for (k in listOf("url_list", "urlList", "uris", "playApi", "play_addr")) {
                    when (val v = obj.opt(k)) {
                        is JSONArray -> for (i in 0 until v.length()) {
                            when (val e = v.opt(i)) {
                                is String -> if (e.startsWith("http") || e.startsWith("//")) out.add(cleanUrl(e))
                                is JSONObject -> urlsOf(e, out)
                            }
                        }
                        is String -> if (v.startsWith("http")) out.add(cleanUrl(v))
                    }
                }
                for (k in obj.keys()) {
                    val v = obj.opt(k)
                    if (v is JSONObject || v is JSONArray) urlsOf(v, out)
                }
            }
            is JSONArray -> for (i in 0 until obj.length()) {
                val v = obj.opt(i)
                if (v is JSONObject || v is JSONArray) urlsOf(v, out)
            }
        }
        return out
    }

    private fun intOf(v: Any?): Int = when (v) {
        is Number -> v.toInt()
        is String -> v.toIntOrNull() ?: 0
        else -> 0
    }

    private fun longOf(v: Any?): Long = when (v) {
        is Number -> v.toLong()
        is String -> v.toLongOrNull() ?: 0
        else -> 0
    }

    private fun firstPositive(obj: JSONObject, vararg keys: String): Long {
        for (k in keys) {
            val n = longOf(obj.opt(k))
            if (n > 0) return n
        }
        return 0
    }

    /** BGM/原声伪装成 video 的地址：mp3、ies-music、douyinstatic、ve-2774 素材库 */
    private fun isMusicUrl(u: String): Boolean =
        u.contains(".mp3") || u.contains("ies-music") || u.contains("douyinstatic.com") || u.contains("ve-2774")

    /**
     * 从 video 对象里按优先级取播放地址（兼容 snake_case 与 camelCase），playwm 自动换 play。
     * 顺序：playApi/play_api（无水印原片流）→ play_addr/playAddr 直链 → 兜底扫描。
     */
    private fun bestVideoUrls(video: JSONObject?): List<String> {
        if (video == null) return emptyList()
        if (isMusicUrl(video.str("uri"))) return emptyList() // BGM 伪装的 video，不是视频
        val out = mutableListOf<String>()
        // 1) playApi / play_api
        for (key in listOf("play_api", "playApi")) {
            val u = video.opt(key)
            if (u is String && u.startsWith("http") && !isMusicUrl(u)) {
                val c = cleanUrl(u)
                if (c !in out) out.add(c)
            }
        }
        // 2) play_addr / playAddr 等各档地址
        for (key in listOf(
            "play_addr", "play_addr_h264", "play_addr_265", "download_addr",
            "playAddr", "playAddrH265", "downloadAddr",
        )) {
            val urls = mutableListOf<String>()
            when (val blk = video.opt(key)) {
                is JSONObject -> {
                    val src = blk.str("src")
                    if (src.isNotEmpty()) urls.add(0, src)
                    val arr = blk.optJSONArray("url_list") ?: blk.optJSONArray("urlList")
                    if (arr != null) for (i in 0 until arr.length()) arr.optString(i).let { if (it.isNotEmpty()) urls.add(it) }
                }
                is JSONArray -> for (i in 0 until blk.length()) {
                    when (val it = blk.opt(i)) {
                        is String -> urls.add(it)
                        is JSONObject -> for (kk in listOf("src", "url", "url_list", "urlList")) {
                            when (val vv = it.opt(kk)) {
                                is JSONArray -> for (j in 0 until vv.length()) urls.add(vv.optString(j))
                                is String -> urls.add(vv)
                            }
                        }
                    }
                }
            }
            for (raw in urls) {
                if (!raw.startsWith("http") && !raw.startsWith("//")) continue
                var u = cleanUrl(if (raw.startsWith("//")) "https:$raw" else raw)
                if (isMusicUrl(u)) continue
                u = u.replace("playwm", "play")
                if (u !in out) out.add(u)
            }
        }
        if (out.isEmpty()) {
            for (u0 in urlsOf(video)) {
                if (isMusicUrl(u0)) continue
                if (u0.contains("douyinvod") || u0.contains("/aweme/v1/play") ||
                    u0.contains("playwm") || u0.contains("/video/tos")
                ) {
                    val u = u0.replace("playwm", "play")
                    if (u !in out) out.add(u)
                }
            }
        }
        return out
    }

    private fun bestMusicUrl(music: JSONObject?): String {
        if (music == null) return ""
        for (key in listOf("play_url", "playUrl")) {
            when (val blk = music.opt(key)) {
                is String -> if (blk.startsWith("http")) return cleanUrl(blk)
                is JSONObject -> for (u in urlsOf(blk)) if (u.startsWith("http")) return u
            }
        }
        for (u in urlsOf(music)) if (u.contains("music") || u.endsWith(".mp3")) return u
        return ""
    }

    /** 把 images[i].video 子对象转成动图（live）媒体 */
    private fun liveFromObject(index: Int, obj: JSONObject): MediaItem? {
        val urls = bestVideoUrls(obj)
        if (urls.isEmpty()) return null
        return MediaItem(
            kind = MediaKind.LIVE,
            index = index,
            url = urls[0],
            variants = urls,
            durationMs = intOf(obj.opt("duration")),
            width = intOf(obj.opt("width")),
            height = intOf(obj.opt("height")),
            sizeBytes = firstPositive(obj, "dataSize", "data_size", "size"),
        )
    }

    fun postFromAweme(awemeId: String, aw: JSONObject): Post {
        val desc = aw.str("desc").trim()
        val auth = aw.optJSONObject("author")
        val author = auth?.str("nickname")?.ifEmpty { null } ?: auth?.str("unique_id") ?: ""
        val secUid = auth?.str("sec_uid") ?: ""
        var createTime = ""
        val ct = aw.optLong("create_time", 0)
        if (ct > 0) createTime = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.CHINA).format(Date(ct * 1000))
        val stats = linkedMapOf<String, String>()
        aw.optJSONObject("statistics")?.let { st ->
            for (k in listOf("digg_count", "comment_count", "share_count", "collect_count", "play_count")) {
                if (st.has(k) && st.str(k).isNotEmpty()) stats[k] = st.str(k)
            }
        }
        val medias = mutableListOf<MediaItem>()
        val imgs = aw.optJSONArray("images")
        val type: String
        if (imgs != null && imgs.length() > 0) {
            type = "images"
            for (i in 0 until imgs.length()) {
                val im = imgs.optJSONObject(i) ?: continue
                val urls = urlsOf(im).map { if (it.startsWith("//")) "https:$it" else it }
                val good = urls.filter { u ->
                    !u.contains("water") && u.startsWith("http") && (
                        u.contains("douyinpic") || u.contains("byteimg") ||
                            listOf(".jpeg", ".jpg", ".webp", ".png", ".heic").any {
                                u.substringBefore('?').lowercase().endsWith(it)
                            }
                        )
                }
                if (good.isNotEmpty()) medias.add(MediaItem(MediaKind.IMAGE, i + 1, good[0], good))
                // 动图 / 实况照片：每张图对象里带一个 video 子对象
                val lvObj = im.optJSONObject("video")
                if (lvObj != null && lvObj.length() > 0) {
                    liveFromObject(i + 1, lvObj)?.let { medias.add(it) }
                }
            }
            // 图文里附带的切片视频（视频+图文混合贴）；纯 BGM 伪 video 会被 bestVideoUrls 过滤掉
            val cu = bestVideoUrls(aw.optJSONObject("video"))
            if (cu.isNotEmpty()) medias.add(MediaItem(MediaKind.VIDEO, 1, cu[0], cu, label = "切片视频"))
        } else {
            type = "video"
            val vid = aw.optJSONObject("video")
            val vs = bestVideoUrls(vid)
            if (vs.isNotEmpty()) medias.add(MediaItem(MediaKind.VIDEO, 1, vs[0], vs, label = "无水印视频"))
            val cov = urlsOf(vid?.optJSONObject("cover") ?: vid?.optJSONObject("origin_cover"))
            if (cov.isNotEmpty()) medias.add(MediaItem(MediaKind.COVER, 1, cov[0], cov))
        }
        var mu = bestMusicUrl(aw.optJSONObject("music"))
        if (mu.isEmpty()) {
            val uri = aw.optJSONObject("video")?.optJSONObject("play_addr")?.str("uri") ?: ""
            if (uri.endsWith(".mp3") || uri.contains("ies-music")) mu = uri
        }
        if (mu.isNotEmpty()) medias.add(MediaItem(MediaKind.MUSIC, 1, mu, listOf(mu)))
        return Post(
            platform = Platform.DOUYIN,
            id = aw.str("aweme_id").ifEmpty { awemeId },
            type = type,
            title = desc,
            author = author,
            createTime = createTime,
            stats = stats,
            medias = medias,
            source = "http-ssr",
            extra = mapOf("secUid" to secUid),
        )
    }

    // ------------------------------------------------------------------ 浏览器渲染兜底
    private fun unescapeState(doc: String): String =
        doc.replace("\\\"", "\"").replace("\\u0026", "&").replace("\\/", "/")

    private fun scanBalanced(text: String, start: Int, open: Char, close: Char): Int {
        var depth = 0
        var inStr = false
        var esc = false
        for (i in start until text.length) {
            val ch = text[i]
            if (inStr) {
                if (esc) esc = false
                else if (ch == '\\') esc = true
                else if (ch == '"') inStr = false
                continue
            }
            if (ch == '"') inStr = true
            else if (ch == open) depth++
            else if (ch == close) {
                depth--
                if (depth == 0) return i
            }
        }
        return -1
    }

    private data class DomImage(val urls: List<String>, val liveBlob: String)

    /** 返回每张图的无水印 url 组 + 该图的动图/实况 video 子对象原文（按图顺序，按首 url 去重） */
    private fun pickImages(doc: String, w: Pair<Int, Int>): List<DomImage> {
        val (lo, hi) = w
        val groups = mutableListOf<DomImage>()
        var pos = lo.coerceAtLeast(0)
        val limit = hi.coerceAtMost(doc.length)
        while (true) {
            val i = doc.indexOf("\"images\":[", pos)
            if (i < 0 || i >= limit) break
            val arrStart = i + "\"images\":".length
            val end = scanBalanced(doc, arrStart, '[', ']')
            if (end < 0) break
            val arr = doc.substring(i, end + 1)
            var ipos = 0
            while (true) {
                val j = arr.indexOf("{\"", ipos)
                if (j < 0) break
                val je = scanBalanced(arr, j, '{', '}')
                if (je < 0) break
                val obj = arr.substring(j, je + 1)
                val clean = obj.replace("\\\"", "\"")
                var urls = mutableListOf<String>()
                for (key in listOf("\"urlList\":[", "\"url_list\":[")) {
                    val m = clean.indexOf(key)
                    if (m >= 0) {
                        val e = scanBalanced(clean, m + key.length - 1, '[', ']')
                        if (e > 0) {
                            urls = Regex("\"([^\"]+)\"").findAll(clean.substring(m + key.length, e + 1))
                                .map { cleanUrl(it.groupValues[1]) }.toMutableList()
                        }
                    }
                    if (urls.isNotEmpty()) break
                }
                val good = urls.filter { it.startsWith("http") && !it.contains("water") }
                // 该图是否带动图视频对象
                var vblob = ""
                val vi = clean.indexOf("\"video\":{")
                if (vi >= 0) {
                    val vStart = vi + "\"video\":".length
                    val ve = scanBalanced(clean, vStart, '{', '}')
                    if (ve > vStart) vblob = clean.substring(vStart, ve + 1)
                }
                groups.add(DomImage(good.ifEmpty { urls.filter { it.startsWith("http") } }, vblob))
                ipos = je + 1
            }
            pos = end + 1
        }
        val seen = mutableSetOf<String>()
        val uniq = mutableListOf<DomImage>()
        for (g in groups) {
            val k = g.urls.firstOrNull() ?: ""
            if (k.isNotEmpty() && seen.add(k)) uniq.add(g)
        }
        return uniq
    }

    private fun pickVideos(doc: String, w: Pair<Int, Int>): List<String> {
        val (lo, hi0) = w
        val hi = hi0.coerceAtMost(doc.length)
        val vids = mutableListOf<String>()
        if (lo < hi) {
            Regex("\"playApi\":\"([^\"]+)\"").findAll(doc.substring(lo, hi)).forEach { m ->
                val u = cleanUrl(m.groupValues[1])
                if (u.startsWith("http")) vids.add(u)
            }
        }
        for (key in listOf("\"play_addr\":", "\"playAddr\":", "\"playAddrH265\":", "\"bitRateList\":")) {
            var pos = lo
            while (true) {
                val i = doc.indexOf(key, pos)
                if (i < 0 || i >= hi) break
                val nextIdx = i + key.length
                if (nextIdx >= doc.length) break
                val openCh = doc[nextIdx]
                if (openCh != '{' && openCh != '[') {
                    pos = nextIdx
                    continue
                }
                val closeCh = if (openCh == '{') '}' else ']'
                val end = scanBalanced(doc, nextIdx, openCh, closeCh)
                if (end < 0) {
                    pos = nextIdx
                    continue
                }
                val blob = doc.substring(i, end + 1)
                if (blob.contains("ies-music") || blob.take(40).contains("music")) {
                    pos = end + 1
                    continue
                }
                Regex("\"(?:url_list|urlList|src|play_url|uri)\":\"([^\"]+)\"").findAll(blob).forEach { m ->
                    var u = cleanUrl(m.groupValues[1])
                    if (u.startsWith("//")) u = "https:$u"
                    if (u.startsWith("http") && !u.contains("music")) {
                        if (u.contains("playwm")) u = u.replace("playwm", "play")
                        vids.add(u)
                    }
                }
                pos = end + 1
            }
        }
        val seen = mutableSetOf<String>()
        val uniq = mutableListOf<String>()
        val strip = Regex("[?&](x-expires|x-signature|signature|us|dy_q|l|rc)=[^&]*")
        for (v in vids) {
            val k = strip.replace(v, "")
            if (seen.add(k)) uniq.add(v)
        }
        return uniq
    }

    private fun pickStr(doc: String, key: String, w: Pair<Int, Int>): String {
        val pat = Regex("\"" + Regex.escape(key) + "\":\"((?:[^\"\\\\]|\\\\.)*)\"")
        val lo = w.first.coerceIn(0, doc.length)
        val hi = w.second.coerceIn(lo, doc.length)
        for (m in pat.findAll(doc.substring(lo, hi))) {
            var s = m.groupValues[1]
            if (s.isEmpty() || s == "\$undefined") continue
            s = s.replace("\\n", " ").replace("\\\"", "\"").replace("\\u0026", "&").replace("\\/", "/")
            s = unescapeHtml(s).trim()
            if (s.isNotEmpty()) return s
        }
        return ""
    }

    private fun awemeWindow(doc: String, awemeId: String): Pair<Int, Int> {
        val anchors = mutableListOf<Int>()
        for (pat in listOf("\"awemeId\":\"$awemeId\"", "\"aweme_id\":\"$awemeId\"", "\"groupId\":\"$awemeId\"")) {
            var i = doc.indexOf(pat)
            while (i >= 0) {
                anchors.add(i)
                i = doc.indexOf(pat, i + 1)
            }
        }
        if (anchors.isEmpty()) {
            for (pat in listOf("\"id\":\"$awemeId\"", "/video/$awemeId", "/note/$awemeId")) {
                val i = doc.indexOf(pat)
                if (i >= 0) anchors.add(i)
            }
        }
        if (anchors.isNotEmpty()) {
            val lo = (anchors.min() - 2000).coerceAtLeast(0)
            return lo to (lo + 400_000).coerceAtMost(doc.length)
        }
        return 0 to doc.length
    }

    fun parseViaBrowser(awemeId: String, render: (String) -> String?): Post? {
        for (url in shareUrls(awemeId).drop(2)) {
            val dom = try {
                render(url)
            } catch (e: Exception) {
                null
            } ?: continue
            val p = parseFromDom(awemeId, dom)
            if (p != null && p.medias.isNotEmpty()) return p
        }
        return null
    }

    /** 补全所需素材是否未齐：抖音图文贴的动图只存在于浏览器渲染状态里，SSR 里没有 */
    fun lacksMedia(post: Post): Boolean {
        if (post.platform != Platform.DOUYIN) return false
        val kinds = post.medias.map { it.kind }.toSet()
        return MediaKind.VIDEO !in kinds ||
            (post.type == "images" && MediaKind.LIVE !in kinds) ||
            MediaKind.MUSIC !in kinds
    }

    /**
     * 对应脚本的 --deep / auto 图文自动补全：
     *  - 动图（images[].video 实况小视频）只在浏览器渲染状态里，缺 LIVE 时全部补上
     *  - 切片视频 / 原声 / 封面 缺哪种补哪种
     */
    fun deepFill(post: Post, render: (String) -> String?): Post? {
        val bp = parseViaBrowser(post.id, render) ?: return null
        val have = post.medias.map { it.kind }.toSet()
        val add = mutableListOf<MediaItem>()
        if (MediaKind.LIVE !in have) {
            add.addAll(bp.medias.filter { it.kind == MediaKind.LIVE })
        }
        for (kind in listOf(MediaKind.VIDEO, MediaKind.MUSIC, MediaKind.COVER)) {
            if (kind in have) continue
            val take = if (kind == MediaKind.VIDEO) 1 else 2
            add.addAll(bp.medias.filter { it.kind == kind }.take(take))
        }
        if (add.isEmpty()) return null
        return post.copy(
            title = post.title.ifEmpty { bp.title },
            author = post.author.ifEmpty { bp.author },
            createTime = post.createTime.ifEmpty { bp.createTime },
            medias = post.medias + add,
        )
    }

    private fun vidOf(url: String): String {
        val q = url.substringAfter('?', "").substringBefore('#')
        for (kv in q.split('&')) {
            val k = kv.substringBefore('=')
            if (k == "video_id" || k == "file_id") return kv.substringAfter('=', "")
        }
        return ""
    }

    /** 把 images[i].video 子对象原文转成 live 媒体（对应脚本 _live_from_blob） */
    private fun liveFromBlob(index: Int, blob: String): MediaItem? {
        var obj: JSONObject? = try {
            JSONObject(blob)
        } catch (e: Exception) {
            null
        }
        if (obj == null) {
            val m = Regex("\"playApi\":\"([^\"]+)\"").find(blob) ?: return null
            obj = JSONObject().apply {
                put("playApi", cleanUrl(m.groupValues[1]))
                put("duration", Regex("\"duration\":(\\d+)").find(blob)?.groupValues?.get(1)?.toIntOrNull() ?: 0)
                put("width", Regex("\"width\":(\\d+)").find(blob)?.groupValues?.get(1)?.toIntOrNull() ?: 0)
                put("height", Regex("\"height\":(\\d+)").find(blob)?.groupValues?.get(1)?.toIntOrNull() ?: 0)
                put("dataSize", Regex("\"dataSize\":(\\d+)").find(blob)?.groupValues?.get(1)?.toLongOrNull() ?: 0L)
            }
        }
        return liveFromObject(index, obj)
    }

    fun parseFromDom(awemeId: String, dom: String): Post? {
        val doc = unescapeState(dom)
        if (!doc.contains("\"images\":") && !doc.contains("\"playApi\":") && !doc.contains("douyinvod")) {
            return null
        }
        val w = awemeWindow(doc, awemeId)
        val seg = doc.substring(w.first, w.second.coerceAtMost(doc.length))
        val desc = pickStr(doc, "desc", w)
        val author = pickStr(doc, "nickname", w)
        val secUid = pickStr(doc, "sec_uid", w).ifEmpty { pickStr(doc, "secUid", w) }
        var createTime = ""
        Regex("\"createTime\":(\\d{10})").find(seg)?.let {
            createTime = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.CHINA)
                .format(Date(it.groupValues[1].toLong() * 1000))
        }
        val stats = linkedMapOf<String, String>()
        for ((key, lbl) in listOf(
            "diggCount" to "digg_count", "commentCount" to "comment_count",
            "shareCount" to "share_count", "collectCount" to "collect_count", "duration" to "duration_ms",
        )) {
            Regex("\"$key\":(\\d+)").find(seg)?.let { stats[lbl] = it.groupValues[1] }
        }
        val medias = mutableListOf<MediaItem>()
        var type = "video"
        val imgGroups = pickImages(doc, w)
        val vids = pickVideos(doc, w)
        if (imgGroups.isNotEmpty()) {
            type = "images"
            val liveVals = mutableSetOf<String>()
            val liveIds = mutableSetOf<String>()
            imgGroups.forEachIndexed { i, g ->
                if (g.urls.isNotEmpty()) medias.add(MediaItem(MediaKind.IMAGE, i + 1, g.urls[0], g.urls))
                if (g.liveBlob.isNotEmpty()) {
                    val lm = liveFromBlob(i + 1, g.liveBlob)
                    if (lm != null) {
                        medias.add(lm)
                        liveVals.addAll(lm.variants)
                        liveVals.add(lm.url)
                        for (u in listOf(lm.url) + lm.variants) {
                            val vid = vidOf(u)
                            if (vid.isNotEmpty()) liveIds.add(vid)
                        }
                    }
                }
            }
            // 切片视频：排除已经当动图收下的那几条
            for (gv in vids) {
                if (gv in liveVals) continue
                val vid = vidOf(gv)
                if (vid.isNotEmpty() && vid in liveIds) continue
                if (gv.contains("/aweme/v1/play") || gv.contains("douyinvod") || gv.contains(".mp4")) {
                    medias.add(MediaItem(MediaKind.VIDEO, 1, gv, listOf(gv), label = "切片视频"))
                    break
                }
            }
        } else {
            for (v in vids) {
                medias.add(MediaItem(MediaKind.VIDEO, 1, v, listOf(v), label = "无水印视频"))
                break
            }
        }
        if (medias.isEmpty()) {
            val broad = 0 to doc.length
            for (v in pickVideos(doc, broad)) {
                medias.add(MediaItem(MediaKind.VIDEO, 1, v, listOf(v)))
                break
            }
            for (g in pickImages(doc, broad)) {
                if (g.urls.isNotEmpty()) {
                    type = "images"
                    val idx = medias.count { it.kind == MediaKind.IMAGE } + 1
                    medias.add(MediaItem(MediaKind.IMAGE, idx, g.urls[0], g.urls))
                    if (g.liveBlob.isNotEmpty()) liveFromBlob(idx, g.liveBlob)?.let { medias.add(it) }
                }
            }
        }
        Regex("\"cover\":\"((?:[^\"\\\\]|\\\\.)+)\"").find(seg)?.let { m ->
            var cu = cleanUrl(m.groupValues[1])
            if (cu.startsWith("//")) cu = "https:$cu"
            if (cu.startsWith("http") && !cu.contains("favicon") && !cu.contains("logo")) {
                if (medias.none { it.kind == MediaKind.COVER }) {
                    medias.add(MediaItem(MediaKind.COVER, 1, cu, listOf(cu)))
                }
            }
        }
        var mu = Regex("\"playUrl\":\"((?:[^\"\\\\]|\\\\.)+)\"").find(seg)?.groupValues?.get(1)
            ?.let { cleanUrl(it) } ?: ""
        if (mu.isEmpty()) {
            mu = Regex("\"playUrl\":\\{\"urlList\":\\[\"([^\"]+)\"").find(seg)?.groupValues?.get(1)
                ?.let { cleanUrl(it) } ?: ""
        }
        if (mu.startsWith("//")) mu = "https:$mu"
        if (mu.startsWith("http")) medias.add(MediaItem(MediaKind.MUSIC, 1, mu, listOf(mu)))
        if (medias.isEmpty()) return null
        return Post(
            platform = Platform.DOUYIN,
            id = awemeId,
            type = type,
            title = desc,
            author = author,
            createTime = createTime,
            stats = stats,
            medias = medias,
            source = "browser",
            extra = mapOf("secUid" to secUid),
        )
    }
}