"""
Grabber Backend — yt-dlp powered media resolver.

Exposes a small HTTP API used by the Grabber Android app to fetch
metadata and direct media URLs for YouTube, Instagram, TikTok, and
Pinterest. The Android app calls /info to get a quality list, then
either:
  (a) GETs the direct media URL itself and downloads via DownloadManager, or
  (b) GETs /download which streams the bytes through this server
      (slower but works behind tight CORS / device restrictions).

Endpoint:
  GET  /health                 -> liveness probe
  POST /info                   -> { url } -> metadata + direct URLs
  GET  /download?url=...&q=... -> streams the chosen quality
  GET  /proxy?url=...          -> proxies any direct media URL (CORS bypass)

Auth: optional bearer token via env GRABBER_API_KEY. If unset, the API
is open (don't deploy publicly without setting a key).

Run locally:
  pip install -r requirements.txt
  python app.py

Run with Docker:
  docker build -t grabber-backend .
  docker run -p 8080:8080 -e GRABBER_API_KEY=secret grabber-backend
"""
import os
import re
import json
import time
import logging
import secrets
import subprocess
import shutil
from pathlib import Path
from urllib.parse import urlparse, parse_qs
from functools import wraps
from flask import Flask, request, jsonify, Response, stream_with_context, abort

logging.basicConfig(level=logging.INFO, format="%(asctime)s %(levelname)s %(message)s")
log = logging.getLogger("grabber")

API_KEY = os.environ.get("GRABBER_API_KEY", "").strip()
ALLOW_NO_AUTH = os.environ.get("ALLOW_NO_AUTH", "1") == "1"
MAX_DURATION = int(os.environ.get("MAX_DURATION_SEC", "1800"))  # 30 min cap
YTDLP_BIN = os.environ.get("YTDLP_BIN", "yt-dlp")
COOKIES_FILE = os.environ.get("COOKIES_FILE", "")  # optional path to a cookies.txt

app = Flask(__name__)


def require_auth(f):
    @wraps(f)
    def wrapper(*a, **kw):
        if not API_KEY:
            if ALLOW_NO_AUTH:
                return f(*a, **kw)
            abort(401, "API key required")
        auth = request.headers.get("Authorization", "")
        if auth.startswith("Bearer "):
            token = auth[7:].strip()
        else:
            token = request.headers.get("X-Api-Key", "").strip() or request.args.get("key", "").strip()
        if not token or not secrets.compare_digest(token, API_KEY):
            abort(401, "Invalid API key")
        return f(*a, **kw)
    return wrapper


def detect_platform(url: str) -> str:
    u = url.lower()
    if "youtube.com" in u or "youtu.be" in u: return "yt"
    if "instagram.com" in u or "instagr.am" in u: return "ig"
    if "tiktok.com" in u: return "tt"
    if "pinterest.com" in u or "pin.it" in u: return "pin"
    if "twitter.com" in u or "x.com" in u: return "tw"
    if "reddit.com" in u: return "rd"
    if "vimeo.com" in u: return "vm"
    if "facebook.com" in u or "fb.watch" in u: return "fb"
    return "other"


def quality_label(fmt: dict) -> str:
    height = fmt.get("height") or 0
    ext = fmt.get("ext", "mp4")
    fps = fmt.get("fps")
    fps_str = f" {fps}fps" if fps and int(fps) > 30 else ""
    if height >= 2160: return f"4K · {ext}{fps_str}"
    if height >= 1440: return f"1440p · {ext}{fps_str}"
    if height >= 1080: return f"1080p · {ext}{fps_str}"
    if height >= 720:  return f"720p · {ext}{fps_str}"
    if height >= 480:  return f"480p · {ext}{fps_str}"
    if height >= 360:  return f"360p · {ext}{fps_str}"
    if height >= 240:  return f"240p · {ext}{fps_str}"
    if height >= 144:  return f"144p · {ext}{fps_str}"
    abr = fmt.get("abr") or fmt.get("tbr") or 0
    if fmt.get("vcodec") in (None, "none") and abr:
        return f"Ses · {int(abr)}kbps"
    return f"{height}p · {ext}" if height else ext


def filesize_human(n) -> str:
    if not n: return ""
    n = float(n)
    for unit in ("B", "KB", "MB", "GB", "TB"):
        if n < 1024: return f"{n:.1f} {unit}"
        n /= 1024
    return f"{n:.1f} PB"


def run_yt_dlp(args: list, timeout: int = 60) -> tuple[int, str, str]:
    """Run yt-dlp with given args, return (returncode, stdout, stderr)."""
    cmd = [YTDLP_BIN] + args
    if COOKIES_FILE and Path(COOKIES_FILE).exists():
        cmd += ["--cookies", COOKIES_FILE]
    log.info("exec: %s", " ".join(cmd))
    try:
        proc = subprocess.run(cmd, capture_output=True, text=True, timeout=timeout)
        return proc.returncode, proc.stdout, proc.stderr
    except subprocess.TimeoutExpired:
        return -1, "", "yt-dlp timeout"
    except FileNotFoundError:
        return -2, "", f"yt-dlp not found at '{YTDLP_BIN}'"


def yt_dlp_available() -> bool:
    return shutil.which(YTDLP_BIN) is not None


@app.route("/")
def index():
    return jsonify({
        "name": "Grabber Backend",
        "version": "1.0.0",
        "yt_dlp": yt_dlp_available(),
        "auth_required": bool(API_KEY),
    })


@app.route("/health")
def health():
    return jsonify({"ok": True, "ts": int(time.time()), "yt_dlp": yt_dlp_available()})


@app.route("/info", methods=["POST", "GET"])
@require_auth
def info():
    """
    Get metadata + direct media URLs.
    Body (POST JSON): { "url": "...", "platforms": ["yt","tt","ig","pin"] }
    Query (GET): ?url=...
    """
    if request.method == "GET":
        url = request.args.get("url", "").strip()
    else:
        data = request.get_json(silent=True) or {}
        url = (data.get("url") or "").strip()
    if not url:
        return jsonify({"error": "url required"}), 400
    if not (url.startswith("http://") or url.startswith("https://")):
        return jsonify({"error": "invalid url"}), 400

    platform = detect_platform(url)
    log.info("info request: platform=%s url=%s", platform, url)

    if not yt_dlp_available():
        return jsonify({
            "error": "yt-dlp not installed on server",
            "platform": platform,
            "hint": "set YTDLP_BIN or install via Dockerfile"
        }), 500

    # Get metadata + format list as JSON
    code, out, err = run_yt_dlp([
        "--no-warnings", "--no-playlist",
        "--dump-json", "--skip-download",
        "-f", "bv*+ba/b",
        url,
    ], timeout=90)

    if code != 0:
        log.warning("yt-dlp dump-json failed: %s", err.strip()[:500])
        return jsonify({"error": "yt-dlp failed", "detail": err.strip()[:1000]}), 502

    try:
        meta = json.loads(out)
    except json.JSONDecodeError as e:
        return jsonify({"error": "could not parse yt-dlp output", "detail": str(e)}), 502

    duration = int(meta.get("duration") or 0)
    if duration and duration > MAX_DURATION:
        return jsonify({"error": f"video too long ({duration}s > {MAX_DURATION}s cap)"}), 413

    # Fetch format list separately to keep response payload focused
    code2, out2, err2 = run_yt_dlp([
        "--no-warnings", "--no-playlist",
        "-F",  # list formats
        url,
    ], timeout=60)

    formats = []
    if code2 == 0:
        # Parse format table; yt-dlp -F output lines like:
        # 233       mp4     640x360    360p  |  408.28KiB   25 fps | video only
        # 18        mp4     640x360         |    9.55MiB        | 360p  (best)
        # Build a dictionary keyed by format_id with details
        for line in out2.splitlines():
            m = re.match(r"^\s*(\S+)\s+(\S+)\s+(\S+)\s+(.*?)\|", line)
            if not m: continue
            fid, ext, res, rest = m.groups()
            # Try to extract size from anywhere on the line
            size_m = re.search(r"(\d+(?:\.\d+)?)\s*(B|KiB|MiB|GiB|KB|MB|GB)\b", line)
            size = None
            if size_m:
                num, unit = float(size_m.group(1)), size_m.group(2)
                mul = {"B":1,"KiB":1024,"MiB":1024**2,"GiB":1024**3,
                       "KB":1000,"MB":1000**2,"GB":1000**3}[unit]
                size = int(num * mul)
            # Note (e.g. "video only", "audio only")
            note = (rest or "").strip()
            # Try to get height from "640x360" or "720p"
            height = None
            hm = re.search(r"(\d{2,4})p\b", line)
            if hm: height = int(hm.group(1))
            else:
                rm = re.search(r"\d{3,4}x(\d{3,4})", line)
                if rm: height = int(rm.group(1))
            formats.append({
                "format_id": fid,
                "ext": ext,
                "height": height,
                "size_bytes": size,
                "size_human": filesize_human(size) if size else "",
                "note": note,
            })

    # Also resolve direct URLs for the most useful formats (best video + best audio)
    # so the client can hand them straight to Android's DownloadManager.
    code3, out3, err3 = run_yt_dlp([
        "--no-warnings", "--no-playlist",
        "-g", "-f", "bv*+ba/b",
        url,
    ], timeout=60)
    direct_urls = []
    if code3 == 0:
        direct_urls = [u for u in out3.splitlines() if u.startswith("http")]

    return jsonify({
        "platform": platform,
        "title": meta.get("title") or "Video",
        "author": meta.get("uploader") or meta.get("channel") or meta.get("creator") or "",
        "description": (meta.get("description") or "")[:500],
        "duration": duration,
        "thumb": meta.get("thumbnail") or meta.get("thumbnails", [{}])[-1].get("url", ""),
        "uploader_avatar": meta.get("uploader_avatar") or meta.get("channel_thumbnail") or "",
        "site": meta.get("extractor") or platform,
        "webpage_url": meta.get("webpage_url") or url,
        "formats": formats[:25],
        "direct_urls": direct_urls[:4],
    })


@app.route("/download")
@require_auth
def download():
    """Stream a chosen yt-dlp format directly to the client."""
    url = request.args.get("url", "").strip()
    fmt = request.args.get("format")  # optional format selector
    if not url:
        return jsonify({"error": "url required"}), 400

    args = ["--no-warnings", "--no-playlist", "-o", "-"]
    if fmt: args += ["-f", fmt]
    else:   args += ["-f", "bv*+ba/b"]
    if COOKIES_FILE and Path(COOKIES_FILE).exists():
        args += ["--cookies", COOKIES_FILE]

    cmd = [YTDLP_BIN] + args + [url]
    log.info("download: %s", " ".join(cmd))
    try:
        proc = subprocess.Popen(cmd, stdout=subprocess.PIPE, stderr=subprocess.PIPE)
    except FileNotFoundError:
        return jsonify({"error": "yt-dlp not installed"}), 500

    def stream():
        try:
            while True:
                chunk = proc.stdout.read(64 * 1024)
                if not chunk: break
                yield chunk
        finally:
            try: proc.kill()
            except Exception: pass

    return Response(stream_with_context(stream()),
                    mimetype="video/mp4",
                    headers={"Content-Disposition": 'attachment; filename="grabber.mp4"'})


@app.route("/proxy")
@require_auth
def proxy():
    """Stream any direct media URL through this server (CORS bypass)."""
    url = request.args.get("url", "").strip()
    if not url:
        return jsonify({"error": "url required"}), 400
    if not (url.startswith("http://") or url.startswith("https://")):
        return jsonify({"error": "invalid url"}), 400

    import requests
    try:
        upstream = requests.get(url, stream=True, timeout=20,
                               headers={"User-Agent": "Mozilla/5.0"})
        ct = upstream.headers.get("Content-Type", "video/mp4")
    except Exception as e:
        return jsonify({"error": "upstream fetch failed", "detail": str(e)}), 502

    def gen():
        try:
            for chunk in upstream.iter_content(chunk_size=64 * 1024):
                if chunk: yield chunk
        finally:
            upstream.close()

    return Response(stream_with_context(gen()), mimetype=ct)


if __name__ == "__main__":
    port = int(os.environ.get("PORT", "8080"))
    app.run(host="0.0.0.0", port=port, threaded=True)
