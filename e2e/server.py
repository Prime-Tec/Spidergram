# A copy of relay-yc/index.py in memory, for the emulator (same answers, nothing stored).
import base64
import hashlib
import json
import sys
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import parse_qs, urlparse

LOCK = threading.Lock()
ITEMS = {}   # box -> [(ts, raw)]
LIVE = {}    # box -> {dev: (time, raw)}
FILES = {}   # (object, n) -> bytes
OPS = {}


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
                return self.reply(200, {"boxes": out, "more": False})
            if op in ("reg", "wake"):
                return self.reply(200, {"ok": True, "woken": 0})
        self.reply(400, {"error": "op"})


if __name__ == "__main__":
    ThreadingHTTPServer(("0.0.0.0", int(sys.argv[1]) if len(sys.argv) > 1 else 8099), H).serve_forever()
