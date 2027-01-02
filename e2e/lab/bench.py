"""The test bench on one machine: an emulator with the app, the app for Windows (its page and its engine) and the
mailbox server of the bench. Made for GitHub Actions (ubuntu, see .github/workflows/spidergram-check.yml).

    bench.py build            both apps for the bench, looked through by the guards
    bench.py up               server, page of the PC app, emulator with the app installed
    bench.py run <group>...   some groups of functions (groups.json), or "all"
    bench.py login            made-up accounts on Telegram's test servers; off unless LAB_LOGIN=1
    bench.py summary          one table; the code is 1 if something failed or left no result
    bench.py list             the groups

A group has up to three legs: "android" (stages of the self-test in the emulator, a made-up Telegram), "pc" (tests
of the engine) and "live" (e2e/lab/live/<group>.py, needs the accounts). A leg that should be there and has left
no result counts as failed. A stage of the self-test uses what the stages before it have left (the order is in
SpiderE2E.run), so "list", "many" or "files" stand in several groups.
"""
import json
import os
import random
import re
import subprocess
import sys
import time
import urllib.request

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.abspath(os.path.join(HERE, "..", ".."))
PC_DIR = os.environ.get("PC_DIR", "/tmp/pc")
OUT = os.environ.get("LAB_OUT", "/tmp/lab")
RESULTS = os.path.join(OUT, "results")
PKG = "app.spidergram"
APK = os.path.join(ROOT, "TMessagesProj_AppStandalone/build/outputs/apk/afat/debug/app.apk")
GROUPS = json.load(open(os.path.join(HERE, "groups.json"), encoding="utf-8"))
LOGIN = os.environ.get("LAB_LOGIN") == "1"
# Telegram's test servers (TMessagesProj/jni/tgnet/ConnectionsManager.cpp, initDatacenters + my.telegram.org DC1)
TEST_SERVERS = ["149.154.175.10", "149.154.175.40", "149.154.167.40", "149.154.175.117"]
os.environ["PATH"] = os.pathsep.join([os.environ.get("ANDROID_HOME", "") + "/platform-tools", os.environ["PATH"]])
ENV = dict(os.environ, SPIDER_TESTLAB="1", PC_DIR=PC_DIR, LAB_ROOT=ROOT, NODE_OPTIONS="--max-old-space-size=6144")


def say(*a):
    print(time.strftime("== %H:%M:%S"), *a, flush=True)


def sh(cmd, log=None, cwd=ROOT, timeout=2400, env=None, tail=40):
    """Runs it; with a log the output goes there and only its end is shown when it fails."""
    out = open(log, "w") if log else None
    try:
        code = subprocess.run(cmd, shell=isinstance(cmd, str), cwd=cwd, env=dict(ENV, **(env or {})), stdout=out,
                              stderr=subprocess.STDOUT if out else None, timeout=timeout).returncode
    except subprocess.TimeoutExpired:
        code = 124
    if code and log:
        print("".join(open(log, errors="replace").readlines()[-tail:]), flush=True)
    return code


def adb(*a, timeout=120):
    return subprocess.run(["adb", *a], capture_output=True, timeout=timeout).stdout.decode("utf-8", "replace").strip()


def prop(name, value):
    adb("shell", "setprop %s '%s'" % (name, value))


def daemon(cmd, log, cwd=ROOT):
    return subprocess.Popen(cmd, cwd=cwd, env=ENV, stdout=open(log, "w"), stderr=subprocess.STDOUT, start_new_session=True)


def result(group, leg, passed, failed, code, note=""):
    ok = code == 0 and not failed and passed > 0
    r = {"group": group, "leg": leg, "passed": passed, "failed": failed, "status": "pass" if ok else "fail", "note": note}
    json.dump(r, open(os.path.join(RESULTS, "%s.%s.json" % (group, leg)), "w"))
    say("%s / %s: %s, passed %d, failed %d %s" % (group, leg, r["status"], passed, failed, note))


# ---- the two apps -------------------------------------------------------------------------------

def build():
    os.makedirs(RESULTS, exist_ok=True)
    say("the app for Windows")
    pc = subprocess.Popen(["bash", "-c", """set -e
        git config --global url."https://github.com/".insteadOf "ssh://git@github.com/"
        git config --global --add url."https://github.com/".insteadOf "git@github.com:"
        node "$LAB_ROOT/e2e/pc_stickers.mjs" src/spidergram/runtime/cross.test.ts
        npm ci --no-audit --no-fund
        npm i --no-save --no-audit --no-fund playwright-core@1.57.0
        SPIDER_TESTLAB=1 VITE_DISABLE_SOURCEMAP=1 npm run build:production
        node scripts/testlab/guard.mjs --mode lab dist"""], cwd=PC_DIR, env=ENV, stdout=open(OUT + "/pc-build.log", "w"), stderr=subprocess.STDOUT)
    bad = sh("python3 e2e/lab/guard.py self-test && python3 e2e/libs.py")
    say("the app for Android")
    bad = bad or sh("./gradlew.real --build-cache :TMessagesProj_AppStandalone:assembleAfatDebug", OUT + "/gradle.log")
    bad = bad or sh(["python3", "e2e/lab/guard.py", "lab", APK])
    sh("./gradlew.real --stop", OUT + "/stop.log")
    if pc.wait():
        print("".join(open(OUT + "/pc-build.log", errors="replace").readlines()[-60:]))
        bad = 1
    say("built" if not bad else "NOT built")
    return bad


# ---- the bench ----------------------------------------------------------------------------------

def server_up():
    try:
        return urllib.request.urlopen("http://127.0.0.1:8099/", timeout=3).status == 200
    except Exception:
        return False


def start_server():
    """A new, empty one: a group does not find the letters of the group before it."""
    pid = OUT + "/server.pid"
    if os.path.exists(pid):
        subprocess.run(["kill", open(pid).read()], stderr=subprocess.DEVNULL)
        time.sleep(1)
    p = daemon(["python3", os.path.join(HERE, "server_lab.py"), "8099"], OUT + "/server.log")
    open(pid, "w").write(str(p.pid))
    for _ in range(40):
        time.sleep(0.5)
        if server_up():
            return True
    print(open(OUT + "/server.log").read()[-3000:])
    return False


def firewall(test_servers):
    """The emulator reaches this machine and, for the accounts, Telegram's test servers. Nothing else, ever."""
    rules = ["iptables -F OUTPUT", "iptables -A OUTPUT -o lo -j ACCEPT", "iptables -A OUTPUT -d 10.0.2.0/24 -j ACCEPT"]
    if test_servers:
        rules += ["iptables -A OUTPUT -d %s -j ACCEPT" % ip for ip in TEST_SERVERS]
    rules += ["iptables -A OUTPUT -j REJECT", "ip6tables -F OUTPUT", "ip6tables -A OUTPUT -o lo -j ACCEPT", "ip6tables -A OUTPUT -j REJECT"]
    adb("shell", "; ".join(rules))
    return "REJECT" in adb("shell", "iptables -S OUTPUT")


def up():
    os.makedirs(RESULTS, exist_ok=True)
    if not start_server():
        return 1
    daemon(["python3", "-m", "http.server", "1234", "--bind", "127.0.0.1", "-d", PC_DIR + "/dist"], OUT + "/page.log")
    if sh(["bash", "e2e/lab/emulator.sh"], OUT + "/emulator.log", timeout=900):
        return 1
    if not firewall(False):
        say("the emulator is not cut off from the network")
        return 1
    print(adb("install", "-r", "-g", APK, timeout=400)[-200:])
    say("the bench is up")
    return 0


# ---- the groups ---------------------------------------------------------------------------------

def vitest(name, tests, log, env=None, timeout=900):
    report = OUT + "/%s.vitest.json" % name
    code = sh(["npx", "vitest", "run", "--config", "vitest.spidergram.config.ts", "--reporter=default", "--reporter=json",
               "--outputFile=" + report] + tests, log, cwd=PC_DIR, env=env, timeout=timeout)
    try:
        r = json.load(open(report))
        return r["numPassedTests"], r["numFailedTests"], code
    except Exception:
        return 0, 1, code or 1


def android(group, g):
    start_server()
    adb("shell", "am", "force-stop", PKG)
    adb("shell", "pm", "clear", PKG)
    sh(["adb", "install", "-r", "-g", APK], OUT + "/install.log")   # the permissions again
    firewall(False)
    adb("logcat", "-c")
    prop("debug.spider.e2e", "1")
    prop("debug.spider.part", g.get("part", ""))
    prop("debug.spider.upgrade", "")
    prop("debug.spider.only", ",".join(g["android"]))
    beside = None
    if "beside" in g:
        b = g["beside"]
        beside = subprocess.Popen([sys.executable, os.path.abspath(__file__), "beside", group], env=ENV)
    log = OUT + "/%s.android.log" % group
    env = {"PART": g["part"]} if "part" in g else {}
    code = sh(["python3", "e2e/drive.py"], log, timeout=2400, env=env, tail=5)
    text = open(log, errors="replace").read()
    m = re.search(r"== passed (\d+), failed (\d+), finished runs (\d+), crash (\w+)", text)
    lines = text.splitlines()
    printed = set()
    for idx, line in enumerate(lines):
        if re.search(r"\bFAIL|FATAL|did not come to the end", line):
            for j in range(max(0, idx - 8), min(len(lines), idx + 12)):
                if j not in printed:
                    printed.add(j)
                    print("  ", lines[j][:300])
    note = "" if m and m.group(4) == "False" else "the app crashed or gave no count"
    prop("debug.spider.e2e", "")
    result(group, "android", int(m.group(1)) if m else 0, int(m.group(2)) if m else 1, code, note)
    if beside:
        try:
            beside.wait(300)
        except subprocess.TimeoutExpired:
            beside.kill()   # it leaves no result, and that counts as failed


def beside(group):
    """The engine of the PC app that talks with the emulator meanwhile."""
    b = GROUPS[group]["beside"]
    result(group, "beside", *vitest(group + ".beside", [b["test"]], OUT + "/%s.beside.log" % group, {b["url"]: "http://127.0.0.1:8099/"}, 2400))


def smoke(group):
    start_server()
    ok = fail = 0

    def check(name, good, more=""):
        nonlocal ok, fail
        ok, fail = ok + bool(good), fail + (not good)
        print("OK" if good else "FAIL", "android:", name, "" if good else more, flush=True)
    adb("shell", "pm", "clear", PKG)
    sh(["adb", "install", "-r", "-g", APK], OUT + "/install.log")
    prop("debug.spider.e2e", "")
    adb("logcat", "-c")
    import phone
    phone.launch()
    time.sleep(12)
    log = adb("logcat", "-d", "-s", "SpiderLab:I", "AndroidRuntime:E")
    check("it is on the test servers", "spidergram-testlab-build account 0 test servers true" in log, log[-1500:])
    try:
        phone.type_number("79990000000")
        check("a real number is refused", phone.wait("only made-up numbers", 15), phone.texts())
    except Exception as e:
        check("the login screen", False, "%s; on the screen: %s" % (e, phone.texts()))
    phone.shot(OUT + "/smoke-android.png")
    result(group, "android", ok, fail, 0)
    log = OUT + "/smoke.pc.log"
    code = sh(["node", os.path.join(HERE, "pc_page.mjs"), "smoke", OUT + "/smoke-pc.png"], log, timeout=300, env={"PC_PROFILE": OUT + "/smoke-profile"}, tail=1)
    text = open(log, errors="replace").read()
    print(text[-3000:])
    m = re.search(r"== passed (\d+), failed (\d+)", text)
    result(group, "pc", int(m.group(1)) if m else 0, int(m.group(2)) if m else 1, code)


def legs(name):
    g = GROUPS[name]
    if g.get("smoke"):
        return ["android", "pc"]
    r = [leg for leg in ("android", "beside", "pc") if leg in g]
    if LOGIN and os.path.exists(os.path.join(HERE, "live", name + ".py")):
        r.append("live")
    return r


def run(names):
    names = list(GROUPS) if names == ["all"] else names
    unknown = [n for n in names if n not in GROUPS]
    if unknown:
        say("no such group:", *unknown)
        return 2
    asked = OUT + "/asked.json"
    before = json.load(open(asked)) if os.path.exists(asked) else []
    json.dump(before + [n for n in names if n not in before], open(asked, "w"))
    for name in names:
        g = GROUPS[name]
        say("group %s: %s" % (name, g["what"]))
        for leg in legs(name):
            if os.path.exists(os.path.join(RESULTS, "%s.%s.json" % (name, leg))):
                os.remove(os.path.join(RESULTS, "%s.%s.json" % (name, leg)))
        try:
            if g.get("smoke"):
                smoke(name)
                continue
            if "android" in g:
                android(name, g)
            if "pc" in g:
                result(name, "pc", *vitest(name, g["pc"], OUT + "/%s.pc.log" % name))
            if "live" in legs(name):
                log = OUT + "/%s.live.log" % name
                code = sh(["python3", os.path.join(HERE, "live", name + ".py")], log, timeout=1800, tail=5)
                text = open(log, errors="replace").read()
                print(text[-16000:], flush=True)
                m = re.search(r"== passed (\d+), failed (\d+)", text)
                result(name, "live", int(m.group(1)) if m else 0, int(m.group(2)) if m else 1, code)
        except Exception as e:
            say("group %s broke off: %r" % (name, e))
    return summary()


def summary():
    asked = OUT + "/asked.json"
    names = json.load(open(asked)) if os.path.exists(asked) else []
    rows, bad = [], not names
    for name in names:
        for leg in legs(name):
            f = os.path.join(RESULTS, "%s.%s.json" % (name, leg))
            r = json.load(open(f)) if os.path.exists(f) else {"passed": 0, "failed": 0, "status": "NO RESULT", "note": ""}
            bad = bad or r["status"] != "pass"
            rows.append("| %s | %s | %s | %d | %d | %s |" % (name, leg, r["status"], r["passed"], r["failed"], r["note"]))
    text = "\n".join(["| group | leg | status | passed | failed | |", "|---|---|---|---|---|---|"] + rows)
    text += "\n\nAccounts: %s. Everything: %s\n" % ("on" if LOGIN else "off, nothing was checked on Telegram's test servers", "FAILED" if bad else "passed")
    print("\n" + text, flush=True)
    if os.environ.get("GITHUB_STEP_SUMMARY"):
        open(os.environ["GITHUB_STEP_SUMMARY"], "w", encoding="utf-8").write(text)
    return 1 if bad else 0


# ---- the accounts -------------------------------------------------------------------------------

def login():
    if not LOGIN:
        say("login is off (LAB_LOGIN=1 turns it on)")
        return 0
    import phone, shutil
    used = set()

    def fresh_num(dc):
        while True:
            n = "99966%d%04d" % (dc, random.randint(1000, 9998))
            if n not in used:
                used.add(n)
                return n

    numbers = {}
    prop("debug.spider.e2e", "")
    if not firewall(True):
        say("firewall(True) failed")
        return 1
    android_ok = False
    android_dc = 2
    for attempt, dc in enumerate((2, 1, 3), start=1):
        num = fresh_num(dc)
        adb("shell", "am", "force-stop", PKG)
        adb("shell", "pm", "clear", PKG)
        sh(["adb", "install", "-r", "-g", APK], OUT + "/install.log")
        adb("logcat", "-c")
        phone.launch()
        time.sleep(6)
        # Restart once after native_switchBackend saved testBackend=true so tgnet starts cleanly on test DCs
        adb("shell", "am", "force-stop", PKG)
        time.sleep(1)
        phone.launch()
        time.sleep(8)
        try:
            phone.log_in(num)
            numbers["android"] = num
            numbers["android_dc"] = dc
            android_dc = dc
            android_ok = True
            say("android: logged in (%s, dc=%d, attempt %d)" % (num, dc, attempt))
            say("android SpiderLab logcat:\n" + adb("logcat", "-d", "-s", "SpiderLab:I")[-1500:])
            break
        except Exception as e:
            say("android: attempt %d (%s, dc=%d) failed: %s" % (attempt, num, dc, e))
            say("android SpiderLab logcat:\n" + adb("logcat", "-d", "-s", "SpiderLab:I", "AndroidRuntime:E")[-3000:])
            say("android iptables:\n" + adb("shell", "iptables -L OUTPUT -v -n"))
            phone.shot(OUT + "/login-android-%d.png" % attempt)

    pc_profile = os.environ.get("PC_PROFILE", OUT + "/pc-profile")
    pc_ok = False
    pc_dcs = [android_dc] + [d for d in (2, 1, 3) if d != android_dc]
    for attempt, dc in enumerate(pc_dcs, start=1):
        num = fresh_num(dc)
        if os.path.exists(pc_profile):
            shutil.rmtree(pc_profile, ignore_errors=True)
        code = sh(["node", os.path.join(HERE, "pc_page.mjs"), "login", num, OUT + "/login-pc-%d.png" % attempt], timeout=300)
        if code == 0:
            numbers["pc"] = num
            numbers["pc_dc"] = dc
            numbers["dc"] = dc
            pc_ok = True
            say("pc: logged in (%s, dc=%d, attempt %d)" % (num, dc, attempt))
            break
        say("pc: attempt %d (%s, dc=%d) failed (code %d)" % (attempt, num, dc, code))
    if not android_ok or not pc_ok:
        say("login failed: android_ok=%s pc_ok=%s" % (android_ok, pc_ok))
        return 1
    json.dump(numbers, open(OUT + "/accounts.json", "w"))
    return 0


if __name__ == "__main__":
    sys.path.insert(0, HERE)
    os.makedirs(RESULTS, exist_ok=True)
    what, rest = sys.argv[1], sys.argv[2:]
    if what == "list":
        print("\n".join("%-10s %s" % (k, v["what"]) for k, v in GROUPS.items()))
    else:
        sys.exit({"build": build, "up": up, "run": lambda: run(rest), "beside": lambda: beside(rest[0]), "login": login, "summary": summary}[what]())
