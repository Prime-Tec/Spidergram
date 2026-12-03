"""Shared Spidergram lookup service and Telegram bot. Python 3.11+, standard library only."""
import argparse
import collections
import contextlib
import http.server
import json
import os
import re
import sqlite3
import time
import urllib.error
import urllib.parse
import urllib.request

KEY = re.compile(r"(?:yt:[A-Za-z0-9_-]{11}|sp:[A-Za-z0-9]{22}|ya:[0-9]{1,20})\Z")
URL = re.compile(r"""(?i)https?://[^\s<>"'«»]{1,1000}""")
YT = {"youtube.com", "www.youtube.com", "m.youtube.com", "music.youtube.com"}
YA = {"music.yandex.ru", "music.yandex.com", "music.yandex.kz", "music.yandex.by"}
FILE_LIMIT = 24 * 1024 * 1024
MAX_CATALOG = 20_000
FIXED_CHANNEL_PREFIX = 10 ** 12
MAX_TL_INT = 2 ** 31 - 1


def track_key(value):
    try:
        u = urllib.parse.urlsplit(value.rstrip(".,;:!?)]}"))
        if u.scheme not in ("https", "http") or u.username is not None or u.port is not None:
            return None
        p = u.path.rstrip("/").split("/")[1:]
        host = u.hostname
        key = None
        if host == "youtu.be" and len(p) == 1:
            key = "yt:" + p[0]
        elif host in YT:
            if p == ["watch"]:
                v = [part[2:] for part in u.query.split("&") if part.startswith("v=")]
                key = "yt:" + v[0] if len(v) == 1 else None
            elif len(p) == 2 and p[0] in ("shorts", "live", "embed"):
                key = "yt:" + p[1]
        elif host == "open.spotify.com":
            if p and (p[0] == "embed" or re.fullmatch(r"intl-[A-Za-z-]{2,12}", p[0])):
                p = p[1:]
            if len(p) == 2 and p[0] == "track":
                key = "sp:" + p[1]
        elif host in YA:
            if len(p) == 2 and p[0] == "track":
                key = "ya:" + p[1]
            elif len(p) == 4 and p[0] == "album" and p[2] == "track" and re.fullmatch(r"[0-9]{1,20}", p[1]):
                key = "ya:" + p[3]
        return key if key and KEY.fullmatch(key) else None
    except (ValueError, TypeError):
        return None


def keys(text):
    found = dict.fromkeys(filter(None, (track_key(m.group()) for m in URL.finditer(text[:4096]))))
    return list(found)[:8]


class Catalog:
    def __init__(self, path, source):
        self.path = path
        self.source = source
        with self.database() as db:
            db.executescript("""
                PRAGMA journal_mode=WAL;
                CREATE TABLE IF NOT EXISTS track (
                    source INTEGER NOT NULL, message INTEGER NOT NULL, key TEXT NOT NULL,
                    PRIMARY KEY (source, message, key)
                ) WITHOUT ROWID;
                CREATE INDEX IF NOT EXISTS lookup ON track(source, key, message DESC);
                CREATE TABLE IF NOT EXISTS handled (
                    update_id INTEGER PRIMARY KEY, at INTEGER NOT NULL
                );
            """)

    @contextlib.contextmanager
    def database(self):
        """One transaction on a connection that is closed afterwards: sqlite3's own `with` leaves it open."""
        connection = sqlite3.connect(self.path)
        try:
            with connection:
                yield connection
        finally:
            connection.close()

    def index(self, post):
        chat = post.get("chat", {})
        msg = post.get("message_id")
        if chat.get("id") != self.source or chat.get("type") != "channel" or type(msg) is not int or not 1 <= msg <= MAX_TL_INT:
            return
        audio = post.get("audio", {})
        size = audio.get("file_size")
        allowed = not (post.get("has_protected_content") or chat.get("has_protected_content"))
        found = keys(post.get("caption", "")) if allowed and type(size) is int and 0 < size <= FILE_LIMIT else []
        with self.database() as db:
            db.execute("DELETE FROM track WHERE source=? AND message=?", (self.source, msg))
            db.executemany("INSERT INTO track VALUES (?, ?, ?)", [(self.source, msg, k) for k in found])
            db.execute("""DELETE FROM track WHERE source=? AND message <
                COALESCE((SELECT DISTINCT message FROM track WHERE source=? ORDER BY message DESC LIMIT 1 OFFSET ?), 0)""",
                       (self.source, self.source, MAX_CATALOG - 1))

    def resolve(self, key):
        if not isinstance(key, str) or not KEY.fullmatch(key):
            return None
        with self.database() as db:
            row = db.execute("SELECT message FROM track WHERE source=? AND key=? ORDER BY message DESC LIMIT 1",
                             (self.source, key)).fetchone()
        return row[0] if row else None

    def claim(self, update_id):
        if type(update_id) is not int:
            return False
        now = int(time.time())
        with self.database() as db:
            db.execute("DELETE FROM handled WHERE at < ?", (now - 2 * 86400,))
            return db.execute("INSERT OR IGNORE INTO handled VALUES (?, ?)", (update_id, now)).rowcount == 1

    def forget(self, message):
        with self.database() as db:
            db.execute("DELETE FROM track WHERE source=? AND message=?", (self.source, message))


def handler(catalog):
    class API(http.server.BaseHTTPRequestHandler):
        def setup(self):
            self.request.settimeout(4)
            super().setup()

        def log_message(self, *_):
            pass  # do not log lookup requests, URLs or visitor IPs

        def reply(self, status, value):
            payload = json.dumps(value, separators=(",", ":")).encode()
            self.send_response(status)
            self.send_header("Content-Type", "application/json")
            self.send_header("Cache-Control", "no-store")
            self.send_header("Content-Length", str(len(payload)))
            self.end_headers()
            self.wfile.write(payload)

        def do_GET(self):
            self.reply(200 if self.path == "/healthz" else 404, {"ok": self.path == "/healthz"})

        def do_POST(self):
            if self.path != "/v1/resolve":
                return self.reply(404, {"error": "not_found"})
            if self.headers.get("Content-Type", "").split(";")[0].strip().lower() != "application/json":
                return self.reply(415, {"error": "invalid_content_type"})
            try:
                length = int(self.headers.get("Content-Length", "0"))
                if not 0 < length <= 256:
                    return self.reply(400, {"error": "invalid_request"})
                data = json.loads(self.rfile.read(length))
                key = data.get("key") if isinstance(data, dict) and set(data) == {"key"} else None
                if not isinstance(key, str) or not KEY.fullmatch(key):
                    return self.reply(400, {"error": "invalid_key"})
                match = catalog.resolve(key)
                if match is None:
                    return self.reply(404, {"error": "not_found"})
                return self.reply(200, {"channel_id": -catalog.source - FIXED_CHANNEL_PREFIX, "message_id": match})
            except (ValueError, UnicodeError, TimeoutError):
                return self.reply(400, {"error": "invalid_request"})
    return API


class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, *_args, **_kwargs):
        return None


class TelegramError(Exception):
    def __init__(self, status, retry=0):
        self.status = status
        self.retry_after = retry


class Telegram:
    def __init__(self, token):
        if not re.fullmatch(r"[1-9][0-9]{4,19}:[A-Za-z0-9_-]{20,100}", token):
            raise SystemExit("Set BOT_TOKEN from BotFather outside this repository.")
        self.base = "https://api.telegram.org/bot" + token + "/"
        self.opener = urllib.request.build_opener(NoRedirect())

    def call(self, method, **body):
        req = urllib.request.Request(self.base + method, json.dumps(body).encode(),
                                     {"Content-Type": "application/json"})
        try:
            with self.opener.open(req, timeout=40) as response:
                data = json.loads(response.read(4 * 1024 * 1024))
        except urllib.error.HTTPError as error:
            status = error.code
            try:
                retry = int(json.loads(error.read(4096)).get("parameters", {}).get("retry_after", 0))
            except (ValueError, TypeError, OSError):
                retry = 0
            error.close()
            raise TelegramError(status, retry) from None
        except (OSError, ValueError):
            raise TelegramError(0) from None
        if not data.get("ok"):
            raise TelegramError(data.get("error_code", 0))
        return data["result"]


class Bot:
    def __init__(self, catalog, telegram, users):
        self.catalog = catalog
        self.telegram = telegram
        self.users = users
        self.recent = {}
        self.global_requests = collections.deque()

    def update(self, event, now):
        for kind in ("channel_post", "edited_channel_post"):
            if kind in event:
                self.catalog.index(event[kind])
                return
        message = event.get("message", {})
        chat = message.get("chat", {})
        user = chat.get("id")
        if chat.get("type") != "private" or user not in self.users:
            return
        while self.global_requests and now - self.global_requests[0] >= 60:
            self.global_requests.popleft()
        if len(self.global_requests) >= 20 or now - self.recent.get(user, float("-inf")) < 5:
            return
        if not self.catalog.claim(event.get("update_id")):
            return
        self.global_requests.append(now)
        self.recent[user] = now
        found = keys(message.get("text", ""))
        match = self.catalog.resolve(found[0]) if len(found) == 1 else None
        if match is None:
            return self.telegram.call("sendMessage", chat_id=user, text=
                                      "Отправь одну ссылку на трек из нашего каталога." if len(found) != 1
                                      else "В каталоге пока нет этого трека.")
        try:
            # forwardMessage, not a file-id reupload: Telegram enforces source protection.
            self.telegram.call("forwardMessage", chat_id=user, from_chat_id=self.catalog.source, message_id=match)
        except TelegramError as error:
            if error.status != 400:
                raise
            self.telegram.call("sendMessage", chat_id=user, text="Не удалось переслать пост. Возможно, он удалён или защищён.")

    def run(self):
        # Validate source ownership/authorization out of band before configuring it.
        source = self.telegram.call("getChat", chat_id=self.catalog.source)
        if source.get("type") != "channel" or not source.get("username") or source.get("has_protected_content"):
            raise SystemExit("The source must be a public channel that allows forwarding.")
        offset = 0
        while True:
            try:
                events = self.telegram.call("getUpdates", offset=offset, timeout=25,
                                            allowed_updates=["message", "channel_post", "edited_channel_post"])
                for event in events:
                    # Do not retry a possibly delivered outbound message after network ambiguity.
                    offset = max(offset, event["update_id"] + 1)
                    self.update(event, time.monotonic())
            except TelegramError as error:
                if error.status in (401, 409):
                    raise SystemExit(f"Telegram Bot API stopped: HTTP {error.status}.") from None
                time.sleep(max(5, min(3600, error.retry_after)))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("mode", choices=("api", "bot", "forget"))
    parser.add_argument("--db", default=os.environ.get("MUSIC_DB", "music.db"))
    parser.add_argument("--port", type=int, default=8787)
    parser.add_argument("--message-id", type=int)
    args = parser.parse_args()
    source = int(os.environ.get("SOURCE_CHANNEL_ID", "0"))
    if not FIXED_CHANNEL_PREFIX < -source < FIXED_CHANNEL_PREFIX + 10 ** 12:
        raise SystemExit("Set SOURCE_CHANNEL_ID to the numeric Telegram channel ID (-100…).")
    catalog = Catalog(args.db, source)
    if args.mode == "api":
        with http.server.HTTPServer(("127.0.0.1", args.port), handler(catalog)) as server:
            server.serve_forever()
    elif args.mode == "bot":
        users = {int(i) for i in os.environ.get("BOT_ALLOWED_IDS", "").split(",") if i}
        if not users or any(i <= 0 for i in users):
            raise SystemExit("Set BOT_ALLOWED_IDS to comma-separated numerical IDs of test users.")
        Bot(catalog, Telegram(os.environ.get("BOT_TOKEN", "")), users).run()
    else:
        if not args.message_id or args.message_id <= 0:
            parser.error("--message-id required for forget")
        catalog.forget(args.message_id)


if __name__ == "__main__":
    main()
