#!/usr/bin/env python3
"""Test only: the version before the messages for later gets letters that the server has kept until their time."""
import pathlib, sys

p = pathlib.Path("TMessagesProj/src/main/java/org/telegram/messenger/spidergram/SpiderE2E.java")
src = p.read_text(encoding="utf-8")
hook = 'stage("last", () -> lastOne(peer));'
if hook not in src:
    print("later35: anchor not found", file=sys.stderr)
    sys.exit(1)
src = src.replace(hook, 'laterFromNewer(peer);\n        ' + hook, 1)
method = r'''
    /** A letter of a newer version: it says about itself (tag 14) what this one does not know. */
    private static String laterWire(Peer peer, String text, byte[] about) {
        SpiderKeys.Key k = Peer.key(PEER);
        SerializedData extras = new SerializedData();
        extras.writeInt32(14);
        extras.writeByteArray(about);
        SerializedData body = new SerializedData();
        byte[] words = Spidergram.Body.pack(text, new ArrayList<>(), null, null);
        body.writeBytes(words);
        body.writeInt32(SpiderExtras.MAGIC);
        body.writeByteArray(extras.toByteArray());
        return SpiderCodec.seal(k.aeadKey, k.keyId, SpiderCodec.CONTEXT_MESSAGE, Spidergram.wireChatId(ME, PEER), peer.uid, body.toByteArray(), false, true);
    }

    private static void laterFromNewer(Peer peer) throws Exception {
        SpiderKeys.Key k = Peer.key(PEER);
        byte[] relayKey = SpiderRelayCodec.relayKey(k.secret);
        int at = now() + 10;
        String wire = laterWire(peer, "Отложенное из новой версии", new byte[4 + 32 + 16]);
        SpiderRelayCodec.Item item = new SpiderRelayCodec.Item();
        item.type = SpiderRelayCodec.TYPE_MESSAGE;
        item.flags = SpiderRelayCodec.FLAG_RELAY_ONLY;
        item.userId = peer.uid;
        item.deviceId = peer.id.bundle.deviceId;
        item.date = at;
        item.envelope = SpiderCodec.unwrapBytes(wire);
        byte[] raw = SpiderRelayCodec.hide(SpiderRelayCodec.seal(item, relayKey, peer.id.ed25519Private), relayKey, SpiderRelayCodec.itemKey(k.secret));
        byte[] own = new byte[32];
        new java.security.SecureRandom().nextBytes(own);
        JSONObject a = http(new JSONObject().put("op", "hold").put("own", b64(own)).put("v", 1).put("k", b64(relayKey)).put("at", at).put("d", b64(raw)));
        check("old version: the server keeps the letter", "held".equals(a.optString("state")), a);
        SpiderRelay.wake();
        sleep(3000);
        check("old version: it is not there before its time", find(PEER, "Отложенное из новой версии") == null, dump(PEER));
        await("old version: it comes at its time", 60000, () -> {
            SpiderRelay.wake();
            return find(PEER, "Отложенное из новой версии") != null;
        }, () -> dump(PEER));
        // a note that something was taken back, about what this phone has never seen
        peer.post(PEER, SpiderRelayCodec.TYPE_DELETE, SpiderRelayCodec.FLAG_RELAY_ONLY | 8, null, new byte[16]);
        peer.say(PEER, "После записки об отмене");
        SpiderRelay.wake();
        await("old version: the note does no harm", 60000, () -> {
            SpiderRelay.wake();
            return find(PEER, "После записки об отмене") != null;
        }, () -> dump(PEER));
        int n = 0;
        for (TLRPC.Message m : all(PEER)) {
            n += "Отложенное из новой версии".equals(m.message) ? 1 : 0;
        }
        check("old version: it is there once", n == 1, dump(PEER));
        open(PEER);
        sleep(1500);
        back();
    }
'''
i = src.rstrip().rfind("}")
p.write_text(src[:i] + method + "}\n", encoding="utf-8", newline="\n")
print("later35: added")
