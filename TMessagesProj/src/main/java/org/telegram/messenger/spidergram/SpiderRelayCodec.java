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
 * </pre>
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
    /** This device has fetched messages that only exist here: the envelope is their wire ids in a row. */
    static final byte TYPE_ACK = 4;

    /** The message never goes to Telegram: this item is its only copy, keep it. */
    static final int FLAG_RELAY_ONLY = 1;
    /** It answers a message that has no Telegram id, named by the fingerprint of its wire text. */
    static final int FLAG_REPLY_WIRE = 2;
    /** The attachment is an encrypted file in the object store, not on Telegram. */
    static final int FLAG_OBJECT = 4;
    private static final int KNOWN_FLAGS = FLAG_RELAY_ONLY | FLAG_REPLY_WIRE | FLAG_OBJECT;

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
        if (item.type < TYPE_MESSAGE || item.type > TYPE_ACK) {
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
