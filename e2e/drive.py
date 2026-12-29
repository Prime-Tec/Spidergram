# Starts the app, follows its test log, takes the pictures it asks for, restarts it once.
import base64, io, os, re, subprocess, sys, threading, time, urllib.request
from PIL import Image

PKG = "app.spidergram"
SERVER_PORT = 8099
SERVER_URL = "http://127.0.0.1:%d/" % SERVER_PORT
HERE = os.path.dirname(os.path.abspath(__file__))


def adb(*a, **k):
    return subprocess.run(["adb", *a], capture_output=True, timeout=k.get("timeout", 120))


def shot(name):
    png = adb("exec-out", "screencap", "-p").stdout
    try:
        im = Image.open(io.BytesIO(png)).convert("RGB")
    except Exception as e:
        print("no picture", name, e, len(png))
        return
    im = im.resize((540, im.height * 540 // im.width), Image.LANCZOS)
    b = io.BytesIO()
    im.save(b, "JPEG", quality=72)
    t = base64.b64encode(b.getvalue()).decode()
    print("IMGBEGIN %s %d" % (name, len(t)))
    for i in range(0, len(t), 3000):
        print("IMG %s" % t[i:i + 3000])
    print("IMGEND %s" % name, flush=True)


def refresh_app_pids():
    try:
        out = adb("shell", "pidof", PKG, timeout=15).stdout.decode("utf-8", "replace").strip()
        for p in out.split():
            if p.isdigit():
                state["app_pids"].add(p)
    except Exception:
        pass


def server_alive():
    try:
        with urllib.request.urlopen(SERVER_URL, timeout=3) as resp:
            return resp.status == 200
    except Exception:
        return False


def ensure_server():
    if server_alive():
        return True
    print("== test server %s did not respond" % SERVER_URL, flush=True)
    try:
        with open("/tmp/server.log", "r", encoding="utf-8", errors="replace") as f:
            lines = f.readlines()[-10:]
            for ln in lines:
                print("    server.log:", ln.rstrip(), flush=True)
    except Exception:
        pass
    if state["server_restarts"] >= 1:
        print("== test server restart already used once; not restarting again", flush=True)
        return False
    state["server_restarts"] += 1
    print("== restarting test server (attempt %d/1)" % state["server_restarts"], flush=True)
    logf = open("/tmp/server.log", "ab")
    subprocess.Popen([sys.executable, os.path.join(HERE, "server.py"), str(SERVER_PORT)], stdout=logf, stderr=subprocess.STDOUT)
    for _ in range(20):
        time.sleep(0.25)
        if server_alive():
            print("== test server recovered on port %d" % SERVER_PORT, flush=True)
            return True
    print("== test server failed to recover after restart", flush=True)
    return False


def launch():
    adb("shell", "am", "start", "-n", PKG + "/org.telegram.ui.LaunchActivity")
    time.sleep(1)
    refresh_app_pids()


def classify_crash_line(tag, pid, text, app_pids, ctx):
    """Returns (is_app_crash, should_print_lines) while ignoring crashes of unrelated system processes."""
    if tag.endswith("/AndroidRuntime"):
        if "FATAL EXCEPTION" in text:
            ctx["java_pending"] = True
            ctx["java_pid"] = pid
            ours = bool(pid and pid in app_pids)
            return (ours, 60)
        if ctx.get("java_pending") and "Process:" in text:
            ctx["java_pending"] = False
            ours = (PKG in text) or bool(pid and pid in app_pids) or bool(ctx.get("java_pid") and ctx["java_pid"] in app_pids)
            return (ours, 60 if ours else 0)
        return (False, 0)
    if tag.endswith("/DEBUG"):
        if "*** *** ***" in text:
            ctx["debug_ours"] = False
            ctx["debug_proc_seen"] = False
            return (False, 0)
        pm = re.search(r"pid:\s*(\d+).*?>>>\s*(.+?)\s*<<<", text)
        if pm:
            dpid, dproc = pm.group(1), pm.group(2)
            ours = (PKG in dproc) or (dpid in app_pids)
            ctx["debug_ours"] = ours
            ctx["debug_proc_seen"] = True
            return (False, 60 if ours else 0)
        if "signal " in text or "Fatal signal" in text:
            ours = bool(ctx.get("debug_ours"))
            return (ours, 60 if ours else 0)
        return (False, 0)
    if tag.endswith("/libc"):
        ours = bool(pid and pid in app_pids) or (PKG in text) or any(("pid %s " % ap in text or "pid %s(" % ap in text) for ap in app_pids)
        is_fatal = ("FATAL" in text or "Fatal" in text or "signal" in text)
        return (ours and is_fatal, 60 if ours else 0)
    return (False, 0)


state = {
    "done": 0,
    "empty": False,
    "end": False,
    "failed": 0,
    "passed": 0,
    "restart": False,
    "crash": False,
    "sigkill": False,
    "expect_kill_until": 0.0,
    "app_pids": set(),
    "server_restarts": 0,
}
tail = []


def follow():
    p = subprocess.Popen(["adb", "logcat", "-v", "time", "E2E:I", "AndroidRuntime:E", "DEBUG:E", "libc:F", "tmessages:E", "*:S"], stdout=subprocess.PIPE)
    crash = 0
    ctx = {"java_pending": False, "java_pid": "", "debug_ours": False, "debug_proc_seen": False}
    for raw in p.stdout:
        line = raw.decode("utf-8", "replace").rstrip()
        m = re.match(r"^\S+ \S+ (./\S+?)\s*\(\s*(\d+)\): (.*)$", line)
        tag, pid, text = (m.group(1), m.group(2), m.group(3)) if m else ("", "", line)
        if tag.endswith("/E2E"):
            if pid:
                state["app_pids"].add(pid)
            print(time.strftime("%H:%M:%S"), text, flush=True)
            if text.startswith("SHOT "):
                name = text[5:].strip()
                shot(name)
                adb("shell", "setprop", "debug.spider.shot", name)
            elif text.startswith("FONT "):
                scale = text[5:].strip()
                adb("shell", "settings", "put", "system", "font_scale", scale)
                time.sleep(1.5)
                adb("shell", "setprop", "debug.spider.font", scale)
            elif text.startswith("SIGKILL_NOW"):
                state["expect_kill_until"] = time.time() + 10.0
                state["sigkill"] = True
            elif text.startswith("RESTART"):
                state["restart"] = True
            elif text == "END":
                state["end"] = True
            elif text.startswith("DONE"):
                a = re.findall(r"\d+", text)
                state["empty"] |= int(a[0]) == 0
                state["passed"] += int(a[0])
                state["failed"] += int(a[1])
                state["done"] += 1
        elif tag.endswith("/AndroidRuntime") or tag.endswith("/DEBUG") or tag.endswith("/libc"):
            is_app_crash, print_lines = classify_crash_line(tag, pid, text, state["app_pids"], ctx)
            if print_lines > 0:
                crash = max(crash, print_lines)
            if is_app_crash and time.time() > state["expect_kill_until"]:
                state["crash"] = True
        if crash > 0 and not tag.endswith("/E2E"):
            crash -= 1
            print("   ", tag, text[:300], flush=True)
        elif tag.endswith("/tmessages") and ("spidergram" in text or (tail and tail[-1] > time.time() - 0.05 and "at org.telegram" in text)):
            tail.append(time.time())
            if len(tail) < 400:
                print("    log", text[:300], flush=True)


def main():
    ensure_server()
    threading.Thread(target=follow, daemon=True).start()
    launch()
    UPDATE = os.environ.get("UPDATE")   # an APK that is put over the first one instead of a mere restart
    # The messages for later end with a kill, not with a restart: that is one run of the app for the count.
    runs = 1 if os.environ.get("PART") == "later" else 2
    limit = time.time() + (55 if UPDATE or os.environ.get("PART") else 30) * 60
    second = False
    last_health_check = time.time()
    while time.time() < limit and not state["crash"]:
        time.sleep(1)
        now = time.time()
        if now - last_health_check >= 10.0:
            last_health_check = now
            ensure_server()
            refresh_app_pids()
        if state["sigkill"]:
            state["sigkill"] = False
            pids = adb("shell", "pidof", PKG).stdout.decode("utf-8", "replace").strip()
            print("== sending real SIGKILL (-9) to pids:", pids, flush=True)
            for pid in pids.split():
                adb("shell", "kill", "-9", pid)
            time.sleep(2)
            ensure_server()
            launch()
        if state["done"] == 1 and not second:
            if not state["restart"]:
                break  # it ended early
            second = True
            print("== restarting the app", flush=True)
            time.sleep(3)
            adb("shell", "am", "force-stop", PKG)
            time.sleep(2)
            ensure_server()
            if UPDATE:
                print("== updating:", adb("install", "-r", "-g", UPDATE, timeout=300).stdout.decode().strip()[-200:], flush=True)
                adb("shell", "setprop", "debug.spider.upgrade", "1")
            launch()
        elif state["done"] >= 2:
            break
    time.sleep(3)
    shot("99-last")
    print("== passed %d, failed %d, finished runs %d, crash %s" % (state["passed"], state["failed"], state["done"], state["crash"]))
    whole = state["done"] == runs and state["end"] and not state["empty"]
    if not whole:
        print("== it did not come to the end")
    sys.exit(0 if whole and not state["failed"] and not state["crash"] else 1)


if __name__ == "__main__":
    main()
