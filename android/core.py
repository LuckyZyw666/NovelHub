"""Prepare the pinned upstream Android PIE, or build it in a disposable checkout."""
import argparse
import hashlib
from pathlib import Path
import shutil
import subprocess
import tempfile
import urllib.request

HERE = Path(__file__).resolve().parent
OUT = HERE / "app/src/main/jniLibs/arm64-v8a/libtomatocore.so"
REV = "7f45465c0f474fcec2aa5f3826d5201ae6474ab9"
SHA = "578cd7551110860c378a7a8b41d87482e610d91f31d29bb205937eb0c22fc13c"
URL = ("https://github.com/zhongbai2333/Tomato-Novel-Downloader/releases/"
       "download/v2.5.3/TomatoNovelDownloader-Android_arm64-v2.5.3")


def build(source, work, public):
    tree = work / "core"
    subprocess.run(["git", "clone", "--no-checkout", source.resolve(), tree], check=True)
    subprocess.run(["git", "checkout", "--detach", REV], cwd=tree, check=True)
    if public:
        import sys
        subprocess.run([sys.executable, "scripts/prepare-public-build.py"], cwd=tree, check=True)
    else:
        api = source.resolve().parent / "Tomato-Novel-Official-API"
        if not api.is_dir():
            raise SystemExit("Missing sibling Tomato-Novel-Official-API. Use the release or --public (limited search).")
        shutil.copytree(api, work / api.name, ignore=shutil.ignore_patterns(".git", "target"))
    import os
    subprocess.run(["cargo", "ndk", "-t", "arm64-v8a", "-p", "26", "build",
                    "--release", "--no-default-features", "--features",
                    "no-official-api" if public else "official-api"], cwd=tree, check=True,
                   env={**os.environ, "CARGO_TARGET_DIR": str(tree / "target"),
                        "RUSTFLAGS": "-C link-arg=-Wl,-z,max-page-size=16384"})
    return tree / "target/aarch64-linux-android/release/tomato-novel-downloader"


def verify(file, release=True):
    data = file.read_bytes()
    digest = hashlib.sha256(data).hexdigest()
    if release and digest != SHA:
        raise SystemExit("TomatoCore SHA-256 mismatch")
    if data[:6] != b"\x7fELF\x02\x01" or data[16:20] != b"\x03\0\xb7\0" or b"/system/bin/linker64\0" not in data:
        raise SystemExit("Expected an Android AArch64 PIE executable")
    print("TomatoCore ARM64", digest)


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    group = parser.add_mutually_exclusive_group()
    group.add_argument("--file", type=Path, help="Verify an offline copy of the official release")
    group.add_argument("--source", type=Path, help="Local upstream git repository (requires cargo-ndk)")
    parser.add_argument("--public", action="store_true", help="Build without the private API")
    args = parser.parse_args()
    if args.public and not args.source:
        parser.error("--public requires --source")
    OUT.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=OUT.parent) as temp:
        work = Path(temp)
        if args.source:
            binary = build(args.source, work, args.public)
        elif args.file:
            binary = args.file
        elif OUT.exists():
            binary = OUT
        else:
            binary = work / "release"
            with urllib.request.urlopen(URL, timeout=90) as response, binary.open("wb") as out:
                shutil.copyfileobj(response, out)
        verify(binary, not args.source)
        if binary != OUT:
            shutil.copyfile(binary, work / "verified")
            (work / "verified").replace(OUT)
