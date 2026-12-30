"""Looks into a finished APK and stops the build when it is mixed up. Called at the end of every assemble
(TMessagesProj_AppStandalone/build.gradle) and by e2e/lab/bench.sh.

    guard.py lab x.apk      the build for the test bench: no address of the real Spidergram may be in it
    guard.py plain x.apk    an ordinary build of this branch: nothing of the bench may be in it
    guard.py release x.apk  a build for people: also none of the self-test of the test branches
    guard.py self-test
"""
import io
import sys
import zipfile

REAL = ["yandexcloud.net", "d4e91natrhc78fg4tu0p", "spidergram.workers.dev", "Prime-Tec/Spidergram", "spidergram-fd327", "1017557151172"]
MARK = "spidergram-testlab-build"
LAB = [MARK, "10.0.2.2:8099", "127.0.0.1:8099"]
SELF_TEST = ["debug.spider.e2e", "debug.spider.only"]


def check(mode, apk):
    bad = {"lab": REAL, "plain": LAB, "release": LAB + SELF_TEST}[mode]
    problems, marked, dex = [], False, 0
    with zipfile.ZipFile(apk) as z:
        for name in z.namelist():
            data = z.read(name)
            dex += name.endswith(".dex")
            low = data.lower()

            def has(s):
                return s.lower().encode() in low or s.encode("utf-16-le") in data
            marked = marked or has(MARK)
            problems += ['%s: "%s"' % (name, s) for s in bad if has(s)]
    if not dex:
        problems.append("no code in it")
    if mode == "lab" and not marked:
        problems.append('no "%s": this is not a build for the test bench' % MARK)
    return problems


def self_test():
    def apk(**files):
        b = io.BytesIO()
        with zipfile.ZipFile(b, "w", zipfile.ZIP_DEFLATED) as z:
            for name, data in files.items():
                z.writestr(name.replace("_", "."), data)
        return b
    lab, real = MARK.encode() + b" http://10.0.2.2:8099/", b"https://functions.yandexcloud.net/d4e91natrhc78fg4tu0p"
    cases = {
        "lab build as lab": not check("lab", apk(a_dex=lab)),
        "ordinary build as ordinary": not check("plain", apk(a_dex=real)),
        "a real address in the lab build": check("lab", apk(a_dex=lab, b_dex=real)),
        "a real project in the resources, UTF-16": check("lab", apk(a_dex=lab, r_arsc="spidergram-fd327".encode("utf-16-le"))),
        "the bench in an ordinary build": check("plain", apk(a_dex=real + lab)),
        "an ordinary build taken for the lab": check("lab", apk(a_dex=real)),
        "the self-test in a release": check("release", apk(a_dex=real + b"debug.spider.e2e")),
        "an empty file": check("plain", apk(a_txt=b"")),
    }
    for name, ok in cases.items():
        print("ok  " if ok else "FAIL", name)
    return 0 if all(cases.values()) else 1


if __name__ == "__main__":
    if sys.argv[1] == "self-test":
        sys.exit(self_test())
    found = check(sys.argv[1], sys.argv[2])
    if found:
        print("== guard: this %s build must not be used" % sys.argv[1])
        print("\n".join("   " + f for f in found[:40]))
        sys.exit(1)
    print("== guard: %s build is clean (%s)" % (sys.argv[1], sys.argv[2]))
