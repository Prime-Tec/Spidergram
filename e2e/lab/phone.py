"""Fingers for the emulator: finds things on the screen by their text and taps them."""
import re
import subprocess
import time

PKG = "app.spidergram"


def adb(*a):
    return subprocess.run(["adb", *a], capture_output=True, timeout=90).stdout


def launch():
    adb("shell", "am", "start", "-n", PKG + "/org.telegram.ui.LaunchActivity")


def nodes():
    """[(text, class, x, y)] of what is on the screen."""
    adb("shell", "uiautomator", "dump", "/sdcard/ui.xml")
    xml = adb("shell", "cat", "/sdcard/ui.xml").decode("utf-8", "replace")
    found = []
    for n in re.findall(r"<node [^>]*>", xml):
        a = dict(re.findall(r'([\w-]+)="([^"]*)"', n))
        x1, y1, x2, y2 = map(int, re.findall(r"-?\d+", a.get("bounds", "[0,0][0,0]"))[:4])
        found.append(((a.get("text") or a.get("content-desc") or ""), a.get("class", ""), (x1 + x2) // 2, (y1 + y2) // 2))
    return found


def texts():
    return " | ".join(t for t, *_ in nodes() if t)[:800]


def find(pattern, cls=""):
    return [n for n in nodes() if re.search(pattern, n[0], re.I) and cls in n[1]]


def wait(pattern, seconds=30):
    end = time.time() + seconds
    while time.time() < end:
        if find(pattern):
            return True
        time.sleep(1)
    return False


def tap(pattern, seconds=30, cls=""):
    end = time.time() + seconds
    while time.time() < end:
        hit = find(pattern, cls)
        if hit:
            adb("shell", "input", "tap", str(hit[-1][2]), str(hit[-1][3]))
            time.sleep(1.2)
            return
        time.sleep(1)
    raise RuntimeError("nothing on the screen says " + pattern)


def write(text):
    for c in text:
        adb("shell", "input", "text", c)


def shot(path):
    open(path, "wb").write(adb("exec-out", "screencap", "-p"))


def type_number(number):
    """From the first screen to a number that has been sent off. The first field takes the code of the country."""
    if not [n for n in nodes() if "EditText" in n[1]]:
        tap(r"^start messaging$", 40)
    time.sleep(2)
    fields = [n for n in nodes() if "EditText" in n[1]]
    if len(fields) < 2:
        raise RuntimeError("no fields for a number")
    code = 3 if number.startswith("999") else 1
    for (_, _, x, y), part in zip(fields[:2], (number[:code], number[code:])):
        adb("shell", "input", "tap", str(x), str(y))
        time.sleep(0.5)
        adb("shell", "input", "keyevent", "KEYCODE_MOVE_END")
        for _ in range(12):
            adb("shell", "input", "keyevent", "67")
        write(part)
        time.sleep(0.5)
    tap(r"^(done|next)$", 10)


def log_in(number):
    """Logs in on Telegram's test servers with a made-up number 99966XYYYY."""
    type_number(number)
    # Handle "Is this the correct number?" and optional permissions rationale ("Continue")
    for _ in range(3):
        if wait(r"code|telegram messages|verification|sms", 5):
            break
        if find(r"^(yes|continue|correct|ok)$"):
            tap(r"^(yes|continue|correct|ok)$", 5)
            time.sleep(1.5)
    if not wait(r"code|telegram messages|verification|sms", 45):
        raise RuntimeError("no screen for the code; screen: " + texts())
    code_fields = [n for n in nodes() if "EditText" in n[1]]
    if code_fields:
        adb("shell", "input", "tap", str(code_fields[0][2]), str(code_fields[0][3]))
        time.sleep(0.5)
    write(number[5] * 5)
    time.sleep(3)
    end = time.time() + 45
    while time.time() < end:
        cur = texts()
        if re.search(r"new message|open navigation menu|chats|saved messages", cur, re.I):
            return
        if re.search(r"two-step|enter.*password|cloud password", cur, re.I):
            raise RuntimeError("2FA_REQUIRED")
        if re.search(r"flood|too many|try again later", cur, re.I):
            raise RuntimeError("FLOOD_WAIT: " + cur[:200])
        if re.search(r"first name|your info|sign up", cur, re.I):
            fields = [n for n in nodes() if "EditText" in n[1]]
            if fields:
                adb("shell", "input", "tap", str(fields[0][2]), str(fields[0][3]))
                time.sleep(0.5)
            write("Lab")
            time.sleep(0.5)
            tap(r"^(done|next|sign up|continue)$", 10)
            if wait(r"^accept$", 6):
                tap(r"^accept$", 5)
            time.sleep(2)
            continue
        if re.search(r"^accept$|^continue$", cur, re.I):
            tap(r"^(accept|continue)$", 5)
            time.sleep(1.5)
            continue
        time.sleep(1.5)
    raise RuntimeError("no list of chats; screen: " + texts())
