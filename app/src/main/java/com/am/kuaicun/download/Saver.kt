package com.am.kuaicun.download

import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import com.am.kuaicun.core.Http
import com.am.kuaicun.core.MediaKind
import com.am.kuaicun.core.Platform
import com.am.kuaicun.core.Post
import com.am.kuaicun.core.Ua
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/** 下载并落到系统媒体库：图片→Pictures/快存，视频/动图→Movies/快存，音乐→Music/快存 */
object Saver {
    fun extFor(url: String, kind: MediaKind): String {
        val path = url.substringBefore('?').substringBefore('#').lowercase()
        for (e in listOf(".mp4", ".webp", ".jpeg", ".jpg", ".png", ".mp3", ".m4a", ".mov", ".heic")) {
            if (path.endsWith(e)) return e
        }
        return when (kind) {
            MediaKind.VIDEO, MediaKind.LIVE -> ".mp4"
            MediaKind.MUSIC -> ".mp3"
            else -> ".jpg"
        }
    }

    fun mimeFor(ext: String): String = when (ext) {
        ".mp4" -> "video/mp4"
        ".webp" -> "image/webp"
        ".png" -> "image/png"
        ".mp3" -> "audio/mpeg"
        ".m4a" -> "audio/mp4"
        ".mov" -> "video/quicktime"
        ".heic" -> "image/heic"
        else -> "image/jpeg"
    }

    fun folderLabel(kind: MediaKind): String = when (kind) {
        MediaKind.IMAGE, MediaKind.COVER -> "Pictures/快存"
        MediaKind.VIDEO, MediaKind.LIVE -> "Movies/快存"
        MediaKind.MUSIC -> "Music/快存"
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

    /** 返回保存结果描述（相对路径），失败抛异常 */
    fun save(
        ctx: Context,
        post: Post,
        url: String,
        baseName: String,
        kind: MediaKind,
        onProgress: (Long, Long) -> Unit,
    ): String {
        val ext = extFor(url, kind)
        val name = if (baseName.lowercase().endsWith(ext)) baseName else baseName + ext
        val mime = mimeFor(ext)
        val conn = Http.open(url, headersFor(post.platform))
        try {
            val total = conn.contentLengthLong.coerceAtLeast(0)
            conn.inputStream.use { input ->
                return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    saveToMediaStore(ctx, kind, name, mime, input, total, onProgress)
                } else {
                    saveToPublicDir(ctx, kind, name, mime, input, total, onProgress)
                }
            }
        } finally {
            try {
                conn.disconnect()
            } catch (_: Exception) {
            }
        }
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
    }

    private fun relativeDir(kind: MediaKind): String = when (kind) {
        MediaKind.IMAGE, MediaKind.COVER -> "${Environment.DIRECTORY_PICTURES}/快存"
        MediaKind.VIDEO, MediaKind.LIVE -> "${Environment.DIRECTORY_MOVIES}/快存"
        MediaKind.MUSIC -> "${Environment.DIRECTORY_MUSIC}/快存"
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
        val typeDir = when (kind) {
            MediaKind.IMAGE, MediaKind.COVER -> Environment.DIRECTORY_PICTURES
            MediaKind.VIDEO, MediaKind.LIVE -> Environment.DIRECTORY_MOVIES
            MediaKind.MUSIC -> Environment.DIRECTORY_MUSIC
        }
        val dir = File(Environment.getExternalStoragePublicDirectory(typeDir), "快存")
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
}