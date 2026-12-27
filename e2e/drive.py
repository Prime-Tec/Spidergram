# Starts the app, follows its test log, takes the pictures it asks for, restarts it once.
import base64, io, os, re, subprocess, sys, threading, time
from PIL import Image

PKG = "app.spidergram"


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


def launch():
    adb("shell", "am", "start", "-n", PKG + "/org.telegram.ui.LaunchActivity")


state = {"done": 0, "failed": 0, "passed": 0, "restart": False, "crash": False, "sigkill": False, "expect_kill_until": 0.0}
tail = []


def follow():
    p = subprocess.Popen(["adb", "logcat", "-v", "time", "E2E:I", "AndroidRuntime:E", "DEBUG:E", "libc:F", "tmessages:E", "*:S"], stdout=subprocess.PIPE)
    crash = 0
    for raw in p.stdout:
        line = raw.decode("utf-8", "replace").rstrip()
        m = re.match(r"^\S+ \S+ (./\S+?)\s*\(\s*\d+\): (.*)$", line)
        tag, text = (m.group(1), m.group(2)) if m else ("", line)
        if tag.endswith("/E2E"):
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
            elif text.startswith("DONE"):
                a = re.findall(r"\d+", text)
                state["passed"] += int(a[0])
                state["failed"] += int(a[1])
                state["done"] += 1
        elif "FATAL EXCEPTION" in text or tag.endswith("/DEBUG") or tag.endswith("/libc"):
            crash = 60
            if time.time() > state["expect_kill_until"]:
                state["crash"] = state["crash"] or "FATAL" in text or "signal" in text
        if crash > 0 and not tag.endswith("/E2E"):
            crash -= 1
            print("   ", tag, text[:300], flush=True)
        elif tag.endswith("/tmessages") and ("spidergram" in text or (tail and tail[-1] > time.time() - 0.05 and "at org.telegram" in text)):
            tail.append(time.time())
            if len(tail) < 400:
                print("    log", text[:300], flush=True)


threading.Thread(target=follow, daemon=True).start()
launch()
UPDATE = os.environ.get("UPDATE")   # an APK that is put over the first one instead of a mere restart
limit = time.time() + (48 if UPDATE else 30) * 60
second = False
while time.time() < limit and not state["crash"]:
    time.sleep(1)
    if state["sigkill"]:
        state["sigkill"] = False
        pids = adb("shell", "pidof", PKG).stdout.decode("utf-8", "replace").strip()
        print("== sending real SIGKILL (-9) to pids:", pids, flush=True)
        for pid in pids.split():
            adb("shell", "kill", "-9", pid)
        time.sleep(2)
        launch()
    if state["done"] == 1 and not second:
        if not state["restart"]:
            break  # it ended early
        second = True
        print("== restarting the app", flush=True)
        time.sleep(3)
        adb("shell", "am", "force-stop", PKG)
        time.sleep(2)
        if UPDATE:
            print("== updating:", adb("install", "-r", "-g", UPDATE, timeout=300).stdout.decode().strip()[-200:], flush=True)
            adb("shell", "setprop", "debug.spider.upgrade", "1")
        launch()
    elif state["done"] >= 2:
        break
time.sleep(3)
shot("99-last")
print("== passed %d, failed %d, finished runs %d, crash %s" % (state["passed"], state["failed"], state["done"], state["crash"]))
sys.exit(0 if state["done"] == 2 and not state["failed"] and not state["crash"] else 1)
