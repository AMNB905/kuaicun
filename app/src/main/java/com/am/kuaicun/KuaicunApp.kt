package com.am.kuaicun

import android.app.Application
import coil.ImageLoader
import coil.ImageLoaderFactory
import com.am.kuaicun.core.Ua
import okhttp3.OkHttpClient

class KuaicunApp : Application(), ImageLoaderFactory {
    override fun newImageLoader(): ImageLoader {
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            val host = req.url.host.lowercase()
            val b = req.newBuilder().header("User-Agent", Ua.DESKTOP)
            when {
                host.endsWith("douyinpic.com") || host.endsWith("douyinstatic.com") || host.endsWith("douyin.com") ->
                    b.header("Referer", "https://www.douyin.com/")
                host.endsWith("hdslb.com") || host.endsWith("bilivideo.com") || host.endsWith("bilibili.com") ->
                    b.header("Referer", "https://www.bilibili.com/")
            }
            chain.proceed(b.build())
        }.build()
        return ImageLoader.Builder(this)
            .okHttpClient(client)
            .crossfade(true)
            .build()
    }
}