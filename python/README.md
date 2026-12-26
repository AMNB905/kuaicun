# 快存 · 无水印解析脚本（已实测）

位置：`C:\快存\`　|　纯 Python 标准库，零依赖（Python 3.9+），无需 pip

| 文件 | 作用 |
|---|---|
| `douyin_dl.py` | 抖音图文 / 视频无水印解析下载（HTTP SSR + 本机浏览器渲染双链路，绕开 a_bogus） |
| `bili_dl.py` | B 站原片直链解析下载（自带 WBI 签名、buvid 过 412、DASH/合并流自动取高清晰度） |
| `samples\` | 两条实测产物（抖音圣诞图文 2 图 + 切片 + 原声；B 站 720P mp4 + 封面） |

跑法（PowerShell，任意目录）：

```powershell
# 抖音：直接粘 App 复制的整段分享文案也行
python C:\快存\douyin_dl.py "5.89 圣诞到了… https://v.douyin.com/wa2_n_sQ_Jk/ 复制此链接…" --img-ext jpeg --music
python C:\快存\douyin_dl.py <链接> --no-download              # 只要无水印直链
python C:\快存\douyin_dl.py <链接> --deep --cover              # HTTP 成功后用浏览器补齐切片视频/音乐
python C:\快存\douyin_dl.py -f C:\快存\dy_links.txt --json -o D:\dy

# B 站
python C:\快存\bili_dl.py "【女皇捡到了一只。。。-哔哩哔哩】 https://b23.tv/yNuYi7s" --cover
python C:\快存\bili_dl.py <链接> --no-download                # 看全部流（含备用域名）
python C:\快存\bili_dl.py BV1ziSWz6EbG --all-part --sessdata "SESSDATA=..."   # 登录态解锁 1080P/1080P60
```

## 实测结论

**抖音** `7723091404445425043`（图文 2 张 + 60s 切片 + 原声）
- `iteminfo` 返回 `encrypt_data_miss`、`aweme/v1/web/aweme/detail` 返回 403 `Blocked by ArgusSecurityPlugin`，所以脚本走：短链 302 → `iesdouyin` 分享页 `window._ROUTER_DATA`；失败就用本机 Edge/Chrome `--headless=new --dump-dom` 渲染 `www.douyin.com/note|video/ID`，从 React Flight 状态 `self.__pace_f` 里按 `awemeId` 定位窗口取素材 —— 全程不需要签名。
- 图文无水印取 `images[].urlList` 的 `~tplv-dy-aweme-images:q75.*`，排除 `~tplv-dy-water-v2:`；视频 `playwm→play` 或直接用 `aweme/v1/play`。
- 产物：1920×1088 + 3840×2160 原图、1.35MB mp4、632KB mp3，`meta.json` 带标题/作者/时间/点赞评论转发收藏。

**B 站** `BV1ziSWz6EbG`（女皇捡到了一只。。。 / UP 龙武仙 / 142s）
- 裸请求 `api.bilibili.com` 会 412，需先 `/x/frontend/finger/spi` 拿 `buvid3/buvid4/b_nut`；下载必须带 `Referer: https://www.bilibili.com/` + 浏览器 UA，否则 403。
- 未登录 `nav` 虽返回 `-101`，但 `data.wbi_img` 仍有密钥；脚本按 64 位 `MIXIN_KEY_ENC_TAB` 混淆 → 32 位 key → 参数排序去 `!'()*` → md5 得 `w_rid`。
- 未登录时 DASH 只给 480P，而 `fnval=1` 的合并流给 720P，脚本两条都探、取高的，且单文件不需要 ffmpeg；登录后（带 SESSDATA）走 `--prefer-dash` 拿 1080P/1080P60/高码率，有 ffmpeg 就自动合并。
- 产物：`P1_女皇捡到了一只。。。.mp4` 27.2MB（时长 141.27s，avc1+mp4a）、`cover.jpg` 2560×1440。

## 注意

- 两边直链都带签名有效期（抖音 `x-expires` 约 30 天，B 站 `deadline` 数小时），过期重跑即可。
- 抖音浏览器链路找不到浏览器时：`set DOUYIN_BROWSER=C:\Program Files (x86)\Microsoft\Edge\Application\msedge.exe`。
- 文件名会自动去话题符和非法字符；重复跑默认跳过已下载，`--overwrite` 强制覆盖。
- B 站脚本对未登录只到 720P；抖音的封面若与首图同素材会自动去重。

## 动图（实况照片 / live photo）

抖音"动图"贴本质是图文贴的一种：`images[]` 里每张图对象带一个 `"video":{...}` 子对象，即该图的动图
小视频（2~4 秒、几百 KB，含 `width/height/duration/dataSize`）。处理规则：

- 该字段**只在浏览器渲染状态里有**，HTTP 分享页 `_ROUTER_DATA` 的 images 只有静图 → `auto` 模式解析到图文贴时
  会自动再跑一次浏览器补全；`--no-live` 可关掉动图与这次补全。
- 每张图产出一个 `…_image_XX_live.mp4`（取 `images[X].video.playApi`，即 `www.douyin.com/aweme/v1/play/?file_id=…`），
  字节数与接口 `dataSize` **完全一致**（原片、无滚动水印、未重编码）；静图另存 `…_image_XX.jpeg/.webp`。
- 实测 `7723282174866372195`（伊蕾娜动图分享，作者 𝒮𝓉𝒶𝓇ℒ𝒾𝓃ℊ，9 张）→ 9 静图 + 9 动图，
  分辨率 1280×720 / 1080×720 / 720×1280，2.5~4.2s，268KB~1.17MB，样例见 `samples\douyin_out\7723282174866372195\`。
- 顺带修的坑：图文贴里 `aweme.video` 常是 BGM 伪装（`douyinstatic.com/…ve-2774…`），旧逻辑会当成视频下出一个
  0 字节 mp4；现在 `_is_music_url()` 统一过滤，且 `download()` 拿到 0 字节直接判失败重试而不是留空文件。

```powershell
# 动图贴：一条命令拿到 静图 + 动图 + （有则）原声
python C:\快存\原版脚本\douyin_dl.py "8.20 伊蕾娜动图分享… https://v.douyin.com/voFDM_mLpp4/ 复制此链接…" --img-ext jpeg
python C:\快存\原版脚本\douyin_dl.py <动图链接> --no-download          # 只看静图/动图直链
python C:\快存\原版脚本\douyin_dl.py -f C:\快存\dy_links.txt --img-ext jpeg   # 批量动图贴
```

