"""Shared inputs and SDK checks for NovelHub releases."""
import hashlib
import json
import os
from pathlib import Path
import subprocess
import re
from core import HERE

PROPS = dict(line.split("=", 1) for line in (HERE / "version.properties").read_text().splitlines()
             if line.strip() and not line.startswith("#"))
NAME = PROPS["versionName"]
CODE = int(PROPS["versionCode"])
ASSET = f"NovelHub-{NAME}-arm64-v8a.apk"
RULES = HERE / "app/src/main/assets/rules/main.json"


def digest(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def metadata():
    return dict(schemaVersion=int(PROPS["rulesSchemaVersion"]), rulesVersion=int(PROPS["rulesVersion"]),
                sha256=digest(RULES), count=len(json.loads(RULES.read_bytes())), source="bundled")


def tool(name):
    sdk = os.getenv("ANDROID_HOME") or os.getenv("ANDROID_SDK_ROOT")
    if not sdk:
        return name
    suffix = (".bat" if name == "apksigner" else ".exe") if os.name == "nt" else ""
    return str(Path(sdk) / "build-tools/35.0.0" / (name + suffix))


def verify_version(path, allow_debug=False):
    out = subprocess.check_output([tool("aapt2"), "dump", "badging", path]).decode(errors="replace")
    match = re.search(r"package: name='([^']+)' versionCode='(\d+)' versionName='([^']+)'", out)
    expected = [("com.novelhub.android", str(CODE), NAME)]
    if allow_debug:
        expected.append(("com.novelhub.android.debug", str(CODE), NAME + "-debug"))
    if not allow_debug and "application-debuggable" in out:
        raise ValueError("Debug APK cannot be published")
    if not match or match.groups() not in expected:
        raise ValueError(f"Unexpected package or version, expected {expected}")
