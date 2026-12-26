#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
抖音（Douyin）图文 / 视频 无水印解析下载脚本  —— 纯标准库，零依赖
============================================================

支持输入：
  * 分享文案（直接粘贴 App 里复制的那一整段，含 https://v.douyin.com/xxxx/ 短链）
  * v.douyin.com 短链 / www.douyin.com/video/ID / /note/ID / www.iesdouyin.com/share/{video,slides}/ID
  * 纯 aweme_id（19 位数字）
  -f/--file 批量（一行一条）

解析链路（自动降级）：
  1) HTTP 直连：短链 302 → 取 id → 抓 iesdouyin 分享页 SSR(`window._ROUTER_DATA`) → 兜底
     /web/api/v2/aweme/iteminfo/ 与 /web/api/v2/aweme/slidesinfo/
  2) 浏览器渲染兜底（本机 Edge/Chrome headless --dump-dom）：分享页会跳到 www.douyin.com，
     页面 React Flight 状态里带完整 aweme detail（images.urlList / video.playApi / desc / nickname）
     这条链路不需要 a_bogus / X-Bogus 签名，最稳。

无水印规则：
  * 视频：playwm → play，或直接用 aweme/v1/play 的 playApi（本身就是无水印流）
  * 图文：取 images[].urlList（`~tplv-dy-aweme-images:q75.*`），主动排除 `dy-water` 水印图；
          可用 --img-ext 换 webp / jpeg
  * 动图（实况照片 / live photo）：图文贴每张图对象里带 `"video":{...}`，就是该图的动图小视频
          （一般 2~4 秒、几百 KB）。它只在浏览器渲染状态里有，HTTP 分享页没有 → auto 模式会自动
          再跑一次浏览器补全；动图存成 `…_image_01_live.mp4`（原片，无滚动水印），静图照常保存。
          `--no-live` 可关掉动图与浏览器补全。

用法示例：
  python douyin_dl.py "5.89 圣诞到了… https://v.douyin.com/wa2_n_sQ_Jk/ 复制此链接…"
  python douyin_dl.py https://v.douyin.com/wa2_n_sQ_Jk/ --out ./out
  python douyin_dl.py -f links.txt --no-download --json
  python douyin_dl.py 7723091404445425043 --music --img-ext jpeg
  python douyin_dl.py <链接> --deep --music   # HTTP 成功后用浏览器补全切片视频/音乐/封面
  python douyin_dl.py "<动图贴链接>" --img-ext jpeg   # 图文自动带下 image_XX_live.mp4 动图
"""

from __future__ import annotations

import argparse
import html
import json
import os
import re
import shutil
import subprocess
import sys
import tempfile
import time
import urllib.error
import urllib.parse
import urllib.request
import uuid
from dataclasses import dataclass, field
from typing import Any, Iterable

UA_DESKTOP = ("Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
              "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36")
UA_MOBILE = ("Mozilla/5.0 (iPhone; CPU iPhone OS 17_0 like Mac OS X) AppleWebKit/605.1.15 "
             "(KHTML, like Gecko) Version/17.0 Mobile/15E148 Safari/604.1")
ID_RE = re.compile(r"\b(7\d{18}|\d{19})\b")
URL_RE = re.compile(r"https?://[^\s'\"<>，。；！？、）（]+", re.I)
BROWSER_CANDIDATES = [
    r"C:\Program Files (x86)\Microsoft\Edge\Application\msedge.exe",
    r"C:\Program Files\Microsoft\Edge\Application\msedge.exe",
    r"C:\Program Files\Google\Chrome\Application\chrome.exe",
    r"C:\Program Files (x86)\Google\Chrome\Application\chrome.exe",
]


# ----------------------------------------------------------------------------- infra
def log(msg: str, quiet: bool = False) -> None:
    if not quiet:
        print(msg, flush=True)


def http_get(url: str, *, headers: dict[str, str] | None = None, timeout: int = 25,
             cookies: str = "", binary: bool = False, max_redirects: int = 10):
    """返回 (status, body_bytes, final_url, resp_headers)。binary=False 时 body 为文本。"""
    hdrs = {
        "User-Agent": headers.get("User-Agent", UA_MOBILE) if headers else UA_MOBILE,
        "Accept": "*/*",
        "Accept-Language": "zh-CN,zh;q=0.9",
    }
    if headers:
        hdrs.update(headers)
    if cookies:
        hdrs["Cookie"] = cookies

    class _NoRedirect(urllib.request.HTTPRedirectHandler):
        def redirect_request(self, req, fp, code, msg, h, newurl):  # noqa: N802
            return None

    opener = urllib.request.build_opener()
    if max_redirects == 0:
        opener = urllib.request.build_opener(_NoRedirect())

    cur, via = url, 0
    last = None
    while True:
        req = urllib.request.Request(cur, headers=hdrs)
        try:
            resp = opener.open(req, timeout=timeout)
        except urllib.error.HTTPError as e:
            if e.code in (301, 302, 303, 307, 308) and via < max_redirects:
                loc = e.headers.get("Location")
                if loc:
                    cur = urllib.parse.urljoin(cur, loc)
                    via += 1
                    last = (e.code, b"", cur, dict(e.headers))
                    continue
            body = e.read() if hasattr(e, "read") else b""
            return e.code, (body if binary else body.decode("utf-8", "replace")), cur, dict(e.headers or {})
        except Exception as e:  # noqa: BLE001
            return -1, (b"" if binary else f"ERR {e}"), cur, {}
        data = resp.read()
        return resp.status, (data if binary else data.decode("utf-8", "replace")), resp.geturl(), dict(resp.headers)


def sane_name(text: str, limit: int = 60) -> str:
    text = re.sub(r"[#＠@]\S*", "", text or "")
    text = re.sub(r"\s+", " ", text).strip()
    text = re.sub(r'[\\/:*?"<>|\r\n\t]+', "_", text)
    text = text.strip(" ._")
    return (text[:limit] or "douyin")


def find_browser() -> str | None:
    env = os.environ.get("DOUYIN_BROWSER") or os.environ.get("CHROME_PATH")
    if env and os.path.exists(env):
        return env
    for name in ("msedge.exe", "chrome.exe", "chromium.exe"):
        p = shutil.which(name)
        if p:
            return p
    for p in BROWSER_CANDIDATES:
        if os.path.exists(p):
            return p
    for name in ("microsoft-edge", "google-chrome", "chromium", "chromium-browser"):
        p = shutil.which(name)
        if p:
            return p
    return None


def browser_dump_dom(url: str, *, timeout: int = 75, virtual_ms: int = 15000,
                     headless: str = "new", dump_path: str | None = None) -> str:
    """用本机 Edge/Chrome 渲染页面后 dump DOM（拿到签名接口的结果）。"""
    exe = find_browser()
    if not exe:
        raise RuntimeError("找不到 Edge/Chrome，可设 DOUYIN_BROWSER=浏览器可执行文件路径")
    profile = os.path.join(tempfile.gettempdir(), "dy_profile_" + uuid.uuid4().hex[:8])
    args = [exe, f"--headless={headless}" if headless else "--headless",
            "--disable-gpu", "--no-first-run", "--no-default-browser-check",
            "--disable-background-networking", "--mute-audio",
            f"--user-data-dir={profile}",
            f"--virtual-time-budget={virtual_ms}",
            "--timeout=" + str(timeout * 1000),
            "--dump-dom", url]
    try:
        proc = subprocess.run(args, capture_output=True, timeout=timeout, creationflags=getattr(
            subprocess, "CREATE_NO_WINDOW", 0))
        dom = proc.stdout.decode("utf-8", "replace") or proc.stderr.decode("utf-8", "replace")
    finally:
        shutil.rmtree(profile, ignore_errors=True)
    if dump_path:
        try:
            with open(dump_path, "w", encoding="utf-8") as f:
                f.write(dom)
        except OSError:
            pass
    if len(dom) < 2000:
        raise RuntimeError(f"浏览器渲染结果为空（{len(dom)} bytes）")
    return dom


# ----------------------------------------------------------------------------- id / url
def extract_url(raw: str) -> str | None:
    m = URL_RE.search(raw or "")
    return m.group(0) if m else None


def extract_id(text: str) -> str | None:
    m = re.search(r"/(?:share/)?(?:video|slides|note|pic|ugc|aweme)/(?:modal/)?(\d{15,20})", text or "")
    if m:
        return m.group(1)
    m = re.search(r"[?&](?:modal_id|aweme_id|item_id|vid|group_id)=(\d{15,20})", text or "")
    if m:
        return m.group(1)
    m = ID_RE.search(text or "")
    return m.group(1) if m else None


def resolve_short(url: str) -> tuple[str, str, dict[str, str]]:
    """短链 → 真实分享地址 + aweme_id + cookie（ttwid 等）"""
    status, body, final, hdrs = http_get(url, max_redirects=0)
    loc = hdrs.get("Location") or ""
    if status in (301, 302, 303, 307, 308) and loc:
        real = urllib.parse.urljoin(url, loc)
    else:
        real = final or url
    cookies = {}
    for k, v in (hdrs.items() if hdrs else []):
        if k.lower() == "set-cookie":
            part = v.split(";")[0]
            if "=" in part:
                n, val = part.split("=", 1)
                cookies[n.strip()] = val.strip()
    return real, (extract_id(real) or extract_id(url) or ""), cookies


def share_urls(aweme_id: str) -> list[str]:
    out = []
    for kind in ("slides", "video"):
        out.append(f"https://www.iesdouyin.com/share/{kind}/{aweme_id}/?from_ssr=1&aid=1128")
    out.append(f"https://www.douyin.com/note/{aweme_id}")
    out.append(f"https://www.douyin.com/video/{aweme_id}")
    return out


# ----------------------------------------------------------------------------- parsing helpers
def _unescape_state(doc: str) -> str:
    """把 React Flight / JSON 里被转义的引号、& 还原，便于正则扫描。"""
    doc = doc.replace('\\"', '"').replace("\\u0026", "&").replace("\\/", "/")
    return doc


def _scan_balanced(text: str, start: int, o: str, c: str) -> int:
    """从 start（指向 o）扫描到匹配的 c，返回结束下标；失败返回 -1。"""
    depth, in_str, esc = 0, False, False
    for i in range(start, len(text)):
        ch = text[i]
        if in_str:
            if esc:
                esc = False
            elif ch == "\\":
                esc = True
            elif ch == '"':
                in_str = False
            continue
        if ch == '"':
            in_str = True
        elif ch == o:
            depth += 1
        elif ch == c:
            depth -= 1
            if depth == 0:
                return i
    return -1


def _json_strings(blob: str) -> list[str]:
    return re.findall(r'"((?:https?:(?:\\/|/)|https?://)[^"]+)"', blob) or \
        re.findall(r'"([^"]*(?:https?://|//)[^"]+)"', blob)


def _clean_url(u: str) -> str:
    u = html.unescape(u).replace("\\u0026", "&").replace("\\/", "/").strip()
    return re.sub(r"[\\]+$", "", u)


def _pick_images(doc: str, window: tuple[int, int]) -> list[tuple[list[str], str]]:
    """返回 [(无水印 url 组, 该图的动图/实况视频对象原文), ...]（按图顺序）。
    动图（实况照片 / live photo）的每一张图对象里带一个 "video":{...} 子对象。
    """
    lo, hi = window
    groups: list[tuple[list[str], str]] = []
    pos = lo
    while True:
        i = doc.find('"images":[', pos, hi)
        if i < 0:
            break
        end = _scan_balanced(doc, i + len('"images":'), "[", "]")
        if end < 0:
            break
        arr = doc[i:end + 1]
        # 逐个 image 对象
        ipos = 0
        while True:
            j = arr.find('{"', ipos)
            if j < 0:
                break
            je = _scan_balanced(arr, j, "{", "}")
            if je < 0:
                break
            obj = arr[j:je + 1]
            clean = obj.replace('\\"', '"')
            m = re.search(r'"urlList":\[', clean)
            urls: list[str] = []
            if m:
                e = _scan_balanced(clean, m.end() - 1, "[", "]")
                if e > 0:
                    urls = [_clean_url(x) for x in re.findall(r'"([^"]+)"', clean[m.end():e + 1])]
            if not urls:
                m2 = re.search(r'"url_list":\[', clean)
                if m2:
                    e = _scan_balanced(clean, m2.end() - 1, "[", "]")
                    if e > 0:
                        urls = [_clean_url(x) for x in re.findall(r'"([^"]+)"', clean[m2.end():e + 1])]
            # 排除水印图（dy-water / water-v2），只留原图模板
            good = [u for u in urls if u.startswith("http") and "water" not in u]
            # 该图是否带动图视频对象
            vblob = ""
            vi = clean.find('"video":{')
            if vi >= 0:
                ve = _scan_balanced(clean, vi + len('"video":'), "{", "}")
                if ve > 0:
                    vblob = clean[vi + len('"video":'):ve + 1]
            groups.append((good or [u for u in urls if u.startswith("http")], vblob))
            ipos = je + 1
        pos = end + 1
    # 去重（同一张图可能在多个 store 里重复）
    uniq: list[tuple[list[str], str]] = []
    seen: set[str] = set()
    for g, vb in groups:
        key = g[0] if g else ""
        if key and key not in seen:
            seen.add(key)
            uniq.append((g, vb))
    return uniq


def _pick_videos(doc: str, window: tuple[int, int]) -> list[str]:
    lo, hi = window
    vids: list[str] = []
    # 1) playApi（www.douyin.com/aweme/v1/play/…，无水印）
    for m in re.finditer(r'"playApi":"([^"]+)"', doc[lo:hi]):
        u = _clean_url(m.group(1))
        if u.startswith("http"):
            vids.append(u)
    # 2) video.play_addr / playAddr 里的直链
    for key in ('"play_addr":', '"playAddr":', '"playAddrH265":', '"bitRateList":'):
        pos = lo
        while True:
            i = doc.find(key, pos, hi)
            if i < 0:
                break
            end = _scan_balanced(doc, i + len(key), "{" if doc[i + len(key)] == "{" else "[",
                                 "}" if doc[i + len(key)] == "{" else "]")
            if end < 0:
                pos = i + len(key)
                continue
            blob = doc[i:end + 1]
            if "ies-music" in blob or "music" in blob[:40]:
                pos = end + 1
                continue
            for m in re.finditer(r'"(?:url_list|urlList|src|play_url|uri)":"([^"]+)"', blob):
                u = _clean_url(m.group(1))
                if u.startswith("//"):
                    u = "https:" + u
                if u.startswith("http") and "music" not in u:
                    if "playwm" in u:
                        u = u.replace("playwm", "play")
                    vids.append(u)
            pos = end + 1
    uniq, seen = [], set()
    for v in vids:
        k = re.sub(r"[?&](x-expires|x-signature|signature|us|dy_q|l|rc)=[^&]*", "", v)
        if k not in seen:
            seen.add(k)
            uniq.append(v)
    return uniq


def _pick_str(doc: str, key: str, window: tuple[int, int]) -> str:
    lo, hi = window
    pat = re.compile(r'"%s":"((?:[^"\\]|\\.)*)"' % re.escape(key))
    for m in pat.finditer(doc, lo, hi):
        s = m.group(1)
        if not s or s == "$undefined":
            continue
        s = s.replace("\\n", " ").replace('\\"', '"').replace("\\u0026", "&").replace("\\/", "/")
        s = html.unescape(s).strip()
        if s:
            return s
    return ""


def _aweme_window(doc: str, aweme_id: str) -> tuple[int, int]:
    anchors = []
    for pat in (f'"awemeId":"{aweme_id}"', f'"aweme_id":"{aweme_id}"', f'"groupId":"{aweme_id}"'):
        anchors += [m.start() for m in re.finditer(re.escape(pat), doc)]
    if not anchors:
        for pat in (f'"id":"{aweme_id}"', f'/video/{aweme_id}', f'/note/{aweme_id}'):
            i = doc.find(pat)
            if i >= 0:
                anchors.append(i)
    if anchors:
        lo = max(0, min(anchors) - 2000)
        return lo, min(len(doc), lo + 400_000)
    return 0, len(doc)


def parse_router_data(page: str) -> dict[str, Any] | None:
    """iesdouyin 分享页 SSR: window._ROUTER_DATA = {...}"""
    m = re.search(r"window\._ROUTER_DATA\s*=\s*(\{.*?\})\s*</script>", page, re.S)
    if not m:
        return None
    try:
        return json.loads(m.group(1))
    except json.JSONDecodeError:
        return None


@dataclass
class Media:
    kind: str                 # video | image | live | cover | music
    url: str
    index: int = 0
    variants: list[str] = field(default_factory=list)
    duration_ms: int = 0
    width: int = 0
    height: int = 0
    size: int = 0


@dataclass
class Post:
    aweme_id: str = ""
    type: str = ""            # video | images
    desc: str = ""
    author: str = ""
    sec_uid: str = ""
    create_time: str = ""
    stats: dict[str, str] = field(default_factory=dict)
    medias: list[Media] = field(default_factory=list)
    source: str = ""          # http-ssr / http-api / browser

    def as_dict(self) -> dict[str, Any]:
        d = {k: v for k, v in self.__dict__.items() if k != "medias"}
        d["medias"] = [{"kind": m.kind, "index": m.index, "url": m.url} for m in self.medias]
        return d


# ----------------------------------------------------------------------------- path 1: HTTP
def try_http(aweme_id: str, cookies: dict[str, str]) -> Post | None:
    cookie = "; ".join(f"{k}={v}" for k, v in cookies.items())
    # 1a. SSR 分享页
    for url in share_urls(aweme_id)[:2]:
        status, page, final, _ = http_get(url, headers={"User-Agent": UA_MOBILE,
                                                       "Referer": "https://www.douyin.com/"}, cookies=cookie)
        if status != 200:
            continue
        rd = parse_router_data(page)
        if rd:
            p = post_from_router(aweme_id, rd)
            if p and (p.medias or p.desc):
                p.source = "http-ssr"
                return p

    # 1b. 老接口
    for path, params in (
        ("/web/api/v2/aweme/iteminfo/", {"item_ids": aweme_id, "aid": "1128"}),
        ("/web/api/v2/aweme/slidesinfo/", {"aweme_ids": aweme_id, "aid": "1128",
                                           "aweme_type": "68", "request_source": "200"}),
    ):
        qs = urllib.parse.urlencode(params)
        status, body, _, _ = http_get(f"https://www.iesdouyin.com{path}?{qs}",
                                      headers={"Referer": "https://www.iesdouyin.com/"}, cookies=cookie)
        if status != 200:
            continue
        try:
            data = json.loads(body)
        except json.JSONDecodeError:
            continue
        details = data.get("item_list") or data.get("aweme_details") or []
        if not details:
            continue
        p = post_from_aweme(aweme_id, details[0])
        if p.medias or p.desc:
            p.source = "http-api"
            return p
    return None


def _urls_of(obj: Any) -> list[str]:
    out = []
    if isinstance(obj, dict):
        for k in ("url_list", "urlList", "uris", "playApi", "play_addr"):
            v = obj.get(k)
            if isinstance(v, list):
                for u in v:
                    if isinstance(u, str) and u.startswith(("http", "//")):
                        out.append(_clean_url(u))
                    elif isinstance(u, dict):
                        out.extend(_urls_of(u))
            elif isinstance(v, str) and v.startswith("http"):
                out.append(_clean_url(v))
        for v in obj.values():
            if isinstance(v, (dict, list)):
                out.extend(_urls_of(v))
    elif isinstance(obj, list):
        for v in obj:
            out.extend(_urls_of(v))
    return out


def _int(v: Any) -> int:
    try:
        return int(v)
    except (TypeError, ValueError):
        return 0


def _is_music_url(u: str) -> bool:
    """BGM/原声伪装成 video 的地址：mp3、ies-music、douyinstatic、ve-2774 素材库。"""
    return any(x in u for x in (".mp3", "ies-music", "douyinstatic.com", "ve-2774"))


def _best_video_urls(video: Any) -> list[str]:
    """从 video 对象里按优先级取播放地址（兼容 snake_case 与 camelCase）；playwm 自动换 play。
    返回顺序：playApi/play_api（无水印流）→ play_addr/playAddr 直链 → 兜底扫描。"""
    if not isinstance(video, dict):
        return []
    out: list[str] = []
    uri = video.get("uri") or ""
    if isinstance(uri, str) and _is_music_url(uri):
        return []   # 图文贴的 aweme.video 可能是 BGM 伪装的，不是视频
    # 1) playApi（网页端 dx 原片流）
    for key in ("play_api", "playApi"):
        u = video.get(key)
        if isinstance(u, str) and u.startswith("http") and not _is_music_url(u):
            u = _clean_url(u)
            if u not in out:
                out.append(u)
    # 2) play_addr / playAddr 等各档地址
    for key in ("play_addr", "play_addr_h264", "play_addr_265", "download_addr",
                "playAddr", "playAddrH265", "downloadAddr"):
        blk = video.get(key)
        urls: list[str] = []
        if isinstance(blk, dict):
            urls = list(blk.get("url_list") or blk.get("urlList") or [])
            if blk.get("src"):
                urls.insert(0, blk["src"])
        elif isinstance(blk, list):
            for it in blk:
                if isinstance(it, str):
                    urls.append(it)
                elif isinstance(it, dict):
                    for kk in ("src", "url", "url_list", "urlList"):
                        vv = it.get(kk)
                        if isinstance(vv, list):
                            urls += [x for x in vv if isinstance(x, str)]
                        elif isinstance(vv, str):
                            urls.append(vv)
        for u in urls:
            if isinstance(u, str) and u.startswith(("http", "//")):
                if u.startswith("//"):
                    u = "https:" + u
                u = _clean_url(u)
                if _is_music_url(u):
                    continue
                u = u.replace("playwm", "play")
                if u not in out:
                    out.append(u)
    if not out:
        for u in _urls_of(video):
            if _is_music_url(u):
                continue
            if any(x in u for x in ("douyinvod", "/aweme/v1/play", "playwm", "/video/tos")):
                out.append(u.replace("playwm", "play"))
    return out


def _best_music_url(music: Any) -> str:
    if not isinstance(music, dict):
        return ""
    for key in ("play_url", "playUrl"):
        blk = music.get(key)
        if isinstance(blk, str) and blk.startswith("http"):
            return _clean_url(blk)
        if isinstance(blk, dict):
            for u in _urls_of(blk):
                if u.startswith("http"):
                    return u
    for u in _urls_of(music):
        if "music" in u or u.endswith(".mp3"):
            return u
    return ""


def post_from_aweme(aweme_id: str, aw: dict[str, Any]) -> Post:
    p = Post(aweme_id=str(aw.get("aweme_id") or aweme_id))
    p.desc = (aw.get("desc") or "").strip()
    auth = aw.get("author") or {}
    p.author = auth.get("nickname") or auth.get("unique_id") or ""
    p.sec_uid = auth.get("sec_uid") or ""
    ct = aw.get("create_time")
    if isinstance(ct, int) and ct > 0:
        p.create_time = time.strftime("%Y-%m-%d %H:%M:%S", time.localtime(ct))
    st = aw.get("statistics") or {}
    p.stats = {k: str(v) for k, v in st.items() if k in
               ("digg_count", "comment_count", "share_count", "collect_count", "play_count")}
    imgs = aw.get("images") or []
    if imgs:
        p.type = "images"
        for i, im in enumerate(imgs, 1):
            urls = _urls_of(im)
            good = [u for u in urls if "water" not in u and (
                "douyinpic" in u or "byteimg" in u or any(
                    x in u for x in (".jpeg", ".jpg", ".webp", ".png", ".heic")))]
            if good:
                p.medias.append(Media("image", good[0], i, variants=good))
            # 动图 / 实况照片：每张图对象里带一个 video 子对象
            lv_obj = im.get("video") if isinstance(im, dict) else None
            if isinstance(lv_obj, dict) and lv_obj:
                lv = _best_video_urls(lv_obj)
                if lv:
                    p.medias.append(Media(
                        "live", lv[0], i, variants=lv,
                        duration_ms=_int(lv_obj.get("duration")),
                        width=_int(lv_obj.get("width")), height=_int(lv_obj.get("height")),
                        size=_int(lv_obj.get("data_size") or lv_obj.get("dataSize")
                                 or lv_obj.get("size"))))
        # 图文里附带的切片视频（视频+图文混合贴）；纯 BGM 伪 video 会被 _best_video_urls 过滤掉
        cu = _best_video_urls(aw.get("video") or {})
        if cu:
            p.medias.append(Media("video", cu[0], 1))
    else:
        p.type = "video"
        vid = aw.get("video") or {}
        vs = _best_video_urls(vid)
        if vs:
            p.medias.append(Media("video", vs[0], 1))
        cov = _urls_of(vid.get("cover") or vid.get("origin_cover") or {})
        if cov:
            p.medias.append(Media("cover", cov[0], 1))
    mu = _best_music_url(aw.get("music") or {})
    if not mu:
        vid = aw.get("video") or {}
        pa = vid.get("play_addr") if isinstance(vid, dict) else None
        uri = pa.get("uri") if isinstance(pa, dict) else ""
        if isinstance(uri, str) and (uri.endswith(".mp3") or "ies-music" in uri):
            mu = uri   # 图文贴的 aweme.video.play_addr.uri 就是 BGM 原声地址
    if mu:
        p.medias.append(Media("music", mu, 1))
    return p


def post_from_router(aweme_id: str, rd: dict[str, Any]) -> Post | None:
    loader = rd.get("loaderData") or {}
    for _, page in loader.items():
        if not isinstance(page, dict):
            continue
        aw = (page.get("aweme_detail") or (page.get("videoInfoRes") or {}).get("item_list", [{}])[0]
              if isinstance(page.get("videoInfoRes"), dict) else page.get("aweme_detail"))
        if isinstance(aw, dict) and aw.get("aweme_id"):
            return post_from_aweme(aweme_id, aw)
        for key in ("slides", "itemList", "list"):
            arr = page.get(key)
            if isinstance(arr, list) and arr and isinstance(arr[0], dict):
                return post_from_aweme(aweme_id, arr[0])
    return None


# ----------------------------------------------------------------------------- path 2: browser
def _vid_of(url: str) -> str:
    q = urllib.parse.parse_qs(urllib.parse.urlsplit(url).query)
    for k in ("video_id", "file_id"):
        v = q.get(k)
        if v:
            return v[0]
    return ""


def _live_from_blob(index: int, blob: str) -> "Media | None":
    """把 images[i].video 子对象原文转成 live 媒体。"""
    obj: Any = None
    try:
        obj = json.loads(blob)
    except Exception:  # noqa: BLE001
        obj = None
    if not isinstance(obj, dict):
        m = re.search(r'"playApi":"([^"]+)"', blob)
        if not m:
            return None
        obj = {"playApi": m.group(1),
               "duration": _int((re.search(r'"duration":(\d+)', blob) or [0, "0"])[1]),
               "width": _int((re.search(r'"width":(\d+)', blob) or [0, "0"])[1]),
               "height": _int((re.search(r'"height":(\d+)', blob) or [0, "0"])[1]),
               "dataSize": _int((re.search(r'"dataSize":(\d+)', blob) or [0, "0"])[1])}
    urls = _best_video_urls(obj)
    if not urls:
        return None
    return Media("live", urls[0], index, variants=urls,
                 duration_ms=_int(obj.get("duration")),
                 width=_int(obj.get("width")), height=_int(obj.get("height")),
                 size=_int(obj.get("dataSize") or obj.get("data_size") or obj.get("size")))


def try_browser(aweme_id: str, *, dump_path: str | None = None, timeout: int = 75) -> Post | None:
    last_err = ""
    for url in share_urls(aweme_id):
        try:
            dom = browser_dump_dom(url, timeout=timeout, dump_path=dump_path)
        except Exception as e:  # noqa: BLE001
            last_err = str(e)
            continue
        doc = _unescape_state(dom)
        if '"images":' not in doc and '"playApi":' not in doc and "douyinvod" not in doc:
            continue
        w = _aweme_window(doc, aweme_id)
        p = Post(aweme_id=aweme_id, source="browser")
        p.desc = _pick_str(doc, "desc", w)
        p.author = _pick_str(doc, "nickname", w)
        p.sec_uid = _pick_str(doc, "sec_uid", w) or _pick_str(doc, "secUid", w)
        m = re.search(r'"createTime":(\d{10})', doc[w[0]:w[1]])
        if m:
            p.create_time = time.strftime("%Y-%m-%d %H:%M:%S", time.localtime(int(m.group(1))))
        for key, lbl in (("diggCount", "digg_count"), ("commentCount", "comment_count"),
                         ("shareCount", "share_count"), ("collectCount", "collect_count"),
                         ("duration", "duration_ms")):
            mm = re.search(r'"%s":(\d+)' % key, doc[w[0]:w[1]])
            if mm:
                p.stats[lbl] = mm.group(1)
        img_groups = _pick_images(doc, w)
        vids = _pick_videos(doc, w)
        live_vals: set[str] = set()
        live_ids: set[str] = set()
        if img_groups:
            p.type = "images"
            for i, (g, vb) in enumerate(img_groups, 1):
                if g:
                    p.medias.append(Media("image", g[0], i, variants=list(g)))
                if vb:
                    lm = _live_from_blob(i, vb)
                    if lm:
                        p.medias.append(lm)
                        live_vals.update(lm.variants)
                        live_vals.add(lm.url)
                        for u in [lm.url] + lm.variants:
                            vid = _vid_of(u)
                            if vid:
                                live_ids.add(vid)
            # 切片视频：排除已经当动图收下的那几条
            for gv in vids:
                if gv in live_vals:
                    continue
                vid = _vid_of(gv)
                if vid and vid in live_ids:
                    continue
                if "/aweme/v1/play" in gv or "douyinvod" in gv or ".mp4" in gv:
                    p.medias.append(Media("video", gv, 1))
                    break
        else:
            p.type = "video"
            for v in vids:
                p.medias.append(Media("video", v, 1))
                break
        if not p.medias:  # 整篇再兜一次
            broad = (0, len(doc))
            for v in _pick_videos(doc, broad):
                p.medias.append(Media("video", v, 1))
                break
            for g, vb in _pick_images(doc, broad):
                if g:
                    p.type = "images"
                    p.medias.append(Media("image", g[0], len(p.medias) + 1))
                    lm = _live_from_blob(len(p.medias), vb) if vb else None
                    if lm:
                        p.medias.append(lm)
        # 封面 / 音乐
        cov = re.search(r'"cover":"((?:[^"\\]|\\.)+)"', doc[w[0]:w[1]])
        if cov:
            cu = _clean_url(cov.group(1))
            if cu.startswith("//"):
                cu = "https:" + cu
            if cu.startswith("http") and not any(x in cu for x in ("favicon", "logo")):
                p.medias.append(Media("cover", cu, 1))
        seg = doc[w[0]:w[1]]
        mu = ""
        m1 = re.search(r'"playUrl":"((?:[^"\\]|\\.)+)"', seg)
        m2 = re.search(r'"playUrl":\{"urlList":\["([^"]+)"', seg)
        if m1:
            mu = _clean_url(m1.group(1))
        elif m2:
            mu = _clean_url(m2.group(1))
        if mu.startswith("//"):
            mu = "https:" + mu
        if mu.startswith("http"):
            p.medias.append(Media("music", mu, 1))
        if p.medias:
            return p
    if last_err:
        log(f"[!] 浏览器渲染失败：{last_err}")
    return None


# ----------------------------------------------------------------------------- download
def pick_image_variant(m: "Media", ext: str) -> str:
    """签名和路径模板绑定，不能改后缀；只能在该图的 urlList 里挑同后缀的已签名地址。"""
    if ext == "keep":
        return m.url
    want = (".jpeg", ".jpg") if ext == "jpeg" else (".webp",)
    for u in m.variants:
        if "water" in u:
            continue
        if urllib.parse.urlsplit(u).path.lower().endswith(want):
            return u
    return m.url


def ext_for(url: str, kind: str) -> str:
    path = urllib.parse.urlsplit(url).path.lower()
    for e in (".mp4", ".webp", ".jpeg", ".jpg", ".png", ".mp3", ".m4a", ".mov", ".heic"):
        if path.endswith(e):
            return e
    if kind in ("video", "live"):
        return ".mp4"
    if kind == "music":
        return ".mp3"
    return ".jpg"


def download(url: str, dest: str, *, referer: str = "https://www.douyin.com/",
             cookie: str = "", retries: int = 3, timeout: int = 60, quiet: bool = False) -> int:
    hdrs = {"User-Agent": UA_DESKTOP, "Referer": referer, "Accept": "*/*"}
    if cookie:
        hdrs["Cookie"] = cookie
    tmp = dest + ".part"
    err = ""
    for attempt in range(1, retries + 1):
        try:
            req = urllib.request.Request(url, headers=hdrs)
            with urllib.request.urlopen(req, timeout=timeout) as r, open(tmp, "wb") as f:
                total = int(r.headers.get("Content-Length") or 0)
                got = 0
                while True:
                    chunk = r.read(1 << 16)
                    if not chunk:
                        break
                    f.write(chunk)
                    got += len(chunk)
                    if not quiet and total:
                        print(f"\r    {os.path.basename(dest)}  {got/1048576:.1f}/{total/1048576:.1f} MB",
                              end="", flush=True)
            if not quiet and total:
                print("\r" + " " * 60 + "\r", end="")
            if os.path.getsize(tmp) == 0:
                raise IOError("空响应（0 bytes）")
            os.replace(tmp, dest)
            return os.path.getsize(dest)
        except Exception as e:  # noqa: BLE001
            err = str(e)
            time.sleep(1.2 * attempt)
        finally:
            if os.path.exists(tmp):
                try:
                    os.remove(tmp)
                except OSError:
                    pass
    if os.path.exists(tmp):
        os.remove(tmp)
    log(f"[x] 下载失败 {url[:96]}… : {err}")
    return 0


# ----------------------------------------------------------------------------- orchestration
def resolve_target(raw: str) -> tuple[str, dict[str, str], str]:
    url = extract_url(raw) or ""
    cookies: dict[str, str] = {}
    real = url
    if url and re.search(r"v\.douyin\.com|iesdouyin\.com|douyin\.com", url, re.I):
        if "v.douyin.com" in url:
            real, aid, cookies = resolve_short(url)
        else:
            aid = extract_id(url) or ""
    else:
        aid = extract_id(raw) or ""
        real = url
    if not aid:
        raise SystemExit(f"[!] 没能从输入里解析出 aweme_id：{raw[:80]}")
    return aid, cookies, real


def handle(raw: str, args) -> Post:
    aweme_id, cookies, real = resolve_target(raw)
    log(f"[i] aweme_id = {aweme_id}", args.quiet)
    post: Post | None = None
    mode = args.render
    if mode in ("auto", "http"):
        try:
            post = try_http(aweme_id, cookies)
        except Exception as e:  # noqa: BLE001
            log(f"[!] HTTP 链路异常：{e}", args.quiet)
        if post is None and mode == "http":
            raise SystemExit("[!] HTTP 链路被风控（encrypt_data_miss / 403），改用 --render auto")
    if post is None and mode in ("auto", "browser"):
        log("[i] 走浏览器渲染链路（本机 Edge/Chrome，无需签名）…", args.quiet)
        post = try_browser(aweme_id, dump_path=args.dump_dom or None, timeout=args.browser_timeout)
    need_enrich = bool(getattr(args, "deep", False))
    # 图文贴的动图（images[].video）HTTP 分享页拿不到，auto 模式下自动补一次浏览器渲染
    if (post is not None and mode == "auto" and post.type == "images"
            and not getattr(args, "no_live", False) and post.source.startswith("http")):
        need_enrich = True
    if post is not None and need_enrich and post.source.startswith("http"):
        log("[i] 再用浏览器补全动图/切片视频/音乐/封面…", args.quiet)
        bp = try_browser(aweme_id, timeout=args.browser_timeout)
        if bp:
            have = {m.kind for m in post.medias}
            if "live" not in have:
                add = [m for m in bp.medias if m.kind == "live"]
                if add:
                    post.medias.extend(add)
            for kind in ("video", "music", "cover"):
                if kind not in have:
                    add = [m for m in bp.medias if m.kind == kind]
                    if add:
                        post.medias.extend(add[:2])
            if bp.desc and not post.desc:
                post.desc = bp.desc
            if bp.author and not post.author:
                post.author = bp.author
    if post is None:
        raise SystemExit("[!] 解析失败：可尝试 --render browser，或带登录 cookie：--cookie-file cookie.txt")
    post.aweme_id = post.aweme_id or aweme_id
    if post.desc or post.author:
        pass
    post.share_url = real  # type: ignore[attr-defined]
    return post


def save(post: Post, args, cookies: dict[str, str]) -> dict[str, Any]:
    if args.img_ext != "keep":
        for m in post.medias:
            if m.kind == "image":
                m.url = pick_image_variant(m, args.img_ext)
    base = os.path.join(args.out, post.aweme_id)
    os.makedirs(base, exist_ok=True)
    cookie = "; ".join(f"{k}={v}" for k, v in cookies.items()) or (args.cookie or "")
    title = sane_name(post.desc or (post.author or post.aweme_id))
    manifest: dict[str, Any] = {"aweme_id": post.aweme_id, "type": post.type, "desc": post.desc,
                                "author": post.author, "create_time": post.create_time,
                                "stats": post.stats, "resolver": post.source, "files": [],
                                "links": []}
    log(f"\n=== {post.aweme_id}  [{post.type}]  来源:{post.source}")
    log(f"标题: {post.desc or '(无)'}")
    log(f"作者: {post.author or '(未知)'}    时间: {post.create_time or '(未知)'}")
    if post.stats:
        log("数据: " + "  ".join(f"{k}={v}" for k, v in post.stats.items()))
    imgs = [m for m in post.medias if m.kind == "image"]
    vids = [m for m in post.medias if m.kind == "video"]
    lives = [m for m in post.medias if m.kind == "live"]
    covs = [m for m in post.medias if m.kind == "cover"]
    music = [m for m in post.medias if m.kind == "music"]
    def _obj_key(u: str) -> str:
        # 同一对象不同模板（~tplv-dy-aweme-images / ~noop / ~tplv-dy-water-v2）视为同一素材
        return urllib.parse.urlsplit(u).path.split("~")[0]

    _paths = {_obj_key(x.url) for x in post.medias if x.kind in ("image", "video")}
    covs = [c for c in covs if _obj_key(c.url) not in _paths]
    groups: list[tuple[str, list[Media]]] = []
    if imgs:
        groups.append(("image", imgs))
    if lives and not getattr(args, "no_live", False):
        groups.append(("live", lives))
    if vids:
        groups.append(("video", vids[:1 if not args.all_video else len(vids)]))
    if args.music and music:
        groups.append(("music", music[:1]))
    if args.cover and covs:
        groups.append(("cover", covs[:1]))

    for kind, items in groups:
        for n, m in enumerate(items, 1):
            if kind == "live":
                tag = f"image_{m.index:02d}_live"
            elif kind == "image" and len(items) > 1:
                tag = f"image_{n:02d}"
            else:
                tag = kind
            if m.url.startswith("//"):
                m.url = "https:" + m.url
            extra = {}
            if kind == "live":
                extra = {"index_in_post": m.index, "duration_ms": m.duration_ms,
                         "width": m.width, "height": m.height, "bytes": m.size}
            manifest["links"].append({"kind": kind, "index": n, "url": m.url, **extra})
            if args.no_download:
                log(f"  [{tag}] {m.url}")
                continue
            fname = f"{title}_{post.aweme_id}_{tag}{ext_for(m.url, kind)}"
            dest = os.path.join(base, fname)
            if os.path.exists(dest) and os.path.getsize(dest) > 0 and not args.overwrite:
                log(f"  = {tag} 已存在，跳过 -> {fname}")
                manifest["files"].append(dest)
                continue
            size = download(m.url, dest, cookie=cookie, quiet=args.quiet)
            if size:
                log(f"  + {tag} {size/1024:.0f} KB -> {dest}")
                manifest["files"].append(dest)
    with open(os.path.join(base, "meta.json"), "w", encoding="utf-8") as f:
        json.dump(manifest, f, ensure_ascii=False, indent=2)
    if args.json:
        print(json.dumps(manifest, ensure_ascii=False, indent=2))
    log(f"[✓] 完成：{base}" if manifest["files"] else f"[!] 无文件落地，链接见 {base}/meta.json")
    return manifest


def build_argp() -> argparse.Namespace:
    ap = argparse.ArgumentParser(description="抖音图文/视频无水印解析下载（纯标准库）",
                                 formatter_class=argparse.RawDescriptionHelpFormatter,
                                 epilog=__doc__.split("用法示例")[-1])
    ap.add_argument("inputs", nargs="*", help="分享文案 / 链接 / aweme_id")
    ap.add_argument("-f", "--file", help="批量：一行一条链接或文案")
    ap.add_argument("-o", "--out", default="./douyin_out", help="输出目录（默认 ./douyin_out）")
    ap.add_argument("--render", choices=["auto", "http", "browser"], default="auto")
    ap.add_argument("--no-download", action="store_true", help="只输出无水印直链，不下载")
    ap.add_argument("--img-ext", choices=["keep", "webp", "jpeg"], default="keep")
    ap.add_argument("--music", action="store_true", help="同时下载 BGM")
    ap.add_argument("--cover", action="store_true", help="同时下载封面")
    ap.add_argument("--deep", action="store_true",
                    help="HTTP 解析成功后再用浏览器补全缺失的动图/切片视频/音乐/封面（较慢）")
    ap.add_argument("--no-live", action="store_true",
                    help="不处理动图（图文贴的 images[].video 实况小视频），也不触发浏览器补全")
    ap.add_argument("--all-video", action="store_true", help="图文里的切片视频之外，所有清晰度都存")
    ap.add_argument("--overwrite", action="store_true")
    ap.add_argument("--browser-timeout", type=int, default=75)
    ap.add_argument("--dump-dom", help="调试：把浏览器渲染后的 DOM 存到此文件")
    ap.add_argument("--cookie", default="", help="额外 Cookie 串")
    ap.add_argument("--cookie-file", help="Netscape/原始 Cookie 文本文件（浏览器复制）")
    ap.add_argument("--json", action="store_true", help="打印结果 JSON")
    ap.add_argument("-q", "--quiet", action="store_true")
    return ap.parse_args()


def main() -> int:
    args = build_argp()
    raws: list[str] = list(args.inputs or [])
    if args.file:
        with open(args.file, encoding="utf-8", errors="replace") as f:
            raws += [ln.strip() for ln in f if ln.strip() and not ln.startswith("#")]
    if not raws:
        print(__doc__)
        return 2
    if args.cookie_file and os.path.exists(args.cookie_file):
        txt = open(args.cookie_file, encoding="utf-8", errors="replace").read()
        pairs = re.findall(r"^(?:[^\t\n]*\t){6}([^\t\n]+)\t(.+)$", txt, re.M)
        if pairs:
            args.cookie = "; ".join(f"{k}={v}" for k, v in pairs)
        elif "=" in txt:
            args.cookie = txt.strip().replace("\n", " ")
    results = []
    for raw in raws:
        try:
            post = handle(raw, args)
            aweme_id, cookies, _ = resolve_target(raw)
            results.append(save(post, args, {**cookies, "ttwid": cookies.get("ttwid", "")}))
        except SystemExit as e:
            print(f"[!] {e}")
        except KeyboardInterrupt:
            raise
        except Exception as e:  # noqa: BLE001
            print(f"[!] 处理失败 {raw[:60]}: {type(e).__name__}: {e}")
    if len(results) > 1:
        log(f"\n[✓] 批量完成：{len(results)}/{len(raws)} 条")
    return 0


if __name__ == "__main__":
    sys.exit(main())
