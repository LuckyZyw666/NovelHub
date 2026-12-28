"""Test the Android login sequence against the pinned Windows core, without a device."""
import json
import os
from pathlib import Path
import secrets
import socket
import subprocess
import tempfile
import time
from urllib.error import HTTPError
from urllib.request import build_opener, ProxyHandler, Request

core = Path("target/desktop-cache/core.exe").resolve()
password = secrets.token_hex(32)
with socket.socket() as sock:
    sock.bind(("127.0.0.1", 0))
    address = "127.0.0.1:" + str(sock.getsockname()[1])
base = "http://" + address
opener = build_opener(ProxyHandler({}))


def call(path, payload=None, cookie=None):
    headers = {"Origin": base, "Content-Type": "application/json"}
    if cookie:
        headers["Cookie"] = cookie
    data = json.dumps(payload).encode() if payload is not None else None
    return opener.open(Request(base + path, data=data, headers=headers), timeout=5)


with tempfile.TemporaryDirectory() as work:
    proc = subprocess.Popen([core, "--server", "--data-dir", work], cwd=work,
                            env={**os.environ, "TOMATO_WEB_ADDR": address, "CARGO": "managed",
                                 "TOMATO_WEB_PASSWORD": password},
                            stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL,
                            stderr=subprocess.DEVNULL, creationflags=subprocess.CREATE_NO_WINDOW)
    try:
        for _ in range(80):
            try:
                call("/api/status")
            except HTTPError as e:
                if e.code != 401:
                    raise
                break
            except OSError:
                time.sleep(.2)
            else:
                raise RuntimeError("unauthorized access allowed")
        else:
            raise TimeoutError("core unavailable")
        with call("/api/login", {"password": password}) as response:
            session = next(c for c in response.headers.get_all("Set-Cookie") if
                           c.startswith("tomato_session=") and "HttpOnly" in c).split(";")[0]
        status = json.load(call("/api/status", cookie=session))
        assert status["locked"] and status["bind_addr"] == address and status["version"] == "2.5.3"
        assert json.load(call("/api/config", {"novel_format": "txt"}, session))["ok"]
        assert json.load(call("/api/config", cookie=session))["novel_format"] == "txt"
        print("OK: anonymous 401, HttpOnly login, authenticated GET and POST")
    finally:
        proc.terminate()
        proc.wait(timeout=8)
