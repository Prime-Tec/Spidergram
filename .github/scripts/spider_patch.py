"""Makes a Spidergram update patch: old APK + patch = new APK, byte for byte.

    python3 spider_patch.py OLD.apk NEW.apk OUT.spdpatch

The difference is computed with bsdiff (pip package bsdiff4) and stored with zlib, which
Android can inflate without extra libraries. The phone applies it with SpiderPatch.java and
then checks the result's SHA-256 and signature exactly like a fully downloaded APK.

Format (big-endian):
    "SPDPT001"                      8 bytes
    old size, new size              2 x u64
    old SHA-256, new SHA-256        2 x 32 bytes
    control count                   u64
    compressed sizes                3 x u64 (control, diff, extra)
    zlib(control)  control = count x (x, y, z) as signed i64: add x bytes, copy y bytes, seek z
    zlib(diff)
    zlib(extra)
"""

import hashlib
import struct
import sys
import zlib

from bsdiff4 import core

MAGIC = b"SPDPT001"


def offtin(b: bytes) -> int:
    """bsdiff's 8-byte integer: little-endian magnitude, sign in the top bit."""
    v = int.from_bytes(b, "little")
    return -(v & ~(1 << 63)) if v & (1 << 63) else v


def make(old: bytes, new: bytes) -> bytes:
    control, diff, extra = core.diff(old, new)
    # self-check with the library's own patcher before publishing anything
    if core.patch(old, control, diff, extra) != new:
        raise SystemExit("bsdiff self-check failed")
    if len(control) % 24:
        raise SystemExit("unexpected control block")
    count = len(control) // 24
    ctrl = b"".join(
        struct.pack(">qqq", *(offtin(control[i * 24 + k * 8:i * 24 + k * 8 + 8]) for k in range(3)))
        for i in range(count))
    cz, dz, ez = zlib.compress(ctrl, 9), zlib.compress(diff, 9), zlib.compress(extra, 9)
    header = (MAGIC + struct.pack(">QQ", len(old), len(new))
              + hashlib.sha256(old).digest() + hashlib.sha256(new).digest()
              + struct.pack(">QQQQ", count, len(cz), len(dz), len(ez)))
    return header + cz + dz + ez


def main() -> None:
    old_path, new_path, out_path = sys.argv[1:4]
    with open(old_path, "rb") as f:
        old = f.read()
    with open(new_path, "rb") as f:
        new = f.read()
    patch = make(old, new)
    with open(out_path, "wb") as f:
        f.write(patch)
    print(f"{out_path}: {len(patch)} bytes ({100 * len(patch) / len(new):.0f}% of the APK)")


if __name__ == "__main__":
    main()
