package com.am.kuaicun.ui

import android.Manifest
import android.content.pm.PackageManager
import android.media.MediaPlayer
import android.net.Uri
import android.os.Build
import android.widget.MediaController
import android.widget.Toast
import android.widget.VideoView
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Comment
import androidx.compose.material.icons.rounded.ContentPaste
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.Image
import androidx.compose.material.icons.rounded.Link
import androidx.compose.material.icons.rounded.Movie
import androidx.compose.material.icons.rounded.MusicNote
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.Photo
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Subtitles
import androidx.compose.material.icons.rounded.Tv
import androidx.compose.material.icons.rounded.VolumeUp
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.AssistChipDefaults
import androidx.compose.material3.Button
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CenterAlignedTopAppBar
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.ClipboardManager
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil.compose.AsyncImage
import com.am.kuaicun.core.Kuaicun
import com.am.kuaicun.core.MediaItem
import com.am.kuaicun.core.MediaKind
import com.am.kuaicun.core.Platform
import com.am.kuaicun.core.Post
import com.am.kuaicun.core.UpdateInfo
import com.am.kuaicun.download.Saver
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeScreen(vm: MainViewModel) {
    val state by vm.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    var preview by remember { mutableStateOf<MediaItem?>(null) }
    var showSettings by remember { mutableStateOf(false) }
    val onPreview: (MediaItem) -> Unit = { preview = it }

    val permLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) vm.downloadSelected() else vm.showMessage("没有存储权限，无法保存到相册")
    }
    val onDownload: () -> Unit = {
        val needPerm = Build.VERSION.SDK_INT < Build.VERSION_CODES.Q &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.WRITE_EXTERNAL_STORAGE) !=
            PackageManager.PERMISSION_GRANTED
        if (needPerm) permLauncher.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE) else vm.downloadSelected()
    }

    LaunchedEffect(state.message) {
        val msg = state.message
        if (msg != null) {
            Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
            vm.clearMessage()
        }
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            CenterAlignedTopAppBar(
                title = { Text("快存", fontWeight = FontWeight.Bold, fontSize = 20.sp) },
                actions = {
                    IconButton(onClick = { showSettings = true }) {
                        Icon(Icons.Rounded.Settings, contentDescription = "设置", tint = Color.White)
                    }
                    IconButton(
                        onClick = { if (!state.parsing && !state.downloading) vm.checkUpdate(silent = false) },
                        enabled = !state.checkingUpdate,
                    ) {
                        if (state.checkingUpdate) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(18.dp),
                                strokeWidth = 2.dp,
                                color = Color.White,
                            )
                        } else {
                            Icon(Icons.Rounded.Refresh, contentDescription = "检查更新", tint = Color.White)
                        }
                    }
                },
                colors = TopAppBarDefaults.centerAlignedTopAppBarColors(
                    containerColor = Brand,
                    titleContentColor = Color.White,
                ),
            )
        },
    ) { inner ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(inner),
            contentPadding = PaddingValues(start = 14.dp, end = 14.dp, top = 12.dp, bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item { InputCard(state, vm, clipboard) }
            if (state.parsing) item { ParsingCard(state.status) }
            state.error?.let { msg -> item { ErrorCard(msg) } }
            state.post?.let { post ->
                item { ResultCard(post, onPreview) }
                item { MediaListCard(post, state, vm, clipboard, onPreview) }
                item { DownloadCard(post, state, vm, onDownload) }
            }
            item { TipCard() }
        }
    }

    // 预览层：图片/封面大图（可捏合放大）、视频播放、原声试听
    val post = state.post
    val pv = preview
    if (post != null && pv != null) {
        when (pv.kind) {
            MediaKind.IMAGE, MediaKind.COVER -> ImagePreviewDialog(
                url = if (pv.kind == MediaKind.IMAGE) pickImageUrl(pv, state.jpegImages) else pv.url,
                onDismiss = { preview = null },
            )
            MediaKind.VIDEO -> VideoPreviewDialog(post, pv) { preview = null }
            MediaKind.LIVE -> VideoPreviewDialog(post, pv) { preview = null }
            MediaKind.MUSIC -> AudioPreviewDialog(post, pv) { preview = null }
            MediaKind.SUBTITLE, MediaKind.DANMAKU -> TextPreviewDialog(pv) { preview = null }
        }
    }

    // 发现新版本：GitHub Release 更新弹窗（应用内下载 + 校验 + 调起系统安装）
    state.update?.let { info -> UpdateDialog(info, state, vm) }

    // 设置：哔哩哔哩登录 Cookie
    if (showSettings) {
        BiliCookieDialog(
            current = state.biliCookie,
            onSave = { v ->
                vm.setBiliCookie(v)
                showSettings = false
                vm.showMessage(if (v.isBlank()) "已清除哔哩哔哩 Cookie" else "已保存哔哩哔哩 Cookie")
            },
            onDismiss = { showSettings = false },
        )
    }
}

@Composable
private fun BiliCookieDialog(current: String, onSave: (String) -> Unit, onDismiss: () -> Unit) {
    var text by remember { mutableStateOf(current) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("哔哩哔哩 Cookie（可选）") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    "粘贴浏览器登录 bilibili.com 后的整段 Cookie（含 SESSDATA；只填 SESSDATA 的值也可以）。登录后可解锁 1080P+/4K、字幕，番剧和大会员内容按账号权限解析；不填默认最高 720P。",
                    style = MaterialTheme.typography.bodySmall,
                )
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 96.dp),
                    placeholder = { Text("SESSDATA=...") },
                    label = { Text("Cookie") },
                    maxLines = 6,
                    shape = RoundedCornerShape(12.dp),
                )
                Text(
                    "留空保存即清除；Cookie 只保存在本机。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        confirmButton = { Button(onClick = { onSave(text.trim()) }) { Text("保存") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}

@Composable
private fun TextPreviewDialog(m: MediaItem, onDismiss: () -> Unit) {
    val shown = remember(m.key) {
        val raw = m.inlineText
        if (raw.length > 12000) {
            raw.take(12000) + "\n…（仅预览前 12000 个字符，保存后为完整文件）"
        } else {
            raw
        }
    }
    Dialog(onDismissRequest = onDismiss) {
        Surface(shape = RoundedCornerShape(20.dp), tonalElevation = 4.dp) {
            Column(Modifier.fillMaxWidth().padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        mediaTitle(m, 1), style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f),
                    )
                    IconButton(onClick = onDismiss) { Icon(Icons.Rounded.Close, contentDescription = "关闭") }
                }
                Text(
                    shown.ifBlank { "（内容为空）" },
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState()),
                )
            }
        }
    }
}

@Composable
private fun UpdateDialog(info: UpdateInfo, state: UiState, vm: MainViewModel) {
    val busy = state.updateDownloading
    AlertDialog(
        onDismissRequest = { if (!busy) vm.dismissUpdate() },
        title = { Text("发现新版本 ${info.version}") },
        text = {
            Column(
                Modifier.heightIn(max = 320.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    info.notes.ifBlank { "快存 ${info.version} 已发布，建议更新体验。" },
                    style = MaterialTheme.typography.bodyMedium,
                )
                if (busy) {
                    Spacer(Modifier.height(4.dp))
                    val p = state.updateProgress
                    if (p >= 0f) {
                        LinearProgressIndicator(
                            progress = { p },
                            modifier = Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(3.dp)),
                        )
                        Text(
                            "正在下载安装包… ${(p * 100).toInt().coerceIn(0, 100)}%",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    } else {
                        LinearProgressIndicator(
                            modifier = Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(3.dp)),
                        )
                        Text("正在下载安装包…", style = MaterialTheme.typography.bodySmall)
                    }
                }
                if (state.updateApkPath != null && !busy) {
                    Text(
                        "安装包已下载并通过校验，点「立即安装」完成更新。首次安装会跳到系统设置，请允许快存安装未知应用，返回后自动继续。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                state.updateError?.let { err ->
                    Text(
                        "下载失败：$err",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                    Text(
                        "可点「重试下载」，或点「浏览器下载」手动下载安装。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (!info.hasApk) {
                    Text(
                        "该版本未提供内置安装包，可点「浏览器下载」打开发布页。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        },
        confirmButton = {
            when {
                state.updateApkPath != null && !busy ->
                    Button(onClick = { vm.installUpdate() }) { Text("立即安装") }

                busy ->
                    Button(onClick = {}, enabled = false) { Text("下载中…") }

                else ->
                    Button(onClick = { vm.downloadUpdate() }) {
                        Text(if (state.updateError != null) "重试下载" else "下载并安装")
                    }
            }
        },
        dismissButton = {
            Row {
                TextButton(onClick = { vm.openUpdatePage() }, enabled = !busy) { Text("浏览器下载") }
                TextButton(onClick = { vm.dismissUpdate() }, enabled = !busy) { Text("稍后") }
            }
        },
    )
}

@Composable
private fun InputCard(state: UiState, vm: MainViewModel, clipboard: ClipboardManager) {
    val busy = state.parsing || state.downloading
    val platform = Kuaicun.detect(state.input)
    ElevatedCard(
        shape = RoundedCornerShape(18.dp),
        colors = CardDefaults.elevatedCardColors(containerColor = MaterialTheme.colorScheme.surface),
    ) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            OutlinedTextField(
                value = state.input,
                onValueChange = vm::setInput,
                modifier = Modifier.fillMaxWidth().heightIn(min = 104.dp),
                placeholder = { Text("粘贴抖音 / 哔哩哔哩分享文案或链接") },
                shape = RoundedCornerShape(14.dp),
                enabled = !busy,
            )
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                AssistChip(
                    onClick = {},
                    label = { Text(platform?.label ?: "自动识别") },
                    leadingIcon = {
                        Icon(
                            when (platform) {
                                Platform.BILIBILI -> Icons.Rounded.Tv
                                Platform.DOUYIN -> Icons.Rounded.AutoAwesome
                                null -> Icons.Rounded.AutoAwesome
                            },
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                    },
                    colors = AssistChipDefaults.assistChipColors(
                        containerColor = MaterialTheme.colorScheme.primaryContainer,
                        labelColor = MaterialTheme.colorScheme.onPrimaryContainer,
                        leadingIconContentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                    ),
                )
                Spacer(Modifier.weight(1f))
                OutlinedButton(
                    onClick = {
                        val t = clipboard.getText()?.text
                        if (t.isNullOrBlank()) vm.showMessage("剪贴板是空的") else vm.setInput(t)
                    },
                    enabled = !busy,
                ) {
                    Icon(Icons.Rounded.ContentPaste, null, Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("粘贴")
                }
                Button(onClick = vm::parse, enabled = !busy && state.input.isNotBlank()) {
                    Text("解析")
                }
            }
        }
    }
}

@Composable
private fun ParsingCard(status: String) {
    ElevatedCard(shape = RoundedCornerShape(18.dp)) {
        Row(
            Modifier.fillMaxWidth().padding(16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.5.dp)
            Text(status.ifBlank { "正在解析…" }, style = MaterialTheme.typography.bodyMedium)
        }
    }
}

@Composable
private fun ErrorCard(message: String) {
    ElevatedCard(
        shape = RoundedCornerShape(18.dp),
        colors = CardDefaults.elevatedCardColors(containerColor = MaterialTheme.colorScheme.errorContainer),
    ) {
        Row(
            Modifier.fillMaxWidth().padding(16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Icon(Icons.Rounded.ErrorOutline, null, tint = MaterialTheme.colorScheme.onErrorContainer)
            Text(message, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onErrorContainer)
        }
    }
}

@Composable
private fun Tag(text: String) {
    Surface(color = MaterialTheme.colorScheme.primaryContainer, shape = RoundedCornerShape(6.dp)) {
        Text(
            text,
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
            fontSize = 11.sp,
            color = MaterialTheme.colorScheme.onPrimaryContainer,
        )
    }
}

@Composable
private fun ResultCard(post: Post, onPreview: (MediaItem) -> Unit) {
    ElevatedCard(shape = RoundedCornerShape(18.dp)) {
        Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                val coverItem = post.medias.firstOrNull { it.kind == MediaKind.COVER }
                    ?: post.medias.firstOrNull { it.kind == MediaKind.IMAGE }
                if (coverItem != null) {
                    AsyncImage(
                        model = coverItem.url,
                        contentDescription = "预览封面",
                        contentScale = ContentScale.Crop,
                        modifier = Modifier
                            .size(86.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .background(MaterialTheme.colorScheme.surfaceVariant)
                            .clickable { onPreview(coverItem) },
                    )
                }
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        post.title.ifBlank { "(无标题)" },
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis,
                    )
                    val sub = listOf(post.author, post.createTime).filter { it.isNotBlank() }.joinToString(" · ")
                    if (sub.isNotBlank()) {
                        Text(sub, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Tag(post.platform.label)
                        Tag(typeLabel(post.type))
                        Tag(post.sourceLabel)
                    }
                }
            }
            val statsText = post.stats.entries.joinToString("  ") { "${statLabel(it.key)} ${fmtCount(it.value)}" }
            if (statsText.isNotBlank()) {
                Text(statsText, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

@Composable
private fun MediaListCard(
    post: Post,
    state: UiState,
    vm: MainViewModel,
    clipboard: ClipboardManager,
    onPreview: (MediaItem) -> Unit,
) {
    val imageCount = post.medias.count { it.kind == MediaKind.IMAGE }
    val allSelected = post.medias.isNotEmpty() && post.medias.all { it.key in state.selected }
    ElevatedCard(shape = RoundedCornerShape(18.dp)) {
        Column(Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
            Row(
                Modifier.fillMaxWidth().padding(start = 14.dp, end = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("已解析内容（点缩略图预览）", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.weight(1f))
                TextButton(onClick = { vm.selectAll(!allSelected) }, enabled = !state.downloading) {
                    Text(if (allSelected) "全不选" else "全选")
                }
            }
            post.medias.forEachIndexed { idx, m ->
                val checked = m.key in state.selected
                val p = state.progress[m.key]
                val downloadingThis = state.downloading && state.downloadingKey == m.key
                Column(
                    Modifier.fillMaxWidth().clickable(enabled = !state.downloading) { vm.toggleSelected(m.key) }
                ) {
                    Row(
                        Modifier.fillMaxWidth().padding(start = 6.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Checkbox(
                            checked = checked,
                            onCheckedChange = { if (!state.downloading) vm.toggleSelected(m.key) },
                            enabled = !state.downloading,
                        )
                        MediaThumb(post, m, Modifier.size(56.dp)) { onPreview(m) }
                        Spacer(Modifier.width(10.dp))
                        Column(Modifier.weight(1f)) {
                            val titleText = mediaTitle(m, imageCount)
                            Text(titleText, style = MaterialTheme.typography.bodyMedium)
                            val parts = mutableListOf<String>()
                            if (m.label.isNotBlank() && m.label != titleText) parts.add(m.label)
                            if (m.kind == MediaKind.LIVE) {
                                if (m.durationMs > 0) parts.add(String.format(Locale.US, "%.1fs", m.durationMs / 1000.0))
                                if (m.width > 0 && m.height > 0) parts.add("${m.width}×${m.height}")
                            } else if (m.kind == MediaKind.VIDEO && m.width > 0 && m.height > 0) {
                                parts.add("${m.width}×${m.height}")
                            }
                            if (m.sizeBytes > 0) parts.add(String.format(Locale.US, "%.1f MB", m.sizeBytes / 1048576.0))
                            if (p != null) {
                                parts.add(
                                    when {
                                        p >= 1f -> "已保存"
                                        p < 0f -> "下载失败"
                                        downloadingThis && p > 0f -> "下载中 ${(p * 100).toInt()}%"
                                        downloadingThis -> "下载中…"
                                        else -> ""
                                    }
                                )
                            }
                            val sub = parts.filter { it.isNotBlank() }.joinToString(" · ")
                            if (sub.isNotBlank()) {
                                Text(sub, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                        IconButton(onClick = {
                            clipboard.setText(AnnotatedString(m.url))
                            vm.showMessage("已复制直链")
                        }) {
                            Icon(Icons.Rounded.Link, contentDescription = "复制直链", Modifier.size(18.dp))
                        }
                    }
                    if (downloadingThis) {
                        if (p != null && p >= 0f) {
                            LinearProgressIndicator(
                                progress = { p },
                                modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 2.dp).height(4.dp).clip(RoundedCornerShape(2.dp)),
                            )
                        } else {
                            LinearProgressIndicator(
                                modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 2.dp).height(4.dp).clip(RoundedCornerShape(2.dp)),
                            )
                        }
                    }
                }
                if (idx != post.medias.lastIndex) {
                    HorizontalDivider(Modifier.padding(horizontal = 14.dp), color = MaterialTheme.colorScheme.surfaceVariant)
                }
            }
        }
    }
}

/** 列表里的缩略图：图片/封面用自身，视频借用封面，音乐用图标；点开进入大图/播放/试听 */
@Composable
private fun MediaThumb(post: Post, m: MediaItem, modifier: Modifier, onClick: () -> Unit) {
    val thumb = when (m.kind) {
        MediaKind.IMAGE, MediaKind.COVER -> m.url
        MediaKind.LIVE -> post.medias.firstOrNull { it.kind == MediaKind.IMAGE && it.index == m.index }?.url
            ?: post.medias.firstOrNull { it.kind == MediaKind.IMAGE }?.url
        MediaKind.VIDEO -> post.medias.firstOrNull { it.kind == MediaKind.COVER }?.url
            ?: post.medias.firstOrNull { it.kind == MediaKind.IMAGE }?.url
        MediaKind.MUSIC -> null
        MediaKind.SUBTITLE, MediaKind.DANMAKU -> null
    }
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(10.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        if (thumb != null) {
            AsyncImage(
                model = thumb,
                contentDescription = "预览${m.kind.label}",
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        } else {
            Icon(kindIcon(m.kind), null, Modifier.size(26.dp), tint = MaterialTheme.colorScheme.primary)
        }
        if (m.kind == MediaKind.VIDEO || m.kind == MediaKind.LIVE || m.kind == MediaKind.MUSIC) {
            Box(
                Modifier.size(24.dp).clip(CircleShape).background(Color(0x99000000)),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    if (m.kind == MediaKind.VIDEO || m.kind == MediaKind.LIVE) Icons.Rounded.PlayArrow else Icons.Rounded.VolumeUp,
                    contentDescription = null,
                    tint = Color.White,
                    modifier = Modifier.size(18.dp),
                )
            }
        }
    }
}

@Composable
private fun ImagePreviewDialog(url: String, onDismiss: () -> Unit) {
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        var scale by remember { mutableFloatStateOf(1f) }
        var offset by remember { mutableStateOf(Offset.Zero) }
        Box(
            Modifier
                .fillMaxSize()
                .background(Color.Black)
                .pointerInput(url) {
                    detectTransformGestures { _, pan, zoom, _ ->
                        scale = (scale * zoom).coerceIn(1f, 6f)
                        offset = if (scale > 1f) {
                            val maxX = (scale - 1f) * size.width / 2f
                            val maxY = (scale - 1f) * size.height / 2f
                            Offset(
                                (offset.x + pan.x).coerceIn(-maxX, maxX),
                                (offset.y + pan.y).coerceIn(-maxY, maxY),
                            )
                        } else {
                            Offset.Zero
                        }
                    }
                },
            contentAlignment = Alignment.Center,
        ) {
            AsyncImage(
                model = url,
                contentDescription = "预览大图",
                contentScale = ContentScale.Fit,
                modifier = Modifier
                    .fillMaxSize()
                    .graphicsLayer {
                        scaleX = scale
                        scaleY = scale
                        translationX = offset.x
                        translationY = offset.y
                    },
            )
            IconButton(
                onClick = onDismiss,
                modifier = Modifier.align(Alignment.TopEnd).statusBarsPadding().padding(8.dp),
            ) {
                Icon(Icons.Rounded.Close, contentDescription = "关闭", tint = Color.White)
            }
            if (scale > 1.05f) {
                TextButton(
                    onClick = {
                        scale = 1f
                        offset = Offset.Zero
                    },
                    modifier = Modifier.align(Alignment.BottomCenter).navigationBarsPadding().padding(16.dp),
                ) {
                    Text("还原", color = Color.White)
                }
            }
        }
    }
}

@Suppress("DEPRECATION")
@Composable
private fun VideoPreviewDialog(post: Post, m: MediaItem, onDismiss: () -> Unit) {
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Box(Modifier.fillMaxSize().background(Color.Black), contentAlignment = Alignment.Center) {
            AndroidView(
                modifier = Modifier.fillMaxSize(),
                factory = { ctx ->
                    VideoView(ctx).apply {
                        val headers = Saver.headersFor(post.platform)
                        setVideoURI(Uri.parse(m.url), headers)
                        val mc = MediaController(ctx)
                        mc.setAnchorView(this)
                        setMediaController(mc)
                        setOnPreparedListener { mp ->
                            mp.isLooping = false
                            start()
                        }
                        setOnErrorListener { _, _, _ -> true }
                    }
                },
            )
            if (m.audioUrl.isNotEmpty()) {
                Text(
                    "预览为无声视频轨，保存时会自动合成音轨",
                    color = Color.White,
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .navigationBarsPadding()
                        .padding(bottom = 72.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .background(Color(0x99000000))
                        .padding(horizontal = 10.dp, vertical = 4.dp),
                )
            }
            IconButton(
                onClick = onDismiss,
                modifier = Modifier.align(Alignment.TopEnd).statusBarsPadding().padding(8.dp),
            ) {
                Icon(Icons.Rounded.Close, contentDescription = "关闭", tint = Color.White)
            }
        }
    }
}

@Suppress("DEPRECATION")
@Composable
private fun AudioPreviewDialog(post: Post, m: MediaItem, onDismiss: () -> Unit) {
    val ctx = LocalContext.current
    var playing by remember { mutableStateOf(false) }
    var prepared by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    val player = remember { MediaPlayer() }
    DisposableEffect(m.url) {
        try {
            player.setDataSource(ctx, Uri.parse(m.url), Saver.headersFor(post.platform))
            player.setOnPreparedListener {
                prepared = true
                it.start()
                playing = true
            }
            player.setOnCompletionListener { playing = false }
            player.setOnErrorListener { _, _, _ ->
                failed = true
                true
            }
            player.prepareAsync()
        } catch (e: Exception) {
            failed = true
        }
        onDispose {
            try {
                player.release()
            } catch (_: Exception) {
            }
        }
    }
    Dialog(onDismissRequest = onDismiss) {
        Surface(shape = RoundedCornerShape(22.dp), tonalElevation = 4.dp) {
            Column(
                Modifier.padding(24.dp).fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Box(
                    Modifier.size(72.dp).clip(CircleShape).background(MaterialTheme.colorScheme.primaryContainer),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        Icons.Rounded.MusicNote, null, Modifier.size(36.dp),
                        tint = MaterialTheme.colorScheme.primary,
                    )
                }
                Text(
                    if (post.platform == Platform.DOUYIN) "原声 BGM 试听" else m.label.ifBlank { "音频试听" },
                    style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold,
                )
                Text(
                    when {
                        failed -> "加载失败，直链可能已过期"
                        prepared -> if (playing) "正在播放…" else "已播放完"
                        else -> "正在缓冲…"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilledTonalButton(
                        onClick = {
                            if (!prepared) return@FilledTonalButton
                            if (playing) {
                                player.pause()
                                playing = false
                            } else {
                                player.start()
                                playing = true
                            }
                        },
                        enabled = prepared && !failed,
                    ) {
                        Icon(if (playing) Icons.Rounded.Pause else Icons.Rounded.PlayArrow, null)
                        Spacer(Modifier.width(4.dp))
                        Text(if (playing) "暂停" else "播放")
                    }
                    TextButton(onClick = onDismiss) { Text("关闭") }
                }
            }
        }
    }
}

@Composable
private fun DownloadCard(post: Post, state: UiState, vm: MainViewModel, onDownload: () -> Unit) {
    val items = state.selectedItems
    val hasImages = post.medias.any { it.kind == MediaKind.IMAGE }
    val overall = if (items.isEmpty()) 0f else {
        items.sumOf { m ->
            val p = state.progress[m.key]
            when {
                p == null -> 0.0
                p < 0f -> 1.0
                else -> p.toDouble()
            }
        }.toFloat() / items.size
    }
    ElevatedCard(shape = RoundedCornerShape(18.dp)) {
        Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            if (hasImages) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.fillMaxWidth().clickable(enabled = !state.downloading) { vm.toggleJpeg() },
                ) {
                    Checkbox(
                        checked = state.jpegImages,
                        onCheckedChange = { if (!state.downloading) vm.toggleJpeg() },
                        enabled = !state.downloading,
                    )
                    Column {
                        Text("图片优先保存 JPEG 原图", style = MaterialTheme.typography.bodyMedium)
                        Text(
                            "关闭则使用接口默认模板（多为 webp）",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
            if (vm.canDeepFill()) {
                OutlinedButton(
                    onClick = { vm.deepFill() },
                    enabled = !state.parsing && !state.downloading,
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(14.dp),
                ) {
                    Icon(Icons.Rounded.Movie, null, Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("重试自动补全动图 / 切片视频（应用内浏览器，较慢）")
                }
            }
            Button(
                onClick = onDownload,
                enabled = !state.downloading && !state.parsing && items.isNotEmpty(),
                modifier = Modifier.fillMaxWidth().height(50.dp),
                shape = RoundedCornerShape(14.dp),
            ) {
                Icon(Icons.Rounded.Download, null)
                Spacer(Modifier.width(8.dp))
                Text(
                    if (state.downloading) "正在保存 ${state.savedCount}/${items.size}…" else "保存所选（${items.size} 项）",
                    fontWeight = FontWeight.SemiBold,
                )
            }
            if (state.downloading) {
                LinearProgressIndicator(
                    progress = { overall.coerceIn(0f, 1f) },
                    modifier = Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(3.dp)),
                )
            }
            Text(
                "默认全选全部已解析素材；保存到媒体库的「快存」文件夹：图片和封面在 Pictures/快存，视频和动图在 Movies/快存，音频在 Music/快存，字幕和弹幕在 Download/快存",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun TipCard() {
    Surface(color = MaterialTheme.colorScheme.surfaceVariant, shape = RoundedCornerShape(16.dp)) {
        Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Icon(Icons.Rounded.CheckCircle, null, Modifier.size(16.dp), tint = MaterialTheme.colorScheme.primary)
                Text("使用提示", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Text(
                "· 解析时自动抓取全部素材：抖音图文贴/动图贴自动补全动图、切片视频、原声和封面；哔哩哔哩自动抓取视频/番剧/课程、封面、字幕（SRT）和弹幕（XML）\n" +
                    "· 哔哩哔哩高清视频支持 DASH 高画质：保存到手机时自动把视频轨和音轨合成带声音的 MP4；右上角 ⚙ 可填登录 Cookie，解锁 1080P+/4K 与字幕\n" +
                    "· 点缩略图即可预览：图片/封面可捏合放大，视频/动图直接播放，音频可试听，字幕/弹幕可看文本预览\n" +
                    "· 解析结果默认全选，点「保存所选」一键全部保存；点右侧链条按钮复制直链\n" +
                    "· 右上角 ↻ 可检查 GitHub 更新，也支持在抖音 / 哔哩哔哩里「分享」→「快存」自动解析",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                lineHeight = 18.sp,
            )
        }
    }
}

private fun kindIcon(kind: MediaKind): ImageVector = when (kind) {
    MediaKind.IMAGE -> Icons.Rounded.Image
    MediaKind.LIVE -> Icons.Rounded.Photo
    MediaKind.VIDEO -> Icons.Rounded.Movie
    MediaKind.MUSIC -> Icons.Rounded.MusicNote
    MediaKind.COVER -> Icons.Rounded.Photo
    MediaKind.SUBTITLE -> Icons.Rounded.Subtitles
    MediaKind.DANMAKU -> Icons.Rounded.Comment
}

private fun typeLabel(type: String): String = when (type) {
    "images" -> "图文"
    "bangumi" -> "番剧"
    "cheese" -> "课程"
    "audio" -> "音频"
    else -> "视频"
}

private fun mediaTitle(m: MediaItem, imageCount: Int): String = when (m.kind) {
    MediaKind.IMAGE -> if (imageCount > 1) "图片 ${m.index}" else "图片"
    MediaKind.LIVE -> "动图 ${m.index}"
    MediaKind.VIDEO -> m.label.ifBlank { "视频" }
    MediaKind.MUSIC -> m.label.ifBlank { "原声 BGM（MP3）" }
    MediaKind.COVER -> "封面"
    MediaKind.SUBTITLE -> m.label.ifBlank { "字幕" }
    MediaKind.DANMAKU -> m.label.ifBlank { "弹幕" }
}

private fun statLabel(k: String): String = when (k) {
    "digg_count", "like" -> "赞"
    "comment_count", "reply" -> "评论"
    "share_count", "share" -> "分享"
    "collect_count", "favorite" -> "收藏"
    "view" -> "播放"
    "danmaku" -> "弹幕"
    "coin" -> "投币"
    else -> k
}

private fun fmtCount(v: String): String {
    val n = v.toLongOrNull() ?: return v
    return when {
        n >= 100_000_000 -> String.format(Locale.US, "%.1f亿", n / 100_000_000.0)
        n >= 10_000 -> String.format(Locale.US, "%.1f万", n / 10_000.0)
        else -> n.toString()
    }
}