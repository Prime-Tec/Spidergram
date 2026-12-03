import http.client
import json
import tempfile
import threading
import unittest
from pathlib import Path

from service import Bot, Catalog, handler, http, track_key


class FakeTelegram:
    def __init__(self):
        self.sent = []

    def call(self, method, **body):
        self.sent.append((method, body))


SOURCE = -1001234567890
LINK = "https://youtu.be/dQw4w9WgXcQ?si=discard"
KEY = "yt:dQw4w9WgXcQ"


class ServiceTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.cat = Catalog(Path(self.tmp.name) / "music.db", SOURCE)
        self.post = {
            "chat": {"id": SOURCE, "type": "channel"},
            "message_id": 42, "audio": {"file_size": 1024}, "caption": LINK,
        }

    def test_exact_key(self):
        self.assertEqual(KEY, track_key(LINK))
        self.assertEqual(KEY, track_key("https://music.youtube.com/watch?v=dQw4w9WgXcQ"))
        self.assertEqual("ya:202", track_key("https://music.yandex.ru/album/43/track/202"))
        self.assertEqual("sp:4cOdK2wGLETKBW3PvgPWqT",
                         track_key("https://open.spotify.com/intl-en/track/4cOdK2wGLETKBW3PvgPWqT"))
        for raw in ("https://youtu.be.example.org/dQw4w9WgXcQ", "https://x@youtu.be/dQw4w9WgXcQ",
                    "https://www.youtube.com/watch?v=dQw4w9WgXcQ&v=aaaaaaaaaaa",
                    "https://youtu.be/dQw4w9WgXcQ/more",
                    "https://music.yandex.ru/album/202"):
            self.assertIsNone(track_key(raw))

    def test_catalogue_source_and_edits(self):
        self.cat.index(dict(self.post, chat={"id": SOURCE - 1, "type": "channel"}))
        self.assertIsNone(self.cat.resolve(KEY))
        self.cat.index(self.post)
        self.assertEqual(42, self.cat.resolve(KEY))
        self.cat.index(dict(self.post, has_protected_content=True))
        self.assertIsNone(self.cat.resolve(KEY))
        self.cat.index(dict(self.post, audio={"file_size": 25 * 1024 * 1024}))
        self.assertIsNone(self.cat.resolve(KEY))
        self.cat.index(self.post)
        self.cat.index(dict(self.post, message_id=43))
        self.assertEqual(43, self.cat.resolve(KEY))
        self.cat.forget(43)
        self.assertEqual(42, self.cat.resolve(KEY))
        self.cat.index(dict(self.post, caption="new caption"))
        self.assertIsNone(self.cat.resolve(KEY))

    def test_bot_and_http_share_same_catalogue(self):
        tg = FakeTelegram()
        bot = Bot(self.cat, tg, {17})
        bot.update({"update_id": 1, "channel_post": self.post}, 1)
        event = {"update_id": 2, "message": {"chat": {"type": "private", "id": 17}, "text": LINK}}
        bot.update(event, 10)
        Bot(self.cat, tg, {17}).update(event, 20)  # replay after process restart
        bot.update(dict(event, update_id=3), 11)  # rate limit
        bot.update({"update_id": 4, "message": {"chat": {"type": "private", "id": 55}, "text": LINK}}, 30)
        self.assertEqual([("forwardMessage", {"chat_id": 17, "from_chat_id": SOURCE, "message_id": 42})], tg.sent)

        with http.server.HTTPServer(("127.0.0.1", 0), handler(self.cat)) as server:
            thread = threading.Thread(target=server.serve_forever)
            thread.start()
            try:
                def post(payload):
                    with_client = http.client.HTTPConnection("127.0.0.1", server.server_port, timeout=3)
                    try:
                        with_client.request("POST", "/v1/resolve", json.dumps(payload), {"Content-Type": "application/json"})
                        response = with_client.getresponse()
                        return response.status, json.loads(response.read())
                    finally:
                        with_client.close()
                self.assertEqual((200, {"channel_id": 1234567890, "message_id": 42}), post({"key": KEY}))
                self.assertEqual(400, post({"key": LINK})[0])
                self.assertEqual(400, post({"key": KEY, "origin_chat": 42})[0])
                self.cat.forget(42)
                self.assertEqual(404, post({"key": KEY})[0])
            finally:
                server.shutdown()
                thread.join()


if __name__ == "__main__":
    unittest.main()
