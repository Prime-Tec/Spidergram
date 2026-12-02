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

import base64
import hashlib
import json
import os

import ydb
import ydb.iam

MAX_ITEM = 16 * 1024      # bytes of one item (a text message is at most ~7 KB)
MAX_BOXES = 8             # boxes per poll
MAX_ITEMS = 100           # items per poll answer
KEY_BYTES = 32
ITEM_TTL = "P90D"         # = SpiderKeys.KEEP_SECONDS: older messages cannot be decrypted anyway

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


def _reply(code, obj):
    return {
        "statusCode": code,
        "headers": {"Content-Type": "application/json", "Cache-Control": "no-store"},
        "body": json.dumps(obj, separators=(",", ":")),
    }


def handler(event, context):
    try:
        body = event.get("body") or ""
        if event.get("isBase64Encoded"):
            body = base64.b64decode(body).decode("utf-8")
        if len(body) > 64 * 1024:
            return _reply(413, {"error": "size"})
        req = json.loads(body) if body else {}
        op = req.get("op")
        if op == "ping":
            return _reply(200, {"ok": True})
        if op not in ("send", "poll"):
            return _reply(400, {"error": "op"})
        pool = _get_pool()
        _ensure_schema(pool)
        code, obj = _send(pool, req) if op == "send" else _poll(pool, req)
        return _reply(code, obj)
    except (ValueError, KeyError, TypeError) as e:
        return _reply(400, {"error": "bad request"})
    except Exception as e:  # the client retries later
        print("relay error: %r" % (e,))
        return _reply(503, {"error": "busy"})
