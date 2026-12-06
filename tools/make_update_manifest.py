"""Create the public update.json attached alongside a signed GitHub Release APK."""
import hashlib
import json
import re
import sys
from pathlib import Path

if len(sys.argv) != 4:
    raise SystemExit("Usage: python tools/make_update_manifest.py APK VERSION_NAME VERSION_CODE")
apk = Path(sys.argv[1])
name = sys.argv[2]
code = int(sys.argv[3])
if not re.fullmatch(r"[0-9]+\.[0-9]+\.[0-9]+", name) or code < 1:
    raise SystemExit("Use a three-part numeric version and a positive versionCode")
if not re.fullmatch(r"ComicBox-[A-Za-z0-9.-]+\.apk", apk.name):
    raise SystemExit("APK filename must match ComicBox-*.apk")
digest = hashlib.sha256()
with apk.open("rb") as stream:
    for block in iter(lambda: stream.read(1024 * 1024), b""):
        digest.update(block)
manifest = dict(applicationId="com.comicbox.app", versionCode=code, versionName=name,
                tag="v" + name, apkName=apk.name, size=apk.stat().st_size,
                sha256=digest.hexdigest(), minSdk=26)
destination = apk.with_name("update.json")
destination.write_text(json.dumps(manifest, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
print(destination)
