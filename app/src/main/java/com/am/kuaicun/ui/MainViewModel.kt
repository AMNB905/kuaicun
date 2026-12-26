package com.am.kuaicun.ui

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.am.kuaicun.core.Douyin
import com.am.kuaicun.core.Http
import com.am.kuaicun.core.Kuaicun
import com.am.kuaicun.core.MediaItem
import com.am.kuaicun.core.MediaKind
import com.am.kuaicun.core.Platform
import com.am.kuaicun.core.Post
import com.am.kuaicun.core.Update
import com.am.kuaicun.core.UpdateInfo
import com.am.kuaicun.core.saneName
import com.am.kuaicun.download.Saver
import com.am.kuaicun.web.WebRenderer
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import java.util.Locale

/** 图文里同一张图有 webp/jpeg 多种同签名模板，按偏好挑一个（不能改后缀，只能挑已签名地址） */
fun pickImageUrl(m: MediaItem, jpeg: Boolean): String {
    if (!jpeg) return m.url
    val want = listOf(".jpeg", ".jpg")
    for (u in m.variants) {
        if (u.contains("water")) continue
        val path = u.substringBefore('?').lowercase()
        if (want.any { path.endsWith(it) }) return u
    }
    return m.url
}

data class UiState(
    val input: String = "",
    val parsing: Boolean = false,
    val status: String = "",
    val post: Post? = null,
    val error: String? = null,
    val selected: Set<String> = emptySet(),
    val jpegImages: Boolean = true,
    val downloading: Boolean = false,
    val downloadingKey: String = "",
    val progress: Map<String, Float> = emptyMap(),
    val savedCount: Int = 0,
    val message: String? = null,
    val checkingUpdate: Boolean = false,
    val update: UpdateInfo? = null,
    val updateDownloading: Boolean = false,
    val updateProgress: Float = -1f,
    val updateApkPath: String? = null,
    val updateError: String? = null,
    val biliCookie: String = "",
) {
    val selectedItems: List<MediaItem>
        get() = post?.medias?.filter { it.key in selected } ?: emptyList()
}

class MainViewModel(app: Application) : AndroidViewModel(app) {
    private val _state = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = _state.asStateFlow()
    private val renderer = WebRenderer()
    private val prefs = app.getSharedPreferences("kuaicun", Context.MODE_PRIVATE)
    private var pendingInstallPath: String? = null

    init {
        val savedCookie = prefs.getString("bili_cookie", "") ?: ""
        _state.update { it.copy(biliCookie = savedCookie) }
        // 启动时静默检查一次 GitHub Release（有新版才弹窗）
        checkUpdate(silent = true)
    }

    fun setBiliCookie(v: String) {
        val clean = v.trim()
        prefs.edit().putString("bili_cookie", clean).apply()
        _state.update { it.copy(biliCookie = clean) }
    }

    fun attachActivity(activity: Activity?) = renderer.attach(activity)

    fun setInput(s: String) = _state.update { it.copy(input = s, error = null) }

    fun clearMessage() = _state.update { it.copy(message = null) }

    fun showMessage(msg: String) = _state.update { it.copy(message = msg) }

    /** 从系统分享面板进来：填入并立刻解析（等页面 attach 完再调用） */
    fun shareText(text: String) {
        setInput(text)
        parse()
    }

    private fun renderDom(url: String): String? =
        runBlocking(Dispatchers.Main) { renderer.dumpDom(url) }

    private fun appVersionName(): String = try {
        val ctx = getApplication<Application>()
        ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName ?: "0.0.0"
    } catch (e: Exception) {
        "0.0.0"
    }

    /** 检查 GitHub Release 更新：有新版本则更新 state.update 弹出更新对话框 */
    fun checkUpdate(silent: Boolean) {
        if (_state.value.checkingUpdate) return
        _state.update { it.copy(checkingUpdate = true) }
        viewModelScope.launch {
            val version = appVersionName()
            val info = withContext(Dispatchers.IO) {
                try {
                    Update.checkLatest()
                } catch (e: Exception) {
                    null
                }
            }
            if (info != null && Update.isNewer(info.version, version)) {
                // 之前已经下载过同一版本安装包（例如点过「稍后」），直接复用免重复下载
                val cached = updateDir().resolve(Update.apkFileName(info.version))
                val cachedPath = if (cached.isFile && cached.length() > 0) cached.absolutePath else null
                _state.update {
                    it.copy(
                        checkingUpdate = false, update = info,
                        updateDownloading = false, updateProgress = -1f,
                        updateApkPath = cachedPath, updateError = null,
                    )
                }
            } else {
                _state.update { it.copy(checkingUpdate = false) }
                if (!silent) {
                    _state.update {
                        it.copy(message = if (info == null) "检查更新失败，请检查网络后重试" else "当前已是最新版本 $version")
                    }
                }
            }
        }
    }

    private fun updateDir(): File = File(getApplication<Application>().cacheDir, "updates")

    /** 关闭更新弹窗（下载中不允许关闭；已下载的缓存包保留，下次检查更新可复用） */
    fun dismissUpdate() {
        if (_state.value.updateDownloading) return
        _state.update {
            it.copy(update = null, updateProgress = -1f, updateError = null, updateApkPath = null)
        }
    }

    /** 应用内下载最新安装包（带进度与 SHA-256/大小校验），下载完成后点「立即安装」 */
    fun downloadUpdate() {
        val cur = _state.value
        val info = cur.update ?: return
        if (cur.updateDownloading) return
        if (!info.hasApk) {
            openUpdatePage()
            _state.update { it.copy(message = "该版本未提供内置安装包，已打开浏览器下载页") }
            return
        }
        _state.update {
            it.copy(updateDownloading = true, updateProgress = 0f, updateApkPath = null, updateError = null)
        }
        viewModelScope.launch {
            val dir = updateDir()
            val target = File(dir, Update.apkFileName(info.version))
            val part = File(dir, target.name + ".part")
            try {
                withContext(Dispatchers.IO) {
                    dir.mkdirs()
                    // 清理旧缓存（包括上次未完成的 .part），避免占用空间或复用坏包
                    dir.listFiles()?.forEach { it.delete() }

                    val urls = Update.apkDownloadUrls(info)
                    if (urls.isEmpty()) throw IOException("该版本没有可下载的安装包")
                    var lastErr: Exception? = null
                    for (url in urls) {
                        val conn = try {
                            part.delete()
                            _state.update { it.copy(updateProgress = 0f) }
                            Http.open(
                                url,
                                headers = mapOf(
                                    "User-Agent" to "Kuaicun-Update",
                                    "Accept" to "application/octet-stream",
                                ),
                                timeoutMs = 30000,
                            )
                        } catch (e: Exception) {
                            lastErr = e
                            continue
                        }
                        try {
                            val total = conn.contentLengthLong
                            var got = 0L
                            var lastTick = 0L
                            conn.inputStream.use { input ->
                                part.outputStream().use { out ->
                                    val buf = ByteArray(1 shl 15)
                                    while (true) {
                                        val n = input.read(buf)
                                        if (n < 0) break
                                        out.write(buf, 0, n)
                                        got += n
                                        val now = System.currentTimeMillis()
                                        if (now - lastTick > 120 || (total > 0 && got >= total)) {
                                            lastTick = now
                                            val p = if (total > 0) (got.toFloat() / total).coerceIn(0f, 1f) else -1f
                                            _state.update { it.copy(updateProgress = p) }
                                        }
                                    }
                                }
                            }
                            if (got <= 0L) throw IOException("下载内容为空")
                            if (total > 0 && got != total) throw IOException("下载不完整（$got/$total）")
                            if (info.apkSize > 0 && got != info.apkSize) {
                                throw IOException("安装包大小不符（$got/${info.apkSize}）")
                            }
                            if (info.apkSha256.isNotEmpty()) {
                                val actual = Update.sha256Hex(part)
                                if (!actual.equals(info.apkSha256, ignoreCase = true)) {
                                    throw IOException("安装包校验失败，请重试")
                                }
                            }
                            if (target.exists()) target.delete()
                            if (!part.renameTo(target)) {
                                part.copyTo(target, overwrite = true)
                                part.delete()
                            }
                            lastErr = null
                            break
                        } catch (e: CancellationException) {
                            part.delete()
                            throw e
                        } catch (e: Exception) {
                            part.delete()
                            lastErr = e
                        } finally {
                            try {
                                conn.disconnect()
                            } catch (_: Exception) {
                            }
                        }
                    }
                    if (!target.isFile) throw lastErr ?: IOException("下载失败")
                }
                _state.update {
                    it.copy(
                        updateDownloading = false, updateProgress = 1f,
                        updateApkPath = target.absolutePath, updateError = null,
                    )
                }
            } catch (e: CancellationException) {
                part.delete()
                throw e
            } catch (e: Exception) {
                part.delete()
                _state.update {
                    it.copy(
                        updateDownloading = false, updateProgress = -1f,
                        updateError = e.message ?: "下载失败",
                    )
                }
            }
        }
    }

    /** 调起系统安装器安装已下载的新版本 APK；未授权「安装未知应用」时先跳到系统授权页 */
    fun installUpdate() {
        val path = _state.value.updateApkPath ?: return
        val ctx = getApplication<Application>()
        val file = File(path)
        if (!file.isFile) {
            _state.update { it.copy(updateApkPath = null, updateError = "安装包已不存在，请重新下载") }
            return
        }
        if (!ctx.packageManager.canRequestPackageInstalls()) {
            pendingInstallPath = path
            try {
                val intent = Intent(
                    Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:${ctx.packageName}"),
                ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                ctx.startActivity(intent)
                _state.update { it.copy(message = "请开启「允许来自此来源的应用」，返回后自动安装") }
            } catch (e: Exception) {
                pendingInstallPath = null
                _state.update { it.copy(updateError = "无法打开安装权限页面，请到系统设置中允许安装未知应用") }
            }
            return
        }
        launchInstaller(ctx, file)
    }

    /** 从系统授权页返回时由 Activity.onResume 调用：若已授权则自动继续安装 */
    fun onResume() {
        val path = pendingInstallPath ?: return
        val ctx = getApplication<Application>()
        if (!ctx.packageManager.canRequestPackageInstalls()) return
        pendingInstallPath = null
        val file = File(path)
        if (file.isFile) {
            launchInstaller(ctx, file)
        } else {
            _state.update { it.copy(updateApkPath = null, updateError = "安装包已不存在，请重新下载") }
        }
    }

    private fun launchInstaller(ctx: Context, file: File) {
        try {
            val uri = FileProvider.getUriForFile(ctx, "${ctx.packageName}.fileprovider", file)
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            ctx.startActivity(intent)
            _state.update { it.copy(message = "请在系统安装界面确认安装") }
        } catch (e: Exception) {
            _state.update { it.copy(updateError = "无法调起系统安装器：${e.message}") }
        }
    }

    /** 浏览器打开发布页（应用内下载失败或没有 APK 资源时的兜底） */
    fun openUpdatePage() {
        val info = _state.value.update ?: return
        val ctx = getApplication<Application>()
        try {
            val url = info.pageUrl.ifBlank { info.apkUrl }
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            ctx.startActivity(intent)
        } catch (e: Exception) {
            _state.update { it.copy(message = "无法打开浏览器，请手动访问 ${info.pageUrl}") }
        }
    }

    fun parse() {
        val cur = _state.value
        if (cur.parsing || cur.downloading) return
        val raw = cur.input.trim()
        if (raw.isEmpty()) {
            _state.update { it.copy(error = "请先粘贴分享文案或链接") }
            return
        }
        _state.update {
            it.copy(
                parsing = true, error = null, post = null, status = "正在识别链接…",
                progress = emptyMap(), savedCount = 0, downloadingKey = "",
            )
        }
        viewModelScope.launch {
            try {
                var post = withContext(Dispatchers.IO) {
                    Kuaicun.parse(
                        raw = raw,
                        sessdata = cur.biliCookie,
                        render = { url -> renderDom(url) },
                        log = { msg -> _state.update { it.copy(status = msg) } },
                    )
                }
                // 自动全部解析：抖音图文贴的动图/切片视频等只在浏览器渲染状态里，自动补齐剩余素材
                if (Douyin.lacksMedia(post)) {
                    _state.update { it.copy(status = "正在自动补全动图 / 切片视频、原声和封面（应用内浏览器，稍等十几秒）…") }
                    val filled = withContext(Dispatchers.IO) {
                        Douyin.deepFill(post) { url -> renderDom(url) }
                    }
                    if (filled != null) post = filled
                }
                _state.update {
                    it.copy(
                        parsing = false, status = "", post = post,
                        selected = post.medias.map { m -> m.key }.toSet(), // 默认全选，可再单独取消
                    )
                }
            } catch (e: Exception) {
                _state.update {
                    it.copy(parsing = false, status = "", error = e.message ?: "解析失败，请稍后重试")
                }
            }
        }
    }

    fun toggleSelected(key: String) = _state.update { s ->
        val next = if (key in s.selected) s.selected - key else s.selected + key
        s.copy(selected = next)
    }

    fun toggleJpeg() = _state.update { it.copy(jpegImages = !it.jpegImages) }

    fun selectAll(all: Boolean) = _state.update { s ->
        val post = s.post ?: return@update s
        s.copy(selected = if (all) post.medias.map { it.key }.toSet() else emptySet())
    }

    /** 自动补全失败后，仍缺动图/视频的抖音结果可手动重试 */
    fun canDeepFill(): Boolean {
        val post = _state.value.post ?: return false
        return Douyin.lacksMedia(post)
    }

    fun deepFill() {
        val cur = _state.value
        val post = cur.post ?: return
        if (cur.parsing || cur.downloading) return
        _state.update {
            it.copy(parsing = true, status = "正在用应用内浏览器补全动图 / 切片视频（较慢）…", error = null)
        }
        viewModelScope.launch {
            try {
                val filled = withContext(Dispatchers.IO) {
                    Douyin.deepFill(post) { url -> renderDom(url) }
                }
                if (filled != null) {
                    val oldKeys = post.medias.map { it.key }.toSet()
                    val added = filled.medias.filter { it.key !in oldKeys }
                    val labels = added.map { m -> m.kind.label }.distinct().joinToString("、")
                    _state.update {
                        it.copy(
                            parsing = false, status = "", post = filled,
                            selected = it.selected + added.map { m -> m.key },
                            message = "已补全：$labels（${added.size} 项）",
                        )
                    }
                } else {
                    _state.update {
                        it.copy(parsing = false, status = "", message = "没有补到动图或切片视频（页面未返回或超时）")
                    }
                }
            } catch (e: Exception) {
                _state.update {
                    it.copy(parsing = false, status = "", message = "补全失败：${e.message}")
                }
            }
        }
    }

    fun fileName(post: Post, m: MediaItem, imageCount: Int): String {
        val title = saneName(post.title.ifEmpty { post.author.ifEmpty { post.id } }, 40)
        val tag = when {
            m.kind == MediaKind.LIVE -> String.format(Locale.US, "image_%02d_live", m.index)
            m.kind == MediaKind.IMAGE && imageCount > 1 -> String.format(Locale.US, "image_%02d", m.index)
            (m.kind == MediaKind.SUBTITLE || m.kind == MediaKind.DANMAKU) && m.index > 1 ->
                String.format(Locale.US, "%s_%02d", m.kind.tagName, m.index)
            else -> m.kind.tagName
        }
        return "${title}_${post.id}_$tag"
    }

    fun downloadSelected() {
        val cur = _state.value
        val post = cur.post ?: return
        if (cur.downloading || cur.parsing) return
        val items = post.medias.filter { it.key in cur.selected }
        if (items.isEmpty()) {
            _state.update { it.copy(message = "请至少选择一项要保存的内容") }
            return
        }
        _state.update {
            it.copy(
                downloading = true, downloadingKey = "", progress = emptyMap(),
                savedCount = 0, message = null,
            )
        }
        viewModelScope.launch {
            val ctx = getApplication<Application>()
            val imageCount = post.medias.count { it.kind == MediaKind.IMAGE }
            var ok = 0
            var failed = 0
            for (m in items) {
                _state.update { it.copy(downloadingKey = m.key) }
                try {
                    val saveItem = if (m.kind == MediaKind.IMAGE) m.copy(url = pickImageUrl(m, cur.jpegImages)) else m
                    val baseName = fileName(post, m, imageCount)
                    var lastTick = 0L
                    withContext(Dispatchers.IO) {
                        Saver.saveItem(ctx, post, saveItem, baseName) { got, total ->
                            val now = System.currentTimeMillis()
                            val f = if (total > 0) (got.toFloat() / total).coerceIn(0f, 1f) else -1f
                            if (now - lastTick > 100 || (total > 0 && got >= total)) {
                                lastTick = now
                                _state.update { s -> s.copy(progress = s.progress + (m.key to f)) }
                            }
                        }
                    }
                    ok++
                    _state.update { s ->
                        s.copy(progress = s.progress + (m.key to 1f), savedCount = ok)
                    }
                } catch (e: Exception) {
                    failed++
                    _state.update { s -> s.copy(progress = s.progress + (m.key to -1f)) }
                }
            }
            _state.update {
                it.copy(
                    downloading = false, downloadingKey = "",
                    message = if (failed == 0) "已保存 $ok 项到「快存」目录"
                    else "成功 $ok 项，失败 $failed 项（直链可能已过期，重新解析再试）",
                )
            }
        }
    }
}