"""Record signed APK identity and verify embedded native dependency pins."""
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
import tempfile
from zipfile import ZipFile

root = Path(__file__).resolve().parents[2]
output = root / 'release-evidence'
output.mkdir(exist_ok=True)
module = (root / 'native/singtun/go.mod').read_text()
pins = dict(re.findall(r'^replace (github.com/(?:xtls/xray-core|sagernet/sing-tun)) => (.+)$', module, re.M))
assert len(pins) == 2
sdk = Path(os.environ['ANDROID_HOME'])
build_tools = sdk / 'build-tools/37.0.0'
build_type = os.environ.get('APK_BUILD_TYPE', 'release')
apks = sorted((root / 'V2rayNG/app/build/outputs/apk').glob(f'*/{build_type}/*.apk'))
assert len(apks) == 10, len(apks)
manifest = {
    'source': subprocess.check_output(['git', 'rev-parse', 'HEAD'], cwd=root, text=True).strip(),
    'gitlinks': subprocess.check_output(['git', 'ls-tree', 'HEAD', 'AndroidLibXrayLite', 'hev-socks5-tunnel'], cwd=root, text=True).splitlines(),
    'module_sha256': {name: hashlib.sha256((root / 'native/singtun' / name).read_bytes()).hexdigest() for name in ('go.mod', 'go.sum')},
    'pins': pins,
    'apks': [],
}
seen = {}
for apk in apks:
    signature = subprocess.check_output([str(build_tools / 'apksigner'), 'verify', '--verbose', '--print-certs', str(apk)], text=True)
    badging = subprocess.check_output([str(build_tools / 'aapt2'), 'dump', 'badging', str(apk)], text=True).splitlines()[0]
    info = {'name': apk.name, 'bytes': apk.stat().st_size, 'sha256': hashlib.sha256(apk.read_bytes()).hexdigest(), 'package': badging, 'signature': signature, 'native': {}}
    with ZipFile(apk) as archive, tempfile.TemporaryDirectory() as temporary:
        for name in archive.namelist():
            if not name.startswith('lib/') or not name.endswith('/libgojni.so'):
                continue
            data = archive.read(name)
            digest = hashlib.sha256(data).hexdigest()
            if digest not in seen:
                path = Path(temporary) / 'libgojni.so'
                path.write_bytes(data)
                buildinfo = subprocess.check_output(['go', 'version', '-m', str(path)], text=True)
                for replacement in pins.values():
                    fork, version = replacement.split()
                    assert fork in buildinfo and version in buildinfo, (apk.name, name, replacement)
                assert 'with_sing_tun' in buildinfo, (apk.name, name)
                seen[digest] = buildinfo
                (output / f'native-{digest}.txt').write_text(buildinfo)
            info['native'][name] = digest
    manifest['apks'].append(info)
(output / 'apk-identity.json').write_text(json.dumps(manifest, indent=2) + '\n')
print('Verified signatures and exact embedded native pins for all 10 APKs')
