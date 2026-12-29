from pathlib import Path
import hashlib
import sys
import json
from release import metadata, RULES, verify_version
import zipfile
from core import SHA, HERE

def check(ok, message):
    if not ok:
        raise ValueError(message)

def web_text(data):
    # Git may restore CRLF in a Windows checkout of the same source revision.
    return data.replace(b"\r\n", b"\n")

verify_version(sys.argv[1], allow_debug=True)
with zipfile.ZipFile(sys.argv[1]) as apk:
    check(apk.testzip() is None, "Invalid ZIP checksum")
    libs = [name for name in apk.namelist() if name.startswith("lib/") and name.endswith(".so")]
    check(libs == ["lib/arm64-v8a/libtomatocore.so"], "Unexpected native libraries")
    check(hashlib.sha256(apk.read(libs[0])).hexdigest() == SHA, "Unpinned TomatoCore")
    check(apk.read("assets/rules/main.json") == RULES.read_bytes(), "Rules differ")
    check(json.loads(apk.read("assets/rules/meta.json")) == metadata(), "Rules metadata mismatch")
    for name in ["desktop.js", "desktop.css", "bridge.js", "other.js", "books.svg"]:
        check(web_text(apk.read("assets/web/" + name)) == web_text((HERE.parent / name).read_bytes()), name)
    for name in ["mobile.css", "android.js"]:
        check(web_text(apk.read("assets/web/" + name)) == web_text((HERE / "app/src/main/assets/web" / name).read_bytes()), name)
    for name in ["Tomato-MIT.txt", "AGPL-3.0.txt", "so-novel-DISCLAIMER.md", "SOURCE.txt"]:
        check(apk.getinfo("assets/licenses/" + name).file_size > 0, name)
    check(not any(n.lower().endswith((".jks", ".p12", ".dpapi", ".keystore")) for n in apk.namelist()),
          "Private key material in APK")
    print("Verified ARM64 core, rules, shared assets and license notices.")
