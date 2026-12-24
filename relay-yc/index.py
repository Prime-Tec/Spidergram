# Spidergram backup channel ("запасной канал"): a mailbox for encrypted messages, for when Telegram
# itself cannot be reached. Runs as a Yandex Cloud Function with a serverless YDB database.
#
# The server only ever sees ciphertext. A mailbox ("box") belongs to one group key: the client sends
# k = HKDF(group secret, "relay") and the box is SHA-256(k), so holding the key is the permission to
# read and write, and the database never stores k itself. Every item is signed by the sending device
# inside the ciphertext envelope; this server cannot forge or read anything, only drop or delay it.
#
#   POST {"op":"send","k":b64,"d":b64[,"ttl":days]}         -> {"seq":n}
#   POST {"op":"poll","boxes":[{"k":b64,"after":n},...]}     -> {"boxes":[{"last":n,"items":[{"s":n,"d":b64}],"live":[[age,b64],...],"upto":n}],"more":bool}
#   POST {"op":"live","k":b64,"dev":hex,"d":b64}             -> {"ok":true}
#   POST {"op":"ping"}                                       -> {"ok":true}
#
# "live" is for what matters only now (somebody is typing, somebody has the chat open): an encrypted
# record of 60 bytes per device, handed out with its age for a minute and a half and then forgotten.
# The records sit in the row of the box, which every poll reads anyway, so watching them costs nothing.
#
# "upto" is only there when some of what was asked for has expired: there is nothing left up to that number.
#
# Every database operation counts: the free tier is 1M request units a month. A query costs its processor time,
# and most of that is compiling it (about 10 units, since our queries are too rare to stay in the database's
# cache). So whatever happens all the time goes through the key-value calls, which cost one unit per row read
# and half a unit per kilobyte written: a poll of n quiet boxes costs n units. "cost":true in a request adds
# what it cost to the answer.
#
# Waking phones whose app is closed: a device registers its push address (a Firebase token of
# Spidergram's own project) with the boxes it reads, and whoever has just posted a message that only
# exists here asks for the others to be woken. The wake-up is empty and goes through the push relay
# (relay/worker.js), which holds the Firebase key; the phone then polls its boxes.
#
#   POST {"op":"reg","boxes":[k,...],"devs":[hex,...],"token":t}   -> {"ok":true}
#   POST {"op":"wake","k":b64,"dev":hex}                           -> {"woken":n}
#
# People: what somebody without Premium puts next to their name (emoji status, colors) is seen by those who have
# Spidergram. A device joins with a proof that Telegram gave it: Telegram signs the data it opens a Mini App with
# (user id, time, our start parameter = the hash of the device's keys), and that signature can be checked with
# Telegram's public key. Nothing of the proof is kept: the row of a person is filed under the hash of the user id and
# holds the public keys of their devices and their look. There is no way to ask for a list of people, only for
# somebody whose id is known. So that phones need not ask about everybody they see, there is a map: 2048 counters, one
# for all the people whose hash begins with the same 11 bits. Zero = nobody there; it changes when one of them does.
#
#   POST {"op":"join"}                                             -> {"bot":s}     (whose Mini App gives the proof)
#   POST {"op":"join","init":s,"dev":hex,"ed":b64,"x":b64}         -> {"at":n}      (403 = no proof)
#   POST {"op":"look","h":hex,"dev":hex,"d":b64,"sig":b64}         -> {"ok":true}   (404 = this device has not joined)
#   POST {"op":"leave","h":hex,"dev":hex,"at":n,"sig":b64}         -> {"ok":true}
#   POST {"op":"who","ids":[hex,...]}                              -> {"who":[{"d":b64,"l":b64}|null,...]}
#   POST {"op":"poll",...,"map":n}                                 -> {...,"map":{"v":n,"d":b64}}   (if n is not the newest)
#
# Notes: reactions, animated emoji and effects that Telegram takes only from those who pay, for messages in ordinary
# chats. All of them lie in one box that every phone reads, so nobody can see from here who reads which chat. A note is
# encrypted with what is known to those who see the message, or for the devices of the two people of a private chat;
# only devices that have joined may write one.
#
#   POST {"op":"note","h":hex,"dev":hex,"d":b64,"sig":b64}         -> {"seq":n}
#   POST {"op":"poll",...,"notes":after}                           -> {...,"notes":{"last":n,"items":[...]}}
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
MAX_BOXES = 24            # boxes per poll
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
_PERSON = re.compile(r"^[0-9a-f]{32}$")

PROOF_BOT = os.environ.get("PROOF_BOT", "")        # the id of the bot whose Mini App data is signed for us
PROOF_NAME = os.environ.get("PROOF_NAME", "")      # and its username
# Telegram's key for "validating data for third-party use" (core.telegram.org/bots/webapps)
PROOF_KEY = os.environ.get("PROOF_KEY", "e7bf03a2fa4602af4580703d88dda5bb59f32ed8b02a56c187fe7d34caed242d")
PROOF_AGE = 3600          # seconds a proof is good for
PEOPLE_TTL = "P200D"      # a phone joins again every month
DEVICE_DAYS = 100         # a device that did not is forgotten
MAX_DEVICES = 8
DEVICE = 8 + 4 + 32 + 32  # name, when it joined, Ed25519 and X25519 public keys
MAX_LOOK = 256
MAX_ASK = 100
CLOCK = 600               # how wrong the clock of a phone may be
BUCKETS = 2048
MAP_BOX = b"people-map"   # its row lies among the boxes, whose names are 32 bytes long
NOTES_BOX = b"notes"      # so does this one
NOTES_BACK = 3000         # how far back a phone may begin
MAX_NOTE = 4096
NOTES_A_MINUTE = 60       # from one person (as far as one instance of this function knows)
_TOKEN = re.compile(r"^[A-Za-z0-9_:\-]{20,512}$")

_pool = None
_tables = None            # the key-value calls
_schema_ready = False
_cost = None              # what this request has cost so far, if it asks: [[what, units], ...]


def _get_pool():
    global _pool, _tables
    if _pool is None:
        driver = ydb.Driver(
            endpoint=os.environ["YDB_ENDPOINT"],
            database=os.environ["YDB_DATABASE"],
            credentials=ydb.iam.MetadataUrlCredentials(),
        )
        driver.wait(fail_fast=True, timeout=5)
        _tables = driver.table_client
        _pool = ydb.QuerySessionPool(driver, size=4)
    return _pool


KV_RETRIES = ydb.RetrySettings(max_retries=4, idempotent=True)
STRUCT = ydb.StructType
BOX_KEY = STRUCT().add_member("box", ydb.PrimitiveType.String)
ITEM_KEY = STRUCT().add_member("box", ydb.PrimitiveType.String).add_member("seq", ydb.PrimitiveType.Uint64)
PERSON_KEY = STRUCT().add_member("h", ydb.PrimitiveType.String)
LIVE_ROW = (
    ydb.BulkUpsertColumns()
    .add_column("box", ydb.PrimitiveType.String)
    .add_column("live", ydb.OptionalType(ydb.PrimitiveType.String))
)


def _table(name):
    return os.environ["YDB_DATABASE"].rstrip("/") + "/" + name


def _read(name, key_type, keys, columns):
    """These rows, as far as they exist, in any order. Not a transaction: see _poll."""
    rows = ydb.retry_operation_sync(
        lambda: _tables.read_rows(_table(name), keys, key_type, columns=columns), KV_RETRIES
    ).rows
    if _cost is not None:
        size = sum(len(v) if isinstance(v, bytes) else 8 for row in rows for v in row.values() if v is not None)
        _cost.append(["read " + name, max(1, len(rows), -(-size // 4096))])
    return rows


def _query(pool, text, params):
    """A query. Asked for its cost, it says so by the rule of the price list: processor time or rows, whichever is more."""
    if _cost is None:
        return pool.execute_with_retries(text, params)

    def callee(session):
        with session.execute(text, params, stats_mode=ydb.QueryStatsMode.BASIC) as parts:
            sets = [part for part in parts]
        _cost.append(["query"] + _query_cost(session.last_query_stats))
        return sets

    return pool.retry_operation_sync(callee)


def _query_cost(stats):
    if stats is None:
        return [None]
    cpu = stats.process_cpu_time_us + stats.compilation.cpu_time_us
    read = [0, 0]
    written = [0, 0]
    for phase in stats.query_phases:
        cpu += phase.cpu_time_us
        for t in phase.table_access:
            read[0] += t.reads.rows
            read[1] += t.reads.bytes
            written[0] += t.updates.rows + t.deletes.rows
            written[1] += t.updates.bytes
    io = max(read[0], -(-read[1] // 4096)) + 2 * max(written[0], -(-written[1] // 1024))
    return [max(1, cpu // 1500, io), {"cpu_us": cpu, "compile_us": stats.compilation.cpu_time_us, "io": io}]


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
    pool.execute_with_retries(
        "CREATE TABLE IF NOT EXISTS people (h String NOT NULL, devs String, look String, ts Timestamp, "
        "PRIMARY KEY (h)) WITH (TTL = Interval(\"%s\") ON ts)" % PEOPLE_TTL
    )
    _schema_ready = True


_MISSING = re.compile(r"Cannot find table|Member not found|not exist|Unknown column|No such column", re.I)


def _run(pool, fn, req):
    try:
        return fn(pool, req)
    except ydb.issues.Error as e:
        if not isinstance(e, ydb.issues.SchemeError) and not _MISSING.search(str(e)):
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
    return _put(pool, box, d, min(ITEM_DAYS, max(1, int(req.get("ttl") or ITEM_DAYS))))


def _put(pool, box, d, days):
    params = {
        "$box": (box, ydb.PrimitiveType.String),
        "$d": (d, ydb.PrimitiveType.String),
        "$older": (datetime.timedelta(days=ITEM_DAYS - days), ydb.PrimitiveType.Interval),
    }

    def callee(tx):
        # One serializable transaction: two senders to the same box never get the same number
        # (the loser is aborted and retried by the pool).
        stats = {} if _cost is None else {"stats_mode": ydb.QueryStatsMode.BASIC}
        with tx.execute(SEND, params, **stats) as results:
            seq = None
            for rs in results:
                for row in rs.rows:
                    seq = int(row.seq)
        if stats:
            _cost.append(["query"] + _query_cost(tx.last_query_stats))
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
    dev = bytes.fromhex(dev)
    now = int(time.time())
    # Read, put in front, write back: two phones in the same instant may lose one record, and say it again soon.
    rows = _read("boxes", BOX_KEY, [{"box": box}], ["live"])
    old = (rows[0].live if rows else None) or b""
    records = [dev + now.to_bytes(4, "big") + d]
    for at in range(0, len(old) - LIVE_RECORD + 1, LIVE_RECORD):
        rec = old[at:at + LIVE_RECORD]
        if now - int.from_bytes(rec[8:12], "big") <= LIVE_SECONDS and rec[:8] != dev and len(records) < LIVE_RECORDS:
            records.append(rec)
    row = {"box": box, "live": b"".join(records)}
    ydb.retry_operation_sync(lambda: _tables.bulk_upsert(_table("boxes"), [row], LIVE_ROW), KV_RETRIES)
    if _cost is not None:
        _cost.append(["write boxes", max(1, -(-(len(box) + len(row["live"])) // 1024) / 2)])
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
    known = req.get("map")
    if req.get("notes") is not None:
        boxes.append(NOTES_BOX)
        afters.append(max(0, int(req["notes"])))
    out = [{"last": 0, "items": []} for _ in boxes]
    answer = {"boxes": out[:len(wanted)], "more": False}
    if len(boxes) > len(wanted):
        answer["notes"] = out[-1]
    if not boxes and known is None:
        return 200, answer
    # Two accounts of one phone may ask for the same box, each from its own place.
    names = list(dict.fromkeys(boxes)) + ([MAP_BOX] if known is not None else [])
    rows = _read("boxes", BOX_KEY, [{"box": box} for box in names], ["box", "last", "live"])
    for row in rows:
        if row.box == MAP_BOX and int(row.last or 0) != known:
            answer["map"] = {"v": int(row.last or 0), "d": base64.b64encode(row.live or b"").decode("ascii")}
    rows = [row for row in rows if row.box != MAP_BOX]
    lasts = {row.box: int(row.last or 0) for row in rows}
    now = int(time.time())
    lives = {row.box: _live_records(row.live, now) for row in rows}
    news = []   # [place in the answer, after]: the boxes with something new
    keys = {}   # (box, number) -> letter: what this answer has room for
    room = MAX_ITEMS
    for i, box in enumerate(boxes):
        last = lasts.get(box, 0)
        out[i]["last"] = last
        if lives.get(box):
            out[i]["live"] = lives[box]
        # A cursor past the end means the box was reset: the client starts over (it skips duplicates).
        after = afters[i] if afters[i] <= last else 0
        if box == NOTES_BOX:
            after = max(after, last - NOTES_BACK)
        if last > after:
            news.append([i, after])
            upto = min(last, after + room)
            room -= upto - after
            keys.update({(box, seq): None for seq in range(after + 1, upto + 1)})
    if not news:
        return 200, answer
    # The numbers in a box have no gaps, so what is new can be asked for by name.
    for row in _read("items", ITEM_KEY, [{"box": box, "seq": seq} for box, seq in keys], ["box", "seq", "d"]):
        keys[(row.box, int(row.seq))] = row.d
    if None not in keys.values():
        more = False
        room = MAX_ITEMS
        for i, after in news:
            last = lasts[boxes[i]]
            upto = min(last, after + room)
            room -= upto - after
            more |= upto < last
            out[i]["items"] = [_item(seq, keys[(boxes[i], seq)]) for seq in range(after + 1, upto + 1)]
        answer["more"] = more
        return 200, answer
    # Something is missing: it has expired, or its row was not to be seen yet. A query reads everything at one moment
    # and knows (the last numbers were read before it, so all that belongs to them is there).
    wanted = [{"box": box, "after": after} for box, after in dict.fromkeys((boxes[i], after) for i, after in news)]
    rows = _query(pool, POLL, {"$req": (wanted, REQ_TYPE)})[0].rows
    more = len(rows) > MAX_ITEMS
    for i, after in news:
        got = {int(row.seq): row.d for row in rows[:MAX_ITEMS] if row.box == boxes[i] and int(row.seq) > after}
        out[i]["items"] = [_item(seq, got[seq]) for seq in sorted(got)]
        if not more:
            out[i]["upto"] = lasts[boxes[i]]
    answer["more"] = more
    return 200, answer


def _item(seq, d):
    return {"s": seq, "d": base64.b64encode(d).decode("ascii")}


# ---- people ---------------------------------------------------------------------------------------------

# Ed25519 (RFC 8032), checking only: a few milliseconds, some times a day, and no package to install for it.
_P = 2 ** 255 - 19
_L = 2 ** 252 + 27742317777372353535851937790883648493
_D = -121665 * pow(121666, _P - 2, _P) % _P
_I = pow(2, (_P - 1) // 4, _P)


def _point(b):
    y = int.from_bytes(b, "little")
    sign = y >> 255
    y &= (1 << 255) - 1
    if y >= _P:
        return None
    u = (y * y - 1) % _P
    v = (_D * y * y + 1) % _P
    x = u * pow(v, 3, _P) * pow(u * pow(v, 7, _P), (_P - 5) // 8, _P) % _P
    if (v * x * x - u) % _P:
        x = x * _I % _P
        if (v * x * x - u) % _P:
            return None
    if x == 0 and sign:
        return None
    if x & 1 != sign:
        x = _P - x
    return x, y, 1, x * y % _P


def _add(p, q):
    a = (p[1] - p[0]) * (q[1] - q[0]) % _P
    b = (p[1] + p[0]) * (q[1] + q[0]) % _P
    c = 2 * p[3] * q[3] * _D % _P
    d = 2 * p[2] * q[2] % _P
    e, f, g, h = b - a, d - c, d + c, b + a
    return e * f % _P, g * h % _P, f * g % _P, e * h % _P


_B = _point((4 * pow(5, _P - 2, _P) % _P).to_bytes(32, "little"))


def _signed(key, sig, text):
    """True if this is the Ed25519 signature of the text."""
    a = _point(key) if len(key) == 32 and len(sig) == 64 else None
    s = int.from_bytes(sig[32:], "little")
    if a is None or s >= _L:
        return False
    k = int.from_bytes(hashlib.sha512(sig[:32] + key + text).digest(), "little") % _L
    a = (_P - a[0], a[1], 1, _P - a[3])
    sums = (_B, a, _add(a, _B))
    q = (0, 1, 1, 0)
    for i in range(252, -1, -1):
        q = _add(q, q)
        n = (s >> i & 1) | (k >> i & 1) << 1
        if n:
            q = _add(q, sums[n - 1])
    z = pow(q[2], _P - 2, _P)
    x, y = q[0] * z % _P, q[1] * z % _P
    return (y | (x & 1) << 255).to_bytes(32, "little") == sig[:32]


def _b64url(b):
    return base64.urlsafe_b64encode(b).decode("ascii").rstrip("=")


def _proven(init, want, now):
    """The user id in the data that Telegram signed for our bot, or None. want = the start parameter it has to carry."""
    if not PROOF_BOT or not isinstance(init, str) or len(init) > 8192:
        return None
    pairs = urllib.parse.parse_qsl(init, keep_blank_values=True, strict_parsing=True)
    data = dict(pairs)
    if len(data) != len(pairs):
        return None
    sig = data.pop("signature", "")
    data.pop("hash", None)
    text = PROOF_BOT + ":WebAppData\n" + "\n".join("%s=%s" % (k, data[k]) for k in sorted(data))
    if not re.match(r"^[A-Za-z0-9_-]{86}$", sig):
        return None
    if not _signed(bytes.fromhex(PROOF_KEY), base64.urlsafe_b64decode(sig + "=="), text.encode("utf-8")):
        return None
    if data.get("start_param") != want or not -CLOCK <= now - int(data.get("auth_date") or 0) <= PROOF_AGE:
        return None
    uid = json.loads(data.get("user") or "{}").get("id")
    return uid if isinstance(uid, int) and 0 < uid < 1 << 63 else None


def _person(uid):
    return hashlib.sha256(b"spidergram/people/1" + uid.to_bytes(8, "big")).digest()[:16]


PERSON = """
DECLARE $h AS String;
DECLARE $map AS String;
SELECT devs, look FROM people WHERE h = $h;
SELECT last, live FROM boxes WHERE box = $map;
"""

PERSON_IS = """
DECLARE $h AS String;
DECLARE $devs AS String;
DECLARE $look AS String;
DECLARE $map AS String;
DECLARE $v AS Uint64;
DECLARE $d AS String;
UPSERT INTO people (h, devs, look, ts) VALUES ($h, $devs, $look, CurrentUtcTimestamp());
UPSERT INTO boxes (box, last, live) VALUES ($map, $v, $d);
"""


def _devices(devs):
    devs = devs or b""
    return [devs[at:at + DEVICE] for at in range(0, len(devs) - DEVICE + 1, DEVICE)]


def _change_person(pool, h, change):
    """change(devices, look) -> the new pair, or None to leave everything as it is. False if it did."""
    string = ydb.PrimitiveType.String

    def callee(tx):
        person, row = [], []
        with tx.execute(PERSON, {"$h": (h, string), "$map": (MAP_BOX, string)}) as sets:
            for rs in sets:   # they come in parts, and one without rows need not come at all
                (row if rs.index else person).extend(rs.rows)
        new = change(_devices(person[0].devs if person else None), (person[0].look if person else None) or b"")
        if new is None:
            return False
        counts = bytearray((row[0].live if row else None) or bytes(BUCKETS))
        n = int.from_bytes(h[:2], "big") >> 5
        counts[n] = counts[n] % 255 + 1
        params = {
            "$h": (h, string), "$devs": (b"".join(new[0]), string), "$look": (new[1], string), "$map": (MAP_BOX, string),
            "$v": (int((row[0].last if row else None) or 0) + 1, ydb.PrimitiveType.Uint64), "$d": (bytes(counts), string),
        }
        with tx.execute(PERSON_IS, params) as sets:
            for _ in sets:   # to the end: that is where an error would come
                pass
        return True

    return pool.retry_tx_sync(callee)


def _join(pool, req):
    if "init" not in req:
        return 200, {"bot": PROOF_NAME if PROOF_BOT else ""}
    dev = req.get("dev") or ""
    ed = base64.b64decode(req["ed"], validate=True)
    x = base64.b64decode(req["x"], validate=True)
    if not _DEV.match(dev) or len(ed) != 32 or len(x) != 32:
        return 400, {"error": "device"}
    dev = bytes.fromhex(dev)
    now = int(time.time())
    want = _b64url(hashlib.sha256(b"spidergram/join/1" + dev + ed + x).digest())
    try:
        uid = _proven(req.get("init"), want, now)
    except (ValueError, TypeError, AttributeError):
        uid = None
    if uid is None:
        return 403, {"error": "proof"}
    record = dev + now.to_bytes(4, "big") + ed + x

    def change(devs, look):
        keep = [d for d in devs if d[:8] != dev and now - int.from_bytes(d[8:12], "big") < DEVICE_DAYS * 86400]
        return [record] + keep[:MAX_DEVICES - 1], look

    _change_person(pool, _person(uid), change)
    return 200, {"at": now}


def _by_device(devs, dev, sig, text):
    """True if one of these devices has signed it."""
    return any(d[:8] == dev and _signed(d[12:44], sig, text) for d in devs)


def _look(pool, req):
    h, dev = req.get("h") or "", req.get("dev") or ""
    d = base64.b64decode(req["d"], validate=True)
    sig = base64.b64decode(req["sig"], validate=True)
    if not _PERSON.match(h) or not _DEV.match(dev) or not 9 <= len(d) <= MAX_LOOK or len(sig) != 64:
        return 400, {"error": "look"}
    h, dev = bytes.fromhex(h), bytes.fromhex(dev)
    at = int.from_bytes(d[1:9], "big")   # version, time, the rest is for the phones
    if abs(at - time.time()) > 86400:
        return 400, {"error": "time"}
    found = [False]

    def change(devs, look):
        found[0] = _by_device(devs, dev, sig, b"spidergram/look/1" + h + dev + d)
        if not found[0] or look == d or len(look) >= 9 and int.from_bytes(look[1:9], "big") > at:
            return None
        return devs, d

    _change_person(pool, h, change)
    return (200, {"ok": True}) if found[0] else (404, {"error": "device"})


def _leave(pool, req):
    h, dev, at = req.get("h") or "", req.get("dev") or "", int(req.get("at") or 0)
    sig = base64.b64decode(req["sig"], validate=True)
    if not _PERSON.match(h) or not _DEV.match(dev) or not 0 < at < 1 << 63 or len(sig) != 64 or abs(at - time.time()) > 86400:
        return 400, {"error": "leave"}
    h, dev = bytes.fromhex(h), bytes.fromhex(dev)

    def change(devs, look):
        if not _by_device(devs, dev, sig, b"spidergram/leave/1" + h + dev + at.to_bytes(8, "big")):
            return None
        left = [d for d in devs if d[:8] != dev]
        return left, look if left else b""   # the last one takes the look along

    _change_person(pool, h, change)
    return 200, {"ok": True}


def _who(pool, req):
    ids = req.get("ids") or []
    if not isinstance(ids, list) or not 0 < len(ids) <= MAX_ASK or not all(isinstance(h, str) and _PERSON.match(h) for h in ids):
        return 400, {"error": "ids"}
    rows = {row.h: row for row in _read("people", PERSON_KEY, [{"h": h} for h in dict.fromkeys(map(bytes.fromhex, ids))], ["h", "devs", "look"])}
    out = []
    for h in ids:
        row = rows.get(bytes.fromhex(h))
        text = lambda b: base64.b64encode(b or b"").decode("ascii")
        out.append({"d": text(row.devs), "l": text(row.look)} if row is not None and row.devs else None)
    return 200, {"who": out}


_written = {}   # person -> when they have written notes in the last minute


def _note(pool, req):
    h, dev = req.get("h") or "", req.get("dev") or ""
    d = base64.b64decode(req["d"], validate=True)
    sig = base64.b64decode(req["sig"], validate=True)
    if not _PERSON.match(h) or not _DEV.match(dev) or len(sig) != 64:
        return 400, {"error": "note"}
    if not 0 < len(d) <= MAX_NOTE:
        return 413, {"error": "size"}
    h, dev = bytes.fromhex(h), bytes.fromhex(dev)
    now = time.time()
    if len(_written) > 1000:
        _written.clear()
    times = [t for t in _written.get(h, ()) if now - t < 60]
    if len(times) >= NOTES_A_MINUTE:
        return 429, {"error": "too many"}
    rows = _read("people", PERSON_KEY, [{"h": h}], ["h", "devs"])
    if not rows or not _by_device(_devices(rows[0].devs), dev, sig, b"spidergram/note/1" + h + dev + d):
        return 404, {"error": "device"}
    _written[h] = times + [now]
    return _put(pool, NOTES_BOX, d, ITEM_DAYS)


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
    _query(pool, REG, {"$rows": (rows, ydb.ListType(REG_TYPE))})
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
    rs = _query(pool, SUBS, {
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
        _query(pool, WOKE, {"$rows": (woken, ydb.ListType(SUB_TYPE))})
    if gone:
        _query(pool, GONE, {"$rows": (gone, ydb.ListType(SUB_TYPE))})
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
    global _cost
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
        ops = {"send": _send, "poll": _poll, "live": _live, "reg": _reg, "wake": _wake,
               "join": _join, "look": _look, "leave": _leave, "who": _who, "note": _note}
        if op not in ops:
            return _reply(400, {"error": "op"})
        _cost = [] if req.get("cost") is True else None
        code, obj = _run(_get_pool(), ops[op], req)
        if _cost is not None:
            obj["cost"] = _cost
        return _reply(code, obj)
    except (ValueError, KeyError, TypeError) as e:
        return _reply(400, {"error": "bad request"})
    except Exception as e:  # the client retries later
        print("relay error: %r" % (e,))
        return _reply(503, {"error": "busy"})
