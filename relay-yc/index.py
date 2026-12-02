# Spidergram backup channel ("запасной канал"): a mailbox for encrypted messages, for when Telegram
# itself cannot be reached. Runs as a Yandex Cloud Function with a serverless YDB database.
#
# The server only ever sees ciphertext. A mailbox ("box") belongs to one group key: the client sends
# k = HKDF(group secret, "relay") and the box is SHA-256(k), so holding the key is the permission to
# read and write, and the database never stores k itself. Every item is signed by the sending device
# inside the ciphertext envelope; this server cannot forge or read anything, only drop or delay it.
#
#   POST {"op":"send","k":b64,"d":b64}                      -> {"seq":n}
#   POST {"op":"poll","boxes":[{"k":b64,"after":n},...]}     -> {"boxes":[{"last":n,"items":[{"s":n,"d":b64}]}],"more":bool}
#   POST {"op":"ping"}                                       -> {"ok":true}
#
# Waking phones whose app is closed: a device registers its push address (a Firebase token of
# Spidergram's own project) with the boxes it reads, and whoever has just posted a message that only
# exists here asks for the others to be woken. The wake-up is empty and goes through the push relay
# (relay/worker.js), which holds the Firebase key; the phone then polls its boxes.
#
#   POST {"op":"reg","boxes":[k,...],"devs":[hex,...],"token":t}   -> {"ok":true}
#   POST {"op":"wake","k":b64,"dev":hex}                           -> {"woken":n}
#
# Attachments: an encrypted file (SpiderFile container) is cut into chunks of at most 2 MiB and kept
# in a private Object Storage bucket for 14 days (bucket lifecycle rule; the bucket is capped at 1 GB).
# The object id is 16 random bytes chosen by the sender and known only to the chat (it travels inside
# the mailbox item). The bucket is never public: chunks go in and out through this function, which
# uses its service account's token.
#
#   POST ?op=put&o=<32 hex>&n=<chunk>   body = raw bytes      -> {"ok":true}   (507 = storage full)
#   POST ?op=get&o=<32 hex>&n=<chunk>                         -> raw bytes     (404 = gone)

import base64
import datetime
import hashlib
import json
import os
import re
import urllib.error
import urllib.request
from concurrent.futures import ThreadPoolExecutor

import ydb
import ydb.iam

MAX_ITEM = 16 * 1024      # bytes of one item (a text message is at most ~7 KB)
MAX_BOXES = 8             # boxes per poll
MAX_ITEMS = 100           # items per poll answer
KEY_BYTES = 32
ITEM_TTL = "P90D"         # = SpiderKeys.KEEP_SECONDS: older messages cannot be decrypted anyway
BUCKET = os.environ.get("MEDIA_BUCKET", "spidergram-media-k7q2x9")
CHUNK_MAX = 2 * 1024 * 1024
MAX_CHUNKS = 1024         # 2 GB per file at most
_OBJECT = re.compile(r"^[0-9a-f]{32}$")

PUSH_RELAY = os.environ.get("PUSH_RELAY", "https://spidergram-push.spidergram.workers.dev/p/")
SUB_TTL = "P30D"          # a phone registers again every few days
MAX_WAKE = 50             # phones per wake-up
WAKE_GAP = 5              # seconds between two wake-ups of one phone
_DEV = re.compile(r"^[0-9a-f]{16}$")
_TOKEN = re.compile(r"^[A-Za-z0-9_:\-]{20,512}$")

_pool = None
_schema_ready = False


def _get_pool():
    global _pool
    if _pool is None:
        driver = ydb.Driver(
            endpoint=os.environ["YDB_ENDPOINT"],
            database=os.environ["YDB_DATABASE"],
            credentials=ydb.iam.MetadataUrlCredentials(),
        )
        driver.wait(fail_fast=True, timeout=5)
        _pool = ydb.QuerySessionPool(driver, size=4)
    return _pool


def _ensure_schema(pool):
    global _schema_ready
    if _schema_ready:
        return
    pool.execute_with_retries(
        "CREATE TABLE IF NOT EXISTS boxes (box String NOT NULL, last Uint64, PRIMARY KEY (box))"
    )
    pool.execute_with_retries(
        "CREATE TABLE IF NOT EXISTS items (box String NOT NULL, seq Uint64 NOT NULL, ts Timestamp, d String, "
        "PRIMARY KEY (box, seq)) WITH (TTL = Interval(\"%s\") ON ts)" % ITEM_TTL
    )
    pool.execute_with_retries(
        "CREATE TABLE IF NOT EXISTS subs (box String NOT NULL, dev String NOT NULL, token String, ts Timestamp, "
        "woke Timestamp, PRIMARY KEY (box, dev)) WITH (TTL = Interval(\"%s\") ON ts)" % SUB_TTL
    )
    try:
        # Messages that went through the mailbox only live here as long as their keys (90 days).
        pool.execute_with_retries("ALTER TABLE items SET (TTL = Interval(\"%s\") ON ts)" % ITEM_TTL)
    except Exception as e:
        print("relay: ttl not changed: %r" % (e,))
    _schema_ready = True


def _box(k_b64):
    k = base64.b64decode(k_b64, validate=True)
    if len(k) != KEY_BYTES:
        raise ValueError("key")
    return hashlib.sha256(b"spidergram/relay-box/1" + k).digest()


SEND = """
DECLARE $box AS String;
DECLARE $d AS String;
$last = (SELECT last FROM boxes WHERE box = $box);
$seq = COALESCE($last, 0ul) + 1ul;
UPSERT INTO boxes (box, last) VALUES ($box, $seq);
UPSERT INTO items (box, seq, ts, d) VALUES ($box, $seq, CurrentUtcTimestamp(), $d);
SELECT $seq AS seq;
"""

LAST = """
DECLARE $boxes AS List<String>;
SELECT box, last FROM boxes WHERE box IN $boxes;
"""

POLL = """
DECLARE $req AS List<Struct<box: String, after: Uint64>>;
SELECT i.box AS box, i.seq AS seq, i.d AS d
FROM AS_TABLE($req) AS r
INNER JOIN items AS i ON i.box = r.box
WHERE i.seq > r.after
ORDER BY box, seq
LIMIT %d;
""" % (MAX_ITEMS + 1)

REQ_TYPE = ydb.ListType(
    ydb.StructType().add_member("box", ydb.PrimitiveType.String).add_member("after", ydb.PrimitiveType.Uint64)
)


def _send(pool, req):
    box = _box(req["k"])
    d = base64.b64decode(req["d"], validate=True)
    if not 0 < len(d) <= MAX_ITEM:
        return 413, {"error": "size"}
    params = {
        "$box": (box, ydb.PrimitiveType.String),
        "$d": (d, ydb.PrimitiveType.String),
    }

    def callee(tx):
        # One serializable transaction: two senders to the same box never get the same number
        # (the loser is aborted and retried by the pool).
        with tx.execute(SEND, params) as results:
            seq = None
            for rs in results:
                for row in rs.rows:
                    seq = int(row.seq)
            return seq

    seq = pool.retry_tx_sync(callee)
    return 200, {"seq": seq}


def _poll(pool, req):
    wanted = req.get("boxes") or []
    if not isinstance(wanted, list) or len(wanted) > MAX_BOXES:
        return 400, {"error": "boxes"}
    boxes = []
    afters = []
    for b in wanted:
        boxes.append(_box(b["k"]))
        afters.append(max(0, int(b.get("after", 0))))
    out = [{"last": 0, "items": []} for _ in boxes]
    if not boxes:
        return 200, {"boxes": out, "more": False}
    index = {box: i for i, box in enumerate(boxes)}
    rs = pool.execute_with_retries(LAST, {"$boxes": (boxes, ydb.ListType(ydb.PrimitiveType.String))})
    lasts = {row.box: int(row.last or 0) for row in rs[0].rows}
    req_rows = []
    for i, box in enumerate(boxes):
        last = lasts.get(box, 0)
        out[i]["last"] = last
        # A cursor past the end means the box was reset: the client starts over (it skips duplicates).
        after = afters[i] if afters[i] <= last else 0
        if last > after:
            req_rows.append({"box": box, "after": after})
    more = False
    if req_rows:
        rs = pool.execute_with_retries(POLL, {"$req": (req_rows, REQ_TYPE)})
        rows = rs[0].rows
        if len(rows) > MAX_ITEMS:
            rows = rows[:MAX_ITEMS]
            more = True
        for row in rows:
            out[index[row.box]]["items"].append({"s": int(row.seq), "d": base64.b64encode(row.d).decode("ascii")})
    return 200, {"boxes": out, "more": more}


REG = """
DECLARE $rows AS List<Struct<box: String, dev: String, token: String>>;
UPSERT INTO subs (box, dev, token, ts)
SELECT box, dev, token, CurrentUtcTimestamp() AS ts FROM AS_TABLE($rows);
"""

SUBS = """
DECLARE $box AS String;
DECLARE $dev AS String;
DECLARE $gap AS Interval;
SELECT dev, token FROM subs
WHERE box = $box AND dev != $dev AND (woke IS NULL OR woke < CurrentUtcTimestamp() - $gap)
LIMIT %d;
""" % MAX_WAKE

WOKE = """
DECLARE $rows AS List<Struct<box: String, dev: String>>;
UPSERT INTO subs (box, dev, woke)
SELECT box, dev, CurrentUtcTimestamp() AS woke FROM AS_TABLE($rows);
"""

GONE = """
DECLARE $rows AS List<Struct<box: String, dev: String>>;
DELETE FROM subs ON SELECT box, dev FROM AS_TABLE($rows);
"""

SUB_TYPE = ydb.StructType().add_member("box", ydb.PrimitiveType.String).add_member("dev", ydb.PrimitiveType.String)
REG_TYPE = (
    ydb.StructType()
    .add_member("box", ydb.PrimitiveType.String)
    .add_member("dev", ydb.PrimitiveType.String)
    .add_member("token", ydb.PrimitiveType.String)
)


def _reg(pool, req):
    keys = req.get("boxes") or []
    devs = req.get("devs") or []
    token = req.get("token") or ""
    if not keys or len(keys) != len(devs) or len(keys) > 32 or not _TOKEN.match(token):
        return 400, {"error": "reg"}
    rows = []
    for k, dev in zip(keys, devs):
        if not _DEV.match(dev):
            return 400, {"error": "dev"}
        rows.append({"box": _box(k), "dev": dev.encode("ascii"), "token": token.encode("ascii")})
    pool.execute_with_retries(REG, {"$rows": (rows, ydb.ListType(REG_TYPE))})
    return 200, {"ok": True}


def _push(token):
    """True = woken, False = this address is gone for good, None = did not work this time."""
    req = urllib.request.Request(
        PUSH_RELAY + token, data=b"", method="POST", headers={"TTL": "86400", "User-Agent": "spidergram-relay"}
    )
    try:
        with urllib.request.urlopen(req, timeout=8) as r:
            return True if r.status in (200, 201) else None
    except urllib.error.HTTPError as e:
        if e.code == 410:
            return False
        print("relay wake: http %d" % e.code)
    except Exception as e:
        print("relay wake: %r" % (e,))
    return None


def _wake(pool, req):
    box = _box(req["k"])
    dev = req.get("dev") or ""
    if not _DEV.match(dev):
        return 400, {"error": "dev"}
    rs = pool.execute_with_retries(SUBS, {
        "$box": (box, ydb.PrimitiveType.String),
        "$dev": (dev.encode("ascii"), ydb.PrimitiveType.String),
        "$gap": (datetime.timedelta(seconds=WAKE_GAP), ydb.PrimitiveType.Interval),
    })
    subs = [(row.dev, row.token.decode("ascii")) for row in rs[0].rows if row.token]
    if not subs:
        return 200, {"woken": 0}
    with ThreadPoolExecutor(max_workers=min(16, len(subs))) as ex:
        results = list(ex.map(_push, [t for _, t in subs]))
    woken = [{"box": box, "dev": d} for (d, _), ok in zip(subs, results) if ok]
    gone = [{"box": box, "dev": d} for (d, _), ok in zip(subs, results) if ok is False]
    if woken:
        pool.execute_with_retries(WOKE, {"$rows": (woken, ydb.ListType(SUB_TYPE))})
    if gone:
        pool.execute_with_retries(GONE, {"$rows": (gone, ydb.ListType(SUB_TYPE))})
    return 200, {"woken": len(woken)}


def _reply(code, obj):
    return {
        "statusCode": code,
        "headers": {"Content-Type": "application/json", "Cache-Control": "no-store"},
        "body": json.dumps(obj, separators=(",", ":")),
    }


def _token(context):
    token = getattr(context, "token", None)
    if isinstance(token, dict):
        return token.get("access_token")
    return None


def _chunk_url(q):
    o = (q.get("o") or "").lower()
    n = int(q.get("n") or "-1")
    if not _OBJECT.match(o) or not 0 <= n < MAX_CHUNKS:
        raise ValueError("object")
    return "https://storage.yandexcloud.net/%s/m/%s/%d" % (BUCKET, o, n)


def _media(op, event, context, q):
    url = _chunk_url(q)
    token = _token(context)
    if not token:
        return _reply(503, {"error": "no token"})
    headers = {"X-YaCloud-SubjectToken": token}
    if op == "put":
        if not event.get("isBase64Encoded"):
            return _reply(400, {"error": "binary body expected"})
        data = base64.b64decode(event.get("body") or "")
        if not 0 < len(data) <= CHUNK_MAX:
            return _reply(413, {"error": "size"})
        headers["Content-Type"] = "application/octet-stream"
        req = urllib.request.Request(url, data=data, method="PUT", headers=headers)
    else:
        req = urllib.request.Request(url, method="GET", headers=headers)
    try:
        with urllib.request.urlopen(req, timeout=25) as r:
            payload = r.read()
    except urllib.error.HTTPError as e:
        detail = e.read()[:300]
        if e.code == 404:
            return _reply(404, {"error": "gone"})
        if b"uota" in detail or e.code == 507:
            return _reply(507, {"error": "full"})
        print("relay media %s %d %r" % (op, e.code, detail))
        return _reply(503, {"error": "storage"})
    if op == "put":
        return _reply(200, {"ok": True})
    return {
        "statusCode": 200,
        "headers": {"Content-Type": "application/octet-stream", "Cache-Control": "no-store"},
        "body": base64.b64encode(payload).decode("ascii"),
        "isBase64Encoded": True,
    }


def handler(event, context):
    try:
        q = event.get("queryStringParameters") or {}
        if q.get("op") in ("put", "get"):
            return _media(q.get("op"), event, context, q)
        body = event.get("body") or ""
        if event.get("isBase64Encoded"):
            body = base64.b64decode(body).decode("utf-8")
        if len(body) > 64 * 1024:
            return _reply(413, {"error": "size"})
        req = json.loads(body) if body else {}
        op = req.get("op")
        if op == "ping":
            return _reply(200, {"ok": True})
        ops = {"send": _send, "poll": _poll, "reg": _reg, "wake": _wake}
        if op not in ops:
            return _reply(400, {"error": "op"})
        pool = _get_pool()
        _ensure_schema(pool)
        code, obj = ops[op](pool, req)
        return _reply(code, obj)
    except (ValueError, KeyError, TypeError) as e:
        return _reply(400, {"error": "bad request"})
    except Exception as e:  # the client retries later
        print("relay error: %r" % (e,))
        return _reply(503, {"error": "busy"})
