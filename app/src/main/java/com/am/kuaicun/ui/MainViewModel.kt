package com.am.kuaicun.ui

import android.app.Activity
import android.app.Application
import android.content.Context
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.am.kuaicun.core.Douyin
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
                _state.update { it.copy(checkingUpdate = false, update = info) }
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

    fun dismissUpdate() = _state.update { it.copy(update = null) }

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