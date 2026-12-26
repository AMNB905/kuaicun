package com.am.kuaicun

import com.am.kuaicun.core.Bili
import com.am.kuaicun.core.Douyin
import com.am.kuaicun.core.Kuaicun
import com.am.kuaicun.core.MediaKind
import com.am.kuaicun.core.Platform
import com.am.kuaicun.core.Update
import com.am.kuaicun.core.saneName
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CoreTest {
    @Test
    fun detectPlatform() {
        assertEquals(Platform.DOUYIN, Kuaicun.detect("5.89 圣诞到了 https://v.douyin.com/wa2_n_sQ_Jk/ 复制此链接"))
        assertEquals(Platform.DOUYIN, Kuaicun.detect("7723091404445425043"))
        assertEquals(Platform.BILIBILI, Kuaicun.detect("【女皇捡到了一只。。。-哔哩哔哩】 https://b23.tv/yNuYi7s"))
        assertEquals(Platform.BILIBILI, Kuaicun.detect("BV1ziSWz6EbG"))
        assertEquals(Platform.BILIBILI, Kuaicun.detect("av117839692501439"))
        assertNull(Kuaicun.detect("https://example.com/hello"))
    }

    @Test
    fun biliInputParse() {
        // 短链只有走 resolve() 才会被展开，parseInput 只认 BV/av 本身
        assertEquals("" to 1, Bili.parseInput("【女皇捡到了一只。。。-哔哩哔哩】 https://b23.tv/yNuYi7s"))
        assertEquals("BV1ziSWz6EbG" to 3, Bili.parseInput("https://www.bilibili.com/video/BV1ziSWz6EbG?p=3"))
        assertEquals("av117839692501439" to 1, Bili.parseInput("https://www.bilibili.com/video/av117839692501439"))
        assertEquals("BV1ziSWz6EbG" to 1, Bili.parseInput("BV1ziSWz6EbG"))
    }

    @Test
    fun biliMixinKeyKnownVector() {
        val k = Bili.mixinKey("7cd084941338484aae1ad9425b84077c", "4932caff0ff746eab6f01bf08b70ac45")
        assertEquals("ea1db124af3c7062474693fa704f4ff8", k)
    }

    @Test
    fun douyinExtractId() {
        assertEquals("7723091404445425043", Douyin.extractId("7723091404445425043"))
        assertEquals("7723091404445425043", Douyin.extractId("https://www.douyin.com/note/7723091404445425043"))
        assertEquals("7723091404445425043", Douyin.extractId("https://www.iesdouyin.com/share/slides/7723091404445425043/?from_ssr=1"))
        assertEquals(
            "7723091404445425043",
            Douyin.extractId("https://www.douyin.com/video/7723091404445425043?modal_id=7723091404445425043")
        )
    }

    @Test
    fun nameSanitize() {
        assertEquals("圣诞到了，打算如何过呢？", saneName("圣诞到了，打算如何过呢？#Krea2 #二次元壁纸 #充能计划"))
        assertEquals("a_b", saneName("a/b"))
    }

    @Test
    fun parseBrowserDom() {
        val doc = "<script>self.__pace_f.push([1,\"{\\\"awemeId\\\":\\\"7723091404445425043\\\"," +
            "\\\"desc\\\":\\\"测试标题\\\",\\\"nickname\\\":\\\"作者A\\\"," +
            "\\\"images\\\":[{\\\"urlList\\\":[\\\"https://p3.douyinpic.com/a~tplv-dy-water-v2.jpeg\\\"," +
            "\\\"https://p3.douyinpic.com/a~tplv-dy-aweme-images:q75.jpeg?sig=1\\\"]}," +
            "{\\\"urlList\\\":[\\\"https://p6.douyinpic.com/b~tplv-dy-aweme-images:q75.jpeg?sig=2\\\"]}]," +
            "\\\"playApi\\\":\\\"https://www.douyin.com/aweme/v1/play/?video_id=abc\\\"}\"])</script>"
        val p = Douyin.parseFromDom("7723091404445425043", doc)
        assertNotNull(p)
        p!!
        assertEquals("测试标题", p.title)
        assertEquals("作者A", p.author)
        val images = p.medias.filter { it.kind == MediaKind.IMAGE }
        assertEquals(2, images.size)
        assertTrue(images.all { !it.url.contains("water") })
        assertTrue(p.medias.any { it.kind == MediaKind.VIDEO })
    }

    @Test
    fun parseBrowserDomLive() {
        // 动图贴：images[i] 内嵌 video 子对象，动图 playApi 的 video_id 不应再被当成切片视频
        val doc = "<script>self.__pace_f.push([1,\"{\\\"awemeId\\\":\\\"7723282174866372195\\\"," +
            "\\\"desc\\\":\\\"伊蕾娜动图分享\\\",\\\"nickname\\\":\\\"作者B\\\"," +
            "\\\"images\\\":[{" +
            "\\\"urlList\\\":[\\\"https://p3.douyinpic.com/a~tplv-dy-aweme-images:q75.jpeg?sig=1\\\"]," +
            "\\\"video\\\":{\\\"playApi\\\":\\\"https://www.douyin.com/aweme/v1/play/?file_id=aa11&video_id=live1&aid=6383\\\"," +
            "\\\"duration\\\":3019,\\\"width\\\":1280,\\\"height\\\":720,\\\"dataSize\\\":487435}" +
            "},{" +
            "\\\"urlList\\\":[\\\"https://p6.douyinpic.com/b~tplv-dy-aweme-images:q75.jpeg?sig=2\\\"]" +
            "}]," +
            "\\\"playApi\\\":\\\"https://www.douyin.com/aweme/v1/play/?file_id=aa11&video_id=live1&aid=6383\\\"}])</script>"
        val p = Douyin.parseFromDom("7723282174866372195", doc)
        assertNotNull(p)
        p!!
        assertEquals("images", p.type)
        val images = p.medias.filter { it.kind == MediaKind.IMAGE }
        assertEquals(2, images.size)
        val lives = p.medias.filter { it.kind == MediaKind.LIVE }
        assertEquals(1, lives.size)
        val live = lives[0]
        assertEquals(1, live.index)
        assertTrue(live.url.contains("video_id=live1"))
        assertEquals(3019, live.durationMs)
        assertEquals(1280, live.width)
        assertEquals(720, live.height)
        assertEquals(487435L, live.sizeBytes)
        assertTrue(p.medias.none { it.kind == MediaKind.VIDEO })
    }

    @Test
    fun postFromAwemeLiveAndBgmFilter() {
        val aw = JSONObject(
            """{"aweme_id":"7723282174866372195","desc":"d","author":{"nickname":"n"},
               "images":[{"url_list":["https://p3.douyinpic.com/a.jpeg"],
                 "video":{"playApi":"https://www.douyin.com/aweme/v1/play/?file_id=ff&video_id=vv",
                   "duration":2508,"width":720,"height":1280,"dataSize":268466}}],
               "video":{"play_addr":{"uri":"https://lf26-music-east.douyinstatic.com/obj/ies-music-hj/7642964729392302897.mp3"}}}"""
        )
        val p = Douyin.postFromAweme("7723282174866372195", aw)
        assertEquals("images", p.type)
        val live = p.medias.firstOrNull { it.kind == MediaKind.LIVE }
        assertNotNull(live)
        assertEquals(1, live!!.index)
        assertEquals(268466L, live.sizeBytes)
        assertEquals(2508, live.durationMs)
        assertEquals(720, live.width)
        assertEquals(1280, live.height)
        // BGM 伪 video 不能当成切片视频
        assertTrue(p.medias.none { it.kind == MediaKind.VIDEO })
    }

    @Test
    fun biliClassifyLinksAndAid() {
        assertEquals("BV17x411w7KC", Bili.aidToBvid(170001))
        val v = Bili.resolveTarget("https://m.bilibili.com/video/av170001?p=2")
        assertEquals(Bili.LinkKind.VIDEO, v.kind)
        assertEquals("av170001", v.id)
        assertEquals(2, v.page)
        val b = Bili.resolveTarget("哔哩哔哩 https://www.bilibili.com/bangumi/play/ep323085")
        assertEquals(Bili.LinkKind.BANGUMI, b.kind)
        assertEquals("ep323085", b.id)
        val ss = Bili.resolveTarget("https://www.bilibili.com/bangumi/play/ss33415")
        assertEquals("ss33415", ss.id)
        val c = Bili.resolveTarget("https://www.bilibili.com/cheese/play/ss12345")
        assertEquals(Bili.LinkKind.CHEESE, c.kind)
        assertEquals("ss12345", c.id)
        val a = Bili.resolveTarget("https://www.bilibili.com/audio/au12345")
        assertEquals(Bili.LinkKind.AUDIO, a.kind)
        assertEquals("au12345", a.id)
        assertEquals("SESSDATA=abc", Bili.normalizeCookie("abc"))
        assertEquals("SESSDATA=x; bili_jct=y", Bili.normalizeCookie("SESSDATA=x; bili_jct=y"))
        assertEquals("", Bili.normalizeCookie("  "))
    }

    @Test
    fun biliChooseMediasDashAndMp4() {
        val data = JSONObject(
            """{"quality":80,"dash":{
                "video":[
                  {"id":80,"codecid":7,"codecs":"avc1.640032","width":1920,"height":1080,"bandwidth":2000000,
                   "baseUrl":"https://cdn/v_avc.m4s","backupUrl":["https://cdn2/v_avc.m4s"],"size":1000},
                  {"id":80,"codecid":12,"codecs":"hev1.1.6.L150","width":1920,"height":1080,"bandwidth":1500000,
                   "base_url":"https://cdn/v_hevc.m4s","size":900},
                  {"id":64,"codecid":7,"codecs":"avc1.640028","width":1280,"height":720,"bandwidth":800000,
                   "baseUrl":"https://cdn/v_720.m4s","size":500}
                ],
                "audio":[
                  {"id":30280,"codecs":"mp4a.40.2","bandwidth":192000,"baseUrl":"https://cdn/a_192.m4s","size":200},
                  {"id":30216,"codecs":"mp4a.40.2","bandwidth":64000,"baseUrl":"https://cdn/a_64.m4s","size":80}
                ],
                "flac":{"audio":{"id":30251,"codecs":"flac","bandwidth":900000,"baseUrl":"https://cdn/a_hi.flac","size":900}}
            }}"""
        )
        val alt720 = JSONObject("""{"quality":64,"durl":[{"url":"https://cdn/v_720.mp4","size":500}]}""")
        val medias = Bili.chooseMedias(data, alt720)
        val video = medias.first { it.kind == MediaKind.VIDEO }
        assertEquals("https://cdn/v_avc.m4s", video.url)
        assertEquals("https://cdn2/v_avc.m4s", video.variants[1])
        assertEquals("https://cdn/a_192.m4s", video.audioUrl)
        assertEquals("https://cdn/a_192.m4s", video.audioVariants[0])
        assertEquals(1920, video.width)
        assertTrue(video.label.contains("1080P") && video.label.contains("AVC") && video.label.contains("合成"))
        val hi = medias.first { it.kind == MediaKind.MUSIC }
        assertEquals("https://cdn/a_hi.flac", hi.url)
        assertTrue(hi.label.contains("Hi-Res"))

        // 合并 mp4 同为 1080P 时优先单文件（无需合成）
        val alt1080 = JSONObject("""{"quality":80,"durl":[{"url":"https://cdn/v_1080.mp4","size":1200}]}""")
        val m2 = Bili.chooseMedias(data, alt1080)
        val v2 = m2.first { it.kind == MediaKind.VIDEO }
        assertEquals("https://cdn/v_1080.mp4", v2.url)
        assertTrue(v2.audioUrl.isEmpty())
        assertTrue(v2.label.contains("MP4"))

        // 多段 durl 不能直接当单文件下载，应回退到 DASH 自动合成
        val altMulti = JSONObject("""{"quality":80,"durl":[{"url":"https://cdn/p1.mp4","size":600},{"url":"https://cdn/p2.mp4","size":600}]}""")
        val m3 = Bili.chooseMedias(data, altMulti)
        assertEquals("https://cdn/v_avc.m4s", m3.first { it.kind == MediaKind.VIDEO }.url)
    }

    @Test
    fun biliSubtitleSrtAndDanmaku() {
        val sub = JSONObject(
            """{"body":[
                {"from":1.2,"to":3.45,"content":"你好，世界"},
                {"from":65.5,"to":70,"content":"第二句"},
                {"from":70,"content":""}
            ]}"""
        )
        val srt = Bili.subtitleToSrt(sub)
        assertEquals(
            "1\n00:00:01,200 --> 00:00:03,450\n你好，世界\n\n2\n00:01:05,500 --> 00:01:10,000\n第二句",
            srt,
        )
        val xml = """<?xml version="1.0"?><i><chatserver>chat.bilibili.com</chatserver><d p="1,2,3,4,5,0,abc,1">弹幕A</d><d p="2,2,3,4,5,0,def,2">弹幕B</d></i>"""
        val item = Bili.buildDanmakuItem(123L, xml)
        assertNotNull(item)
        item!!
        assertEquals(MediaKind.DANMAKU, item.kind)
        assertTrue(item.label.contains("2 条"))
        assertEquals(xml, item.inlineText)
        assertTrue(item.url.contains("oid=123"))
        assertNull(Bili.buildDanmakuItem(1L, "<i></i>"))
        assertEquals("1.3.0", Update.parseRelease("""{"tag_name":"v1.3.0","assets":[],"html_url":"u"}""")!!.version)
    }

    @Test
    fun updateVersionCompare() {
        assertTrue(Update.isNewer("v1.2.0", "1.1.0"))
        assertTrue(Update.isNewer("1.10.0", "1.9.9"))
        assertFalse(Update.isNewer("1.2.0", "1.2.0"))
        assertFalse(Update.isNewer("1.1.0", "1.2.0"))
        assertTrue(Update.compare("1.2", "1.2.0") == 0)
    }

    @Test
    fun updateParseRelease() {
        val json = """{"tag_name":"v1.2.0","name":"快存 1.2.0","body":"1.新增动图适配\n2.新增检查更新",
            "html_url":"https://github.com/AMNB905/kuaicun/releases/tag/v1.2.0",
            "assets":[{"name":"Kuaicun-1.2.0.apk","size":1455017,"digest":"sha256:ABCDEF",
                "url":"https://api.github.com/repos/AMNB905/kuaicun/releases/assets/123",
                "browser_download_url":"https://github.com/AMNB905/kuaicun/releases/download/v1.2.0/Kuaicun-1.2.0.apk"}]}"""
        val info = Update.parseRelease(json)
        assertNotNull(info)
        assertEquals("1.2.0", info!!.version)
        assertEquals("https://github.com/AMNB905/kuaicun/releases/download/v1.2.0/Kuaicun-1.2.0.apk", info.apkUrl)
        assertTrue(info.notes.contains("动图"))
        assertTrue(info.hasApk)
        assertEquals(1455017L, info.apkSize)
        assertEquals("abcdef", info.apkSha256)
        assertEquals("https://api.github.com/repos/AMNB905/kuaicun/releases/assets/123", info.apkApiUrl)
        // 应用内下载优先走 API 资产地址，github.com 直链和 ghproxy.net 镜像兜底
        val urls = Update.apkDownloadUrls(info)
        assertEquals(3, urls.size)
        assertEquals("https://api.github.com/repos/AMNB905/kuaicun/releases/assets/123", urls[0])
        assertEquals(info.apkUrl, urls[1])
        assertEquals("https://ghproxy.net/" + info.apkUrl, urls[2])
        assertEquals("Kuaicun-1.4.0.apk", Update.apkFileName("v1.4.0"))
        // 没有 apk 资源时回退到 release 页面
        val info2 = Update.parseRelease("""{"tag_name":"1.3.0","body":"","html_url":"https://github.com/AMNB905/kuaicun/releases/tag/1.3.0","assets":[]}""")
        assertEquals("https://github.com/AMNB905/kuaicun/releases/tag/1.3.0", info2!!.apkUrl)
        assertFalse(info2.hasApk)
        assertTrue(Update.apkDownloadUrls(info2).isEmpty())
        assertNull(Update.parseRelease("not json"))
        // 安装包 SHA-256 校验（"abc" 的标准向量）
        val tmp = java.io.File.createTempFile("kc-sha", ".bin")
        try {
            tmp.writeText("abc")
            assertEquals(
                "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
                Update.sha256Hex(tmp),
            )
        } finally {
            tmp.delete()
        }
    }
}