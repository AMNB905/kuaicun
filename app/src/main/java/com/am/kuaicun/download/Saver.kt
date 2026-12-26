package com.am.kuaicun.download

import android.content.ContentValues
import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaScannerConnection
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import com.am.kuaicun.core.Http
import com.am.kuaicun.core.MediaItem
import com.am.kuaicun.core.MediaKind
import com.am.kuaicun.core.Platform
import com.am.kuaicun.core.Post
import com.am.kuaicun.core.Ua
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer

/**
 * 下载并落到系统媒体库：
 *  图片/封面 → Pictures/快存，视频/动图 → Movies/快存，音频/原声 → Music/快存，字幕/弹幕 → Download/快存
 *  - B 站 DASH 分离流（视频轨 + 音轨）会在手机端用 MediaExtractor + MediaMuxer 自动合成带声音的 MP4
 *  - 字幕 SRT / 弹幕 XML 解析时已生成文本，直接写入
 */
object Saver {
    private val KNOWN_EXTS = listOf(
        ".mp4", ".webp", ".jpeg", ".jpg", ".png", ".mp3", ".m4a", ".mov", ".heic", ".flac", ".ec3",
    )

    fun extFor(url: String, kind: MediaKind): String {
        if (kind == MediaKind.SUBTITLE) return ".srt"
        if (kind == MediaKind.DANMAKU) return ".xml"
        val path = url.substringBefore('?').substringBefore('#').lowercase()
        for (e in KNOWN_EXTS) {
            if (path.endsWith(e)) return e
        }
        return when (kind) {
            MediaKind.VIDEO, MediaKind.LIVE -> ".mp4"
            MediaKind.MUSIC -> ".m4a"
            MediaKind.SUBTITLE -> ".srt"
            MediaKind.DANMAKU -> ".xml"
            else -> ".jpg"
        }
    }

    fun mimeFor(ext: String): String = when (ext) {
        ".mp4" -> "video/mp4"
        ".webp" -> "image/webp"
        ".png" -> "image/png"
        ".mp3" -> "audio/mpeg"
        ".m4a" -> "audio/mp4"
        ".flac" -> "audio/flac"
        ".ec3" -> "audio/eac3"
        ".mov" -> "video/quicktime"
        ".heic" -> "image/heic"
        ".srt" -> "application/x-subrip"
        ".xml" -> "text/xml"
        else -> "image/jpeg"
    }

    fun folderLabel(kind: MediaKind): String = when (kind) {
        MediaKind.IMAGE, MediaKind.COVER -> "Pictures/快存"
        MediaKind.VIDEO, MediaKind.LIVE -> "Movies/快存"
        MediaKind.MUSIC -> "Music/快存"
        MediaKind.SUBTITLE, MediaKind.DANMAKU -> "Download/快存"
    }

    fun headersFor(platform: Platform): Map<String, String> = when (platform) {
        Platform.DOUYIN -> mapOf(
            "User-Agent" to Ua.DESKTOP,
            "Referer" to "https://www.douyin.com/",
            "Accept" to "*/*",
        )
        Platform.BILIBILI -> mapOf(
            "User-Agent" to Ua.DESKTOP,
            "Referer" to "https://www.bilibili.com/",
            "Accept" to "*/*",
        )
    }

    /** 统一入口：按素材类型选择普通下载 / DASH 合成 / 文本写入 */
    fun saveItem(
        ctx: Context,
        post: Post,
        item: MediaItem,
        baseName: String,
        onProgress: (Long, Long) -> Unit,
    ): String {
        val ext = extFor(item.url, item.kind)
        val name = if (baseName.lowercase().endsWith(ext)) baseName else baseName + ext
        if (item.inlineText.isNotEmpty()) {
            val bytes = item.inlineText.toByteArray(Charsets.UTF_8)
            return saveBytes(ctx, item.kind, name, mimeFor(ext), bytes, onProgress)
        }
        if (item.kind == MediaKind.VIDEO && item.audioUrl.isNotEmpty()) {
            return saveDash(ctx, post, item, baseName, onProgress)
        }
        val urls = (listOf(item.url) + item.variants).filter { it.isNotEmpty() }.distinct()
        return saveAny(ctx, post, urls.ifEmpty { listOf(item.url) }, baseName, item.kind, onProgress)
    }

    /** 返回保存结果描述（相对路径），失败抛异常 */
    fun save(
        ctx: Context,
        post: Post,
        url: String,
        baseName: String,
        kind: MediaKind,
        onProgress: (Long, Long) -> Unit,
    ): String = saveAny(ctx, post, listOf(url), baseName, kind, onProgress)

    private fun saveAny(
        ctx: Context,
        post: Post,
        urls: List<String>,
        baseName: String,
        kind: MediaKind,
        onProgress: (Long, Long) -> Unit,
    ): String {
        val ext = extFor(urls.firstOrNull() ?: "", kind)
        val name = if (baseName.lowercase().endsWith(ext)) baseName else baseName + ext
        val mime = mimeFor(ext)
        val headers = headersFor(post.platform)
        var lastErr: Exception? = null
        for (u in urls) {
            val conn = try {
                Http.open(u, headers)
            } catch (e: Exception) {
                lastErr = e
                continue
            }
            try {
                val total = conn.contentLengthLong.coerceAtLeast(0)
                conn.inputStream.use { input ->
                    return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        saveToMediaStore(ctx, kind, name, mime, input, total, onProgress)
                    } else {
                        saveToPublicDir(ctx, kind, name, mime, input, total, onProgress)
                    }
                }
            } catch (e: Exception) {
                lastErr = e
            } finally {
                try {
                    conn.disconnect()
                } catch (_: Exception) {
                }
            }
        }
        throw lastErr ?: IOException("下载失败")
    }

    private fun copyStream(input: InputStream, out: OutputStream, total: Long, onProgress: (Long, Long) -> Unit) {
        val buf = ByteArray(1 shl 16)
        var got = 0L
        var last = 0L
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            if (n == 0) continue
            out.write(buf, 0, n)
            got += n
            if (got - last >= 128 * 1024 || (total > 0 && got >= total)) {
                last = got
                onProgress(got, total)
            }
        }
        out.flush()
        if (got == 0L) throw IOException("空响应（0 字节）")
        onProgress(got, total)
    }

    private fun collectionFor(kind: MediaKind): android.net.Uri = when (kind) {
        MediaKind.IMAGE, MediaKind.COVER -> MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        MediaKind.VIDEO, MediaKind.LIVE -> MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        MediaKind.MUSIC -> MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
        MediaKind.SUBTITLE, MediaKind.DANMAKU -> MediaStore.Downloads.EXTERNAL_CONTENT_URI
    }

    private fun relativeDir(kind: MediaKind): String = when (kind) {
        MediaKind.IMAGE, MediaKind.COVER -> "${Environment.DIRECTORY_PICTURES}/快存"
        MediaKind.VIDEO, MediaKind.LIVE -> "${Environment.DIRECTORY_MOVIES}/快存"
        MediaKind.MUSIC -> "${Environment.DIRECTORY_MUSIC}/快存"
        MediaKind.SUBTITLE, MediaKind.DANMAKU -> "${Environment.DIRECTORY_DOWNLOADS}/快存"
    }

    private fun publicTypeDir(kind: MediaKind): String = when (kind) {
        MediaKind.IMAGE, MediaKind.COVER -> Environment.DIRECTORY_PICTURES
        MediaKind.VIDEO, MediaKind.LIVE -> Environment.DIRECTORY_MOVIES
        MediaKind.MUSIC -> Environment.DIRECTORY_MUSIC
        MediaKind.SUBTITLE, MediaKind.DANMAKU -> Environment.DIRECTORY_DOWNLOADS
    }

    private fun saveWithKind(
        ctx: Context,
        kind: MediaKind,
        name: String,
        mime: String,
        input: InputStream,
        total: Long,
        onProgress: (Long, Long) -> Unit,
    ): String = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        saveToMediaStore(ctx, kind, name, mime, input, total, onProgress)
    } else {
        saveToPublicDir(ctx, kind, name, mime, input, total, onProgress)
    }

    private fun saveToMediaStore(
        ctx: Context,
        kind: MediaKind,
        name: String,
        mime: String,
        input: InputStream,
        total: Long,
        onProgress: (Long, Long) -> Unit,
    ): String {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) throw IOException("系统版本过低")
        val resolver = ctx.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, relativeDir(kind))
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = resolver.insert(collectionFor(kind), values) ?: throw IOException("无法在媒体库创建文件")
        try {
            val out = resolver.openOutputStream(uri) ?: throw IOException("无法写入媒体库")
            out.use { copyStream(input, it, total, onProgress) }
            val done = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
            resolver.update(uri, done, null, null)
        } catch (e: Exception) {
            try {
                resolver.delete(uri, null, null)
            } catch (_: Exception) {
            }
            throw e
        }
        return folderLabel(kind)
    }

    private fun saveToPublicDir(
        ctx: Context,
        kind: MediaKind,
        name: String,
        mime: String,
        input: InputStream,
        total: Long,
        onProgress: (Long, Long) -> Unit,
    ): String {
        val dir = File(Environment.getExternalStoragePublicDirectory(publicTypeDir(kind)), "快存")
        if (!dir.exists() && !dir.mkdirs()) throw IOException("无法创建目录 ${dir.absolutePath}")
        var file = File(dir, name)
        var n = 1
        val base = name.substringBeforeLast('.', name)
        val ext = if (name.contains('.')) "." + name.substringAfterLast('.') else ""
        while (file.exists()) {
            file = File(dir, "${base}_${n}${ext}")
            n++
        }
        FileOutputStream(file).use { out -> copyStream(input, out, total, onProgress) }
        MediaScannerConnection.scanFile(ctx, arrayOf(file.absolutePath), arrayOf(mime), null)
        return "${folderLabel(kind)}/${file.name}"
    }

    // ------------------------------------------------------------------ 文本素材（字幕 / 弹幕）
    private fun saveBytes(
        ctx: Context,
        kind: MediaKind,
        name: String,
        mime: String,
        bytes: ByteArray,
        onProgress: (Long, Long) -> Unit,
    ): String {
        val total = bytes.size.toLong()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver = ctx.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                put(MediaStore.MediaColumns.MIME_TYPE, mime)
                put(MediaStore.MediaColumns.RELATIVE_PATH, relativeDir(kind))
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val uri = resolver.insert(collectionFor(kind), values) ?: throw IOException("无法在媒体库创建文件")
            try {
                resolver.openOutputStream(uri)?.use { it.write(bytes) } ?: throw IOException("无法写入媒体库")
                val done = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
                resolver.update(uri, done, null, null)
            } catch (e: Exception) {
                try {
                    resolver.delete(uri, null, null)
                } catch (_: Exception) {
                }
                throw e
            }
        } else {
            val dir = File(Environment.getExternalStoragePublicDirectory(publicTypeDir(kind)), "快存")
            if (!dir.exists() && !dir.mkdirs()) throw IOException("无法创建目录 ${dir.absolutePath}")
            var file = File(dir, name)
            var n = 1
            val base = name.substringBeforeLast('.', name)
            val ext = if (name.contains('.')) "." + name.substringAfterLast('.') else ""
            while (file.exists()) {
                file = File(dir, "${base}_${n}${ext}")
                n++
            }
            FileOutputStream(file).use { it.write(bytes) }
            MediaScannerConnection.scanFile(ctx, arrayOf(file.absolutePath), arrayOf(mime), null)
        }
        onProgress(total, total)
        return folderLabel(kind)
    }

    // ------------------------------------------------------------------ DASH 视频轨 + 音轨合成
    private fun saveDash(
        ctx: Context,
        post: Post,
        item: MediaItem,
        baseName: String,
        onProgress: (Long, Long) -> Unit,
    ): String {
        val name = if (baseName.lowercase().endsWith(".mp4")) baseName else "$baseName.mp4"
        val headers = headersFor(post.platform)
        val vFile = File.createTempFile("kc_v_", ".m4s", ctx.cacheDir)
        val aFile = File.createTempFile("kc_a_", ".m4s", ctx.cacheDir)
        val outFile = File.createTempFile("kc_mux_", ".mp4", ctx.cacheDir)
        var cum = 0L
        val totalHint = if (item.sizeBytes > 0) item.sizeBytes else 0L
        val report = { got: Long ->
            onProgress(if (totalHint > 0) got.coerceAtMost(totalHint) else got, totalHint)
        }
        try {
            val vUrls = (listOf(item.url) + item.variants).filter { it.isNotEmpty() }.distinct()
            val aUrls = (listOf(item.audioUrl) + item.audioVariants).filter { it.isNotEmpty() }.distinct()
            val vGot = downloadToFile(vUrls, headers, vFile) { delta ->
                cum += delta
                report(cum)
            }
            val aGot = downloadToFile(aUrls, headers, aFile) { delta ->
                cum += delta
                report(cum)
            }
            if (vGot <= 0 || aGot <= 0) throw IOException("DASH 轨道为空")
            if (muxDash(vFile, aFile, outFile)) {
                outFile.inputStream().use { input ->
                    return saveWithKind(ctx, MediaKind.VIDEO, name, "video/mp4", input, outFile.length(), onProgress)
                }
            }
            // 合成失败（极少数机型不支持该容器）：降级为视频轨与音频轨分开保存，保证素材不丢
            val audioBase = baseName + "_audio"
            val audioName = if (audioBase.lowercase().endsWith(".m4a")) audioBase else "$audioBase.m4a"
            vFile.inputStream().use { input ->
                saveWithKind(ctx, MediaKind.VIDEO, name, "video/mp4", input, vFile.length(), onProgress)
            }
            aFile.inputStream().use { input ->
                saveWithKind(ctx, MediaKind.MUSIC, audioName, "audio/mp4", input, aFile.length(), onProgress)
            }
            return "${folderLabel(MediaKind.VIDEO)}（音视频已分开保存）"
        } finally {
            try {
                vFile.delete()
            } catch (_: Exception) {
            }
            try {
                aFile.delete()
            } catch (_: Exception) {
            }
            try {
                outFile.delete()
            } catch (_: Exception) {
            }
        }
    }

    private fun downloadToFile(
        urls: List<String>,
        headers: Map<String, String>,
        dst: File,
        onDelta: (Long) -> Unit,
    ): Long {
        var lastErr: Exception? = null
        for (u in urls) {
            try {
                val conn = Http.open(u, headers, 30000)
                try {
                    FileOutputStream(dst).use { out ->
                        conn.inputStream.use { input ->
                            val buf = ByteArray(1 shl 16)
                            while (true) {
                                val n = input.read(buf)
                                if (n < 0) break
                                if (n == 0) continue
                                out.write(buf, 0, n)
                                onDelta(n.toLong())
                            }
                            out.flush()
                        }
                    }
                    if (dst.length() == 0L) throw IOException("空响应（0 字节）")
                    return dst.length()
                } finally {
                    try {
                        conn.disconnect()
                    } catch (_: Exception) {
                    }
                }
            } catch (e: Exception) {
                lastErr = e
                try {
                    dst.delete()
                } catch (_: Exception) {
                }
            }
        }
        throw lastErr ?: IOException("下载失败")
    }

    private fun muxDash(video: File, audio: File, out: File): Boolean {
        val ve = MediaExtractor()
        val ae = MediaExtractor()
        var muxer: MediaMuxer? = null
        try {
            ve.setDataSource(video.absolutePath)
            ae.setDataSource(audio.absolutePath)
            val vt = findTrack(ve, "video/")
            val at = findTrack(ae, "audio/")
            if (vt < 0 || at < 0) return false
            ve.selectTrack(vt)
            ae.selectTrack(at)
            val vFmt = ve.getTrackFormat(vt)
            val aFmt = ae.getTrackFormat(at)
            muxer = MediaMuxer(out.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            val vOut = muxer.addTrack(vFmt)
            val aOut = muxer.addTrack(aFmt)
            try {
                if (vFmt.containsKey("rotation-degrees")) muxer.setOrientationHint(vFmt.getInteger("rotation-degrees"))
            } catch (_: Exception) {
            }
            muxer.start()
            val wroteV = copyTrack(ve, vOut, muxer)
            val wroteA = copyTrack(ae, aOut, muxer)
            muxer.stop()
            return wroteV > 0 && wroteA > 0 && out.length() > 0
        } catch (e: Exception) {
            return false
        } finally {
            try {
                muxer?.release()
            } catch (_: Exception) {
            }
            try {
                ve.release()
            } catch (_: Exception) {
            }
            try {
                ae.release()
            } catch (_: Exception) {
            }
        }
    }

    private fun findTrack(ex: MediaExtractor, prefix: String): Int {
        for (i in 0 until ex.trackCount) {
            val mime = try {
                ex.getTrackFormat(i).getString(MediaFormat.KEY_MIME) ?: ""
            } catch (e: Exception) {
                ""
            }
            if (mime.startsWith(prefix)) return i
        }
        return -1
    }

    private fun copyTrack(ex: MediaExtractor, outTrack: Int, muxer: MediaMuxer): Int {
        val buf = ByteBuffer.allocateDirect(4 * 1024 * 1024)
        val info = MediaCodec.BufferInfo()
        var count = 0
        while (true) {
            buf.clear()
            val size = ex.readSampleData(buf, 0)
            if (size < 0) break
            info.offset = 0
            info.size = size
            info.presentationTimeUs = ex.sampleTime
            info.flags = if ((ex.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
            muxer.writeSampleData(outTrack, buf, info)
            count++
            if (!ex.advance()) break
        }
        return count
    }
}