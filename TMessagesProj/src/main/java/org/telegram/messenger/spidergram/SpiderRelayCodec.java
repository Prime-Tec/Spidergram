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
 * item = version(1) type(1) userId(8) deviceId(8) date(8) topicId(8) replyTo(4) length(4) envelope sig(64)
 * sig  = Ed25519(device key, "spidergram/relay/1" || box || item without sig)
 * </pre>
 *
 * The envelope is the very ciphertext that goes to Telegram (SpiderCodec bytes, before the CJK
 * wrapping), so the Telegram copy of a message is recognised by its wire text. Telegram vouches
 * for the sender of what it delivers; on this channel the device signature does, and it is checked
 * against the device keys pinned during the key exchange.
 */
final class SpiderRelayCodec {

    static final byte VERSION = 1;
    static final byte TYPE_MESSAGE = 1;
    static final byte TYPE_CONTROL = 2;

    static final int KEY_BYTES = 32;
    private static final int HEADER_BYTES = 1 + 1 + 8 + 8 + 8 + 8 + 4 + 4;
    private static final int SIG_BYTES = 64;
    static final int MAX_ENVELOPE = 15 * 1024;
    private static final byte[] SIG_LABEL = "spidergram/relay/1".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] BOX_LABEL = "spidergram/relay-box/1".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] KEY_LABEL = "spidergram/1/relay".getBytes(StandardCharsets.US_ASCII);

    private SpiderRelayCodec() {
    }

    static final class Item {
        byte type;
        long userId;
        long deviceId;
        /** Unix time the sender wrote it. */
        long date;
        /** 0 = a chat without topics, 1 = General, else the topic's id. */
        long topicId;
        /** The Telegram id of the message it answers, 0 if none. */
        int replyTo;
        byte[] envelope;
    }

    /** The secret that opens one group key's mailbox. */
    static byte[] relayKey(byte[] groupSecret) {
        return SpiderCrypto.hkdf(groupSecret, null, KEY_LABEL, KEY_BYTES);
    }

    /** The name the server files the mailbox under (it computes the same from the relay key). */
    static byte[] box(byte[] relayKey) {
        return SpiderControl.sha256(BOX_LABEL, relayKey);
    }

    static byte[] seal(Item item, byte[] relayKey, byte[] ed25519Private) {
        if (item.envelope == null || item.envelope.length == 0 || item.envelope.length > MAX_ENVELOPE) {
            throw new IllegalArgumentException("envelope");
        }
        ByteBuffer b = ByteBuffer.allocate(HEADER_BYTES + item.envelope.length + SIG_BYTES);
        b.put(VERSION).put(item.type).putLong(item.userId).putLong(item.deviceId).putLong(item.date)
                .putLong(item.topicId).putInt(item.replyTo).putInt(item.envelope.length).put(item.envelope);
        int signedLength = b.position();
        byte[] signed = SpiderCodec.slice(b.array(), 0, signedLength);
        b.put(SpiderPq.ed25519Sign(ed25519Private, SpiderControl.concat(SIG_LABEL, box(relayKey), signed)));
        return b.array();
    }

    /** Reads the fields without checking the signature; null if malformed or of an unknown version. */
    static Item parse(byte[] raw) {
        if (raw == null || raw.length < HEADER_BYTES + 1 + SIG_BYTES || raw[0] != VERSION) {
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
        int length = b.getInt();
        if (length <= 0 || length > MAX_ENVELOPE || raw.length != HEADER_BYTES + length + SIG_BYTES) {
            return null;
        }
        if (item.type != TYPE_MESSAGE && item.type != TYPE_CONTROL) {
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
     * message with the one that came over this channel.
     */
    static String wireId(String wire) {
        byte[] h = SpiderControl.sha256(wire.getBytes(StandardCharsets.UTF_8));
        return SpiderControl.toHex(SpiderCodec.slice(h, 0, 16));
    }
}
