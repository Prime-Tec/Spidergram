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
    adb("shell", "rm", "-f", "/sdcard/ui.xml")
    adb("shell", "uiautomator", "dump", "/sdcard/ui.xml")
    xml = adb("shell", "cat", "/sdcard/ui.xml").decode("utf-8", "replace")
    found = []
    for n in re.findall(r"<node [^>]*>", xml):
        a = dict(re.findall(r'([\w-]+)="([^"]*)"', n))
        x1, y1, x2, y2 = map(int, re.findall(r"-?\d+", a.get("bounds", "[0,0][0,0]"))[:4])
        found.append(((a.get("text") or a.get("content-desc") or ""), a.get("class", ""), (x1 + x2) // 2, (y1 + y2) // 2))
    return found


def spider_log():
    return adb("logcat", "-d", "-s", "SpiderLab:I").decode("utf-8", "replace")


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
        raise RuntimeError("no fields for a number; screen: " + texts())
    code = 3 if number.startswith("999") else 1
    # 1. Country code field (delete only existing digits so focus never jumps)
    cur_code, _, cx, cy = fields[0]
    adb("shell", "input", "tap", str(cx), str(cy))
    time.sleep(0.5)
    adb("shell", "input", "keyevent", "KEYCODE_MOVE_END")
    for _ in range(len(re.sub(r"\D", "", cur_code)) + 2):
        adb("shell", "input", "keyevent", "67")
    write(number[:code])
    time.sleep(0.8)
    # 2. Phone number field (NEVER backspace past empty, or Telegram jumps focus back to codeField!)
    fields = [n for n in nodes() if "EditText" in n[1]]
    cur_phone, _, px, py = fields[1]
    adb("shell", "input", "tap", str(px), str(py))
    time.sleep(0.5)
    existing_phone = re.sub(r"\D", "", cur_phone)
    if existing_phone:
        adb("shell", "input", "keyevent", "KEYCODE_MOVE_END")
        for _ in range(len(existing_phone)):
            adb("shell", "input", "keyevent", "67")
    write(number[code:])
    time.sleep(0.8)
    tap(r"^(done|next)$", 10)


def _is_code_screen(cur):
    if re.search(r"your phone number|country code", cur, re.I):
        return False
    return bool(re.search(r"check your telegram|we've sent|enter.*code|activation code|sent.*sms|phone verification|didn't get", cur, re.I))


def log_in(number):
    """Logs in on Telegram's test servers with a made-up number 99966XYYYY."""
    type_number(number)
    # Handle "Is this the correct number?" ("Yes") and optional permissions rationale ("Continue")
    time.sleep(1.5)
    end = time.time() + 55
    code_ready = False
    code_len = 5
    while time.time() < end:
        slog = spider_log()
        m_err = re.search(r"auth\.sendCode done resp=null err=(\S+)", slog)
        if m_err:
            raise RuntimeError("SEND_CODE_ERR: " + m_err.group(1))
        m_len = re.search(r"fillNextCodeParams .*len=(\d+)", slog)
        if m_len:
            parsed = int(m_len.group(1))
            if 5 <= parsed <= 6:
                code_len = parsed
        if re.search(r"LoginActivity\.setPage=[12]\b", slog):
            code_ready = True
            break
        cur = texts()
        if _is_code_screen(cur):
            code_ready = True
            break
        if re.search(r"flood|too many attempts|try again later|number is banned|invalid phone number|wrong country", cur, re.I):
            raise RuntimeError("SEND_CODE_ERR: " + cur[:300])
        if find(r"^(yes|continue|correct)$"):
            tap(r"^(yes|continue|correct)$", 5)
            time.sleep(2.0)
            continue
        time.sleep(1.2)
    if not code_ready:
        raise RuntimeError("no screen for the code; screen: " + texts())
    # LoginActivitySmsView plays a Lottie animation that blocks uiautomator dump,
    # and onShow() already focuses codeField[0] after SHOW_DELAY.
    time.sleep(1.8)
    code_fields = [n for n in nodes() if "EditText" in n[1]]
    if len(code_fields) >= 5:
        if 5 <= len(code_fields) <= 6:
            code_len = len(code_fields)
        adb("shell", "input", "tap", str(code_fields[0][2]), str(code_fields[0][3]))
        time.sleep(0.5)
    write(number[5] * code_len)
    time.sleep(3)
    end = time.time() + 45
    registered = False
    while time.time() < end:
        slog = spider_log()
        if "LoginActivity.onAuthSuccess" in slog:
            time.sleep(3)
            return
        if re.search(r"LoginActivity\.setPage=6\b", slog) or "SESSION_PASSWORD_NEEDED" in slog:
            raise RuntimeError("2FA_REQUIRED")
        m_sign = re.search(r"auth\.signIn done resp=null err=(\S+)", slog)
        if m_sign:
            raise RuntimeError("SIGN_IN_ERR: " + m_sign.group(1))
        m_up = re.search(r"auth\.signUp done resp=null err=(\S+)", slog)
        if m_up:
            raise RuntimeError("SIGN_UP_ERR: " + m_up.group(1))
        if re.search(r"LoginActivity\.setPage=5\b", slog) and not registered:
            registered = True
            time.sleep(1.5)
            fields = [n for n in nodes() if "EditText" in n[1]]
            if fields:
                adb("shell", "input", "tap", str(fields[0][2]), str(fields[0][3]))
                time.sleep(0.4)
            write("Lab")
            time.sleep(0.6)
            if find(r"^(done|next|sign up|continue)$"):
                tap(r"^(done|next|sign up|continue)$", 5)
            else:
                # Move from firstName to lastName, then submit
                adb("shell", "input", "keyevent", "KEYCODE_ENTER")
                time.sleep(0.4)
                adb("shell", "input", "keyevent", "KEYCODE_ENTER")
            time.sleep(2.0)
            if wait(r"^accept$", 5):
                tap(r"^accept$", 5)
            time.sleep(2.0)
            continue
        cur = texts()
        if re.search(r"new message|open navigation menu|chats|saved messages", cur, re.I) and not _is_code_screen(cur):
            return
        if re.search(r"two-step|enter.*password|cloud password", cur, re.I):
            raise RuntimeError("2FA_REQUIRED")
        if re.search(r"flood|too many|try again later", cur, re.I):
            raise RuntimeError("FLOOD_WAIT: " + cur[:200])
        if find(r"^(accept|continue)$"):
            tap(r"^(accept|continue)$", 5)
            time.sleep(1.5)
            continue
        time.sleep(1.5)
    raise RuntimeError("no list of chats; screen: " + texts())
