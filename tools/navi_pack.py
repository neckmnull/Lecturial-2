"""Packs the navigator's building data, encrypts it and uploads it to Supabase Storage.

The building data (navigator/src/main/assets/map and radio) is content, not code: it is not in git and not in the APK.
The app downloads this pack after the Yandex function navi-access has checked the student's LKS sign-in; the same
function hands out the key. Run from the repository root:

    python -I tools/navi_pack.py            # pack, encrypt, upload; prints what navi-access needs
    python -I tools/navi_pack.py --dry-run  # pack and encrypt only

Local files (git-ignored keystore/): navi-pack.key (base64 AES-256 key, made on the first run) and navi-pack.name
(the object's random name, made on the first run). sect.txt: SUPABASE_URL and the sb_secret_ key (upload only).
Format: 12-byte nonce + AES-256-GCM(zip), associated data b"lecturial-navi-pack-v1".
"""
import base64
import hashlib
import io
import os
import secrets
import sys
import urllib.error
import urllib.request
import zipfile

from cryptography.hazmat.primitives.ciphers.aead import AESGCM

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
ASSETS = os.path.join(ROOT, "navigator", "src", "main", "assets")
KEYSTORE = os.path.join(ROOT, "keystore")
AAD = b"lecturial-navi-pack-v1"
BUCKET = "navi"


def local_secret(name, make):
    path = os.path.join(KEYSTORE, name)
    if not os.path.exists(path):
        os.makedirs(KEYSTORE, exist_ok=True)
        with open(path, "w", encoding="ascii") as f:
            f.write(make())
    with open(path, encoding="ascii") as f:
        return f.read().strip()


def pack_zip():
    buf = io.BytesIO()
    # Crowd-learning rollback copies and in-progress atomic writes stay on the owner's machine.
    files = [f"{sub}/{name}" for sub in ("map", "radio") for name in sorted(os.listdir(os.path.join(ASSETS, sub)))
             if name != "wifi.json.prev" and not name.startswith(".wifi.json.")]
    # the app reads the zip front to back for each file: the big navigation grids last, so reaching the rest is cheap
    files.sort(key=lambda f: f.endswith(".u16"))
    with zipfile.ZipFile(buf, "w", zipfile.ZIP_DEFLATED, compresslevel=9) as z:
        for f in files:
            z.write(os.path.join(ASSETS, f), f)
    return buf.getvalue()


def encrypt(key, data):
    nonce = secrets.token_bytes(12)
    return nonce + AESGCM(key).encrypt(nonce, data, AAD)


def selftest():
    key = secrets.token_bytes(32)
    blob = encrypt(key, b"zip")
    if AESGCM(key).decrypt(blob[:12], blob[12:], AAD) != b"zip":  # not assert: python -O drops asserts
        raise RuntimeError("AES-GCM self-test failed")


def main():
    selftest()
    key = base64.b64decode(local_secret("navi-pack.key", lambda: base64.b64encode(secrets.token_bytes(32)).decode()))
    name = local_secret("navi-pack.name", lambda: secrets.token_hex(16)) + ".bin"
    data = pack_zip()
    blob = encrypt(key, data)
    print(f"zip {len(data) / 1e6:.1f} MB -> pack {len(blob) / 1e6:.1f} MB, sha256 {hashlib.sha256(blob).hexdigest()[:16]}")
    if "--dry-run" in sys.argv:
        return
    lines = [l.strip() for l in open(os.path.join(ROOT, "sect.txt"), encoding="utf-8")]
    url = next(l.split("=", 1)[1].strip() for l in lines if l.startswith("SUPABASE_URL=")).rstrip("/")
    secret = next(l for l in lines if l.startswith("sb_secret_"))
    auth = {"apikey": secret, "Authorization": f"Bearer {secret}"}

    def call(method, path, body, ctype):
        req = urllib.request.Request(url + path, data=body, method=method, headers={**auth, "Content-Type": ctype})
        try:
            with urllib.request.urlopen(req, timeout=120) as r:
                return r.status
        except urllib.error.HTTPError as e:
            return e.code

    # public bucket: the object's name is random and only navi-access tells it; listing stays closed (no storage policy)
    call("POST", "/storage/v1/bucket", b'{"id":"navi","name":"navi","public":true}', "application/json")
    st = call("POST", f"/storage/v1/object/{BUCKET}/{name}", blob, "application/octet-stream")
    if st in (400, 409):
        st = call("PUT", f"/storage/v1/object/{BUCKET}/{name}", blob, "application/octet-stream")
    if st >= 300:
        sys.exit(f"upload failed: HTTP {st}")
    print("uploaded. navi-access needs NAVI_URL (below) and NAVI_KEY = keystore/navi-pack.key")
    print(f"NAVI_URL={url}/storage/v1/object/public/{BUCKET}/{name}")


if __name__ == "__main__":
    main()
