"""Metadata-only probe and short-lived in-memory reuse for the same URL."""

from collections import OrderedDict
from copy import deepcopy
import json
import os
from threading import Condition, RLock
import time

from yt_dlp import YoutubeDL
from media_formats import (MP3_BITRATE_KBPS, QUALITY_MODES, choose, is_tiktok,
                          positive, quality_warning, stream_size)

_META_TTL = 90
_LIMIT = 12
_LOCK = RLock()
_CACHE = OrderedDict()
_READY = Condition(_LOCK)
_FETCHING = set()

# Kept for tools or callers that used this helper.
_size_of = stream_size


def source_options(url):
    opts = {"http_headers": {"Referer": "https://www.tiktok.com/"}} if is_tiktok(url) else {}
    runtime = os.environ.get("HVATI_QJS")
    if runtime and os.path.isfile(runtime) and os.access(runtime, os.X_OK):
        opts["js_runtimes"] = {"quickjs": {"path": runtime}}
    return opts


def get_cached(url):
    with _LOCK:
        hit = _CACHE.get(url)
        if not hit:
            return None
        until, info = hit
        if until < time.monotonic():
            _CACHE.pop(url, None)
            return None
        _CACHE.move_to_end(url)
        return deepcopy(info)


def put_cached(url, info):
    if not info or info.get("_type") in ("playlist", "multi_video"):
        return
    if not info.get("formats") and not info.get("url"):
        return
    with _LOCK:
        _CACHE[url] = time.monotonic() + _META_TTL, deepcopy(info)
        _CACHE.move_to_end(url)
        while len(_CACHE) > _LIMIT:
            _CACHE.popitem(last=False)


def invalidate(url):
    with _LOCK:
        _CACHE.pop(url, None)


def load_metadata(url, fetch, check_cancel=lambda: None):
    """Reuse a completed probe, or briefly share its in-flight request."""
    with _READY:
        while True:
            check_cancel()
            cached = get_cached(url)
            if cached is not None:
                return cached
            if url not in _FETCHING:
                _FETCHING.add(url)
                break
            _READY.wait(0.2)
    try:
        info = fetch()
        put_cached(url, info)
        return info
    finally:
        with _READY:
            _FETCHING.discard(url)
            _READY.notify_all()


def estimate(ydl, info, youtube=False, *, tiktok=False):
    # A carousel can contain multiple different files; don't show the first
    # slide's size for the whole item.
    if not info or info.get("_type") in ("playlist", "multi_video"):
        return {}
    duration = positive(info.get("duration"))
    result, actuals, warnings = {}, {}, {}
    for value in QUALITY_MODES:
        mode = str(value)
        choice = choose(info, mode, tiktok=tiktok)
        if not choice:
            result[mode] = 0
            continue
        first, second, actual = choice
        size = stream_size(first, duration)
        second_size = stream_size(second, duration)
        result[mode] = (size + second_size if size and second_size else 0) if second else size
        actuals[mode] = actual
        warning = quality_warning(value, actual)
        if warning:
            warnings[mode] = warning
    result["mp3"] = int(duration * MP3_BITRATE_KBPS * 1000 / 8) if duration else 0
    result["actual_quality"] = actuals
    result["warnings"] = warnings
    return result


def probe(url):
    opts = {
        "quiet": True,
        "no_warnings": True,
        "noplaylist": True,
        "extract_flat": "in_playlist",
        "playlistend": 1,
        "skip_download": True,
        "cachedir": False,
        "check_formats": False,
        "format": "best/bestvideo/bestaudio",
        "ignore_no_formats_error": True,
        "socket_timeout": 12,
        "retries": 0,
        "extractor_retries": 0,
        **source_options(url),
    }
    try:
        with YoutubeDL(opts) as ydl:
            info = load_metadata(url, lambda: ydl.extract_info(url, download=False))
            return json.dumps(estimate(ydl, info, tiktok=is_tiktok(url)), ensure_ascii=False)
    except Exception:
        return "{}"
