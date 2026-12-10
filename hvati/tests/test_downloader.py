from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
from pathlib import Path
import re
import tempfile
from threading import Thread
import unittest
from unittest.mock import patch

from test_probe import fmt, probe
from yt_dlp import YoutubeDL
import downloader


class DownloadTests(unittest.TestCase):
    def setUp(self):
        self.folder = tempfile.TemporaryDirectory()
        self.addCleanup(self.folder.cleanup)
        self.root = Path(self.folder.name)
        self.progress = self.root / 'progress.txt'
        self.cancel = self.root / 'cancel'
        self.url = 'https://example.invalid/media'
        self.reported = []
        probe._CACHE.clear()

    def fake_download(self, _, name, info):
        self.reported.append(info['format_id'])
        data = bytes([ord('A') + len(self.reported)]) * info['filesize']
        Path(name).write_bytes(data)
        return True, True

    def run_download(self, mode='720'):
        return json.loads(downloader.download(
            self.url, mode, str(self.root), str(self.progress), str(self.cancel)))

    def test_muxed_download_resolves_once(self):
        info = {'id': 'test', 'title': 'A test movie', 'duration': 3,
                'formats': [fmt('videoaudio', height=720, size=390)]}
        with patch.object(YoutubeDL, 'extract_info', return_value=info) as extract, \
             patch.object(YoutubeDL, 'dl', autospec=True, side_effect=self.fake_download):
            result = self.run_download()
        self.assertEqual(extract.call_count, 1)
        self.assertEqual(self.reported, ['videoaudio'])
        self.assertEqual(result['kind'], 'single')
        self.assertTrue(result['has_audio'])
        self.assertEqual(result['duration'], 3)
        self.assertEqual(Path(result['source']).stat().st_size, 390)

    def test_split_reuses_probe_and_completed_tracks(self):
        info = {'id': 'test', 'title': 'split', 'duration': 3,
                'formats': [fmt('video', height=720, size=400, audio='none'),
                            fmt('audio', ext='m4a', size=170, video='none')]}
        probe.put_cached(self.url, info)
        with patch.object(YoutubeDL, 'extract_info', side_effect=AssertionError('re-extract')), \
             patch.object(YoutubeDL, 'dl', autospec=True, side_effect=self.fake_download):
            first = self.run_download()
            second = self.run_download()
            Path(first['audio']).write_bytes(b'invalid')
            third = self.run_download()
        self.assertEqual(self.reported, ['video', 'audio', 'audio'])
        for result in (first, second, third):
            self.assertIn('metadata', result.pop('timings_ms'))
        self.assertEqual(first, second)
        self.assertEqual(first, third)
        self.assertEqual(first['kind'], 'merge')
        self.assertTrue(first['has_audio'])

    def test_cancel_before_request(self):
        self.cancel.touch()
        with patch.object(YoutubeDL, 'extract_info', side_effect=AssertionError('external call')):
            with self.assertRaisesRegex(RuntimeError, 'CANCELLED_BY_USER'):
                self.run_download()

    def test_native_http_resume_after_cancel(self):
        body = bytes(range(256)) * 8192
        requested = []

        class Fixtures(BaseHTTPRequestHandler):
            def log_message(self, *args):
                pass

            def do_GET(handler):
                match = re.fullmatch(r'bytes=(\d+)-(\d*)', handler.headers.get('Range', ''))
                start = int(match[1]) if match else 0
                end = min(len(body) - 1, int(match[2])) if match and match[2] else len(body) - 1
                requested.append(start)
                handler.send_response(206 if match else 200)
                handler.send_header('Content-Type', 'video/mp4')
                handler.send_header('Accept-Ranges', 'bytes')
                handler.send_header('Content-Length', str(end + 1 - start))
                if match:
                    handler.send_header('Content-Range', f'bytes {start}-{end}/{len(body)}')
                handler.end_headers()
                try:
                    handler.wfile.write(body[start:end + 1])
                except (BrokenPipeError, ConnectionResetError):
                    pass

        with ThreadingHTTPServer(('127.0.0.1', 0), Fixtures) as server:
            runner = Thread(target=server.serve_forever, daemon=True)
            runner.start()
            try:
                stream = fmt('videoaudio', height=720, size=len(body))
                stream.update(url=f'http://127.0.0.1:{server.server_port}/movie.mp4', protocol='http')
                info = {'id': 'test', 'title': 'Range fixture', 'formats': [stream]}
                real_hook = downloader._hook

                def cancel_after_first_chunk(*args):
                    callback = real_hook(*args)
                    def watching(progress):
                        if (progress.get('status') == 'downloading' and
                                0 < (progress.get('downloaded_bytes') or 0) < len(body)):
                            self.cancel.touch()
                        callback(progress)
                    return watching

                with patch.object(YoutubeDL, 'extract_info', return_value=info) as extract:
                    with patch.object(downloader, '_hook', side_effect=cancel_after_first_chunk):
                        with self.assertRaisesRegex(RuntimeError, 'CANCELLED_BY_USER'):
                            self.run_download()
                    parts = list(self.root.rglob('*.part'))
                    self.assertEqual(len(parts), 1)
                    self.assertLess(parts[0].stat().st_size, len(body))
                    self.assertGreater(parts[0].stat().st_size, 0)
                    self.cancel.unlink()
                    result = self.run_download()
                    self.assertEqual(Path(result['source']).read_bytes(), body)
                    self.assertEqual(extract.call_count, 1)
                    self.assertGreater(requested[-1], 0)
            finally:
                server.shutdown()
                runner.join(2)

    def test_track_progress_matches_bytes_and_does_not_fabricate_percent(self):
        callback = downloader._hook(str(self.progress), {'stage': 'video', 'title': 'Title', 'quality': 720})
        callback({'status': 'downloading', 'downloaded_bytes': 22, 'total_bytes': 30})
        self.assertEqual(self.progress.read_text().split('\t')[:4], ['73', 'video', '22', '30'])
        callback({'status': 'finished', 'downloaded_bytes': 22, 'fragment_count': 9, 'fragment_index': 9})
        self.assertEqual(self.progress.read_text().split('\t')[:4], ['-1', 'video', '22', '0'])


if __name__ == '__main__':
    unittest.main()
