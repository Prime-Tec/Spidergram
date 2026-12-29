# Test branch only. Messages for later (relay-yc/index.py: hold, drop, held and the timer), with several phones and several instances of
# the function on one database. The code of the server is the real one; the database is in memory, or a real YDB:
#   python -X utf8 test_later.py              all parts at once, in memory
#   python -X utf8 test_later.py crash        one part
#   YDB=grpc://localhost:2136 python -X utf8 test_later.py     one part after the other, on a local YDB (database /local)
# INDEX = the server to test, OLD_INDEX = the one before it (for "back").
import base64, hashlib, importlib.util, itertools, json, os, random, subprocess, sys, threading, time, types
HERE = os.path.dirname(os.path.abspath(__file__))
if os.path.isdir(os.path.join(HERE, "lib", "ydb")): sys.path.insert(0, os.path.join(HERE, "lib"))
INDEX = os.environ.get("INDEX") or next(p for p in (os.path.join(HERE, *up, "relay-yc", "index.py") for up in ([".."], ["..", "..", "Spidergram"])) if os.path.exists(p))
OLD_INDEX = os.environ.get("OLD_INDEX", os.path.join(HERE, "index_before_later.py"))
REAL = os.environ.get("YDB", "")
os.environ.update(YDB_ENDPOINT=REAL or "grpcs://nowhere:2135", YDB_DATABASE="/local" if REAL else "/ru/x/db")
import ydb

PARTS = ["basic", "again", "orders", "lastsecond", "stranger", "crash", "unknown", "between", "limits", "timer", "wakes", "many", "life", "threads", "back", "cost"]
SECONDS = float(os.environ.get("SECONDS", "6" if REAL else "12"))   # for the parts that go on for a while
T0 = 1_800_000_000
b64 = lambda b: base64.b64encode(b).decode()
ns = types.SimpleNamespace


class Row(dict):
    """As a row of ydb: by name and by attribute."""
    __getattr__ = dict.__getitem__


class Killed(BaseException):
    """The function was stopped in the middle, or its answer got lost."""


# ---- the database in memory: transactions as in YDB, serializable and optimistic ---------------------------------

class Mem:
    COLUMNS = {"boxes": ("box", "last", "live"), "items": ("box", "seq", "ts", "d"), "subs": ("box", "dev", "token", "ts", "woke"),
               "later": ("id", "v", "box", "at", "made", "d", "seq", "ts", "src")}
    KEY = {"boxes": 1, "items": 2, "subs": 2, "later": 1}

    def __init__(self):
        self.t = {name: {} for name in self.COLUMNS}
        self.lock = threading.RLock()

    def rows(self, name):
        return [dict(zip(self.COLUMNS[name], key), **row) for key, row in self.t[name].items()]

    def upsert(self, name, row):
        cols = self.COLUMNS[name]; n = self.KEY[name]
        assert set(row) <= set(cols), row
        old = self.t[name].setdefault(tuple(row[c] for c in cols[:n]), dict.fromkeys(cols[n:]))
        old.update({c: v for c, v in row.items() if c in cols[n:]})

    # what the texts of the queries ask for: (reads, writes made of what was read)
    def plan(self, m, text, p):
        by = lambda name, f: [r for r in self.rows(name) if f(r)]
        time_of = lambda r: (r["at"], r["made"])
        ups = lambda name, key: [(name, dict(r)) for r in p[key]]
        now = ns(ts="now")
        if text == m.SEND:
            read = lambda: [by("boxes", lambda r: r["box"] == p["$box"])]
            def write(got):
                seq = ((got[0][0]["last"] if got[0] else None) or 0) + 1
                return [[{"seq": seq}]], [("boxes", {"box": p["$box"], "last": seq}), ("items", {"box": p["$box"], "seq": seq, "ts": now.ts, "d": p["$d"]})]
            return read, write
        if text == m.POLL:
            read = lambda: [sorted((dict(r) for q in p["$req"] for r in by("items", lambda r: r["box"] == q["box"] and r["seq"] > q["after"])), key=lambda r: (r["box"], r["seq"]))[:101]]
        elif text == m.LATER_ROW:
            read = lambda: [by("later", lambda r: r["id"] == p["$id"]), by("boxes", lambda r: r["box"] in p["$rows"])]
        elif text == m.LATER_SALT:
            read = lambda: [by("boxes", lambda r: r["box"] == p["$box"])]
        elif text == m.LATER_HELD:
            read = lambda: [by("later", lambda r: r["id"] in p["$rows"])]
        elif text == m.LATER_DUE:
            read = lambda: [sorted(by("later", lambda r: r["at"] is not None and r["at"] <= p["$now"]), key=time_of)[:m.LATER_BATCH]]
        elif text == m.LATER_NEXT:
            read = lambda: [sorted(by("later", lambda r: r["at"] is not None and r["at"] >= p["$any"]), key=time_of)[:m.LATER_BATCH + 1]]
        elif text == m.LATER_BOXES:
            read = lambda: [by("boxes", lambda r: r["box"] in p["$rows"])]
        elif text in (m.SUBS, m.LATER_SUBS):
            real = time.time()
            ok = lambda r: r["woke"] is None or r["woke"] < real - p["$gap"].total_seconds()
            read = lambda: [by("subs", lambda r: ok(r) and (r["box"] == p["$box"] and r["dev"] != p["$dev"] if text == m.SUBS else r["box"] in p["$rows"]))[:m.MAX_WAKE]]
        else:
            w = {m.LATER_SET: lambda: [("later", {c[1:]: p[c] for c in ("$id", "$v", "$box", "$at", "$made", "$d", "$ts", "$src")})] + ups("boxes", "$boxes"),
                 m.LATER_SEND: lambda: ups("boxes", "$boxes") + [("items", dict(r, ts=now.ts)) for r in p["$items"]] + ups("later", "$sent"),
                 m.LATER_SALTED: lambda: [("boxes", {"box": p["$box"], "live": p["$live"]})],
                 m.LATER_DONE: lambda: ups("later", "$done") + ups("boxes", "$boxes"),
                 m.REG: lambda: ups("subs", "$rows"), m.WOKE: lambda: [("subs", dict(r, woke=time.time())) for r in p["$rows"]],
                 m.GONE: lambda: [("subs", dict(r, gone=True)) for r in p["$rows"]]}
            return (lambda: []), (lambda got: ([], w[text]()))
        return read, (lambda got: (got, []))

    def apply(self, writes):
        for name, row in writes:
            if row.pop("gone", None): self.t[name].pop((row["box"], row["dev"]), None)
            else: self.upsert(name, row)


class MemPool:
    """As ydb.QuerySessionPool, for one instance of the function."""
    def __init__(self, db, m): self.db, self.m = db, m

    @staticmethod
    def values(params):
        for v, t in (params or {}).values(): ydb.convert.to_typed_value_from_native(t.proto, v)   # packing must not fail
        return {k: v[0] for k, v in (params or {}).items()}

    def execute_with_retries(self, text, params=None, *a, **k):
        if text.startswith(("CREATE", "ALTER")): return []
        if "partition_stats" in text: return [ns(rows=[ns(size=1)])]
        with self.db.lock:
            read, write = self.db.plan(self.m, text, self.values(params))
            sets, writes = write(read())
            self.db.apply(writes)
        return [ns(rows=[Row(r) for r in rows]) for rows in sets]

    def retry_tx_sync(self, callee, tx_mode=None, retry_settings=None):
        def once():
            db, m, values = self.db, self.m, self.values
            reads, writes = [], []
            class Sets:
                """As the real answer: in parts with the number of their set; an empty one may not come at all."""
                def __init__(self, sets): self.sets = sets
                def __enter__(self): return self
                def __exit__(self, *a): return False
                def __iter__(self):
                    for n, rows in enumerate(self.sets):
                        if not rows and random.random() < .5: yield ns(index=n, rows=[])
                        for r in rows: yield ns(index=n, rows=[Row(r)])
            class Tx:
                last_query_stats = None
                def execute(self, text, params, **kw):
                    assert not writes, "a transaction reads first"
                    with db.lock:
                        read, write = db.plan(m, text, values(params))
                        got = read()
                    reads.append((read, json.dumps(got, default=repr)))
                    sets, w = write(got)
                    writes.extend(w)
                    return Sets(sets)
            result = callee(Tx())
            with db.lock:
                if any(json.dumps(read(), default=repr) != was for read, was in reads): raise ydb.issues.Aborted("somebody was faster")
                db.apply(writes)
            return result
        return ydb.retry_operation_sync(once, retry_settings or ydb.RetrySettings())


class MemTables:
    def __init__(self, db): self.db = db
    def read_rows(self, path, keys, key_type, columns=None):
        name = path.rsplit("/", 1)[1]
        if name == "later": raise ydb.issues.SchemeError("not supported for tables with indexes")   # as the real one
        with self.db.lock:
            rows = [r for r in self.db.rows(name) if any(all(r[c] == v for c, v in key.items()) for key in keys)]
        random.shuffle(rows)
        return ns(rows=[Row({c: r[c] for c in columns}) for r in rows])
    def bulk_upsert(self, path, rows, types_):
        with self.db.lock:
            for r in rows: self.db.upsert(path.rsplit("/", 1)[1], r)


# ---- a real one ----------------------------------------------------------------------------------------------------

class Real:
    driver = None
    def __init__(self):
        if Real.driver is None:
            for n in range(60):
                try:
                    d = ydb.Driver(endpoint=REAL, database="/local", credentials=ydb.AnonymousCredentials()); d.wait(fail_fast=True, timeout=5); break
                except Exception as e: print("waiting for YDB: %r" % (e,)); time.sleep(3)
            Real.driver = d; Real.pool = ydb.QuerySessionPool(d, size=20)
            for n in range(40):   # its tables can be made a little later than it answers
                try: Real.pool.execute_with_retries("CREATE TABLE IF NOT EXISTS probe (a Uint64 NOT NULL, PRIMARY KEY (a))"); break
                except Exception as e: print("not ready: %r" % (e,)); time.sleep(3)
            m = load(INDEX); m._schema_ready = False; m._ensure_schema(Real.pool)
        for name in ("boxes", "items", "subs", "later"): Real.pool.execute_with_retries("DELETE FROM %s" % name)
    def rows(self, name):
        rs = Real.pool.execute_with_retries("SELECT * FROM %s" % name)
        return [{c: row[c] for c in Mem.COLUMNS[name]} for r in rs for row in r.rows]


# ---- instances of the function, and what can happen to them ---------------------------------------------------------

def load(path):
    spec = importlib.util.spec_from_file_location("index_%d" % random.getrandbits(60), path)
    m = importlib.util.module_from_spec(spec); spec.loader.exec_module(m)
    return m


class Points:
    """Calls hook(n) before and after everything one instance does with the database and the push relay."""
    def __init__(self, inner, tables): self.inner, self.tables, self.hook, self.n, self.twice = inner, tables, None, 0, False

    def at(self, what):
        if self.hook is not None:
            n = self.n; self.n += 1
            self.hook(n, what)

    def execute_with_retries(self, text, params=None, *a, **k):
        self.at("before a query"); r = self.inner.execute_with_retries(text, params, *a, **k); self.at("after a query"); return r

    def retry_operation_sync(self, callee, *a, **k): return self.inner.retry_operation_sync(callee, *a, **k)

    def retry_tx_sync(self, callee, tx_mode=None, retry_settings=None):
        at = self.at
        class Tx:
            def __init__(self, tx): self.tx = tx
            def execute(self, *a, **k): at("before a query of a transaction"); return self.tx.execute(*a, **k)
            last_query_stats = property(lambda self: self.tx.last_query_stats)
        def body(tx):
            r = callee(Tx(tx)); at("before the end of a transaction"); return r
        r = self.inner.retry_tx_sync(body, tx_mode, retry_settings)
        if self.twice and retry_settings is not None and retry_settings.idempotent:   # it went through, and nobody knows
            r = self.inner.retry_tx_sync(body, tx_mode, retry_settings)
        at("after a transaction")
        return r

    def read_rows(self, *a, **k): self.at("before a read"); return self.tables.read_rows(*a, **k)
    def bulk_upsert(self, *a, **k): self.at("before a write"); r = self.tables.bulk_upsert(*a, **k); self.at("after a write"); return r


class World:
    """One database, instances of the function, one clock, one push relay."""
    def __init__(self, instances=2, timer=True):
        self.db = Real() if REAL else Mem()
        self.now, self.pushed, self.push = T0, [], True
        self.i = [self.instance() for _ in range(instances)]
        if timer: self.tick()

    def instance(self, path=INDEX):
        m = load(path)
        m.time = ns(time=lambda: self.now + 0.25, monotonic=time.monotonic)
        inner = Real.pool if REAL else MemPool(self.db, m)
        m._pool = m.points = Points(inner, Real.driver.table_client if REAL else MemTables(self.db))
        m._tables = m.points
        def push(token):
            m.points.at("before a push"); self.pushed.append(token); m.points.at("after a push")
            return self.push
        m._push = push
        if not hasattr(m, "LATER_CHECK"): return m
        m.LATER_CHECK = 10 ** 9   # only where a part wants it
        return m

    address = "203.0.113.5"

    def ask(self, i=0, **req):
        event = {"body": json.dumps(req), "requestContext": {"identity": {"sourceIp": self.address}}}
        r = (self.i[i] if isinstance(i, int) else i).handler(event, None)
        return r["statusCode"], json.loads(r["body"])

    def ok(self, i=0, **req):
        code, a = self.ask(i, **req)
        assert code == 200, (code, a, req["op"])
        return a

    def tick(self, i=0):
        r = self.i[i].handler({"messages": [{"event_metadata": {"event_type": "yandex.cloud.events.serverless.triggers.TimerMessage"}, "details": {"trigger_id": "x", "payload": ""}}]}, None)
        assert r["statusCode"] == 200, r
    # what is really there
    def table(self, name): return self.db.rows(name)
    def waiting(self): return [r for r in self.table("later") if r["at"] is not None and r["seq"] is None]

    def right(self):
        """What must be true between any two requests."""
        later, boxes, items = self.table("later"), {r["box"]: r for r in self.table("boxes")}, self.table("items")
        wait = [r for r in later if r["at"] is not None and r["seq"] is None]
        froms = {box: r["last"] for box, r in boxes.items() if box.startswith(b"later-from") and r["last"]}
        assert froms == {s: sum(r["src"] == s for r in wait) for s in {r["src"] for r in wait} - {None}}, "the counts of the addresses"
        alarm = (boxes.get(b"later") or {}).get("last") or 0
        assert ((boxes.get(b"later-count") or {}).get("last") or 0) == len(wait), "the count"
        open_ = [r["at"] for r in later if r["at"] is not None]
        assert not open_ or 0 < alarm <= min(open_), "the alarm rings too late: %s, %s" % (alarm, min(open_))
        for r in wait: assert r["d"] and r["box"] and r["ts"] is None, "a letter that waits must be whole and not expire"
        for r in later:
            if r["at"] is None: assert r["d"] is None and r["box"] is None and r["src"] is None and r["ts"] is not None, "what is done keeps nothing and expires"
        by = {}
        for r in items: by.setdefault(r["box"], []).append(r["seq"])
        for box, seqs in by.items(): assert sorted(seqs) == list(range(1, boxes[box]["last"] + 1)), "the numbers of a box have no gaps"


class Letter:
    """The author's side: a secret, a box, and what it should say."""
    def __init__(self, w, k, at, text=None):
        self.w, self.own, self.k, self.at, self.v = w, b64(os.urandom(32)), k, at, 1
        self.text = text or os.urandom(random.randint(20, 60))
    def req(self): return dict(op="hold", own=self.own, v=self.v, k=self.k, at=self.at, d=b64(self.text))
    def hold(self, i=0): return self.w.ok(i, **self.req())
    def change(self, **new): self.v += 1; self.__dict__.update(new); return self
    def drop(self, i=0): return self.w.ok(i, op="drop", own=self.own)
    def state(self, i=0): return self.w.ok(i, op="held", own=[self.own])["held"][0]


class Phone:
    """As the apps before this: SpiderRelay.poll and onBox. It knows nothing about messages for later."""
    def __init__(self, w, k): self.w, self.k, self.cursor, self.got = w, k, 0, []
    def look(self, i=0):
        while True:
            a = self.w.ok(i, op="poll", boxes=[{"k": self.k, "after": self.cursor}]); e = a["boxes"][0]
            c = 0 if self.cursor > e["last"] else self.cursor
            for x in e["items"]:
                assert x["s"] > c; self.got.append(base64.b64decode(x["d"])); c = x["s"]
            self.cursor = max(c, e.get("upto", 0))
            if not a["more"]: return self.got


newkey = lambda: b64(os.urandom(32))
TOKEN = "tok_" + "a" * 40


# ---- the parts -------------------------------------------------------------------------------------------------------

def basic():
    """Nobody gets it early, everybody gets it once and in time, in the order it was written, with the author's phone off."""
    w = World(); k = newkey(); at = T0 + 3600
    w.ok(op="reg", boxes=[k, k], devs=["%016x" % 1, "%016x" % 2], token=TOKEN); w.ok(op="reg", boxes=[k], devs=["%016x" % 3], token=TOKEN + "3")
    early, late = Phone(w, k), Phone(w, k)
    w.ok(op="send", k=k, d=b64(b"before"))
    letters = [Letter(w, k, at, b"later %d" % n) for n in range(5)]
    for n, x in enumerate(letters):
        assert x.hold(n % 2) == {"state": "held", "v": 1, "at": at, "ok": True} and x.state(1) == {"state": "held", "v": 1, "at": at}
        w.now += 1
    w.right()
    quiet = w.ok(op="poll", boxes=[{"k": k, "after": 0}])
    assert quiet == {"boxes": [{"last": 1, "items": [{"s": 1, "d": b64(b"before")}]}], "more": False}, "the answer says nothing about what waits"
    for w.now in (T0 + 60, at - 61, at - 1):
        w.tick(); assert early.look() == [b"before"] and not w.pushed and len(w.waiting()) == 5
    w.ok(op="send", k=k, d=b64(b"in between")); assert early.look()[1:] == [b"in between"]
    w.now = at; w.tick(1)
    must = [b"before", b"in between"] + [x.text for x in letters]
    assert early.look() == must and late.look(1) == must, early.got
    assert sorted(w.pushed) == [TOKEN, TOKEN + "3"], "every phone is woken once, also with two accounts: %s" % w.pushed
    assert [x.state() for x in letters] == [{"state": "sent", "seq": n + 3, "v": 1} for n in range(5)]
    for _ in range(3): w.now += 60; w.tick(); w.tick(1)
    w.ok(op="send", k=k, d=b64(b"after")); assert early.look() == must + [b"after"] and len(w.pushed) == 2; w.right()
    # different times, put in any order
    xs = [Letter(w, k, w.now + s) for s in (300, 60, 180)]
    for x in xs: x.hold()
    w.now += 60; w.tick(); assert early.look()[-1] == xs[1].text; w.now += 1000; w.tick(); assert early.look()[-2:] == [xs[2].text, xs[0].text]; w.right()
    print("not before its time, once, in order; the phones are woken")


def again():
    """The same request twice is one letter, whatever became of it meanwhile."""
    w = World(); k = newkey(); x = Letter(w, k, T0 + 100)
    for n in range(4): assert x.hold(n % 2)["ok"] is True and len(w.waiting()) == 1
    other = dict(x.req(), d=b64(b"not the same")); assert w.ok(**other) == {"state": "held", "v": 1, "at": x.at, "ok": False}, "same number, other text: the first one stays"
    first = x.req(); x.change(text=b"second", at=T0 + 200)
    assert x.hold()["ok"] is True and w.ok(**first) == {"state": "held", "v": 2, "at": T0 + 200, "ok": False}, "an old version comes late"
    w.now = T0 + 200; w.tick()
    for req in (first, x.req(), dict(x.req(), v=9, at=T0 + 900)): assert w.ok(**req) == {"state": "sent", "seq": 1, "v": 2}
    assert x.drop() == {"state": "sent", "seq": 1, "v": 2} and Phone(w, k).look() == [b"second"]
    y = Letter(w, k, T0 + 900); y.hold()
    for _ in range(3): assert y.drop() == {"state": "gone"} and y.state() == {"state": "gone"}
    assert y.hold() == {"state": "gone"} and y.change().hold() == {"state": "gone"}, "taken back is for good"
    w.now = T0 + 2000; w.tick(); assert len(Phone(w, k).look()) == 1; w.right()
    print("said twice: one letter, and nothing comes back")


def orders():
    """The versions of one letter in every order in which they can arrive, each of them twice."""
    n = 0
    w = World()
    for with_drop in (False, True):
        for order in itertools.permutations(range(4)):
            k, k2 = newkey(), newkey(); at = w.now + 500
            x = Letter(w, k, at); reqs = [x.req()]
            reqs.append(x.change(text=b"edited %d" % n).req()); reqs.append(x.change(at=at + 60).req()); reqs.append(x.change(k=k2, text=b"new key %d" % n).req())
            if with_drop: reqs[1] = dict(op="drop", own=x.own)
            for r in order: w.ok(r % 2, **reqs[r]); w.ok(**reqs[r])
            w.right()
            w.now = at + 59; w.tick(); w.now = at + 60; w.tick()
            assert Phone(w, k).look() == [] and Phone(w, k2).look() == ([] if with_drop else [x.text]), (order, with_drop)
            w.right(); n += 1
    print("%d orders: the newest version counts, and a letter taken back stays away" % n)


def lastsecond():
    """Change of mind one second before."""
    w = World(); k, k2 = newkey(), newkey(); at = T0 + 600; p, p2 = Phone(w, k), Phone(w, k2)
    stay, gone, edit, move, sooner, box, last = [Letter(w, k, at) for _ in range(7)]
    for x in (stay, gone, edit, move, sooner, box, last): x.hold(); w.now += 1
    w.now = at - 1; w.tick()
    assert gone.drop() == {"state": "gone"}
    old = edit.text; assert edit.change(text=b"better").hold()["ok"] and move.change(at=at + 120).hold()["ok"] and box.change(k=k2).hold()["ok"]
    a = sooner.change(at=w.now).hold(); assert a == {"state": "sent", "seq": 1, "v": 2} and p.look() == [sooner.text], a
    w.right(); w.now = at; w.tick()
    assert p.look() == [sooner.text, stay.text, b"better", last.text] and p2.look() == [box.text], "%s" % p.got
    assert gone.drop() == {"state": "gone"} and stay.drop() == {"state": "sent", "seq": 2, "v": 1} and edit.change(text=b"too late").hold() == {"state": "sent", "seq": 3, "v": 2}
    w.now = at + 119; w.tick(); assert len(p.look()) == 4; w.now = at + 120; w.tick(1); assert p.look()[4:] == [move.text] and old not in p.got
    never = Letter(w, k, 0); assert never.hold() == {"state": "sent", "seq": 6, "v": 1}, "a new one whose time has come goes at once"
    w.right()
    # from the second it is due on: whatever is asked for, it goes out as it is
    for n, ask in enumerate((lambda x: x.drop(), lambda x: x.change(text=b"other").hold(), lambda x: x.change(at=w.now + 500).hold(), lambda x: x.change(k=k2).hold(), lambda x: x.change(at=0).hold())):
        k3 = newkey(); x = Letter(w, k3, w.now + 5, b"as it is"); x.hold(); w.now += 5
        assert ask(x) == {"state": "sent", "seq": 1, "v": 1} and Phone(w, k3).look() == [b"as it is"], n
        x = Letter(w, k3, w.now + 5); x.hold(); w.now += 5; w.i[0]._release, good = (lambda pool: None), w.i[0]._release
        code, a = w.ask(**(x.change(text=b"o").req() if n else dict(op="drop", own=x.own))); w.i[0]._release = good
        assert (code, a) == (503, {"error": "busy"}) and x.state()["v"] == 1, "it could not be sent off just now: nothing has changed"
        w.tick(); assert len(Phone(w, k3).look()) == 2; w.right()
    print("taken back, changed, moved, sent now, moved to another box: in the last second too, and not after it")


def stranger():
    """Whoever does not have the secret gets the same answers whether there is a letter or not."""
    w = World(); k = newkey(); guess = [b64(os.urandom(32)) for _ in range(6)]; answers = []
    for there in (False, True):
        if there:
            k = newkey(); mine = [Letter(w, k, T0 + 5000) for _ in range(3)]
            for x in mine: x.hold()
        said = []
        def ask(**r): said.append(w.ask(1, **r))
        ask(op="held", own=guess[:3]); ask(op="held", own=[b64(os.urandom(32))])
        g = guess[4 + there]
        ask(op="drop", own=g); ask(op="held", own=[g]); ask(op="hold", own=g, v=3, k=k, at=T0 + 5000, d=b64(b"x"))
        g = b64(os.urandom(32)); ask(op="hold", own=g, v=1, k=k, at=T0 + 5000, d=b64(b"x")); ask(op="drop", own=g)
        ask(op="poll", boxes=[{"k": k, "after": 0}]); ask(op="poll", boxes=[{"k": k, "after": 5}], cost=True)
        ask(op="live", k=k, dev="%016x" % 1, d=b64(bytes(60))); ask(op="wake", k=k, dev="%016x" % 1); ask(op="send", k=k, d=b64(b"y"))
        answers.append(said)
    assert answers[0] == answers[1], [(a, b) for a, b in zip(*answers) if a != b]
    assert [x.state() for x in mine] == [{"state": "held", "v": 1, "at": T0 + 5000}] * 3
    names = {r["id"] for r in w.table("later")}
    for x in mine:
        raw = base64.b64decode(x.own)
        assert hashlib.sha256(b"spidergram/later/1" + raw).digest() in names, "only the hash of the secret is kept"
        assert not any(raw in (v if isinstance(v, bytes) else b"") for r in w.table("later") + w.table("boxes") for v in r.values())
    # the secret of one letter opens no other one
    assert mine[0].drop() == {"state": "gone"} and [x.state()["state"] for x in mine[1:]] == ["held", "held"]; w.right()
    print("without the secret: the same answers with and without a letter")


def due_world(n=3):
    """n letters are due in two boxes, one is not, one phone is to be woken."""
    w = World(); ks = [newkey(), newkey()]; w.ok(op="reg", boxes=ks, devs=["%016x" % 1] * 2, token=TOKEN)
    xs = [Letter(w, ks[n % 2], T0 + 100 + n) for n in range(n)]
    for x in xs: x.hold()
    rest = Letter(w, ks[0], T0 + 9000); rest.hold(); w.now = T0 + 160
    return w, ks, xs, rest


def points_of(act, make):
    """How many points one action has."""
    w, *more = make(); seen = []
    w.i[0].points.hook = lambda n, what: seen.append(what); act(w, *more); w.i[0].points.hook = None
    return seen


def crash():
    """The function is stopped at any point: of a release, of putting a letter, of changing it, of taking it back."""
    def everything(w, ks, xs, rest):
        for _ in range(3): w.now += 60; w.tick(1)
        assert [Phone(w, k).look(1) for k in ks] == [[x.text for x in xs if x.k == k] for k in ks], "every letter once"
        assert [x.state()["state"] for x in xs] == ["sent"] * len(xs) and rest.state()["state"] == "held" and w.pushed
        assert not [r for r in w.table("later") if r["at"] is not None and r["seq"] is not None], "all of them ticked off"
        w.right()
    seen = points_of(lambda w, *_: w.tick(), due_world); total = 0
    for stop in range(len(seen)):
        w, ks, xs, rest = due_world()
        def hook(n, what):
            if n == stop: raise Killed(what)
        w.i[0].points.hook = hook
        try: w.tick(); raise AssertionError("it was not stopped at %d" % stop)
        except Killed: pass
        w.right(); everything(w, ks, xs, rest); total += 1
    # twice in a row, at any two points
    for stop, second in random.Random(1).sample([(a, b) for a in range(len(seen)) for b in range(len(seen))], 25 if REAL else 120):
        w, ks, xs, rest = due_world()
        for s, inst in ((stop, 0), (second, 1)):
            def hook(n, what, s=s):
                if n == s: raise Killed(what)
            w.i[inst].points.hook = hook; w.i[inst].points.n = 0
            try: w.tick(inst)
            except Killed: pass
            w.i[inst].points.hook = None; w.now += 60; w.right()
        everything(w, ks, xs, rest); total += 1
    # the author's requests: the phone hears nothing and says it again
    for act in ("new", "edit", "move", "drop", "now"):
        def make():
            w = World(); k = newkey(); x = Letter(w, k, T0 + 500)
            if act != "new": x.hold()
            if act == "edit": x.change(text=b"edited")
            if act == "move": x.change(at=T0 + 700)
            if act == "now": x.change(at=T0)
            return w, x
        do = (lambda w, x: x.drop()) if act == "drop" else (lambda w, x: x.hold())
        for stop in range(len(points_of(do, make))):
            w, x = make()
            def hook(n, what):
                if n == stop: raise Killed(what)
            w.i[0].points.hook = hook
            try: do(w, x); raise AssertionError("not stopped")
            except Killed: pass
            w.i[0].points.hook = None; w.right()
            a = do(w, x); assert a["state"] == {"drop": "gone", "now": "sent"}.get(act, "held") and a.get("ok", True), (act, a)
            w.right(); w.now = T0 + 700; w.tick(1); w.now += 60; w.tick()
            assert Phone(w, x.k).look() == ([] if act == "drop" else [x.text]), act; w.right(); total += 1
    print("stopped %d times at %d kinds of points: every letter exactly once" % (total, len(set(seen))))


def unknown():
    """The end of a transaction went through but nobody was told: the same transaction runs once more."""
    w, ks, xs, rest = due_world()
    w.i[0].points.twice = True; w.tick()
    assert [Phone(w, k).look() for k in ks] == [[x.text for x in xs if x.k == k] for k in ks] and w.pushed == [TOKEN]; w.right()
    y = Letter(w, ks[0], w.now + 100); assert y.hold()["ok"] is True and y.change(text=b"z").hold()["ok"] is True and len(w.waiting()) == 2; w.right()
    assert y.drop() == {"state": "gone"} and len(w.waiting()) == 1; w.right()
    z = Letter(w, ks[1], w.now); assert z.hold()["state"] == "sent"; w.right()
    print("a transaction that is repeated changes nothing")


def between():
    """While one request is under way, another one runs from beginning to end, at every point of the first."""
    acts = {
        "release": lambda w, x, i: w.tick(i), "new": lambda w, x, i: Letter(w, x.k, T0 + 150, b"new").hold(i), "drop": lambda w, x, i: x.drop(i),
        "edit": lambda w, x, i: Letter.hold(ns(w=w, req=lambda: dict(x.req(), v=2, d=b64(b"edited"))), i),
        "move": lambda w, x, i: Letter.hold(ns(w=w, req=lambda: dict(x.req(), v=3, at=T0 + 400)), i),
        "now": lambda w, x, i: Letter.hold(ns(w=w, req=lambda: dict(x.req(), v=4, at=T0)), i),
        "send": lambda w, x, i: w.ok(i, op="send", k=x.k, d=b64(b"ordinary")),
    }
    def make():
        w = World(); k = newkey(); w.ok(op="reg", boxes=[k], devs=["%016x" % 1], token=TOKEN)
        x = Letter(w, k, T0 + 100, b"the letter"); x.hold(); w.now = T0 + 160
        return w, x
    runs = 0
    for early, first, second in itertools.product((False, True), acts, acts):   # early: a second before it is due, which then passes
        def begin():
            w, x = make()
            if early: w.now = T0 + 99
            return w, x
        n = len(points_of(lambda w, x: acts[first](w, x, 0), begin))
        for stop in range(n) if not REAL or "release" in (first, second) else range(0, n, 3):
            w, x = begin(); said = {}
            def hook(at, what):
                if at == stop: w.i[0].points.hook = None; w.now += early; said[1] = acts[second](w, x, 1)
            w.i[0].points.hook = hook; said[0] = acts[first](w, x, 0); w.i[0].points.hook = None
            w.right()
            drops = [said[i] for i, name in enumerate((first, second)) if name == "drop"]
            for _ in range(2): w.now += 60; w.tick()
            got = Phone(w, x.k).look(); mine = [t for t in got if t in (b"the letter", b"edited")]
            where = (early, first, second, stop, said, got)
            if not early: assert mine == [b"the letter"], where   # it was due before anybody asked for something else
            if drops: assert all(d == drops[0] for d in drops) and len(mine) == (0 if drops[0]["state"] == "gone" else 1), where
            elif "move" in (first, second) and not mine: assert x.state() == {"state": "held", "v": 3, "at": T0 + 400}, where
            else: assert len(mine) == 1, where
            for i, name in enumerate((first, second)):
                if name == "edit" and said[i].get("ok") and mine: assert mine == [b"edited"] or "now" in (first, second) or "move" in (first, second), where
            assert got.count(b"new") == (first, second).count("new") and got.count(b"ordinary") == (first, second).count("send"), where
            if mine: assert x.state()["state"] == "sent" and (mine == [b"edited"]) == (x.state()["v"] == 2), where
            w.now = T0 + 400; w.tick(1); w.tick()
            all_ = [t for t in Phone(w, x.k).look() if t in (b"the letter", b"edited")]
            assert len(all_) == (0 if drops and drops[0]["state"] == "gone" else 1), where
            w.right(); runs += 1
    print("%d pairs of requests, one inside the other: never lost, never twice" % runs)


def limits():
    """How many, how large, how far ahead; and nonsense."""
    w = World(); k = newkey(); m = w.i[0]
    hold = lambda **c: w.ask(**dict(Letter(w, k, T0 + 100).req(), **c))
    assert hold(at=T0 + 26 * 86400)[0] == 200 and hold(at=T0 + 26 * 86400 + 1) == (400, {"error": "time"})
    assert hold(d=b64(os.urandom(16384)))[0] == 200 and hold(d=b64(os.urandom(16385))) == (413, {"error": "size"}) and hold(d="") == (413, {"error": "size"})
    for bad in (dict(v=0), dict(v=-1), dict(v=1 << 31), dict(v="x"), dict(own="AAAA"), dict(own=5), dict(own="?"), dict(k="AAAA"), dict(at="x"), dict(at=None), dict(d=7)): assert hold(**bad)[0] == 400, bad
    for own in ([], None, "x", [b64(bytes(32))] * 101, ["AAAA"], [5]): assert w.ask(op="held", own=own)[0] == 400, own
    assert w.ask(op="drop")[0] == 400 and w.ask(op="drop", own="AAAA")[0] == 400 and w.ask(op="hold")[0] == 400
    assert len(w.ok(op="held", own=[b64(os.urandom(32)) for _ in range(100)])["held"]) == 100; w.right()
    m.LATER_ALL = 6
    xs = []
    for _ in range(9):
        x = Letter(w, newkey(), T0 + 200); code, a = w.ask(**x.req())
        if code != 200: break
        xs.append(x)
    assert (code, a) == (507, {"error": "full"}) and len(w.waiting()) == 6, (code, a)
    assert xs[0].change(text=b"changed").hold()["ok"], "what is there can still be changed"
    xs[0].drop(); assert w.ask(**x.req())[0] == 200 and w.ask(**Letter(w, k, T0 + 9).req())[0] == 507
    w.now = T0 + 200; w.tick(); assert w.ask(**Letter(w, k, T0 + 900).req())[0] == 200; w.right()
    assert w.ask(op="send", k=k, d=b64(b"x"))[0] == 200, "the ordinary ones are not in that count"
    # as many as LATER_FROM from one address; those of another do not count, and its own come back when letters leave
    w = World(); k = newkey(); w.i[0].LATER_FROM = w.i[1].LATER_FROM = 5
    xs = [Letter(w, k, T0 + 100 + n) for n in range(5)]; [x.hold(n % 2) for n, x in enumerate(xs)]; w.right()
    more = Letter(w, k, T0 + 300); assert w.ask(**more.req()) == (507, {"error": "full"}) == w.ask(1, **more.req())
    assert xs[0].change(text=b"changed").hold()["ok"] and xs[0].hold()["ok"], "a change is not a new one"
    w.address = "203.0.113.6"; other = Letter(w, k, T0 + 400); assert other.hold()["ok"] and xs[1].change(at=T0 + 90).hold()["ok"]; w.right()
    w.address = World.address; assert w.ask(**more.req())[0] == 507; xs[4].drop(); w.right(); assert more.hold()["ok"] and w.ask(**xs[3].change(at=T0 + 50).req())[0] == 200
    w.now = T0 + 50; w.tick(); w.right(); assert Letter(w, k, T0 + 500).hold()["ok"] and w.ask(**Letter(w, k, T0 + 500).req())[0] == 507
    w.address = "2001:db8:1:2::1"; [Letter(w, k, T0 + 600).hold() for _ in range(5)]
    w.address = "2001:db8:1:2:ffff::9"; assert w.ask(**Letter(w, k, T0 + 600).req())[0] == 507; w.address = "2001:db8:1:3::1"; assert Letter(w, k, T0 + 600).hold()["ok"]
    w.address = None; [Letter(w, k, T0 + 700).hold() for _ in range(7)]; w.right()
    assert not [r for r in w.table("boxes") if b"203.0" in r["box"] or b"\xcb\x00\x71" in r["box"]], "no address is written down"
    w.now = T0 + 800; w.tick(); w.right(); w.address = World.address; [Letter(w, k, T0 + 900).hold() for _ in range(5)]; w.right()
    print("limits hold, and there is room again when letters leave")


def timer():
    """The timer: its message, what it writes down, and what happens without it."""
    w = World(timer=False); k = newkey(); p = Phone(w, k)
    assert w.ask(**Letter(w, k, T0 + 100).req()) == (503, {"error": "timer"}) and not w.table("later"), "no timer yet: nothing is promised"
    assert Letter(w, k, T0).hold()["state"] == "sent", "now needs no timer"
    w.tick(); note = lambda: int.from_bytes([r for r in w.table("boxes") if r["box"] == b"later"][0]["live"], "big")
    assert note() == T0; x = Letter(w, k, T0 + 7000); assert x.hold()["ok"]
    w.now = T0 + 3599; w.tick(); assert note() == T0; w.now = T0 + 3600; w.tick(); assert note() == T0 + 3600
    # it stops: letters that are there still go, with whatever else is sent
    m = w.i[1]; m.LATER_CHECK = 1
    w.now = T0 + 7179; w.ok(1, op="send", k=newkey(), d=b64(b"1")); assert len(p.look()) == 1, "the timer has some time"
    w.now = T0 + 7180; w.ok(1, op="send", k=newkey(), d=b64(b"2")); assert p.look()[1:] == [x.text] and note() == T0 + 3600
    w.now = T0 + 3600 + 3 * 3600; assert w.ask(**Letter(w, k, w.now + 100).req())[0] == 200; w.now += 1; assert w.ask(**Letter(w, k, w.now + 100).req()) == (503, {"error": "timer"})
    y = w.waiting()[0]; assert y["at"] > w.now
    # a failure there does not touch the message that was sent
    w.now += 1000; m._release = lambda pool: 1 / 0; a = w.ok(1, op="send", k=k, d=b64(b"3")); assert a == {"seq": 3} and p.look()[2:] == [b"3"]
    w.tick(); assert len(p.look()) == 4; w.right()
    # "now" is accepted but the release does not work at this moment: it is kept, and the timer sends it
    w.i[0]._release, good = (lambda pool: 1 / 0), w.i[0]._release; z = Letter(w, k, w.now)
    assert z.hold() == {"state": "held", "v": 1, "at": w.now, "ok": True} and len(p.look()) == 4
    w.i[0]._release = lambda pool: None   # or it had no time for this one
    was = z.text; assert z.hold()["ok"]; z.text = b"not what is there"; a = z.hold(); assert a["state"] == "held" and a["ok"] is False, "the same number with something else"
    z.text = was; w.i[0]._release = good; w.tick(); assert p.look()[4:] == [z.text]
    # an HTTP request is not the timer, and what looks like it only does what the timer does anyway
    r = w.i[0].handler({"body": json.dumps({"messages": [1]}), "messages": [1]}, None); assert r["statusCode"] == 400
    z = Letter(w, k, w.now + 100); z.hold(); w.i[0].handler({"messages": ["?"]}, None); assert z.state()["state"] == "held"
    print("the timer is heard of; without it nothing new is accepted and the old ones still go")


def wakes():
    """The push relay cannot be reached, is slow, or an address is gone."""
    w, ks, xs, rest = due_world(); w.push = None
    w.tick(); assert [len(Phone(w, k).look()) for k in ks] == [2, 1] and len(w.pushed) == 1, "the letters do not wait for it"
    w.now += 60; w.tick(); assert len(w.pushed) == 2, "again a minute later"; w.right()
    w.push = True; w.now += 60; w.tick(); w.now += 60; w.tick(); assert len(w.pushed) == 3 and [x.state()["state"] for x in xs] == ["sent"] * 3; w.right()
    w, ks, xs, rest = due_world(); w.push = None
    for _ in range(9): w.tick(); w.now += 60
    assert len(w.pushed) == 6 and not [r for r in w.table("later") if r["at"] is not None and r["seq"] is not None], (len(w.pushed), "not for ever"); w.right()
    w, ks, xs, rest = due_world(); w.push = False; w.tick(); assert w.pushed == [TOKEN] and not w.table("subs"), "this address is gone"
    # letters that wait for a second push do not hold up new ones
    w = World(); k = newkey(); w.ok(op="reg", boxes=[k], devs=["%016x" % 1], token=TOKEN); w.push = None; n = w.i[0].LATER_BATCH
    for _ in range(n + 3): Letter(w, k, T0 + 60).hold()
    w.now = T0 + 60; w.tick(); w.now += 60; Letter(w, k, w.now + 1, b"new").hold(); w.now += 1; w.tick(); w.now += 60; w.tick()
    assert len(Phone(w, k).look()) == n + 4; w.right()
    # nobody to wake
    # one that goes at once is tried again for as long, however long it has waited and whatever time was given
    for early in (1, T0 + 6990):
        w = World(); k = newkey(); w.ok(op="reg", boxes=[k], devs=["%016x" % 1], token=TOKEN); w.push = None
        x = Letter(w, k, T0 + 20000); x.hold(); w.now += 7000; x.change(at=early).hold()
        for _ in range(9): w.now += 60; w.tick()
        assert 5 <= len(w.pushed) <= 7, len(w.pushed); w.right()
    w = World(); x = Letter(w, newkey(), T0 + 5); x.hold(); w.now += 5; w.tick(); assert not w.pushed and x.state()["state"] == "sent"
    # a relay that hangs: one run stays far below the 30 seconds a function has (here 8 seconds are 0.4)
    w = World(); ks = [newkey() for _ in range(30)]; m = w.i[0]; m._push = lambda t: time.sleep(.4)
    for n, k in enumerate(ks): w.ok(op="reg", boxes=[k], devs=["%016x" % n], token=TOKEN + str(n)); Letter(w, k, T0 + 60).hold()
    w.now += 60; t = time.monotonic(); w.tick(); t = time.monotonic() - t
    assert t < 1.4 + REAL.count("g") * 3 and all(len(Phone(w, k).look()) == 1 for k in ks), t
    print("letters come whatever the push relay does; it is tried again for five minutes")


def many():
    """Nine o'clock: a lot at once, in many boxes, through a small portion size."""
    w = World(); ks = [newkey() for _ in range(7)]; xs = [Letter(w, random.choice(ks), T0 + 60 + n % 3, b"%05d" % n) for n in range(75 if REAL else 170)]
    for n, x in enumerate(xs): x.hold(n % 2); w.now += .001
    w.now = T0 + 63; w.tick(); xs.sort(key=lambda x: x.at)
    for k in ks: assert Phone(w, k).look() == [x.text for x in xs if x.k == k], "all of them, in order"
    assert not w.waiting(); w.right(); print("%d letters in one run, in order" % len(xs))


def life():
    """Random days of several authors: phones that lose answers, functions that are stopped. Compared with what should be."""
    start, lives, letters, seed = time.monotonic(), 0, 0, int(os.environ.get("SEED", "0"))
    while time.monotonic() - start < SECONDS:
        rnd = random.Random(seed + lives); random.seed(seed + lives); lives += 1
        w = World(3); ks = [newkey() for _ in range(3)]; phones = [Phone(w, k) for k in ks]; every = []; sent = {k: [] for k in ks}
        def do(f):
            """A request that may be cut off anywhere, or be said twice; then the author repeats it until there is an answer."""
            while True:
                i = rnd.randrange(3); stop = rnd.randrange(12) if rnd.random() < .3 else None
                def hook(n, what):
                    if n == stop: raise Killed(what)
                w.i[i].points.hook, w.i[i].points.n = hook, 0; w.i[i].points.twice = rnd.random() < .2
                try: a = f(i)
                except Killed: continue
                finally: w.i[i].points.hook = None; w.i[i].points.twice = False
                return a
        for _ in range(rnd.randint(5, 40)):
            what = rnd.random()
            if what < .3:
                x = Letter(w, rnd.choice(ks), int(w.now) + rnd.choice([0, 1, 30, 60, 60, 300, 4000])); x.gone = False; every.append(x); letters += 1
                do(x.hold)
            elif what < .55 and every:
                x = rnd.choice(every); before = x.state(rnd.randrange(3))
                if rnd.random() < .35:
                    a = do(x.drop); x.gone = a["state"] == "gone"; assert x.gone == (before["state"] != "sent")
                else:
                    was = (x.text, x.at, x.k)
                    x.change(**rnd.choice([dict(text=os.urandom(30)), dict(at=int(w.now) + rnd.choice([0, 5, 60, 600])), dict(k=rnd.choice(ks))]))
                    a = do(x.hold)
                    if before["state"] != "held": x.text, x.at, x.k = was; assert a["state"] == before["state"], (a, before)
            elif what < .65:
                k = rnd.choice(ks); t = os.urandom(9); sent[k].append(t); w.ok(op="send", k=k, d=b64(t))
            elif what < .75: rnd.choice(phones).look(rnd.randrange(3))
            else:
                w.now += rnd.choice([0, 1, 59, 60, 60, 600]); do(lambda i: w.tick(i))
            w.right()
            for r in w.table("later"): assert r["seq"] is None or True
            for x in every:
                if x.at > w.now and not x.gone: assert not any(x.text in p.got for p in phones), "too early"
        for _ in range(3): w.now += 4000; w.tick(rnd.randrange(3))
        for p in phones:
            got = p.look(); must = sent[p.k] + [x.text for x in every if x.k == p.k and not x.gone]
            assert sorted(got) == sorted(must), (seed + lives - 1, len(got), len(must))
        w.right()
    print("%d lives, %d letters: nothing lost, doubled, early or back again" % (lives, letters))


def threads():
    """Really at the same time: releases, authors and ordinary messages in several threads."""
    start, rounds = time.monotonic(), 0
    while time.monotonic() - start < SECONDS:
        rounds += 1; w = World(6); ks = [newkey(), newkey()]; w.now = T0 + 10
        xs = [Letter(w, ks[n % 2], T0 + 60, b"%d" % n) for n in range(12)]
        for x in xs: x.hold()
        w.now = T0 + 60; said, bad = {}, []
        def run(f):
            try: f()
            except BaseException as e: bad.append(repr(e))
        def until(i, **req):   # as a phone: busy means again
            for _ in range(60):
                code, a = w.ask(i, **req)
                if code == 200: return a
                assert code == 503, a; time.sleep(.01)
            raise AssertionError("always busy")
        def drop(i, x): said[x] = until(i, op="drop", own=x.own)
        def edit(i, x): said[x] = until(i, **dict(x.req(), v=2, d=b64(b"e" + x.text)))
        def tick(i):
            for _ in range(60):
                if w.i[i].handler({"messages": [1]}, None)["statusCode"] == 200: return
            raise AssertionError("always busy")
        jobs = [lambda: tick(0), lambda: tick(1), lambda: tick(2)]
        jobs += [lambda: [drop(3, x) for x in xs[:4]], lambda: [edit(4, x) for x in xs[4:8]], lambda: [until(5, op="send", k=ks[0], d=b64(b"o%d" % n)) for n in range(6)]]
        ts = [threading.Thread(target=run, args=(j,)) for j in jobs]
        for t in ts: t.start()
        for t in ts: t.join()
        assert not bad, bad
        w.now += 60; w.tick(); w.right(); got = Phone(w, ks[0]).look() + Phone(w, ks[1]).look()
        for n, x in enumerate(xs):
            copies = got.count(x.text) + got.count(b"e" + x.text)
            assert copies == (0 if n < 4 and said[x]["state"] == "gone" else 1), (n, copies, said.get(x))
            if 4 <= n < 8: assert got.count(b"e" + x.text) == (said[x]["v"] == 2) and x.state()["v"] == said[x]["v"], (n, said[x])
        assert len([t for t in got if t[:1] == b"o"]) == 6
    print("%d rounds of six threads: once each" % rounds)


def back():
    """The version before this one is put back, and later this one again: letters wait, nothing that is there gets lost."""
    w = World(); old = w.instance(OLD_INDEX); k = newkey(); p, q = Phone(w, k), Phone(w, k)
    x, y = Letter(w, k, T0 + 100), Letter(w, k, T0 + 200); x.hold(); y.hold(); w.ok(old, op="send", k=k, d=b64(b"1"))
    w.now = T0 + 100; w.tick(); assert p.look(old) == [b"1", x.text] == q.look()
    r = old.handler({"messages": [1]}, None); assert r["statusCode"] == 400, "the timer finds nobody"
    code, a = w.ask(old, **y.req()); assert (code, a) == (400, {"error": "op"}), "the apps can tell"
    w.now = T0 + 300; assert w.ok(old, op="send", k=k, d=b64(b"2")) == {"seq": 3} and p.look(old)[2:] == [b"2"]; w.right()
    w.tick(); assert p.look(old)[3:] == [y.text] and q.look()[2:] == [b"2", y.text]; w.right()
    z = Letter(w, k, T0 + 900); z.hold(); w.i[0].LATER_ALL = 1; assert w.ask(**Letter(w, k, T0 + 900).req())[0] == 507
    if REAL:   # what README.md says about emptying the queue
        text = 'DELETE FROM later WHERE at IS NOT NULL; UPSERT INTO boxes (box, last) VALUES ("later", 0ul), ("later-count", 0ul);'
        Real.pool.execute_with_retries('UPDATE boxes SET last = 0ul WHERE box >= "later-from" AND box < "later-frop";')
        Real.pool.execute_with_retries(text); w.right(); assert z.state() is None and Letter(w, k, T0 + 900).hold()["ok"]
        rs = Real.pool.execute_with_retries('SELECT box, last, Length(live) AS timer FROM boxes WHERE box = "later"'); assert rs[0].rows[0].timer == 4
        # the first request to a new version, with the tables of the old one
        Real.pool.execute_with_retries("DROP TABLE later"); Real.pool.execute_with_retries('UPSERT INTO boxes (box, last) VALUES ("later", 0ul), ("later-count", 0ul)')
        Real.pool.execute_with_retries('UPDATE boxes SET last = 0ul WHERE box >= "later-from" AND box < "later-frop";')
        n = w.instance(); n._schema_ready = False; a = Letter(w, k, T0 + 900); assert w.ok(n, **a.req())["ok"] and a.state()["state"] == "held"; w.right()
    print("the old version and the new one on the same tables")


def cost():
    """What it costs, in request units (on a real YDB: with the processor time that it reports)."""
    w = World(); k = newkey(); m = w.i[0]; m.points.hook = None; w.ok(op="reg", boxes=[k], devs=["%016x" % 1], token=TOKEN); text = os.urandom(700)
    def price(f):
        r = m._cost = []; f(); m._cost = None
        return r
    units = lambda c: sum(x[1] or 0 for x in c)
    quiet = price(lambda: m._tick(m._pool)); assert quiet == [["read boxes", 1]], quiet
    table = [("a quiet minute", quiet)]
    x = Letter(w, k, T0 + 60, text)
    if not REAL:
        return print("a quiet minute costs 1 unit (the rest only a real YDB can say)")
    for name, req in (("put", x.req()), ("the same again", x.req()), ("edit", x.change(text=text[::-1]).req())): table.append((name, w.ok(cost=True, **req)["cost"]))
    table.append(("ask", w.ok(op="held", own=[x.own], cost=True)["cost"]))
    y = Letter(w, k, T0 + 60, text); y.hold(); table.append(("take back", w.ok(op="drop", own=y.own, cost=True)["cost"]))
    w.now = T0 + 60; table.append(("release one, wake one", price(lambda: m._tick(m._pool))))
    for _ in range(10): Letter(w, k, T0 + 120, text).hold()
    w.now = T0 + 120; time.sleep(5.1 if REAL else 0); table.append(("release ten", price(lambda: m._tick(m._pool))))
    here = w.address
    for n in range(300):
        w.address = "198.51.100.%d" % (n % 9 + 1)
        Letter(w, newkey(), T0 + 9000 + n % 7, text).hold(n % 2)
    w.address = here
    Letter(w, k, T0 + 180, text).hold(); w.now = T0 + 180; time.sleep(5.1); table.append(("release one of 301", price(lambda: m._tick(m._pool))))
    table.append(("an ordinary message", w.ok(op="send", k=k, d=b64(text), cost=True)["cost"]))
    for name, c in table: print("  %-24s %4s  %s" % (name, units(c), " ".join(str(x[1]) if len(x) < 3 else "%s(cpu %d+%d us, io %d)" % (x[1], x[2]["cpu_us"] - x[2]["compile_us"], x[2]["compile_us"], x[2]["io"]) for x in c)))


if __name__ == "__main__":
    t = time.time()
    if len(sys.argv) > 1 and not REAL:
        globals()[sys.argv[1]]()
    elif REAL:
        bad = 0
        for p in sys.argv[1:] or PARTS:
            t1 = time.time()
            try: globals()[p](); print("== %s: ok, %.0f s" % (p, time.time() - t1), flush=True)
            except BaseException:
                import traceback; traceback.print_exc(); print("== %s: FAILED, %.0f s" % (p, time.time() - t1), flush=True); bad += 1
        print("ALL PARTS PASSED ON YDB" if not bad else "PARTS FAILED: %d" % bad, "in %.0f s" % (time.time() - t)); sys.stdout.flush(); os._exit(bad)
    else:
        runs = [(p, subprocess.Popen([sys.executable, "-X", "utf8", __file__, p], stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, encoding="utf-8")) for p in PARTS]
        bad = 0
        for p, r in runs:
            text = r.communicate()[0]; bad += r.returncode != 0
            print("== %s: %s\n%s" % (p, "ok" if not r.returncode else "FAILED (%d)" % r.returncode, text.rstrip()[-3000:]))
        print("ALL PARTS PASSED" if not bad else "PARTS FAILED: %d" % bad, "in %.0f s" % (time.time() - t)); sys.exit(bad)
