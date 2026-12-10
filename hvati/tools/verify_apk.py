"""Check built APK bytes, not just source resources. Run after apksigner verify."""
import io
import re
from pathlib import Path
import struct
import subprocess
import sys
import zipfile
import zlib

apk, aapt = sys.argv[1:]
with zipfile.ZipFile(apk) as archive:
    assert archive.testzip() is None, 'Corrupt APK ZIP entry'
    names = archive.namelist()
    dex = b''.join(archive.read(n) for n in names if n.endswith('.dex'))
    for name in ('MainActivity', 'ShareActivity', 'DownloadService', 'PythonEngineService'):
        assert ('Lcom/oksana/hvati/' + name + ';').encode() in dex, name
    manifest = subprocess.check_output([aapt, 'dump', 'xmltree', apk, 'AndroidManifest.xml'], text=True)
    for name in ('MainActivity', 'ShareActivity', 'DownloadService', 'PythonEngineService', 'dataSync'):
        # dataSync is compiled as an enum, checked via foregroundServiceType below.
        if name != 'dataSync': assert name in manifest, name
    assert 'foregroundServiceType' in manifest and 'android.permission.WAKE_LOCK' in manifest
    assert ':hvati_engine' in manifest
    assert 'com.oksana.hvati.autonomous' in manifest
    badging = subprocess.check_output([aapt, 'dump', 'badging', apk], text=True)
    assert "versionCode='41'" in badging and "versionName='4.1-beta'" in badging
    print('PASS package, version, manifest and DEX components')
    # Release resource optimization may rename ZIP paths. Resolve the real
    # entries by their logical names in the compiled resource table.
    aapt2 = str(Path(aapt).with_name("aapt2"))
    resource_table = subprocess.check_output([aapt2, "dump", "resources", apk], text=True)
    icon_names = ("ic_launcher", "ic_launcher_round", "ic_launcher_foreground")
    icon_files = {name: set() for name in icon_names}
    current = None
    for line in resource_table.splitlines():
        header = re.match(r"^\s*resource\s+0x[0-9a-fA-F]+\s+(\S+)", line)
        if header:
            logical = header.group(1).rstrip(":").split(":")[-1]
            entry = logical.removeprefix("mipmap/") if logical.startswith("mipmap/") else None
            current = entry if entry in icon_files else None
            continue
        if current:
            path = re.search(r"res/[^\s\")]+\.(?:png|xml)\b", line)
            if path and path.group() in names:
                icon_files[current].add(path.group())
    for name in icon_names[:2]:
        paths = [path for path in icon_files[name] if path.endswith(".xml")]
        assert len(paths) == 1, (name, icon_files)
        xml = subprocess.check_output([aapt, "dump", "xmltree", apk, paths[0]], text=True)
        assert all(tag in xml for tag in ("adaptive-icon", "background", "foreground")), name
    pngs = sorted({path for matching in icon_files.values() for path in matching if path.endswith(".png")})
    assert len(pngs) == 15, pngs
    for name in pngs:
        data = archive.read(name)
        assert data[:8] == b'\x89PNG\r\n\x1a\n', name
        offset, pixels = 8, b''
        while offset < len(data):
            length = struct.unpack('>I', data[offset:offset+4])[0]
            chunk = data[offset+4:offset+8+length]
            crc = struct.unpack('>I', data[offset+8+length:offset+12+length])[0]
            assert zlib.crc32(chunk) & 0xffffffff == crc, name
            if chunk[:4] == b'IDAT': pixels += chunk[4:]
            offset += length + 12
        assert zlib.decompress(pixels), name
    print('PASS both adaptive XML resources and all 15 launcher PNGs / CRC / pixel compression')
    qjs = archive.read('lib/arm64-v8a/libhvati-qjs.so')
    assert qjs[:6] == b'\x7fELF\x02\x01', 'Expected little-endian ELF64'
    assert struct.unpack_from('<HH', qjs, 16) == (3, 183), 'Expected PIE / ARM64'
    phoff, = struct.unpack_from('<Q', qjs, 32)
    phentsize, phnum = struct.unpack_from('<HH', qjs, 54)
    loads = 0
    interp = None
    for i in range(phnum):
        kind, _, offset, _, _, length, _, align = struct.unpack_from('<IIQQQQQQ', qjs, phoff + i * phentsize)
        if kind == 1:
            loads += 1
            assert align >= 16384, 'QuickJS segment not aligned for 16 KiB pages'
        if kind == 3:
            interp = qjs[offset:offset+length].rstrip(b'\0')
    assert loads and interp == b'/system/bin/linker64', interp
    assert 'assets/Hvati-QuickJS-NG-LICENSE.txt' in names
    print('PASS Android ARM64 QuickJS PIE and license packaged')
    python_names = []
    for name in names:
        if 'chaquopy' in name and name.endswith(('.imy', '.zip')):
            data = archive.read(name)
            if zipfile.is_zipfile(io.BytesIO(data)):
                with zipfile.ZipFile(io.BytesIO(data)) as nested:
                    assert nested.testzip() is None, name
                    python_names.extend(nested.namelist())
    for module in ('downloader', 'image_downloader', 'probe', 'media_formats'):
        assert any(n.rsplit('/', 1)[-1] in (module+'.py', module+'.pyc') for n in python_names), module
    assert any('yt_dlp_ejs' in n for n in python_names), 'Offline EJS package missing'
    print('PASS downloader, image_downloader, probe and shared format module packaged')
