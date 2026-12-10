"""Resolve a link once and pass only the chosen streams to Android FFmpeg."""

import hashlib
import json
import os
import re
import shutil
import time

from yt_dlp import YoutubeDL
from yt_dlp.utils import DownloadError, sanitize_filename

from media_formats import choose, has_audio, host_matches, is_tiktok, positive, stream_size
from probe import invalidate, load_metadata, source_options


def _write_progress(path, percent, stage, downloaded=0, total=0, speed=0, eta=-1, title="", quality=0):
    tmp = path + ".tmp"
    safe_title = re.sub(r"[\t\r\n]+", " ", title).strip()
    line = (f"{int(percent)}\t{stage}\t{int(downloaded or 0)}\t{int(total or 0)}"
            f"\t{int(speed or 0)}\t{int(positive(eta)) if eta in (0, 0.0) or positive(eta) else -1}"
            f"\t{safe_title}\t{int(quality or 0)}")
    with open(tmp, "w", encoding="utf-8") as f:
        f.write(line)
    os.replace(tmp, path)


def _check_cancel(cancel_path):
    if cancel_path and os.path.exists(cancel_path):
        raise RuntimeError("CANCELLED_BY_USER")


def _session_dir(root, url, mode):
    # Stable directory for continuation. It is not pruned while another
    # interrupted task may still reference its fragments.
    key = hashlib.sha256(f"{mode}|{url}".encode("utf-8")).hexdigest()[:18]
    current = os.path.join(root, key)
    os.makedirs(current, exist_ok=True)
    return current


def _hook(progress_path, state, cancel_path=None):
    last_update = [0.0]
    last_stage = [None]

    def hook(d):
        _check_cancel(cancel_path)
        now = time.monotonic()
        status = d.get("status")
        stage = state["stage"]
        downloaded = positive(d.get("downloaded_bytes"))
        total = positive(d.get("total_bytes")) or positive(d.get("total_bytes_estimate"))

        if status == "downloading":
            if last_stage[0] == stage and now - last_update[0] < 0.15:
                return
            last_stage[0] = stage
            last_update[0] = now
            percent = min(99, int(downloaded / total * 100)) if total else -1
            _write_progress(progress_path, percent, stage, downloaded, total,
                            positive(d.get("speed")), d.get("eta"),
                            state["title"], state["quality"])

        elif status == "finished":
            # 100% is reserved for Java after verification and publication.
            _write_progress(progress_path, 99 if total else -1, stage, downloaded,
                            total, 0, 0, state["title"], state["quality"])

    return hook


def _base_opts(outtmpl, hook, url, cancel_path):
    def retry_delay(attempt):
        _check_cancel(cancel_path)
        # Keep retry waits interruptible; preserve aggressive retry counts for
        # long fragmented/CDN downloads.
        for _ in range(min(attempt, 8)):
            _check_cancel(cancel_path)
            time.sleep(0.125)
        return 0

    opts = {
        "outtmpl": outtmpl,
        "noplaylist": True,
        "quiet": True,
        "no_warnings": True,
        "noprogress": True,
        "overwrites": False,
        "continuedl": True,
        "nopart": False,
        "restrictfilenames": False,
        "check_formats": False,
        "cachedir": False,
        "format": "best/bestvideo/bestaudio",
        "progress_hooks": [hook],
        "playlistend": 1,
        "extract_flat": "in_playlist",
        "retries": 15,
        "fragment_retries": 30,
        "extractor_retries": 3,
        "file_access_retries": 5,
        "socket_timeout": 20,
        "concurrent_fragment_downloads": 2,
        "buffersize": 1024 * 1024,
        "skip_unavailable_fragments": False,
        "retry_sleep_functions": dict.fromkeys(("http", "fragment", "extractor", "file_access"), retry_delay),
        **source_options(url),
    }
    # Keep the existing VK chunk sizing, without applying it to every site.
    if host_matches(url, "vk.com", "vk.ru", "vkvideo.ru", "vk.cc"):
        opts["http_chunk_size"] = 8 * 1024 * 1024
        opts["socket_timeout"] = 60
    return opts


def _target(outdir, stream, role, name):
    key = hashlib.sha256(
        f"{role}|{stream.get('format_id')}|{stream.get('ext')}|{stream.get('vcodec')}|{stream.get('acodec')}"
        .encode("utf-8")
    ).hexdigest()[:12]
    folder = os.path.join(outdir, key)
    os.makedirs(folder, exist_ok=True)
    return os.path.join(folder, name)


def _validated_track(ydl, meta, stream, path, progress_path, state, cancel_path):
    _check_cancel(cancel_path)
    exact = int(positive(stream.get("filesize")))
    if os.path.isfile(path):
        size = os.path.getsize(path)
        if size > 0 and (not exact or exact == size):
            return path
        os.remove(path)
    existing = os.path.getsize(path + ".part") if os.path.isfile(path + ".part") else 0
    expected = stream_size(stream, meta.get("duration"))
    if expected and shutil.disk_usage(os.path.dirname(path)).free < max(0, expected - existing):
        raise RuntimeError("INSUFFICIENT_SPACE")
    _write_progress(progress_path, -1, state["stage"], existing, 0, 0, -1,
                    state["title"], state["quality"])
    # The application pins yt-dlp. Its native downloader keeps Range/HLS
    # continuation and avoids resolving the webpage again for each stream.
    info = {**meta, **stream}
    for key in ("requested_formats", "requested_downloads", "filepath", "_filename"):
        info.pop(key, None)
    if stream.get("cookies"):
        # Load only domain-scoped cookies from the extractor, never export them.
        info["http_headers"] = ydl._calc_headers(info, load_cookies=True)
    success, _ = ydl.dl(path, info)
    _check_cancel(cancel_path)
    if not success or not os.path.isfile(path) or not os.path.getsize(path):
        raise RuntimeError("Не нашёл завершённый медиафайл")
    if exact and os.path.getsize(path) != exact:
        os.remove(path)
        raise RuntimeError("Не совпал размер скачанного файла")
    return path


def _name(value, fallback):
    return sanitize_filename(str(value or fallback), restricted=False)[:80].strip() or fallback


def _extension(stream, fallback):
    ext = str(stream.get("ext") or "").lower()
    return ext if re.fullmatch(r"[a-z0-9]{1,8}", ext) else fallback


def download(url, mode, root_dir, progress_path, cancel_path=None):
    _check_cancel(cancel_path)
    outdir = _session_dir(root_dir, url, mode)
    _write_progress(progress_path, -1, "Получаю данные…")
    state = {"stage": "", "title": "", "quality": 0}
    opts = _base_opts(os.path.join(outdir, "probe.%(ext)s"),
                      _hook(progress_path, state, cancel_path), url, cancel_path)
    timings = {}

    def timed(stage, operation):
        before = time.monotonic()
        try:
            return operation()
        finally:
            timings[stage] = int((time.monotonic() - before) * 1000)

    with YoutubeDL(opts) as ydl:
        meta = timed("metadata", lambda: load_metadata(url, lambda: ydl.extract_info(url, download=False),
                             lambda: _check_cancel(cancel_path)))
        _check_cancel(cancel_path)
        choice = timed("format_selection", lambda: choose(meta, mode, tiktok=is_tiktok(url)))
        if not choice:
            raise RuntimeError("Нет подходящего формата для выбранного качества")
        first, second, actual = choice
        title = _name(meta.get("title"), "media")
        media_id = _name(meta.get("id"), "download")[:45]
        name = f"{title} [{media_id}]"
        state.update(title=title, quality=actual)
        duration = positive(meta.get("duration"))
        fields = {"title": title, "actual_quality": actual, "duration": duration,
                  "has_audio": has_audio(first) or bool(second), "timings_ms": timings}
        is_mp3 = mode == "mp3"
        role = "audio" if is_mp3 else ("video" if second else "single")
        state["stage"] = "Скачиваю аудио…" if is_mp3 else ("Скачиваю видео…" if second else "Скачиваю…")
        first_ext = _extension(first, "m4a" if is_mp3 else "mp4")
        first_path = _target(outdir, first, role, f"{name}.{first_ext}")
        try:
            timed(role, lambda: _validated_track(ydl, meta, first, first_path, progress_path, state, cancel_path))
            if second:
                state["stage"] = "Скачиваю звук…"
                second_path = _target(outdir, second, "audio", f"{name}.{_extension(second, 'm4a')}")
                timed("audio", lambda: _validated_track(ydl, meta, second, second_path, progress_path, state, cancel_path))
        except (DownloadError, OSError):
            # A signed CDN URL may expire earlier than its nominal cache TTL.
            # Don't blindly retry a server refusal; a user retry resolves anew.
            invalidate(url)
            raise
        if second:
            return json.dumps({**fields, "kind": "merge", "video": first_path,
                               "audio": second_path, "output_name": f"{name}.mp4"}, ensure_ascii=False)
        return json.dumps({**fields, "kind": "mp3" if is_mp3 else "single",
                           "source": first_path,
                           "output_name": f"{name}.mp3" if is_mp3 else os.path.basename(first_path)},
                          ensure_ascii=False)
