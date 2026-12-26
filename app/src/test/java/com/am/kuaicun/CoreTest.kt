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
            "assets":[{"name":"Kuaicun-1.2.0.apk","browser_download_url":"https://github.com/AMNB905/kuaicun/releases/download/v1.2.0/Kuaicun-1.2.0.apk"}]}"""
        val info = Update.parseRelease(json)
        assertNotNull(info)
        assertEquals("1.2.0", info!!.version)
        assertEquals("https://github.com/AMNB905/kuaicun/releases/download/v1.2.0/Kuaicun-1.2.0.apk", info.apkUrl)
        assertTrue(info.notes.contains("动图"))
        // 没有 apk 资源时回退到 release 页面
        val info2 = Update.parseRelease("""{"tag_name":"1.3.0","body":"","html_url":"https://github.com/AMNB905/kuaicun/releases/tag/1.3.0","assets":[]}""")
        assertEquals("https://github.com/AMNB905/kuaicun/releases/tag/1.3.0", info2!!.apkUrl)
        assertNull(Update.parseRelease("not json"))
    }
}