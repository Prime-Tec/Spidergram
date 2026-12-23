# The native libraries for the emulator, x86_64: Telegram's own build of the same version (telegram.org/android,
# 13.4.6, version code 74219, sha256 of the APK aea96bd8cbd9149009215cace1f98665e52b7d46967ca2e1a29e57967a241520).
# Spidergram changes nothing in the native code, and building it takes long. A new base needs new files here.
import glob, lzma, os
props = dict(l.strip().split("=", 1) for l in open("gradle.properties", encoding="utf-8") if "=" in l and not l.startswith("#"))
assert props["APP_VERSION_CODE"] == "7421", "e2e/libs are of 7421, the sources are of " + props["APP_VERSION_CODE"]
d = "TMessagesProj/e2e_libs/x86_64"
os.makedirs(d, exist_ok=True)
for f in sorted(glob.glob("e2e/libs/x86_64/*.so.xz")):
    data = lzma.open(f).read()
    open(os.path.join(d, os.path.basename(f)[:-3]), "wb").write(data)
    print("  ", os.path.basename(f)[:-3], len(data))
