import json
import sys
import unittest
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / 'app/src/main/python'))
from yt_dlp import YoutubeDL
import probe
from media_formats import choose, is_tiktok


def fmt(name, height=0, ext='mp4', video='h264', audio='aac', size=None, **extra):
    return dict(format_id=name, url='https://example.invalid/' + name,
                height=height, ext=ext, vcodec=video, acodec=audio,
                filesize=size, **extra)


class ProbeTests(unittest.TestCase):
    def setUp(self):
        self.ydl = YoutubeDL({'quiet': True, 'check_formats': False})
        probe._CACHE.clear()

    def estimate(self, formats, **kwargs):
        return probe.estimate(self.ydl, {'formats': formats, 'duration': 100}, **kwargs)

    def test_sums_separate_streams_for_any_provider(self):
        sizes = self.estimate([
            fmt('a', ext='m4a', video='none', size=100),
            fmt('v', height=720, audio='none', size=900),
        ])
        self.assertEqual(sizes['720'], 1000)
        self.assertEqual(sizes['mp3'], 2400000)

    def test_same_quality_muxed_mp4_avoids_second_download(self):
        formats = [fmt('mp4', height=480, size=400),
                   fmt('webm', height=480, size=800, ext='webm'),
                   fmt('v', height=480, audio='none', size=900),
                   fmt('a', ext='m4a', video='none', size=100)]
        selected, soundtrack, res = choose({'formats': formats}, '480')
        self.assertEqual((selected['format_id'], soundtrack, res), ('mp4', None, 480))

    def test_vertical_resolution_short_edge_and_warned_fallback(self):
        sizes = self.estimate([fmt('vertical', height=1024, width=576, size=1234)])
        self.assertEqual(sizes['480'], 1234)
        self.assertEqual(sizes['actual_quality']['480'], 576)
        self.assertEqual(sizes['warnings']['480'], 'Выбрано 480p, доступно 576p.')
        self.assertEqual(sizes['240'], 0)

    def test_low_quality_does_not_fall_back_to_large_1080p(self):
        self.assertEqual(self.estimate([fmt('only', height=1080, size=900)])['240'], 0)

    def test_unknown_audio_does_not_publish_partial_size(self):
        self.assertEqual(self.estimate([fmt('a', ext='m4a', video='none'),
                                       fmt('v', height=720, audio='none', size=900)])['720'], 0)

    def test_pinterest_audio_inside_muxed_lower_video_is_not_dropped(self):
        muxed = fmt('muxed', height=480, size=450)
        silent = fmt('silent', height=720, audio='none', size=900)
        selected, soundtrack, actual = choose({'formats': [muxed, silent]}, '720')
        self.assertEqual((selected['format_id'], soundtrack, actual), ('muxed', None, 480))

    def test_actual_silent_media_is_allowed_without_copies(self):
        silent = fmt('silent', height=720, audio='none', size=900)
        self.assertEqual(choose({'formats': [silent]}, '720'), (silent, None, 720))

    def test_tiktok_short_host_and_h264_preference_at_same_resolution(self):
        self.assertTrue(is_tiktok('https://vm.tiktok.com/abc'))
        self.assertFalse(is_tiktok('https://not-tiktok.com/tiktok.com/abc'))
        self.assertEqual(probe.source_options('https://vt.tiktok.com/abc'),
                         {'http_headers': {'Referer': 'https://www.tiktok.com/'}})
        formats = [fmt('avc', height=720, video='avc1.42'),
                   fmt('hevc', height=720, video='hev1.1')]
        self.assertEqual(choose({'formats': formats}, '720', tiktok=True)[0]['format_id'], 'avc')
        self.assertEqual(choose({'formats': formats[1:]}, '720', tiktok=True)[0]['format_id'], 'hevc')

    def test_size_sources_and_invalid_numbers(self):
        self.assertEqual(probe._size_of({'filesize': 12, 'filesize_approx': 20}, 10), 12)
        self.assertEqual(probe._size_of({'filesize': -1, 'filesize_approx': 20}, 10), 20)
        self.assertEqual(probe._size_of({'tbr': 800}, 10), 1000000)
        self.assertEqual(probe._size_of({'vbr': 640, 'abr': 160}, 10), 1000000)
        self.assertEqual(probe._size_of({'tbr': 'nan'}, 10), 0)
        self.assertEqual(probe._size_of({}, 10), 0)

    def test_playlist_is_not_first_slide_size(self):
        self.assertEqual(probe.estimate(self.ydl, {'_type': 'playlist', 'entries': []}), {})

    def test_probe_never_invokes_media_downloader_and_reuses_metadata(self):
        info = dict(id='test', title='test', duration=10,
                    formats=[fmt('muxed', height=720, size=1234)])
        with patch.object(YoutubeDL, 'extract_info', autospec=True) as extract, \
             patch.object(YoutubeDL, 'dl', side_effect=AssertionError('media download')):
            extract.side_effect = lambda ydl, url, download: ydl.process_video_result(info, download=download)
            url = 'https://example.invalid/video'
            first = json.loads(probe.probe(url))
            second = json.loads(probe.probe(url))
            self.assertEqual(first['720'], 1234)
            self.assertEqual(first, second)
            self.assertEqual(extract.call_count, 1)
            self.assertFalse(extract.call_args.kwargs['download'])

    def test_concurrent_probe_and_download_share_metadata(self):
        from threading import Event
        entered, unblock = Event(), Event()
        info = {'formats': [fmt('muxed', height=720, size=1234)]}
        def fetch():
            entered.set()
            unblock.wait(3)
            return info
        url = 'https://example.invalid/concurrent'
        with ThreadPoolExecutor(2) as pool:
            first = pool.submit(probe.load_metadata, url, fetch)
            self.assertTrue(entered.wait(2))
            second = pool.submit(probe.load_metadata, url, lambda: self.fail('double fetch'))
            unblock.set()
            self.assertEqual(first.result(2), second.result(2))

    def test_network_failure_is_silent(self):
        with patch.object(YoutubeDL, 'extract_info', side_effect=OSError('offline')):
            self.assertEqual(probe.probe('https://example.invalid/video'), '{}')


if __name__ == '__main__':
    unittest.main()
