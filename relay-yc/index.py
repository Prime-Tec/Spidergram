# Spidergram backup channel ("запасной канал"): a mailbox for encrypted messages, for when Telegram
# itself cannot be reached. Runs as a Yandex Cloud Function with a serverless YDB database.
#
# The server only ever sees ciphertext. A mailbox ("box") belongs to one group key: the client sends
# k = HKDF(group secret, "relay") and the box is SHA-256(k), so holding the key is the permission to
# read and write, and the database never stores k itself. Every item is signed by the sending device
# inside the ciphertext envelope; this server cannot forge or read anything, only drop or delay it.
#
#   POST {"op":"send","k":b64,"d":b64[,"ttl":days]}         -> {"seq":n}
#   POST {"op":"poll","boxes":[{"k":b64,"after":n},...]}     -> {"boxes":[{"last":n,"items":[{"s":n,"d":b64}],"live":[[age,b64],...]}],"more":bool}
#   POST {"op":"live","k":b64,"dev":hex,"d":b64}             -> {"ok":true}
#   POST {"op":"ping"}                                       -> {"ok":true}
#
# "live" is for what matters only now (somebody is typing, somebody has the chat open): an encrypted
# record of 60 bytes per device, handed out with its age for a minute and a half and then forgotten.
# The records sit in the row of the box, which every poll reads anyway, so watching them costs nothing.
#
# Every database operation counts: the free tier is 1M request units a month. A poll of n quiet boxes
# reads n rows and nothing else.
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
# Nothing ever fills up: when the bucket is four fifths full the oldest files make room for new ones,
# days before their time (the function may not delete, so it overwrites them with nothing; the bucket's
# lifecycle rule clears the empty ones away). The database does the same by itself: the more of its 1 GB
# is used, the sooner old items expire (_tidy).
#
#   POST ?op=put&o=<32 hex>&n=<chunk>   body = raw bytes      -> {"ok":true}   (507 = storage full)
#   POST ?op=get&o=<32 hex>&n=<chunk>                         -> raw bytes     (404 = gone)

import base64
import datetime
import hashlib
import json
import os
import random
import re
import time
import urllib.error
import urllib.parse
import urllib.request
import xml.etree.ElementTree as ET
from concurrent.futures import ThreadPoolExecutor

import ydb
import ydb.iam

MAX_ITEM = 16 * 1024      # bytes of one item (a text message is at most ~7 KB)
MAX_BOXES = 8             # boxes per poll
MAX_ITEMS = 100           # items per poll answer
KEY_BYTES = 32
ITEM_DAYS = 90            # = SpiderKeys.KEEP_SECONDS: older messages cannot be decrypted anyway
BUCKET = os.environ.get("MEDIA_BUCKET", "spidergram-media-k7q2x9")
CHUNK_MAX = 2 * 1024 * 1024
MAX_CHUNKS = 1024         # 2 GB per file at most
_OBJECT = re.compile(r"^[0-9a-f]{32}$")
MB = 1024 * 1024
MEDIA_HIGH = 800 * MB     # of the bucket's 1 GB: from here on the oldest files go ...
MEDIA_LOW = 550 * MB      # ... until this much is left
MEDIA_KEEP = 3600         # seconds in which a file is safe whatever happens
MEDIA_CHECK = 12          # one upload in so many looks how full the bucket is

LIVE_BYTES = 60           # one encrypted "live" record
LIVE_SECONDS = 90         # how long it is handed out
LIVE_RECORD = 8 + 4 + LIVE_BYTES   # device, time, record
LIVE_RECORDS = 28         # the newest ones that are kept (2 KB, so a write stays cheap)
TIDY_CHECK = 300          # one message in so many looks how full the database is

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
    """Only when a query has found something missing: these statements are not free, and functions start often."""
    global _schema_ready
    if _schema_ready:
        return
    pool.execute_with_retries(
        "CREATE TABLE IF NOT EXISTS boxes (box String NOT NULL, last Uint64, live String, PRIMARY KEY (box))"
    )
    try:
        pool.execute_with_retries("ALTER TABLE boxes ADD COLUMN live String")
    except Exception:
        pass  # it has it
    pool.execute_with_retries(
        "CREATE TABLE IF NOT EXISTS items (box String NOT NULL, seq Uint64 NOT NULL, ts Timestamp, d String, "
        "PRIMARY KEY (box, seq)) WITH (TTL = Interval(\"P%dD\") ON ts)" % ITEM_DAYS
    )
    pool.execute_with_retries(
        "CREATE TABLE IF NOT EXISTS subs (box String NOT NULL, dev String NOT NULL, token String, ts Timestamp, "
        "woke Timestamp, PRIMARY KEY (box, dev)) WITH (TTL = Interval(\"%s\") ON ts)" % SUB_TTL
    )
    _schema_ready = True


_MISSING = re.compile(r"Cannot find table|Member not found|not exist|Unknown column|No such column", re.I)


def _run(pool, fn, req):
    try:
        return fn(pool, req)
    except ydb.issues.Error as e:
        if not _MISSING.search(str(e)):
            raise
        _ensure_schema(pool)
        return fn(pool, req)


def _keep_items(pool, days):
    pool.execute_with_retries("ALTER TABLE items SET (TTL = Interval(\"P%dD\") ON ts)" % days)


def _tidy(pool):
    """The fuller the database (1 GB), the shorter items are kept; YDB deletes the old ones in the background."""
    try:
        rs = pool.execute_with_retries("SELECT SUM(DataSize) AS size FROM `.sys/partition_stats`")
        size = int(rs[0].rows[0].size or 0)
        if size > 850 * MB:
            days = 14
        elif size > 700 * MB:
            days = 45
        elif size > 500 * MB:
            return
        else:
            days = ITEM_DAYS
        if days != ITEM_DAYS:
            print("relay: database %d MB, items are kept %d days" % (size // MB, days))
        _keep_items(pool, days)
    except Exception as e:
        print("relay tidy: %r" % (e,))


def _box(k_b64):
    k = base64.b64decode(k_b64, validate=True)
    if len(k) != KEY_BYTES:
        raise ValueError("key")
    return hashlib.sha256(b"spidergram/relay-box/1" + k).digest()


SEND = """
DECLARE $box AS String;
DECLARE $d AS String;
DECLARE $older AS Interval;
$last = (SELECT last FROM boxes WHERE box = $box);
$seq = COALESCE($last, 0ul) + 1ul;
UPSERT INTO boxes (box, last) VALUES ($box, $seq);
UPSERT INTO items (box, seq, ts, d) VALUES ($box, $seq, CurrentUtcTimestamp() - $older, $d);
SELECT $seq AS seq;
"""

LAST = """
DECLARE $boxes AS List<String>;
SELECT box, last, live FROM boxes WHERE box IN $boxes;
"""

LIVE = """
DECLARE $box AS String;
DECLARE $rec AS String;
$old = (SELECT live FROM boxes WHERE box = $box);
UPSERT INTO boxes (box, live) VALUES ($box, $rec || COALESCE(SUBSTRING($old, 0u, %du), ""));
""" % ((LIVE_RECORDS - 1) * LIVE_RECORD)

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
    days = min(ITEM_DAYS, max(1, int(req.get("ttl") or ITEM_DAYS)))
    params = {
        "$box": (box, ydb.PrimitiveType.String),
        "$d": (d, ydb.PrimitiveType.String),
        "$older": (datetime.timedelta(days=ITEM_DAYS - days), ydb.PrimitiveType.Interval),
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

    try:
        seq = pool.retry_tx_sync(callee)
    except ydb.issues.Error as e:
        if re.search(r"space|quota|storage", str(e), re.I):
            _keep_items(pool, 7)  # full after all: the old ones go now, the sender tries again
            print("relay: database full: %r" % (e,))
        raise
    if random.randrange(TIDY_CHECK) == 0:
        _tidy(pool)
    return 200, {"seq": seq}


def _live(pool, req):
    box = _box(req["k"])
    dev = req.get("dev") or ""
    d = base64.b64decode(req["d"], validate=True)
    if not _DEV.match(dev) or len(d) != LIVE_BYTES:
        return 400, {"error": "live"}
    rec = bytes.fromhex(dev) + int(time.time()).to_bytes(4, "big") + d
    pool.execute_with_retries(LIVE, {"$box": (box, ydb.PrimitiveType.String), "$rec": (rec, ydb.PrimitiveType.String)})
    return 200, {"ok": True}


def _live_records(live, now):
    """[[age, b64], ...]: the newest record of every device that is still worth something."""
    out = []
    seen = set()
    for at in range(0, len(live or b"") - LIVE_RECORD + 1, LIVE_RECORD):
        dev = live[at:at + 8]
        age = max(0, now - int.from_bytes(live[at + 8:at + 12], "big"))
        if age > LIVE_SECONDS:
            break  # newest first: the rest is older still
        if dev not in seen:
            seen.add(dev)
            out.append([age, base64.b64encode(live[at + 12:at + LIVE_RECORD]).decode("ascii")])
    return out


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
    now = int(time.time())
    lives = {row.box: _live_records(row.live, now) for row in rs[0].rows}
    req_rows = []
    for i, box in enumerate(boxes):
        last = lasts.get(box, 0)
        out[i]["last"] = last
        if lives.get(box):
            out[i]["live"] = lives[box]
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


_S3 = "{http://s3.amazonaws.com/doc/2006-03-01/}"


def _storage(token, method, path, data=None):
    req = urllib.request.Request(
        "https://storage.yandexcloud.net/%s%s" % (BUCKET, path), data=data, method=method,
        headers={"X-YaCloud-SubjectToken": token, "Content-Type": "application/octet-stream"},
    )
    with urllib.request.urlopen(req, timeout=25) as r:
        return r.read()


def _files(token):
    """The stored files, oldest first: [newest change (unix), size, [chunk keys]]."""
    files = {}
    more = ""
    for _ in range(30):
        root = ET.fromstring(_storage(token, "GET", "?list-type=2&prefix=m%2F&max-keys=1000" + more))
        for c in root.iter(_S3 + "Contents"):
            size = int(c.findtext(_S3 + "Size") or 0)
            key = c.findtext(_S3 + "Key") or ""
            if size == 0 or key.count("/") != 2:
                continue  # an emptied one
            changed = datetime.datetime.strptime((c.findtext(_S3 + "LastModified") or "")[:19], "%Y-%m-%dT%H:%M:%S")
            f = files.setdefault(key.split("/")[1], [0, 0, []])
            f[0] = max(f[0], int(changed.replace(tzinfo=datetime.timezone.utc).timestamp()))
            f[1] += size
            f[2].append(key)
        token2 = root.findtext(_S3 + "NextContinuationToken")
        if not token2:
            break
        more = "&continuation-token=" + urllib.parse.quote(token2, safe="")
    return sorted(files.values())


def _make_room(token, full):
    """Empties the oldest files if the bucket is nearly full; True if there is more room than before."""
    files = _files(token)
    total = sum(f[1] for f in files)
    if total <= MEDIA_HIGH and not full:
        return False
    keep = min(MEDIA_LOW, total * 2 // 3) if full else MEDIA_LOW
    now = time.time()
    keys = []
    before = total
    for changed, size, chunks in files:
        if total <= keep or now - changed < MEDIA_KEEP or len(keys) > 400:
            break
        keys += chunks
        total -= size
    if not keys:
        return False
    with ThreadPoolExecutor(max_workers=16) as ex:
        list(ex.map(lambda k: _storage(token, "PUT", "/" + k, b""), keys))
    print("relay: storage %d MB -> %d MB, %d chunks emptied" % (before // MB, total // MB, len(keys)))
    return True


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
    for attempt in (1, 2):
        req = urllib.request.Request(url, data=data if op == "put" else None, method="PUT" if op == "put" else "GET", headers=headers)
        try:
            with urllib.request.urlopen(req, timeout=25) as r:
                payload = r.read()
            break
        except urllib.error.HTTPError as e:
            detail = e.read()[:300]
            if e.code == 404:
                return _reply(404, {"error": "gone"})
            if op == "put" and (b"MaxSize" in detail or b"uota" in detail or e.code == 507):
                try:
                    if attempt == 1 and _make_room(token, True):
                        continue
                except Exception as x:
                    print("relay: no room made: %r" % (x,))
                return _reply(507, {"error": "full"})
            print("relay media %s %d %r" % (op, e.code, detail))
            return _reply(503, {"error": "storage"})
    if op == "put":
        if random.randrange(MEDIA_CHECK) == 0:
            try:
                _make_room(token, False)
            except Exception as e:
                print("relay: storage not checked: %r" % (e,))
        return _reply(200, {"ok": True})
    if not payload:
        return _reply(404, {"error": "gone"})  # emptied to make room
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
        ops = {"send": _send, "poll": _poll, "live": _live, "reg": _reg, "wake": _wake}
        if op not in ops:
            return _reply(400, {"error": "op"})
        code, obj = _run(_get_pool(), ops[op], req)
        return _reply(code, obj)
    except (ValueError, KeyError, TypeError) as e:
        return _reply(400, {"error": "bad request"})
    except Exception as e:  # the client retries later
        print("relay error: %r" % (e,))
        return _reply(503, {"error": "busy"})
