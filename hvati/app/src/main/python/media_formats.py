"""One quality policy for both metadata-only estimates and Android downloads."""
import math
from urllib.parse import urlsplit

QUALITY_MODES = (240, 480, 720, 1080)
MP3_BITRATE_KBPS = 192


def host_matches(url, *domains):
    try:
        host = (urlsplit(url).hostname or "").lower().rstrip(".")
    except (ValueError, TypeError):
        return False
    return any(host == domain or host.endswith("." + domain) for domain in domains)


def is_youtube(url):
    return host_matches(url, "youtube.com", "youtu.be", "youtube-nocookie.com")


def is_tiktok(url):
    return host_matches(url, "tiktok.com")


def positive(value):
    try:
        number = float(value)
        return number if math.isfinite(number) and number > 0 else 0
    except (ValueError, TypeError, OverflowError):
        return 0


def video_height(fmt):
    """Use the shorter edge for portrait; permit height-only landscape metadata."""
    height, width = positive(fmt.get("height")), positive(fmt.get("width"))
    if height and width:
        return int(min(height, width))
    # A width by itself isn't enough to know the display resolution.
    return int(height)


def has_audio(fmt):
    return bool(fmt.get("acodec") not in (None, "", "none")
                or (fmt.get("acodec") not in ("none",) and positive(fmt.get("abr"))))


def has_video(fmt):
    return bool(fmt.get("vcodec") not in (None, "", "none")
                or (fmt.get("vcodec") != "none" and video_height(fmt)))


def _codecs(fmt):
    return (str(fmt.get("vcodec") or "").lower(), str(fmt.get("acodec") or "").lower())


def _compatible_video(fmt):
    return _codecs(fmt)[0].startswith(("avc1", "avc3", "h264"))


def _compatible_audio(fmt):
    return _codecs(fmt)[1].startswith(("aac", "mp4a")) or fmt.get("ext") == "m4a"


def choose(info, mode, *, tiktok=False):
    """Return exact stream records; never silently upgrade to a huge format."""
    if not info or info.get("_type") in ("playlist", "multi_video"):
        return None
    formats = info.get("formats") or ([info] if info.get("url") else [])
    files = [f for f in formats if f.get("url") and not f.get("has_drm")]
    audio = [(idx, f) for idx, f in enumerate(files) if has_audio(f)]
    audio_only = [(idx, f) for idx, f in audio if not has_video(f)]
    if mode == "mp3":
        candidates = audio_only or audio
        return (max(candidates, key=lambda x: x[0])[1], None, 0) if candidates else None

    video = [(idx, f, video_height(f)) for idx, f in enumerate(files) if has_video(f)]
    if not video:
        return None
    if mode == "best":
        target = max(size for _, _, size in video)
        pool = [x for x in video if x[2] == target]
    else:
        try:
            target = int(mode)
        except (ValueError, TypeError):
            return None
        if target not in QUALITY_MODES:
            return None
        match = [x for x in video if x[2] == target]
        lower = [x for x in video if 0 < x[2] < target]
        # If no lower format exists, allow a modest, explicit nearest fallback
        # (e.g. 270p for 240p), never 720/1080p for a 240p request.
        near_upper = [x for x in video if target < x[2] <= target * 1.25]
        best_lower = max((x[2] for x in lower), default=0)
        best_upper = min((x[2] for x in near_upper), default=0)
        # When both are available, prefer a closer modest raise over a very
        # poor downscale; ties go to the smaller stream.
        if best_upper and (not best_lower or best_upper - target < target - best_lower):
            fallback = [x for x in near_upper if x[2] == best_upper]
        else:
            fallback = [x for x in lower if x[2] == best_lower]
        pool = match or fallback
        if not pool:
            return None

    # Resolution tier first. Prefer source video+audio at that tier, with
    # standard Android-friendly H.264 ahead of other TikTok variants.
    _, selected, actual = max(pool, key=lambda x: (
        (has_audio(x[1]) or bool(audio_only)),
        _compatible_video(x[1]) if tiktok else 0,
        has_audio(x[1]),
        x[1].get("ext") == "mp4",
        x[0],
    ))
    if has_audio(selected):
        return selected, None, actual

    compatible = [_ for _ in audio_only if _compatible_audio(_[1])]
    candidates = compatible or audio_only
    soundtrack = max(candidates, key=lambda x: x[0])[1] if candidates else None
    if soundtrack is None and audio:
        # Some extractors only offer audio inside a lower-quality muxed file.
        # Prefer a video with sound to silently discarding that soundtrack.
        playable = [x for x in video if has_audio(x[1]) and
                    (mode == "best" or 0 < x[2] <= target * 1.25)]
        if playable:
            if mode == "best":
                _, selected, actual = max(playable, key=lambda x: (x[2], x[0]))
            else:
                _, selected, actual = min(playable, key=lambda x: (abs(x[2] - target), x[2], -x[0]))
            return selected, None, actual
        return None
    return selected, soundtrack, actual


def stream_size(fmt, duration):
    if not fmt:
        return 0
    for key in ("filesize", "filesize_approx"):
        amount = positive(fmt.get(key))
        if amount:
            return int(amount)
    rate = positive(fmt.get("tbr")) or (positive(fmt.get("vbr")) + positive(fmt.get("abr")))
    seconds = positive(fmt.get("duration")) or positive(duration)
    return int(rate * 1000 / 8 * seconds) if rate and seconds else 0


def quality_warning(target, actual):
    if not actual or target not in QUALITY_MODES or actual == target:
        return ""
    return f"Выбрано {target}p, доступно {actual}p."
