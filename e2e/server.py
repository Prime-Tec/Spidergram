# A copy of relay-yc/index.py in memory, for the emulator (same answers, nothing stored).
import base64
import hashlib
import importlib.util
import json
import os
import sys
import threading
import time
import types
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import parse_qs, quote, urlencode, urlparse

HERE = os.path.dirname(os.path.abspath(__file__))


# The messages for later: the real code of the server on the database in memory of its own test.
sys.path.insert(0, HERE)
import test_later as T


class Later(T.World):
    now = property(lambda self: time.time(), lambda self, value: None)


LATER = Later(instances=1)
FAILS = [0]   # until then it says that it is busy
DEAF = [0]    # the same when it is asked for the mailboxes


class Anything:
    """In place of the package for the database, which is not needed here."""
    def __getattr__(self, name):
        return self

    def __call__(self, *a, **k):
        return self


sys.modules["ydb"] = sys.modules["ydb.iam"] = Anything()
_spec = importlib.util.spec_from_file_location("relay", os.path.join(HERE, "..", "relay-yc", "index.py"))
R = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(R)   # who takes part, and the notes: the real code, with its tables in memory

SEED = hashlib.sha512(b"made up, for the emulator only").digest()
PEOPLE = {}   # person -> (devices, look)
MAP = [0, bytes(R.BUCKETS)]
NOTES = []


def _times(n):
    q, p = (0, 1, 1, 0), R._B
    while n:
        if n & 1:
            q = R._add(q, p)
        p = R._add(p, p)
        n >>= 1
    z = pow(q[2], R._P - 2, R._P)
    x, y = q[0] * z % R._P, q[1] * z % R._P
    return (y | (x & 1) << 255).to_bytes(32, "little")


_A = int.from_bytes(SEED[:32], "little") & ((1 << 254) - 8) | 1 << 254
R.PROOF_KEY = _times(_A).hex()
R.PROOF_NAME = "spider_test_bot"


def _sign(text):
    """As Telegram would: an Ed25519 signature."""
    r = int.from_bytes(hashlib.sha512(SEED[32:] + text).digest(), "little") % R._L
    p = _times(r)
    k = int.from_bytes(hashlib.sha512(p + bytes.fromhex(R.PROOF_KEY) + text).digest(), "little") % R._L
    return p + ((r + k * _A) % R._L).to_bytes(32, "little")


def _init(uid, start):
    data = {"query_id": "AAE", "auth_date": str(int(time.time())), "start_param": start, "user": json.dumps({"id": uid, "first_name": "Дима & «Ко» +1=2%"}, ensure_ascii=False)}
    text = R.PROOF_BOT + ":WebAppData\n" + "\n".join("%s=%s" % (k, data[k]) for k in sorted(data))
    data["signature"] = R._b64url(_sign(text.encode()))
    data["hash"] = "00"
    return urlencode(data, quote_via=quote)


def _change_person(pool, h, change):
    devs, look = PEOPLE.get(h, (b"", b""))
    new = change(R._devices(devs), look)
    if new is None:
        return False
    PEOPLE[h] = (b"".join(new[0]), new[1])
    counts, n = bytearray(MAP[1]), int.from_bytes(h[:2], "big") >> 5
    counts[n] = counts[n] % 255 + 1
    MAP[:] = [MAP[0] + 1, bytes(counts)]
    return True


def _put(pool, where, d, days):
    NOTES.append(d)
    return 200, {"seq": len(NOTES)}


R._change_person = _change_person
R._put = _put
R._read = lambda name, kind, keys, columns: [types.SimpleNamespace(h=k["h"], devs=PEOPLE[k["h"]][0], look=PEOPLE[k["h"]][1]) for k in keys if k["h"] in PEOPLE]

LOCK = threading.Lock()
ITEMS = {}   # box -> [(ts, raw)]
LIVE = {}    # box -> {dev: (time, raw)}
FILES = {}   # (object, n) -> bytes
OPS = {}
BOARD = {}   # name -> [values]


def pour():
    """What has gone out is in the boxes like everything else."""
    items = LATER.db.t["items"]
    for (b, _), row in sorted(items.items(), key=lambda x: x[0]):
        ITEMS.setdefault(b.hex(), []).append((time.time(), row["d"]))
    items.clear()


def timer():
    while True:
        time.sleep(3)
        with LOCK:
            LATER.tick()
            pour()


def box(k):
    return hashlib.sha256(b"spidergram/relay-box/1" + base64.b64decode(k)).hexdigest()


class H(BaseHTTPRequestHandler):
    def log_message(self, *a):
        pass

    def reply(self, code, obj, raw=None):
        data = raw if raw is not None else json.dumps(obj).encode()
        self.send_response(code)
        self.send_header("Content-Type", "application/octet-stream" if raw is not None else "application/json")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def do_GET(self):
        self.reply(200, {"ops": OPS, "boxes": {b[:8]: len(v) for b, v in ITEMS.items()}})

    def do_POST(self):
        body = self.rfile.read(int(self.headers.get("Content-Length") or 0))
        q = parse_qs(urlparse(self.path).query)
        with LOCK:
            if "op" in q:
                op = q["op"][0]
                OPS[op] = OPS.get(op, 0) + 1
                key = (q["o"][0], int(q["n"][0]))
                if op == "put":
                    FILES[key] = body
                    return self.reply(200, {"ok": True})
                return self.reply(200, None, FILES[key]) if key in FILES else self.reply(404, {"error": "gone"})
            r = json.loads(body or b"{}")
            op = r.get("op")
            OPS[op] = OPS.get(op, 0) + 1
            if op == "ping":
                return self.reply(200, {"ok": True})
            if op == "send":
                v = ITEMS.setdefault(box(r["k"]), [])
                v.append((time.time(), base64.b64decode(r["d"])))
                return self.reply(200, {"seq": len(v)})
            if op == "live":
                LIVE.setdefault(box(r["k"]), {})[r["dev"]] = (time.time(), r["d"])
                return self.reply(200, {"ok": True})
            if op == "poll":
                if time.time() < DEAF[0]:
                    return self.reply(503, {"error": "busy"})
                out = []
                if len(r["boxes"]) > 24:
                    return self.reply(400, {"error": "boxes"})
                for b in r["boxes"]:
                    h = box(b["k"])
                    v = ITEMS.get(h, [])
                    after = b.get("after", 0)
                    if after > len(v):
                        after = 0
                    e = {"last": len(v), "items": [{"s": i + 1, "d": base64.b64encode(v[i][1]).decode()} for i in range(after, len(v))][:100]}
                    live = [[int(time.time() - t), d] for t, d in LIVE.get(h, {}).values() if time.time() - t <= 90]
                    if live:
                        e["live"] = live
                    out.append(e)
                answer = {"boxes": out, "more": False}
                if r.get("notes") is not None:
                    after = r["notes"] if r["notes"] <= len(NOTES) else 0
                    answer["notes"] = {"last": len(NOTES), "items": [R._item(i + 1, NOTES[i]) for i in range(after, len(NOTES))][:100]}
                    answer["more"] = len(NOTES) - after > 100
                if r.get("map") is not None and r["map"] != MAP[0]:
                    answer["map"] = {"v": MAP[0], "d": base64.b64encode(MAP[1]).decode()}
                return self.reply(200, answer)
            if op in ("join", "look", "leave", "who", "note"):
                return self.reply(*{"join": R._join, "look": R._look, "leave": R._leave, "who": R._who, "note": R._note}[op](None, r))
            if op in ("hold", "drop", "held"):
                if time.time() < FAILS[0]:
                    return self.reply(503, {"error": "busy"})
                code, answer = LATER.ask(**r)
                pour()
                return self.reply(code, answer)
            if op == "test_later":
                if "deaf" in r:
                    DEAF[0] = time.time() + r["deaf"]
                if "fail" in r:
                    FAILS[0] = time.time() + r["fail"]
                return self.reply(200, {"now": time.time(), "waiting": [{"at": x["at"], "v": x["v"]} for x in sorted(LATER.waiting(), key=lambda x: x["at"])]})
            if op == "test_add":   # what the phone and the app for Windows tell each other (pc.sh)
                BOARD.setdefault(r["name"], []).append(r["value"])
                return self.reply(200, {})
            if op == "test_from":
                return self.reply(200, {"values": BOARD.get(r["name"], [])[r["after"]:]})
            if op == "test_bot":
                R.PROOF_BOT = "777888"
                return self.reply(200, {})
            if op == "test_sign":
                return self.reply(200, {"init": _init(r["uid"], r["start"])})
            if op == "test_notes":
                return self.reply(200, {"notes": [base64.b64encode(d).decode() for d in NOTES]})
            if op in ("reg", "wake"):
                return self.reply(200, {"ok": True, "woken": 0})
        self.reply(400, {"error": "op"})


if __name__ == "__main__":
    threading.Thread(target=timer, daemon=True).start()
    ThreadingHTTPServer(("0.0.0.0", int(sys.argv[1]) if len(sys.argv) > 1 else 8099), H).serve_forever()
