"""Reuse the official upstream ARM64 runtime, never upstream UI, code or signatures."""
import hashlib, pathlib, sys, zipfile, shutil
root = pathlib.Path(__file__).resolve().parents[1] / 'app/src/main'
apk = pathlib.Path(sys.argv[1])
with apk.open('rb') as f:
    if hashlib.file_digest(f,'sha256').hexdigest() != '0a26cecf61f864e09c2995ffba709d283642637b38e06d1bc7e1495a9a5d8cbc':
        raise ValueError('Expected upstream Mobile Codex 0.5.2 ARM64')
with zipfile.ZipFile(apk) as z:
    for entry in z.namelist():
        if entry.startswith(('assets/devtools/','assets/runtime/')):
            dst = root / entry
        elif entry.startswith('lib/arm64-v8a/') and entry.endswith('.so') and 'libjingle_peerconnection' not in entry:
            dst = root / 'jniLibs' / entry[4:]
        else:
            continue
        dst.parent.mkdir(parents=True,exist_ok=True)
        with z.open(entry) as src, dst.open('wb') as out:
            shutil.copyfileobj(src,out)
