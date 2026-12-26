package com.am.kuaicun

import com.am.kuaicun.core.Douyin
import com.am.kuaicun.core.Http
import com.am.kuaicun.core.Kuaicun
import com.am.kuaicun.core.MediaKind
import com.am.kuaicun.core.Platform
import com.am.kuaicun.download.Saver
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/** 真实网络验证：需要加 -Plive=1 才会运行 */
class LiveParseTest {
    private fun needLive() = assumeTrue("需要 -Plive=1 才跑真实网络用例", System.getProperty("live") == "1")

    @Test
    fun douyinSampleById() {
        needLive()
        val p = Kuaicun.parse("7723091404445425043")
        println("DOUYIN id=${p.id} type=${p.type} title=${p.title} author=${p.author} time=${p.createTime} source=${p.source} stats=${p.stats}")
        p.medias.forEach { println("  ${it.kind} #${it.index} [${it.label}] variants=${it.variants.size} ${it.url.take(110)}") }
        assertEquals(Platform.DOUYIN, p.platform)
        assertTrue(p.medias.any { it.kind == MediaKind.IMAGE })
        assertTrue(p.medias.any { it.kind == MediaKind.MUSIC })
        // 图文贴的切片视频只在 www.douyin.com 渲染后的状态里，SSR 里没有：由 App 内「补全切片视频」负责
        val img = p.medias.first { it.kind == MediaKind.IMAGE }
        assertTrue(img.variants.any {
            val path = it.substringBefore('?').lowercase()
            path.endsWith(".jpeg") || path.endsWith(".jpg")
        })
    }

    @Test
    fun douyinLivePostSsr() {
        needLive()
        val p = Kuaicun.parse("7723282174866372195")
        println("DOUYIN(live) id=${p.id} type=${p.type} title=${p.title} author=${p.author} source=${p.source} medias=${p.medias.map { it.kind }}")
        assertEquals(Platform.DOUYIN, p.platform)
        assertEquals("images", p.type)
        assertTrue(p.title.contains("伊蕾娜"))
        assertEquals(9, p.medias.count { it.kind == MediaKind.IMAGE })
        // 动图只存在于浏览器渲染状态里：SSR 拿不到 LIVE，App 解析后会据此自动补全
        assertTrue(p.medias.none { it.kind == MediaKind.LIVE })
        assertTrue(Douyin.lacksMedia(p))
    }

    @Test
    fun douyinShareTextWithShortLink() {
        needLive()
        val raw = "5.89 圣诞到了，打算如何过呢？#Krea2 #二次元壁纸 #充能计划 https://v.douyin.com/wa2_n_sQ_Jk/ 复制此链接，打开Dou音搜索，直接观看视频！"
        val p = Kuaicun.parse(raw)
        println("DOUYIN(short) id=${p.id} title=${p.title} author=${p.author} source=${p.source} medias=${p.medias.map { it.kind }}")
        assertTrue(p.medias.isNotEmpty())
    }

    @Test
    fun biliSampleByBvid() {
        needLive()
        val p = Kuaicun.parse("BV1ziSWz6EbG")
        println("BILI id=${p.id} title=${p.title} up=${p.author} time=${p.createTime} source=${p.source} stats=${p.stats}")
        p.medias.forEach { println("  ${it.kind} #${it.index} [${it.label}] size=${it.sizeBytes} ${it.url.take(100)}") }
        assertEquals(Platform.BILIBILI, p.platform)
        assertTrue(p.title.contains("女皇捡到了一只"))
        assertTrue(p.medias.any { it.kind == MediaKind.VIDEO && it.url.startsWith("https://") })
        assertTrue(p.medias.any { it.kind == MediaKind.COVER })
    }

    @Test
    fun biliShortLink() {
        needLive()
        val p = Kuaicun.parse("【女皇捡到了一只。。。-哔哩哔哩】 https://b23.tv/yNuYi7s")
        println("BILI(short) id=${p.id} title=${p.title} medias=${p.medias.map { it.kind to it.label }}")
        assertEquals("BV1ziSWz6EbG", p.id)
    }

    private fun probe(name: String, url: String, headers: Map<String, String>, rangeEnd: Int = 4096) {
        val h = headers + mapOf("Range" to "bytes=0-$rangeEnd")
        val conn = Http.open(url, h, 20000)
        val total = conn.contentLengthLong
        val buf = ByteArray(4096)
        var got = 0
        val input = conn.inputStream
        while (got < buf.size) {
            val r = input.read(buf, got, buf.size - got)
            if (r <= 0) break
            got += r
        }
        input.close()
        conn.disconnect()
        println("PROBE $name read=$got bytes total=$total")
        assertTrue("$name 下载探测失败", got > 256)
    }

    @Test
    fun downloadsReachable() {
        needLive()
        val dy = Kuaicun.parse("7723091404445425043")
        val img = dy.medias.first { it.kind == MediaKind.IMAGE }
        val imgUrl = img.variants.firstOrNull {
            val p = it.substringBefore('?').lowercase()
            p.endsWith(".jpeg") || p.endsWith(".jpg")
        } ?: img.url
        probe("douyin-image-jpeg", imgUrl, Saver.headersFor(Platform.DOUYIN))
        probe("douyin-music", dy.medias.first { it.kind == MediaKind.MUSIC }.url, Saver.headersFor(Platform.DOUYIN))

        val bili = Kuaicun.parse("BV1ziSWz6EbG")
        probe("bili-video", bili.medias.first { it.kind == MediaKind.VIDEO }.url, Saver.headersFor(Platform.BILIBILI))
        probe("bili-cover", bili.medias.first { it.kind == MediaKind.COVER }.url, Saver.headersFor(Platform.BILIBILI))
    }
}