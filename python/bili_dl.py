#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
Bilibili 原片直链解析下载脚本（无水印 / 纯标准库 / 自带 WBI 签名）
================================================================

支持输入：
  * b23.tv 短链（App 分享出来的整段文案也行）
  * www.bilibili.com/video/BVxxxx  /  /video/av12345  / ?p=3 分P
  * BV / av 号本身
  * -f/--file 批量

关键点：
  1. /x/web-interface/view      → 标题、UP、分P、cid、封面、统计数据（免签）
  2. /x/player/wbi/playurl      → 需要 WBI 签名（img_key+sub_key → mixin table → md5 w_rid）
     fnval=4048 拿 DASH（视频流 + 音频流分离，可选最高清晰度）
     fnval=1    拿 durl（mp4 合并流，低清晰度兜底，无需二次合成）
  3. 播放直链必须带 UA + Referer=https://www.bilibili.com，否则 403 / 秒过期
  4. 未登录 Cookie 最高 360P/480P；要 1080P/60帧/杜比/8K 需带 SESSDATA
     → --sessdata SESSDATA=xxx / --cookie-file cookie.txt / --cookie "BUVID=..; SESSDATA=.."

用法示例：
  python bili_dl.py "【女皇捡到了一只。。。-哔哩哔哩】 https://b23.tv/yNuYi7s"
  python bili_dl.py https://b23.tv/yNuYi7s --no-download              # 只输出直链
  python bili_dl.py BV1ziSWz6EbG --all-part --quality 80 --cover
  python bili_dl.py <链接> --sessdata "SESSDATA=...; bili_jct=..."     # 解锁高清晰度
  python bili_dl.py -f bili_links.txt --json -o D:\\bili

依赖：只有 Python 3.9+；若系统有 ffmpeg 会自动合并 DASH 音视频，没有则分别保存 .m4s 并提示。
"""

from __future__ import annotations

import argparse
import hashlib
import json
import os
import re
import shutil
import subprocess
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
from dataclasses import dataclass, field
from typing import Any

UA = ("Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
      "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36")
REFERER = "https://www.bilibili.com/"
MIXIN_KEY_ENC_TAB = [46, 47, 18, 2, 53, 8, 23, 32, 15, 50, 10, 31, 58, 3, 45, 35, 27, 43, 5, 49, 33, 9,
                     42, 19, 29, 28, 14, 39, 12, 38, 41, 13, 37, 48, 7, 16, 24, 55, 40, 61, 26, 17, 0,
                     1, 60, 51, 30, 4, 22, 25, 54, 21, 56, 59, 6, 63, 57, 62, 11, 36, 20, 34, 44, 52]
QN_NAME = {6: "240P", 16: "360P", 32: "480P", 64: "720P", 74: "720P60", 80: "1080P",
           82: "1080P+", 100: "1080P4K", 112: "1080P高码率", 116: "1080P60", 120: "4K",
           125: "HDR", 126: "杜比视界", 127: "8K"}
URL_RE = re.compile(r"https?://[^\s'\"<>，。；！？、）（]+", re.I)


# ------------------------------------------------------------------ http
def req(url: str, *, headers: dict[str, str] | None = None, timeout: int = 25,
        follow: bool = True) -> tuple[int, bytes, str, dict[str, str]]:
    hdrs = {"User-Agent": UA, "Accept": "*/*", "Origin": "https://www.bilibili.com",
            "Referer": REFERER}
    if headers:
        hdrs.update(headers)

    class _NoRedirect(urllib.request.HTTPRedirectHandler):
        def redirect_request(self, *a, **k):
            return None

    opener = urllib.request.build_opener() if follow else urllib.request.build_opener(_NoRedirect())
    try:
        with opener.open(urllib.request.Request(url, headers=hdrs), timeout=timeout) as r:
            return r.status, r.read(), r.geturl(), dict(r.headers)
    except urllib.error.HTTPError as e:
        loc = e.headers.get("Location") or ""
        if not follow and e.code in (301, 302, 303, 307, 308) and loc:
            return e.code, b"", urllib.parse.urljoin(url, loc), dict(e.headers)
        return e.code, (e.read() if hasattr(e, "read") else b""), url, dict(e.headers or {})
    except Exception as e:  # noqa: BLE001
        return -1, str(e).encode(), url, {}


def get_json(url: str, cookie: str = "") -> dict[str, Any]:
    st, body, _, _ = req(url, headers={"Cookie": cookie} if cookie else None)
    try:
        return json.loads(body.decode("utf-8", "replace"))
    except json.JSONDecodeError:
        return {"code": st, "message": f"non-json ({st})", "data": None}


# ------------------------------------------------------------------ wbi
def _key_from(url: str) -> str:
    tail = url.rsplit("/", 1)[-1]
    return re.sub(r"\.[a-z0-9]+$", "", tail)


def mixin_key(img_key: str, sub_key: str) -> str:
    raw = img_key + sub_key
    return "".join(raw[i] for i in MIXIN_KEY_ENC_TAB if i < len(raw))[:32]


class Wbi:
    def __init__(self, cookie: str = ""):
        self.key = ""
        self.cookie = cookie
        self.refresh()

    def refresh(self) -> None:
        data = get_json("https://api.bilibili.com/x/web-interface/nav", self.cookie).get("data") or {}
        w = data.get("wbi_img") or data.get("wbi") or {}
        if w.get("img_url") and w.get("sub_url"):
            self.key = mixin_key(_key_from(w["img_url"]), _key_from(w["sub_url"]))

    def sign(self, params: dict[str, Any]) -> dict[str, Any]:
        clean = {k: v for k, v in params.items()}
        clean["wts"] = int(time.time())
        for k, v in list(clean.items()):
            if isinstance(v, str):
                clean[k] = re.sub(r"[!'()*]", "", v)
        query = urllib.parse.urlencode(sorted(clean.items()))
        clean["w_rid"] = hashlib.md5((query + self.key).encode()).hexdigest()
        return clean


# ------------------------------------------------------------------ id / meta
def parse_input(raw: str) -> tuple[str, int]:
    """返回 (bvid 或 aid, 起始分P)"""
    m = re.search(r"(BV[0-9A-Za-z]{10})", raw)
    page = 1
    pm = re.search(r"[?&]p=(\d+)", raw)
    if pm:
        page = int(pm.group(1))
    if m:
        return m.group(1), page
    m = re.search(r"(?:/video/|aid=|av)(\d{5,12})", raw, re.I)
    if m:
        return "av" + m.group(1), page
    if re.fullmatch(r"av?\d{5,12}", raw.strip(), re.I):
        s = raw.strip()
        return (s if s.lower().startswith("av") else "av" + s[2:]), page
    return "", page


def resolve(raw: str) -> tuple[str, int]:
    bv, page = parse_input(raw)
    if bv:
        return bv, page
    url = None
    m = URL_RE.search(raw or "")
    if m:
        url = m.group(0)
    elif raw.strip().startswith(("http", "//")):
        url = raw.strip()
    if not url:
        raise SystemExit(f"[!] 输入里没找到 BV/av 号或链接：{raw[:60]}")
    st, _, final, hdr = req(url, follow=False)
    loc = hdr.get("Location") or final
    if loc and loc != url:
        st2, _, final2, _ = req(loc, follow=False)
        loc = final2 if final2 and final2 != loc else loc
    bv, p2 = parse_input(loc)
    if not bv:
        raise SystemExit(f"[!] 短链解析后没拿到 BV 号：{loc[:120]}")
    return bv, page or p2


@dataclass
class Stream:
    kind: str          # video | audio | mp4
    qn: int
    width: int = 0
    height: int = 0
    codecs: str = ""
    bandwidth: int = 0
    fps: str = ""
    urls: list[str] = field(default_factory=list)
    size: int = 0

    @property
    def label(self) -> str:
        return f"{QN_NAME.get(self.qn, self.qn)}{' ' + self.codecs if self.codecs else ''}"


@dataclass
class Bili:
    bvid: str = ""
    aid: int = 0
    cid: int = 0
    title: str = ""
    up: str = ""
    up_mid: int = 0
    desc: str = ""
    duration: int = 0
    pubdate: str = ""
    pic: str = ""
    parts: list[dict[str, Any]] = field(default_factory=list)
    stats: dict[str, int] = field(default_factory=dict)
    streams: list[Stream] = field(default_factory=list)
    formats: list[int] = field(default_factory=list)


def bootstrap_cookie() -> str:
    """免登录拿 buvid3/buvid4/b_nut，否则 api.bilibili.com 直接 412 风控。"""
    j = get_json("https://api.bilibili.com/x/frontend/finger/spi")
    d = j.get("data") or {}
    parts = []
    if d.get("b_3"):
        parts.append(f"buvid3={d['b_3']}")
    if d.get("b_4"):
        parts.append(f"buvid4={d['b_4']}")
    parts.append(f"b_nut={int(time.time())}")
    return "; ".join(parts)


def fetch_meta(idq: str, cookie: str = "") -> Bili:
    q = f"bvid={idq}" if idq.startswith("BV") else f"aid={idq.lstrip('av')}"
    j = get_json(f"https://api.bilibili.com/x/web-interface/view?{q}", cookie)
    if j.get("code") != 0:
        raise SystemExit(f"[!] view 接口失败：code={j.get('code')} msg={j.get('message')}")
    d = j["data"]
    b = Bili(bvid=d.get("bvid", ""), aid=int(d.get("aid") or 0), cid=int(d.get("cid") or 0),
             title=d.get("title", ""), up=(d.get("owner") or {}).get("name", ""),
             up_mid=int((d.get("owner") or {}).get("mid") or 0), desc=(d.get("desc") or "").strip(),
             duration=int(d.get("duration") or 0), pic=d.get("pic") or "",
             parts=d.get("pages") or [])
    ts = int(d.get("pubdate") or 0)
    b.pubdate = time.strftime("%Y-%m-%d %H:%M:%S", time.localtime(ts)) if ts else ""
    st = d.get("stat") or {}
    b.stats = {k: int(st.get(k) or 0) for k in ("view", "danmaku", "reply", "favorite", "coin",
                                                "share", "like") if k in st}
    return b


def fetch_playurl(b: Bili, cid: int, wbi: Wbi, cookie: str, qn: int = 127,
                  fnval: int = 4048) -> dict[str, Any]:
    params = {"bvid": b.bvid, "cid": cid, "qn": qn, "fnval": fnval, "fnver": 0, "fourk": 1,
              "platform": "web", "high_quality": 1, "voice_balance": 1}
    for _ in range(2):
        signed = wbi.sign(params)
        url = "https://api.bilibili.com/x/player/wbi/playurl?" + urllib.parse.urlencode(signed)
        j = get_json(url, cookie)
        if j.get("code") == 0:
            return j.get("data") or {}
        if j.get("code") == -799 or "wbi" in str(j.get("message", "")).lower():
            wbi.refresh()
            continue
        print(f"[!] playurl code={j.get('code')} msg={j.get('message')}")
        return {}
    return {}


def parse_streams(data: dict[str, Any]) -> list[Stream]:
    out: list[Stream] = []
    top_q = int(data.get("quality") or 0)
    dash = data.get("dash") or {}
    for v in dash.get("video") or []:
        if not isinstance(v, dict):
            continue
        urls = [v.get("baseUrl") or v.get("base_url") or ""] + list(v.get("backupUrl") or [])
        out.append(Stream("video", int(v.get("id") or 0), int(v.get("width") or 0),
                          int(v.get("height") or 0), str(v.get("codecs") or ""),
                          int(v.get("bandwidth") or 0), str(v.get("frameRate") or ""),
                          [u for u in urls if u], int(v.get("size") or 0)))
    for a in dash.get("audio") or []:
        if not isinstance(a, dict):
            continue
        urls = [a.get("baseUrl") or a.get("base_url") or ""] + list(a.get("backupUrl") or [])
        out.append(Stream("audio", int(a.get("id") or 0), codecs=str(a.get("codecs") or ""),
                          bandwidth=int(a.get("bandwidth") or 0), urls=[u for u in urls if u],
                          size=int(a.get("size") or 0)))
    for d in data.get("durl") or []:
        if not isinstance(d, dict):
            continue
        urls = [d.get("url") or ""] + list(d.get("backup_url") or [])
        out.append(Stream("mp4", top_q or int(d.get("quality") or 0),
                          urls=[u for u in urls if u], size=int(d.get("size") or 0),
                          codecs="mp4"))
    return out


# ------------------------------------------------------------------ download
def sane(text: str, limit: int = 60) -> str:
    t = re.sub(r"\s+", " ", text or "").strip()
    t = re.sub(r'[\\/:*?"<>|\r\n\t]+', "_", t)
    return (t[:limit] or "bilibili")


def dl(url: str, dest: str, *, cookie: str = "", referer: str = "", retries: int = 3,
       quiet: bool = False) -> int:
    hdr = {"User-Agent": UA, "Referer": referer or REFERER}
    if cookie:
        hdr["Cookie"] = cookie
    tmp = dest + ".part"
    err = ""
    for i in range(retries):
        try:
            with urllib.request.urlopen(urllib.request.Request(url, headers=hdr), timeout=90) as r, \
                    open(tmp, "wb") as f:
                total = int(r.headers.get("Content-Length") or 0)
                got = 0
                while True:
                    chunk = r.read(1 << 18)
                    if not chunk:
                        break
                    f.write(chunk)
                    got += len(chunk)
                    if not quiet and total:
                        print(f"\r    {os.path.basename(dest)[:40]}  {got/1048576:.1f}/{total/1048576:.1f} MB",
                              end="", flush=True)
            if not quiet:
                print("\r" + " " * 76 + "\r", end="")
            os.replace(tmp, dest)
            return os.path.getsize(dest)
        except Exception as e:  # noqa: BLE001
            err = f"{type(e).__name__}: {e}"
            time.sleep(1.5 * (i + 1))
    if os.path.exists(tmp):
        os.remove(tmp)
    print(f"\n[x] 下载失败：{err}\n    {url[:100]}")
    return 0


def ffmpeg() -> str | None:
    return shutil.which("ffmpeg") or shutil.which("ffmpeg.exe")


def merge(v: str, a: str, out: str, quiet: bool = False) -> bool:
    ff = ffmpeg()
    if not ff:
        return False
    p = subprocess.run([ff, "-y", "-loglevel", "error", "-i", v, "-i", a, "-c", "copy", out],
                       capture_output=True, creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0))
    if p.returncode != 0 and not quiet:
        print(f"[!] ffmpeg 合并失败：{p.stderr.decode('utf-8','replace')[:200]}")
        return False
    return os.path.exists(out) and os.path.getsize(out) > 0


# ------------------------------------------------------------------ orchestration
def pick(streams: list[Stream], kind: str) -> Stream | None:
    xs = [s for s in streams if s.kind == kind]
    if not xs:
        return None
    return max(xs, key=lambda s: (s.qn, s.bandwidth, s.size))


def handle(raw: str, args) -> dict[str, Any]:
    idq, start_page = resolve(raw)
    cookie = args.cookie or ""
    if args.sessdata:
        cookie = (cookie + "; " if cookie else "") + (
            args.sessdata if "=" in args.sessdata else f"SESSDATA={args.sessdata}")
    if "buvid3=" not in cookie:
        cookie = (cookie + "; " if cookie else "") + bootstrap_cookie()
    b = fetch_meta(idq, cookie)
    parts = b.parts or [{"cid": b.cid, "page": 1, "part": b.title}]
    want = list(range(len(parts))) if args.all_part else [
        min(max(start_page - 1, 0), len(parts) - 1)]
    wbi = Wbi(cookie)
    if not wbi.key:
        print("[!] 没拿到 WBI 密钥（nav 接口被风控），可加 --cookie-file cookie.txt")
    print(f"\n=== {b.bvid}  av{b.aid}")
    print(f"标题: {b.title}")
    print(f"UP : {b.up} (mid {b.up_mid})    发布: {b.pubdate}    时长: {b.duration}s")
    if b.stats:
        print("数据: " + "  ".join(f"{k}={v}" for k, v in b.stats.items()))
    print(f"分P: {len(parts)}" + (f"  (本次取 P{','.join(str(i+1) for i in want)})" if len(parts) > 1 else ""))
    manifest: dict[str, Any] = {"bvid": b.bvid, "aid": b.aid, "title": b.title, "up": b.up,
                                "pubdate": b.pubdate, "duration": b.duration, "stats": b.stats,
                                "pic": b.pic, "parts": [], "wbi_key": bool(wbi.key)}
    for idx in want:
        part = parts[idx]
        cid = int(part.get("cid") or b.cid)
        data = fetch_playurl(b, cid, wbi, cookie, qn=args.quality,
                             fnval=1 if args.durl else 4048)
        if not data:
            data = fetch_playurl(b, cid, wbi, cookie, qn=16, fnval=1)   # 兜底 mp4
        streams = parse_streams(data)
        b.formats = [int(x.get("quality") or 0) for x in (data.get("support_formats") or [])
                     if isinstance(x, dict)]
        v = pick(streams, "video")
        a = pick(streams, "audio")
        m4 = pick(streams, "mp4")
        # guest 账号的 DASH 只给到 480P，而 fnval=1 的合并 mp4 能给 720P：两条都探一下取高的
        if not args.durl and not args.prefer_dash:
            alt = fetch_playurl(b, cid, wbi, cookie, qn=args.quality, fnval=1)
            m4alt = pick(parse_streams(alt), "mp4")
            for x in alt.get("support_formats") or []:
                q = int(x.get("quality") or 0)
                if q and q not in b.formats:
                    b.formats.append(q)
            if m4alt and m4alt.urls and (not v or m4alt.qn > v.qn):
                m4 = m4alt
        use_mp4 = bool(m4 and m4.urls) and (not v or m4.qn >= v.qn)
        base = os.path.join(args.out, sane(f"{b.title}_{b.bvid}"))
        os.makedirs(base, exist_ok=True)
        tag = f"P{part.get('page', idx+1)}"
        rec = {"page": part.get("page", idx + 1), "part": part.get("part", ""), "cid": cid,
               "allow": data.get("result") if isinstance(data.get("result"), str) else "",
               "support_formats": sorted(b.formats), "video": [], "files": []}
        print(f"  [{tag}] {part.get('part','')}  cid={cid}")
        chosen = m4 if use_mp4 else v
        if chosen:
            print(f"       可选清晰度: " + (", ".join(
                QN_NAME.get(q, str(q)) for q in sorted(b.formats)) if b.formats else "(接口没给)"))
            print(f"       命中: {chosen.label}  {chosen.width}x{chosen.height}  "
                  f"{(chosen.size or 0)/1048576:.1f}MB  fps={chosen.fps or '-'}  codec={chosen.codecs}")
        for s in streams:
            print(f"       - {s.kind:5s} {s.label:12s} {s.width}x{s.height} "
                  f"{s.bandwidth//1000}kbps  {s.urls[0][:78]}…")
            rec["video"].append({"kind": s.kind, "qn": s.qn, "label": s.label,
                                 "wh": f"{s.width}x{s.height}", "size": s.size, "urls": s.urls})
        if use_mp4 and not any(x["kind"] == "mp4" for x in rec["video"]):
            rec["video"].append({"kind": "mp4", "qn": m4.qn, "label": m4.label,
                                 "wh": f"{m4.width}x{m4.height}", "size": m4.size,
                                 "urls": m4.urls})
        if args.no_download:
            manifest["parts"].append(rec)
            continue
        if use_mp4:
            dest = os.path.join(base, f"{tag}_{sane(part.get('part') or b.title, 40)}.mp4")
            n = dl(m4.urls[0], dest, cookie=cookie, quiet=args.quiet)
            if n:
                print(f"     + mp4 {n/1048576:.1f}MB -> {dest}")
                rec["files"].append(dest)
        elif v:
            vout = os.path.join(base, f"{tag}_video.m4s")
            aout = os.path.join(base, f"{tag}_audio.m4s")
            fv = dl(v.urls[0], vout, cookie=cookie, quiet=args.quiet)
            fa = dl(a.urls[0], aout, cookie=cookie, quiet=args.quiet) if (a and a.urls) else 0
            if fv and fa:
                final = os.path.join(base, f"{tag}_{sane(part.get('part') or b.title, 40)}.mp4")
                if merge(vout, aout, final, args.quiet):
                    print(f"     + 合并 {os.path.basename(final)} "
                          f"({os.path.getsize(final)/1048576:.1f}MB)")
                    rec["files"].append(final)
                    os.remove(vout)
                    os.remove(aout)
                else:
                    print("     ! 未找到 ffmpeg，音视频已分别保存")
                    rec["files"] += [vout, aout]
            elif fv:
                rec["files"].append(vout)
        if args.cover and b.pic:
            dest = os.path.join(base, "cover.jpg")
            n = dl(b.pic, dest, quiet=True)
            if n:
                print(f"     + cover {n/1024:.0f}KB -> {dest}")
                rec["files"].append(dest)
        if args.sub:
            subs = (data.get("subtitle") or {}).get("subtitles") or []
            for s in subs:
                u = s.get("subtitle_url") or ""
                if u.startswith("//"):
                    u = "https:" + u
                if not u:
                    continue
                st, body, _, _ = req(u, headers={"Cookie": cookie} if cookie else None)
                fp = os.path.join(base, f"{tag}_{s.get('lan', 'und')}.srt")
                try:
                    js = json.loads(body.decode("utf-8", "replace"))
                except json.JSONDecodeError:
                    continue
                lines = []
                for i, x in enumerate(js.get("body") or [], 1):
                    stp = time.strftime("%H:%M:%S", time.gmtime(float(x.get("from") or 0)))
                    ez = time.strftime("%H:%M:%S", time.gmtime(float(x.get("to") or 0)))
                    lines += [str(i), f"{stp.replace('.', ':')} --> {ez.replace('.', ':')}",
                              x.get("content", ""), ""]
                open(fp, "w", encoding="utf-8").write("\n".join(lines))
                print(f"     + 字幕 {s.get('lan_doc') or s.get('lan')} -> {fp}")
                rec["files"].append(fp)
            if not subs:
                print("     - 该视频没有 CC 字幕")
        manifest["parts"].append(rec)
    if args.json:
        print(json.dumps(manifest, ensure_ascii=False, indent=2))
    mdir = os.path.join(args.out, sane(f"{b.title}_{b.bvid}"))
    os.makedirs(mdir, exist_ok=True)
    with open(os.path.join(mdir, "meta.json"), "w", encoding="utf-8") as f:
        json.dump(manifest, f, ensure_ascii=False, indent=2)
    return manifest


def build_args() -> argparse.Namespace:
    ap = argparse.ArgumentParser(description="B站原片直链解析下载（WBI 签名，纯标准库）",
                                 formatter_class=argparse.RawDescriptionHelpFormatter,
                                 epilog=__doc__.split("用法示例")[-1])
    ap.add_argument("inputs", nargs="*", help="分享文案 / 链接 / BVxxx / av123")
    ap.add_argument("-f", "--file", help="批量文件，一行一条")
    ap.add_argument("-o", "--out", default="./bili_out")
    ap.add_argument("-q", "--quality", type=int, default=127, help="请求最高清晰度 qn（默认 127）")
    ap.add_argument("--all-part", action="store_true", help="下载全部分P")
    ap.add_argument("--durl", action="store_true", help="强制 mp4 合并流（fnval=1，不用 ffmpeg）")
    ap.add_argument("--prefer-dash", action="store_true",
                    help="不探 fnval=1 合并流，直接用 DASH 最高清晰度（登录后 1080P+ 走这条）")
    ap.add_argument("--no-download", action="store_true", help="只打印直链")
    ap.add_argument("--cover", action="store_true", help="下载封面原图")
    ap.add_argument("--sub", action="store_true", help="下载 CC 字幕为 srt")
    ap.add_argument("--cookie", default="", help="完整 Cookie 串（含 SESSDATA 才能高清晰度）")
    ap.add_argument("--sessdata", help="只给 SESSDATA 值")
    ap.add_argument("--cookie-file", help="浏览器导出的 cookie 文件（Netscape 或原始串）")
    ap.add_argument("--json", action="store_true")
    ap.add_argument("--quiet", action="store_true")
    return ap.parse_args()


def main() -> int:
    args = build_args()
    raws = list(args.inputs or [])
    if args.file:
        raws += [ln.strip() for ln in open(args.file, encoding="utf-8", errors="replace")
                 if ln.strip() and not ln.startswith("#")]
    if not raws:
        print(__doc__)
        return 2
    if args.cookie_file and os.path.exists(args.cookie_file):
        txt = open(args.cookie_file, encoding="utf-8", errors="replace").read()
        pairs = re.findall(r"^(?:[^\t\n]*\t){6}([^\t\n]+)\t(.+)$", txt, re.M)
        args.cookie = ("; ".join(f"{k}={v}" for k, v in pairs) if pairs else txt.strip().replace("\n", " "))
    ok = 0
    for raw in raws:
        try:
            handle(raw, args)
            ok += 1
        except SystemExit as e:
            print(f"[!] {e}")
        except KeyboardInterrupt:
            raise
        except Exception as e:  # noqa: BLE001
            print(f"[!] 失败 {raw[:50]} -> {type(e).__name__}: {e}")
    if len(raws) > 1:
        print(f"\n[✓] 批量完成 {ok}/{len(raws)}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
