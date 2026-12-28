"""Exercise the packaged binary on a connected arm64 device without installing the APK."""
import json
import secrets
import subprocess
import time
from urllib.error import HTTPError
from urllib.request import build_opener, ProxyHandler, Request
from core import OUT


def adb(*args):
    return subprocess.check_output(["adb", *args], text=True).strip()


token = secrets.token_hex(32)
root = "/data/local/tmp/novelhub-" + secrets.token_hex(8)
port = str(secrets.randbelow(26000) + 30000)
forward = None
adb("shell", "mkdir", root)
try:
    adb("push", str(OUT), root + "/core")
    forward = adb("forward", "tcp:0", "tcp:" + port)
    proc = subprocess.Popen(["adb", "shell", f"cd {root} && chmod 700 core && echo $$ > pid && "
                             f"export TOMATO_WEB_ADDR=127.0.0.1:{port} CARGO=managed && "
                             "read TOMATO_WEB_PASSWORD && export TOMATO_WEB_PASSWORD && "
                             "exec ./core --server --data-dir ."], stdin=subprocess.PIPE, text=True)
    proc.stdin.write(token + "\n")
    proc.stdin.close()
    opener = build_opener(ProxyHandler({}))
    url = f"http://127.0.0.1:{forward}/api/status"
    headers = {"Host": f"127.0.0.1:{port}"}
    for _ in range(100):
        if proc.poll() is not None:
            raise RuntimeError("Core exited")
        try:
            opener.open(Request(url, headers=headers), timeout=2)
        except HTTPError as e:
            if e.code != 401:
                raise
            break
        except OSError:
            time.sleep(.25)
        else:
            raise RuntimeError("Unlocked /api/status")
    else:
        raise TimeoutError("Core did not start")
    headers["x-tomato-password"] = token
    status = json.load(opener.open(Request(url, headers=headers), timeout=5))
    if not status["locked"] or status["version"] != "2.5.3" or status["bind_addr"] != headers["Host"]:
        raise RuntimeError(status)
    print("OK: anonymous 401, authenticated 200", status["version"])
finally:
    if forward:
        adb("forward", "--remove", "tcp:" + forward)
    adb("shell", f'cd {root} && if [ -f pid ] && [ "$(readlink /proc/$(cat pid)/exe)" = "{root}/core" ]; then kill "$(cat pid)"; fi')
    adb("shell", "rm", "-rf", root)
