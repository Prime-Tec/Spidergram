/*
 * Spidergram: end-to-end encryption for chosen Telegram group chats.
 * Licensed under GNU GPL v. 2 or later, like the rest of this source tree.
 */

package org.telegram.messenger.spidergram;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;

/**
 * Items of the backup channel ("запасной канал"). Pure Java, testable on a desktop JVM.
 *
 * A mailbox belongs to one group key: relayKey = HKDF(group secret, "relay"), and the server files
 * items under SHA-256("spidergram/relay-box/1" || relayKey). Whoever holds the group key can read and
 * write the box; the server keeps only the hash.
 *
 * <pre>
 * v2 item = version(1)=2 type(1) flags(1) userId(8) deviceId(8) date(8) topicId(8) replyTo(4)
 *           [replyWire(16) if FLAG_REPLY_WIRE] [object(16) objectSize(8) if FLAG_OBJECT]
 *           length(4) envelope sig(64)
 * v1 item = version(1)=1 type(1) userId(8) deviceId(8) date(8) topicId(8) replyTo(4) length(4) envelope sig(64)
 * sig     = Ed25519(device key, "spidergram/relay/1" || box || item without sig)
 *
 * v3      = version(1)=3 nonce(12) AES-256-GCM-SIV(itemKey, nonce, length(4) || v2 item || 0x00*, "spidergram/relay/3" || box)
 * live    = nonce(12) AES-256-GCM-SIV(itemKey, nonce, userId(8) deviceId(8) flags(1) action(1) topicId(8) 0x00(6), "spidergram/relay-live/1" || box)
 * itemKey = HKDF(group secret, "spidergram/1/relay-item")
 * </pre>
 *
 * A v2 item is readable for the server except for the text: who sent it, when, in which topic. v3 is
 * the same item inside one more layer that only the chat's members can open, padded to a few sizes;
 * the server learns that something was put into the box and how big it is. Everything is sent as v3; v2
 * is still read, from builds that hid only a part.
 *
 * "live" is not kept in the log of the box: it says that somebody is typing or has the chat open right
 * now. It has no signature (a member of the chat could pretend that another member is typing).
 *
 * The envelope is the very ciphertext that goes to Telegram (SpiderCodec bytes, before the CJK
 * wrapping), so the Telegram copy of a message is recognised by its wire text. Telegram vouches
 * for the sender of what it delivers; on this channel the device signature does, and it is checked
 * against the device keys pinned during the key exchange.
 */
final class SpiderRelayCodec {

    static final byte VERSION = 2;
    private static final byte VERSION_1 = 1;
    static final byte TYPE_MESSAGE = 1;
    static final byte TYPE_CONTROL = 2;
    /** The sender deletes messages that only exist here: the envelope is their wire ids in a row. */
    static final byte TYPE_DELETE = 3;
    /** Builds before spider.25: this device has fetched messages (the envelope is their wire ids in a row). */
    static final byte TYPE_ACK = 4;
    /** The person has seen these messages: the envelope is their wire ids in a row. */
    static final byte TYPE_READ = 5;
    /** The sender changed the text of replyWire: the envelope is the new message, sealed like the first one. */
    static final byte TYPE_EDIT = 6;
    /** The reactions of this person to replyWire, all of them (none = taken back): see {@link #reactions}. */
    static final byte TYPE_REACTION = 7;
    /** The envelope is one byte: the level of this device's build (SpiderCaps). */
    static final byte TYPE_HELLO = 8;
    /** Something done with a poll or a checklist: the envelope is a letter of SpiderBoard. */
    static final byte TYPE_BOARD = 9;
    private static final byte TYPE_LAST = TYPE_BOARD;

    /** The message never goes to Telegram: this item is its only copy, keep it. */
    static final int FLAG_RELAY_ONLY = 1;
    /** It answers a message that has no Telegram id, named by the fingerprint of its wire text. */
    static final int FLAG_REPLY_WIRE = 2;
    /** The attachment is an encrypted file in the object store, not on Telegram. */
    static final int FLAG_OBJECT = 4;
    /** TYPE_READ: not only seen but played (voice and round video messages). */
    static final int FLAG_CONTENT = 8;
    private static final int KNOWN_FLAGS = FLAG_RELAY_ONLY | FLAG_REPLY_WIRE | FLAG_OBJECT | FLAG_CONTENT;

    static final int KEY_BYTES = 32;
    static final int WIRE_ID_BYTES = 16;
    static final int OBJECT_ID_BYTES = 16;
    private static final int HEADER_V1 = 1 + 1 + 8 + 8 + 8 + 8 + 4 + 4;
    private static final int HEADER_V2 = 1 + 1 + 1 + 8 + 8 + 8 + 8 + 4 + 4;
    private static final int SIG_BYTES = 64;
    static final int MAX_ENVELOPE = 15 * 1024;
    private static final byte[] SIG_LABEL = "spidergram/relay/1".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] BOX_LABEL = "spidergram/relay-box/1".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] DEVICE_LABEL = "spidergram/relay-device/1".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] KEY_LABEL = "spidergram/1/relay".getBytes(StandardCharsets.US_ASCII);

    private SpiderRelayCodec() {
    }

    static final class Item {
        byte type;
        int flags;
        long userId;
        long deviceId;
        /** Unix time the sender wrote it. */
        long date;
        /** 0 = a chat without topics, 1 = General, else the topic's id. */
        long topicId;
        /** The Telegram id of the message it answers, 0 if none. */
        int replyTo;
        /** {@link #wireId} bytes of the message it answers when that one has no Telegram id. */
        byte[] replyWire;
        /** The encrypted file in the object store (FLAG_OBJECT). */
        byte[] objectId;
        long objectSize;
        byte[] envelope;

        boolean relayOnly() {
            return (flags & FLAG_RELAY_ONLY) != 0;
        }

        boolean contentRead() {
            return (flags & FLAG_CONTENT) != 0;
        }
    }

    // ---- v3: the whole item is hidden from the server -------------------------------------------------

    private static final byte VERSION_HIDDEN = 3;
    private static final byte[] HIDDEN_LABEL = "spidergram/relay/3".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] LIVE_LABEL = "spidergram/relay-live/1".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] ITEM_KEY_LABEL = "spidergram/1/relay-item".getBytes(StandardCharsets.US_ASCII);

    static byte[] itemKey(byte[] groupSecret) {
        return SpiderCrypto.hkdf(groupSecret, null, ITEM_KEY_LABEL, KEY_BYTES);
    }

    static boolean isHidden(byte[] raw) {
        return raw != null && raw.length > 0 && raw[0] == VERSION_HIDDEN;
    }

    /** Steps of 64 bytes up to 1 KB, then 1/16 each; small items (a reaction, a read mark) all look alike. */
    private static int hiddenSize(int size) {
        if (size <= 256) {
            return 256;
        }
        int step = 64;
        while (step * 16 < size) {
            step *= 2;
        }
        return (size + step - 1) / step * step;
    }

    static byte[] hide(byte[] v2, byte[] relayKey, byte[] itemKey) {
        byte[] nonce = SpiderCrypto.randomBytes(SpiderCrypto.NONCE_BYTES);
        byte[] plain = ByteBuffer.allocate(hiddenSize(4 + v2.length)).putInt(v2.length).put(v2).array();
        byte[] sealed = SpiderCrypto.aeadSeal(itemKey, nonce, plain, SpiderControl.concat(HIDDEN_LABEL, box(relayKey)));
        return SpiderControl.concat(new byte[]{VERSION_HIDDEN}, nonce, sealed);
    }

    /** The item inside, or null if it is not for this key (or not intact). */
    static byte[] unhide(byte[] raw, byte[] relayKey, byte[] itemKey) {
        int head = 1 + SpiderCrypto.NONCE_BYTES;
        if (!isHidden(raw) || raw.length < head + SpiderCrypto.TAG_BYTES + 4) {
            return null;
        }
        try {
            byte[] plain = SpiderCrypto.aeadOpen(itemKey, SpiderCodec.slice(raw, 1, SpiderCrypto.NONCE_BYTES), SpiderCodec.slice(raw, head, raw.length - head),
                    SpiderControl.concat(HIDDEN_LABEL, box(relayKey)));
            int length = ByteBuffer.wrap(plain).getInt();
            return length <= 0 || length > plain.length - 4 ? null : SpiderCodec.slice(plain, 4, length);
        } catch (SpiderCrypto.AuthenticationException e) {
            return null;
        }
    }

    // ---- live: typing and being here --------------------------------------------------------------------

    static final class Live {
        /** Telegram cannot be reached there: typing has to be told through this channel. */
        static final int NO_TELEGRAM = 1;
        /** Not to be shown as online: that is hidden from the people of this chat (see SpiderQuiet). */
        static final int QUIET = 2;

        long userId;
        long deviceId;
        int flags;
        /** 0 = only here, otherwise 1 + the number of MessagesController.sendTyping's action. */
        int action;
        long topicId;

        boolean noTelegram() {
            return (flags & NO_TELEGRAM) != 0;
        }

        boolean quiet() {
            return (flags & QUIET) != 0;
        }
    }

    static byte[] sealLive(Live live, byte[] relayKey, byte[] itemKey) {
        byte[] nonce = SpiderCrypto.randomBytes(SpiderCrypto.NONCE_BYTES);
        byte[] plain = ByteBuffer.allocate(32).putLong(live.userId).putLong(live.deviceId).put((byte) live.flags).put((byte) live.action).putLong(live.topicId).array();
        return SpiderControl.concat(nonce, SpiderCrypto.aeadSeal(itemKey, nonce, plain, SpiderControl.concat(LIVE_LABEL, box(relayKey))));
    }

    static Live openLive(byte[] raw, byte[] relayKey, byte[] itemKey) {
        if (raw == null || raw.length != SpiderCrypto.NONCE_BYTES + 32 + SpiderCrypto.TAG_BYTES) {
            return null;
        }
        try {
            byte[] plain = SpiderCrypto.aeadOpen(itemKey, SpiderCodec.slice(raw, 0, SpiderCrypto.NONCE_BYTES),
                    SpiderCodec.slice(raw, SpiderCrypto.NONCE_BYTES, raw.length - SpiderCrypto.NONCE_BYTES), SpiderControl.concat(LIVE_LABEL, box(relayKey)));
            ByteBuffer b = ByteBuffer.wrap(plain);
            Live live = new Live();
            live.userId = b.getLong();
            live.deviceId = b.getLong();
            live.flags = b.get() & 0xff;
            live.action = b.get() & 0xff;
            live.topicId = b.getLong();
            return live;
        } catch (SpiderCrypto.AuthenticationException e) {
            return null;
        }
    }

    // ---- reactions ----------------------------------------------------------------------------------------

    static final int MAX_REACTIONS = 8;

    /** One reaction: an emoji, or the id of a custom one. */
    static final class Reaction {
        final String emoji;
        final long document;
        /** Telegram has been told of this one; of the others it has not. */
        boolean told;

        Reaction(String emoji, long document) {
            this.emoji = emoji;
            this.document = document;
        }
    }

    /** count(1) ( 1 || length(1) || utf-8 | 2 || document(8) )* [number of the one Telegram knows, from 1 (1)] */
    static byte[] packReactions(java.util.List<Reaction> list) {
        ByteBuffer b = ByteBuffer.allocate(2 + MAX_REACTIONS * 66);
        int n = Math.min(MAX_REACTIONS, list.size());
        b.put((byte) n);
        for (int i = 0; i < n; i++) {
            Reaction r = list.get(i);
            if (r.emoji != null) {
                byte[] text = r.emoji.getBytes(StandardCharsets.UTF_8);
                int length = Math.min(64, text.length);
                b.put((byte) 1).put((byte) length).put(text, 0, length);
            } else {
                b.put((byte) 2).putLong(r.document);
            }
        }
        for (int i = 0; i < n; i++) {
            if (list.get(i).told) {
                b.put((byte) (i + 1));
                break;
            }
        }
        return SpiderCodec.slice(b.array(), 0, b.position());
    }

    /** Null if malformed. */
    static java.util.ArrayList<Reaction> reactions(byte[] envelope) {
        try {
            ByteBuffer b = ByteBuffer.wrap(envelope);
            int n = b.get();
            if (n < 0 || n > MAX_REACTIONS) {
                return null;
            }
            java.util.ArrayList<Reaction> out = new java.util.ArrayList<>();
            for (int i = 0; i < n; i++) {
                int kind = b.get();
                if (kind == 1) {
                    byte[] text = new byte[b.get() & 0x7f];
                    b.get(text);
                    out.add(new Reaction(new String(text, StandardCharsets.UTF_8), 0));
                } else if (kind == 2) {
                    out.add(new Reaction(null, b.getLong()));
                } else {
                    return null;
                }
            }
            int told = b.hasRemaining() ? b.get() : 0;
            if (told > 0 && told <= n) {
                out.get(told - 1).told = true;
            }
            return out;
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** The secret that opens one group key's mailbox. */
    static byte[] relayKey(byte[] groupSecret) {
        return SpiderCrypto.hkdf(groupSecret, null, KEY_LABEL, KEY_BYTES);
    }

    /** The name the server files the mailbox under (it computes the same from the relay key). */
    static byte[] box(byte[] relayKey) {
        return SpiderControl.sha256(BOX_LABEL, relayKey);
    }

    /** The name a device registers its push address under in one mailbox (different in every box). */
    static String deviceName(long deviceId, byte[] relayKey) {
        byte[] h = SpiderControl.sha256(DEVICE_LABEL, ByteBuffer.allocate(8).putLong(deviceId).array(), box(relayKey));
        return SpiderControl.toHex(SpiderCodec.slice(h, 0, 8));
    }

    static byte[] seal(Item item, byte[] relayKey, byte[] ed25519Private) {
        if (item.envelope == null || item.envelope.length == 0 || item.envelope.length > MAX_ENVELOPE) {
            throw new IllegalArgumentException("envelope");
        }
        int flags = item.flags & KNOWN_FLAGS;
        if (item.replyWire != null && item.replyWire.length == WIRE_ID_BYTES) {
            flags |= FLAG_REPLY_WIRE;
        } else {
            flags &= ~FLAG_REPLY_WIRE;
        }
        if (item.objectId != null && item.objectId.length == OBJECT_ID_BYTES) {
            flags |= FLAG_OBJECT;
        } else {
            flags &= ~FLAG_OBJECT;
        }
        int size = HEADER_V2 + item.envelope.length + SIG_BYTES
                + ((flags & FLAG_REPLY_WIRE) != 0 ? WIRE_ID_BYTES : 0)
                + ((flags & FLAG_OBJECT) != 0 ? OBJECT_ID_BYTES + 8 : 0);
        ByteBuffer b = ByteBuffer.allocate(size);
        b.put(VERSION).put(item.type).put((byte) flags).putLong(item.userId).putLong(item.deviceId).putLong(item.date)
                .putLong(item.topicId).putInt(item.replyTo);
        if ((flags & FLAG_REPLY_WIRE) != 0) {
            b.put(item.replyWire);
        }
        if ((flags & FLAG_OBJECT) != 0) {
            b.put(item.objectId).putLong(item.objectSize);
        }
        b.putInt(item.envelope.length).put(item.envelope);
        int signedLength = b.position();
        byte[] signed = SpiderCodec.slice(b.array(), 0, signedLength);
        b.put(SpiderPq.ed25519Sign(ed25519Private, SpiderControl.concat(SIG_LABEL, box(relayKey), signed)));
        return b.array();
    }

    /** Reads the fields without checking the signature; null if malformed or of an unknown version. */
    static Item parse(byte[] raw) {
        if (raw == null || raw.length < 1) {
            return null;
        }
        try {
            if (raw[0] == VERSION_1) {
                return parseV1(raw);
            }
            if (raw[0] == VERSION) {
                return parseV2(raw);
            }
        } catch (RuntimeException e) {
            return null;
        }
        return null;
    }

    private static Item parseV1(byte[] raw) {
        if (raw.length < HEADER_V1 + 1 + SIG_BYTES) {
            return null;
        }
        ByteBuffer b = ByteBuffer.wrap(raw);
        Item item = new Item();
        b.get();
        item.type = b.get();
        item.userId = b.getLong();
        item.deviceId = b.getLong();
        item.date = b.getLong();
        item.topicId = b.getLong();
        item.replyTo = b.getInt();
        return readEnvelope(raw, b, item);
    }

    private static Item parseV2(byte[] raw) {
        if (raw.length < HEADER_V2 + 1 + SIG_BYTES) {
            return null;
        }
        ByteBuffer b = ByteBuffer.wrap(raw);
        Item item = new Item();
        b.get();
        item.type = b.get();
        item.flags = b.get() & 0xff;
        if ((item.flags & ~KNOWN_FLAGS) != 0) {
            return null; // made by a newer version: the fields after this point may differ
        }
        item.userId = b.getLong();
        item.deviceId = b.getLong();
        item.date = b.getLong();
        item.topicId = b.getLong();
        item.replyTo = b.getInt();
        if ((item.flags & FLAG_REPLY_WIRE) != 0) {
            item.replyWire = new byte[WIRE_ID_BYTES];
            b.get(item.replyWire);
        }
        if ((item.flags & FLAG_OBJECT) != 0) {
            item.objectId = new byte[OBJECT_ID_BYTES];
            b.get(item.objectId);
            item.objectSize = b.getLong();
            if (item.objectSize <= 0) {
                return null;
            }
        }
        return readEnvelope(raw, b, item);
    }

    private static Item readEnvelope(byte[] raw, ByteBuffer b, Item item) {
        int length = b.getInt();
        if (length <= 0 || length > MAX_ENVELOPE || raw.length != b.position() + length + SIG_BYTES) {
            return null;
        }
        if (item.type < TYPE_MESSAGE || item.type > TYPE_LAST) {
            return null;
        }
        item.envelope = new byte[length];
        b.get(item.envelope);
        return item;
    }

    /** True if the item was signed by this device key for this mailbox. */
    static boolean verify(byte[] raw, byte[] relayKey, byte[] ed25519Public) {
        if (raw == null || raw.length <= SIG_BYTES || ed25519Public == null) {
            return false;
        }
        int signedLength = raw.length - SIG_BYTES;
        byte[] signed = SpiderCodec.slice(raw, 0, signedLength);
        byte[] sig = SpiderCodec.slice(raw, signedLength, SIG_BYTES);
        return SpiderPq.ed25519Verify(ed25519Public, SpiderControl.concat(SIG_LABEL, box(relayKey), signed), sig);
    }

    /**
     * Short fingerprint of a wire text (what Telegram shows), to match the Telegram copy of a
     * message with the one that came over this channel, and to name a message that has no
     * Telegram id in a reply.
     */
    static String wireId(String wire) {
        return SpiderControl.toHex(wireIdBytes(wire));
    }

    static byte[] wireIdBytes(String wire) {
        byte[] h = SpiderControl.sha256(wire.getBytes(StandardCharsets.UTF_8));
        return SpiderCodec.slice(h, 0, WIRE_ID_BYTES);
    }
}
