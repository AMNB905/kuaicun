# 快存 · Android 客户端

把 `C:\快存\原版脚本\` 下的抖音 / B 站无水印解析 Python 脚本移植成原生 Android App（Kotlin + Compose，包名 `com.am.kuaicun`，应用名「快存」）。仓库里也保留了原版 Python 脚本：`python/`。

- GitHub 仓库：https://github.com/AMNB905/kuaicun
- Releases（安装包）：https://github.com/AMNB905/kuaicun/releases
- 应用内更新：启动时静默请求 GitHub `releases/latest`，有新版本弹窗提示；点「下载并安装」直接在应用内下载 APK（带进度条，校验大小与 Release 的 SHA-256），下载完成后点「立即安装」调起系统安装器；首次会引导开启「允许安装未知应用」，返回后自动继续安装。右上角 ↻ 可手动检查；应用内下载失败可点「浏览器下载」兜底。

## 功能对照

| 脚本 | App 内实现 |
|---|---|
| `douyin_dl.py` 短链 302 → aweme_id、cookie | `core/Douyin.kt` `resolveShort` / `resolveTarget` |
| iesdouyin 分享页 SSR `window._ROUTER_DATA`、iteminfo / slidesinfo 兜底 | `Douyin.tryHttp` / `parseRouterData` / `postFromRouter` / `postFromAweme` |
| 图文 `images[].urlList` 排除 `water`；`--img-ext jpeg` 选同签名 jpeg 模板 | `postFromAweme` + `MainViewModel.pickImageUrl` |
| **动图（实况照片）**：`images[i].video` → `playApi` 原片，带 `duration/width/height/dataSize` | `postFromAweme` / `liveFromBlob` → `MediaKind.LIVE`（index 与对应静图一致，另存 `..._image_XX_live.mp4`，落 `Movies/快存`） |
| 视频 `playApi` → `play_addr`/`playAddr`，playwm→play；BGM 伪装 video（mp3/ies-music/douyinstatic/ve-2774）统一过滤 | `bestVideoUrls` / `isMusicUrl` / `bestMusicUrl` |
| 浏览器渲染兜底（Edge `--dump-dom` + React Flight 状态解析） | `web/WebRenderer.kt`（应用内不可见 WebView 取 outerHTML）+ `Douyin.parseFromDom` / `pickImages` / `pickVideos` / `pickStr` |
| `--deep` 浏览器补全动图/切片视频/音乐/封面 | 解析到抖音图文贴时**自动**用应用内浏览器补齐（`MainViewModel.parse` + `Douyin.deepFill`），失败后才显示「重试自动补全」按钮 |
| 动图 playApi 的 video_id 不再被误收成切片视频 | `vidOf` + `parseFromDom` 里按 `video_id/file_id` 排除 |
| `bili_dl.py` BV/av/b23 短链解析 | `core/Bili.kt` `parseInput` / `resolveTarget` / `expandShort`，另支持 `av` 号转 BV |
| buvid3/4 引导防 412、WBI 签名（mixin 表 + md5 w_rid） | `bootstrapCookie` / `Wbi` |
| view 元信息、分P、统计 | `fetchMeta`（WBI view，失败回退旧 view） |
| playurl：DASH(fnval=4048) + 合并流(fnval=1) 双探；合并流仅单段时可用 | `fetchPlayurl` / `parseStreams` / `chooseMedias`，同画质优先 AVC > HEVC > AV1 |
| **B 站增强（参考 [Bili23-Downloader](https://github.com/ScottSloan/Bili23-Downloader) 的接口与选流策略，Kotlin 独立实现）** | |
| 投稿视频 / 番剧（`/bangumi/play/ep|ss|md`）/ 课程（`/cheese/play/ep|ss`）/ 音频（`/audio/au`） | `parseVideo` / `parseBangumi`（pgc 接口，fnval=143312）/ `parseCheese`（pugv 接口）/ `parseAudio` |
| 登录 Cookie 解锁 1080P+/4K/8K/HDR/杜比与字幕（右上角 ⚙ 设置，只存本机） | `MainViewModel.setBiliCookie` + `Bili.normalizeCookie`；未登录自动用 buvid 匿名 Cookie |
| DASH 分离流自动合成带声音的 MP4（视频轨 + 最佳 AAC 音轨，MediaExtractor + MediaMuxer；失败降级为音视频分开保存） | `Bili.chooseMedias`（设置 `audioUrl`）+ `Saver.saveDash` / `muxDash` |
| Hi-Res 无损 FLAC / 杜比全景声 EC-3 单独列出可下 | `chooseMedias` → `MediaKind.MUSIC` |
| 字幕：`/x/player/wbi/v2` 取全部字幕，JSON 转 SRT 保存 | `appendSubtitles` / `subtitleToSrt` → `MediaKind.SUBTITLE`（`Download/快存/*.srt`） |
| 弹幕：`/x/v1/dm/list.so` 返回 deflate 压缩 XML，自动解压后保存完整 XML | `appendDanmaku` / `inflateText` / `buildDanmakuItem` → `MediaKind.DANMAKU`（`Download/快存/*.xml`） |
| 下载带 Referer/UA 校验；0 字节响应判失败 | `download/Saver.kt` `headersFor` / `copyStream` / `saveAny`（多备用 CDN 轮询） |
| `meta.json` | 不进文件，直接展示在结果卡片（标题/作者/时间/数据/来源/类型标签） |

## 与脚本的差异

- 下载落盘改为系统媒体库：图片/封面 → `Pictures/快存`，视频/动图 → `Movies/快存`，音频 → `Music/快存`，字幕/弹幕 → `Download/快存`（Android 10+ 走 MediaStore 无需权限；9 及以下写公共目录并申请存储权限）。
- 1.4.0 起支持应用内下载并安装更新：APK 存到应用缓存目录 `cache/updates/`（不占相册/下载目录），通过 `androidx.core.content.FileProvider`（authority `com.am.kuaicun.fileprovider`）授权给系统安装器，需声明 `REQUEST_INSTALL_PACKAGES` 权限；安装包优先走 `api.github.com` 的 Release 资产地址（302 到 `release-assets.githubusercontent.com`），失败自动换 `github.com` 直链与 `ghproxy.net` 加速镜像兜底；所有线路下载后都用 Release 的 `size` 与 `digest`（SHA-256）校验，镜像无法篡改安装包。
- 1.3.0 起支持 B 站登录 Cookie（右上角 ⚙，可只填 SESSDATA 值或整段 Cookie）：未登录按匿名权限拿画质（投稿合并流可到 720P，番剧仅 DASH 480P 等）；登录后按账号权限拿 1080P+/4K/8K/HDR/杜比与字幕。B 站 Cookie 不填也能正常解析。
- 未登录/仅 DASH 分离流时：视频项带 `audioUrl`，保存时在手机端用 MediaExtractor + MediaMuxer 自动合成带声音的 MP4（无需 ffmpeg）；若个别机型合成失败则降级为视频轨（`Movies/快存`）与音轨（`Music/快存`）分开保存。DASH 视频预览为无声画面，界面会提示。
- B 站字幕与弹幕随解析自动全部抓取：字幕转 SRT（可点开看文本预览），弹幕保存完整 XML；两者都在 `Download/快存`。
- 番剧 `ss/ep/md`、课程 `ep/ss`、音频 `au` 链接在 `Kuaicun.detect` 里与普通视频一样识别为哔哩哔哩；`am` 歌单暂不支持（会提示粘贴单曲链接）。
- B 站增强功能参考 [Bili23-Downloader](https://github.com/ScottSloan/Bili23-Downloader) 的接口用法与选流思路（fnval 参数、DASH/合并流比较、字幕/弹幕/选流规则），本项目为 Kotlin 独立实现，未包含其源代码。
- 抖音图文贴/动图贴的 SSR 只有静图（可能带 BGM），动图与切片视频只在 www.douyin.com 浏览器渲染状态里 → App 解析完会**自动**用应用内 WebView 补抓动图、切片视频、原声、封面（对应脚本 auto + `--deep`），全部素材默认全选。
- 1.1.0 起提供媒体预览：解析结果列表每项都有缩略图（动图/视频/原声带角标），点开即可看大图（捏合放大）/ 播放动图与视频 / 试听原声；封面同为大图预览。
- 预览图与下载统一带 UA + Referer（`KuaicunApp` 自定义 Coil ImageLoader）。
- 支持从抖音/B 站分享面板「分享 → 快存」直接带入文案并自动解析。

## 工程与构建

- 源码：`C:\快存\Android\source\Kuaicun`（复用 Nova 同款工具链：`C:\toolchain` / `C:\Android\Sdk` / JDK17 / Gradle 8.13 / AGP 8.10.1 / Kotlin 2.2.21 / Compose BOM 2025.04.00）
- 中文路径：AGP/单测在 Windows 上不接受非 ASCII 工程路径，`build_release.ps1` 会自动建 ASCII 目录联接 `C:\build\Kuaicun → 源码目录` 再交给 Gradle（真实文件仍全部在 `C:\快存`），`gradle.properties` 同时带 `android.overridePathCheck=true` 与 `kotlin.incremental=false`（该路径下增量编译曾出现跨文件 Unresolved 的脏缓存问题）。
- 单测：`gradle -p C:\build\Kuaicun :app:testDebugUnitTest`（离线 13 例：平台识别、抖音图文/动图/SSR、B 站链接分类与 av→BV、DASH/合并流选流、字幕转 SRT、弹幕构造、更新解析/资产候选地址/SHA-256 校验）；加 `-Plive=1` 跑真实网络 9 例（抖音图文/动图 SSR/短链、B 站 BV+短链、番剧 ep323085、弹幕抓取、直链下载探测、最新 Release 检查与安装包下载线路探测）。
- 出包：`powershell -NoProfile -File C:\快存\Android\source\Kuaicun\build_release.ps1`
  - 签名成品 → `C:\快存\Android\release\Kuaicun-<version>.apk`（与 Nova 同一把证书签名，SHA-256 `33a8be…df9c`）
  - 中间产物 → `C:\快存\Android\intermediate\`：`aligned\`（zipalign 后未签名）、`unsigned\`（Gradle 原始产物）、`test-reports\`（单测 HTML/XML 报告）；Gradle 自身中间文件在 `app\build\`
- 发版：把 `Kuaicun-<version>.apk` 传到 GitHub Release（tag `v<version>`），App 内检查更新与下载读取的即该 Release（含 `size` 与 `digest` 字段用于校验）。

## 目录

```
app/src/main/java/com/am/kuaicun/
  KuaicunApp.kt      Application（Coil 图片加载带 UA/Referer）
  core/       Models.kt Http.kt Util.kt Douyin.kt Bili.kt Kuaicun.kt Update.kt   # 纯 Kotlin，JVM 可单测
  download/   Saver.kt                                                           # 下载 + MediaStore 落盘
  web/        WebRenderer.kt                                                     # 应用内 WebView 渲染兜底
  ui/         MainActivity / MainViewModel / HomeScreen / Theme
python/       原版 Python 脚本（douyin_dl.py / bili_dl.py / README.md）
```