"""Generate Release assets from a verified, signed ARM64 APK."""
import argparse
from datetime import date, datetime, timezone
import json
from pathlib import Path
import subprocess
from urllib.parse import urlsplit
from release import HERE, NAME, CODE, ASSET, digest, metadata, tool, verify_version

REPO = "LuckyZyw666/NovelHub"
BASE = f"https://github.com/{REPO}/releases"


def https(value):
    url = urlsplit(value)
    if (url.scheme != "https" or not url.hostname or url.username is not None or url.fragment
            or "\\" in value or any(c.isspace() for c in value) or url.port == 0):
        raise argparse.ArgumentTypeError("Expected HTTPS URL without credentials or fragment")
    return value


def prefix(value):
    if "?" in value:
        raise argparse.ArgumentTypeError("Unexpected query in mirror prefix")
    return https(value).rstrip("/") + "/"


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("apk", type=Path)
    parser.add_argument("--notes", required=True)
    parser.add_argument("--rules-notes", default="")
    parser.add_argument("--published-at", type=date.fromisoformat, help="Original APK release date (YYYY-MM-DD)")
    parser.add_argument("--min-app-version-code", type=int, default=1, help="Minimum app build for these rules")
    parser.add_argument("--mirror", action="append", type=prefix, default=[])
    parser.add_argument("--apk-mirror", action="append", type=https, default=[])
    parser.add_argument("--rules-mirror", action="append", type=https, default=[])
    parser.add_argument("--rules-url", type=https, default=(
        f"https://raw.githubusercontent.com/{REPO}/main/android/app/src/main/assets/rules/main.json"))
    parser.add_argument("--output", type=Path, default=HERE.parent / "dist/android")
    args = parser.parse_args()
    apk = args.apk
    if apk.name != ASSET:
        parser.error(f"Expected {ASSET}")
    if not 1 <= args.min_app_version_code <= CODE:
        parser.error("Invalid minimum build for rules")
    verify_version(apk)
    subprocess.run([tool("apksigner"), "verify", apk], check=True)
    now = datetime.now(timezone.utc)
    day = now.date().isoformat()
    sha = digest(apk)
    rules = metadata()
    data = dict(schemaVersion=1, updatedAt=now.strftime("%Y-%m-%dT%H:%M:%SZ"), mirrors=args.mirror,
                android=dict(versionCode=CODE, versionName=NAME, minSupportedVersionCode=1,
                             forceUpdate=False, publishedAt=str(args.published_at or day), notes=args.notes, assetName=ASSET,
                             url=f"{BASE}/download/v{NAME}/{ASSET}", mirrorUrls=args.apk_mirror,
                             size=apk.stat().st_size, sha256=sha, releasePageUrl=f"{BASE}/tag/v{NAME}"),
                rules=dict(schemaVersion=rules["schemaVersion"], version=rules["rulesVersion"],
                           minAppVersionCode=args.min_app_version_code, updatedAt=day, notes=args.rules_notes, url=args.rules_url,
                           mirrorUrls=args.rules_mirror, sha256=rules["sha256"], count=rules["count"]),
                ios=None)
    args.output.mkdir(parents=True, exist_ok=True)
    manifest = args.output / "latest.json"
    manifest.write_text(json.dumps(data, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    (args.output / "SHA256SUMS.txt").write_text(
        f"{sha}  {ASSET}\n{digest(manifest)}  latest.json\n", encoding="ascii")
    print(manifest)


if __name__ == "__main__":
    main()
