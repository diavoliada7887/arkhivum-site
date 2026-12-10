import glob
import hashlib
import json
import os
import re
import shutil
import socket
import time

from yt_dlp import YoutubeDL
from yt_dlp.utils import DownloadError, sanitize_filename
import requests

from media_formats import YOUTUBE_AUDIO, video_format



_ORIGINAL_GETADDRINFO = socket.getaddrinfo
_DNS_OVERRIDES = {}


def _patched_getaddrinfo(host, port, *args, **kwargs):
    key = str(host).lower()
    ips = _DNS_OVERRIDES.get(key)
    if ips:
        results = []
        for ip in ips:
            try:
                results.extend(_ORIGINAL_GETADDRINFO(ip, port, *args, **kwargs))
            except OSError:
                pass
        if results:
            return results
    return _ORIGINAL_GETADDRINFO(host, port, *args, **kwargs)


socket.getaddrinfo = _patched_getaddrinfo


def _resolve_via_doh(host):
    providers = (
        ("https://cloudflare-dns.com/dns-query", {"name": host, "type": "A"}),
        ("https://dns.google/resolve", {"name": host, "type": "A"}),
    )

    for endpoint, params in providers:
        try:
            response = requests.get(
                endpoint,
                params=params,
                headers={"accept": "application/dns-json"},
                timeout=10,
            )
            response.raise_for_status()
            data = response.json()
            ips = []
            for answer in data.get("Answer") or []:
                value = str(answer.get("data") or "").strip()
                try:
                    socket.inet_aton(value)
                    ips.append(value)
                except OSError:
                    continue

            if ips:
                _DNS_OVERRIDES[host.lower()] = list(dict.fromkeys(ips))
                return True
        except Exception:
            continue

    return False


def _dns_host_from_error(error):
    message = str(error)
    patterns = (
        r"Failed to resolve ['\"]([^'\"]+)['\"]",
        r"host=['\"]([^'\"]+)['\"]",
    )
    for pattern in patterns:
        match = re.search(pattern, message, flags=re.I)
        if match:
            return match.group(1)
    return None


def _extract_with_dns_fallback(ydl, url, progress_path, download=True):
    try:
        return ydl.extract_info(url, download=download)
    except DownloadError as error:
        host = _dns_host_from_error(error)
        if not host:
            raise

        _write_progress(progress_path, -1, "Переключаю DNS и продолжаю…")
        if not _resolve_via_doh(host):
            raise

        time.sleep(0.4)
        return ydl.extract_info(url, download=download)


def _write_progress(path, percent, stage, downloaded=0, total=0, speed=0, eta=-1):
    tmp = path + ".tmp"
    line = f"{int(percent)}\t{stage}\t{int(downloaded or 0)}\t{int(total or 0)}\t{int(speed or 0)}\t{int(eta if eta is not None else -1)}"
    with open(tmp, "w", encoding="utf-8") as f:
        f.write(line)
    os.replace(tmp, path)


def _check_cancel(cancel_path):
    if cancel_path and os.path.exists(cancel_path):
        raise RuntimeError("CANCELLED_BY_USER")


def _session_dir(root, url, mode):
    os.makedirs(root, exist_ok=True)
    key = hashlib.sha256(f"{mode}|{url}".encode("utf-8")).hexdigest()[:18]
    current = os.path.join(root, key)
    os.makedirs(current, exist_ok=True)

    cutoff = time.time() - 24 * 60 * 60
    try:
        for name in os.listdir(root):
            path = os.path.join(root, name)
            if path == current or not os.path.isdir(path):
                continue
            try:
                if os.path.getmtime(path) < cutoff:
                    shutil.rmtree(path, ignore_errors=True)
            except OSError:
                pass
    except OSError:
        pass

    return current


def _hook(progress_path, stage, start_percent, end_percent, cancel_path=None):
    last_update = [0.0]

    def hook(d):
        _check_cancel(cancel_path)
        now = time.monotonic()
        status = d.get("status")

        if status == "downloading":
            if now - last_update[0] < 0.15:
                return
            last_update[0] = now

            downloaded = d.get("downloaded_bytes") or 0
            total = d.get("total_bytes") or d.get("total_bytes_estimate") or 0
            speed = d.get("speed") or 0
            eta = d.get("eta")
            percent = -1

            if total > 0:
                ratio = min(1.0, max(0.0, downloaded / total))
                percent = start_percent + int((end_percent - start_percent) * ratio)
            else:
                frag_i = d.get("fragment_index") or 0
                frag_n = d.get("fragment_count") or 0
                if frag_n > 0:
                    ratio = min(1.0, max(0.0, frag_i / frag_n))
                    percent = start_percent + int((end_percent - start_percent) * ratio)

            _write_progress(
                progress_path,
                percent,
                stage,
                downloaded,
                total,
                speed,
                eta if eta is not None else -1,
            )

        elif status == "finished":
            _write_progress(
                progress_path,
                end_percent,
                stage,
                d.get("downloaded_bytes") or 0,
                d.get("total_bytes") or d.get("total_bytes_estimate") or 0,
                0,
                0,
            )

    return hook


def _base_opts(outtmpl, hook, is_youtube):
    opts = {
        "outtmpl": outtmpl,
        "noplaylist": True,
        "quiet": True,
        "no_warnings": True,
        "overwrites": False,
        "continuedl": True,
        "nopart": False,
        "restrictfilenames": False,
        "progress_hooks": [hook],

        # v0.8: large downloads should survive temporary network/server drops.
        "retries": 15,
        "fragment_retries": 30,
        "extractor_retries": 5,
        "file_access_retries": 5,
        "socket_timeout": 60,
        "concurrent_fragment_downloads": 2,
        "buffersize": 1024 * 1024,
    }


    return opts


def _apply_vk_http_tuning(opts, is_vk):
    if not is_vk:
        return

    # VK/CDN often gives an initial burst and then throttles one long HTTP
    # connection. yt-dlp's native chunked HTTP downloader re-opens bounded
    # Range requests, which is specifically intended for server-side throttling.
    opts["http_chunk_size"] = 8 * 1024 * 1024


def _existing_file(prepared, pattern):
    if prepared and os.path.exists(prepared):
        return prepared

    files = [
        p for p in glob.glob(pattern)
        if os.path.isfile(p) and not p.endswith((".part", ".ytdl"))
    ]
    if not files:
        return None

    files.sort(key=os.path.getmtime, reverse=True)
    return files[0]


def download(url, mode, root_dir, progress_path, cancel_path=None):
    outdir = _session_dir(root_dir, url, mode)

    try:
        os.remove(progress_path)
    except OSError:
        pass

    _write_progress(progress_path, 0, "Получаю данные…")

    lower_url = url.lower()
    is_youtube = any(host in lower_url for host in (
        "youtube.com/",
        "youtu.be/",
        "youtube-nocookie.com/",
    ))
    is_vk = any(host in lower_url for host in (
        "vk.com/",
        "vk.ru/",
        "vkvideo.ru/",
        "vk.cc/",
    ))

    if mode == "mp3":
        opts = _base_opts(
            os.path.join(outdir, "audio.%(ext)s"),
            _hook(progress_path, "Скачиваю аудио…", 0, 92, cancel_path),
            is_youtube,
        )
        opts["format"] = "bestaudio/best"
        _apply_vk_http_tuning(opts, is_vk)

        with YoutubeDL(opts) as ydl:
            info = _extract_with_dns_fallback(ydl, url, progress_path, download=True)
            prepared = ydl.prepare_filename(info)

        source = _existing_file(prepared, os.path.join(outdir, "audio.*"))
        if not source:
            raise RuntimeError("Не нашёл скачанный аудиофайл")

        title = sanitize_filename(info.get("title") or "audio", restricted=False)[:80]
        media_id = info.get("id") or "download"
        output_name = f"{title} [{media_id}].mp3"

        _write_progress(progress_path, 94, "Конвертирую в MP3…")
        return json.dumps({
            "kind": "mp3",
            "source": source,
            "output_name": output_name,
        }, ensure_ascii=False)

    # Select metadata first, then use the existing native FFmpeg merge path
    # for sources with separate streams (including Pinterest).
    meta_opts = _base_opts(os.path.join(outdir, "probe.%(ext)s"), lambda d: None, is_youtube)
    meta_opts.update({"skip_download": True, "format": "best/bestvideo/bestaudio"})
    if "tiktok.com/" in lower_url:
        meta_opts["http_headers"] = {"Referer": "https://www.tiktok.com/"}
    with YoutubeDL(meta_opts) as ydl:
        meta = _extract_with_dns_fallback(ydl, url, progress_path, download=False)
    formats = meta.get("formats") or []
    separate = any(x.get("vcodec") not in (None, "none") and x.get("acodec") == "none" for x in formats) and any(x.get("vcodec") == "none" for x in formats)
    muxed = any(x.get("vcodec") not in (None, "none") and x.get("acodec") not in (None, "none") for x in formats)
    if is_youtube or (separate and not muxed):
        video_opts = _base_opts(
            os.path.join(outdir, "video.%(ext)s"),
            _hook(progress_path, "Скачиваю видео…", 0, 68, cancel_path),
            True,
        )
        video_opts["format"] = video_format(mode, True)

        with YoutubeDL(video_opts) as ydl:
            video_info = _extract_with_dns_fallback(ydl, url, progress_path, download=True)
            video_prepared = ydl.prepare_filename(video_info)

        video_path = _existing_file(video_prepared, os.path.join(outdir, "video.*"))
        if not video_path:
            raise RuntimeError("Не нашёл видеопоток")

        audio_opts = _base_opts(
            os.path.join(outdir, "audio.%(ext)s"),
            _hook(progress_path, "Скачиваю звук…", 68, 94, cancel_path),
            True,
        )
        audio_opts["format"] = YOUTUBE_AUDIO

        with YoutubeDL(audio_opts) as ydl:
            audio_info = _extract_with_dns_fallback(ydl, url, progress_path, download=True)
            audio_prepared = ydl.prepare_filename(audio_info)

        audio_path = _existing_file(audio_prepared, os.path.join(outdir, "audio.*"))
        if not audio_path:
            raise RuntimeError("Не нашёл аудиопоток")

        title = sanitize_filename(video_info.get("title") or "video", restricted=False)[:80]
        video_id = video_info.get("id") or "download"
        output_name = f"{title} [{video_id}].mp4"

        _write_progress(progress_path, 95, "Склеиваю видео и звук…")
        return json.dumps({
            "kind": "merge",
            "video": video_path,
            "audio": audio_path,
            "output_name": output_name,
        }, ensure_ascii=False)

    fmt = video_format(mode, False)

    opts = _base_opts(
        os.path.join(outdir, "%(title).80s [%(id)s].%(ext)s"),
        _hook(progress_path, "Скачиваю…", 0, 95, cancel_path),
        False,
    )
    opts["format"] = fmt
    if "tiktok.com/" in lower_url:
        opts["http_headers"] = {"Referer": "https://www.tiktok.com/"}
        opts["format"] = "best[vcodec^=h264]/best"
        opts["format_sort"] = ["res:" + mode] if mode in ("240","480","720","1080") else ["res"]
    _apply_vk_http_tuning(opts, is_vk)

    with YoutubeDL(opts) as ydl:
        info = _extract_with_dns_fallback(ydl, url, progress_path, download=True)
        prepared = ydl.prepare_filename(info)

    source = _existing_file(prepared, os.path.join(outdir, "*"))
    if not source:
        raise RuntimeError("yt-dlp закончил работу, но файл не найден")

    _write_progress(progress_path, 97, "Сохраняю в Downloads…")
    return json.dumps({
        "kind": "single",
        "source": source,
        "output_name": os.path.basename(source),
    }, ensure_ascii=False)
