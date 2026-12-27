/*
 * Spidergram: end-to-end encryption for chosen Telegram group chats.
 * Licensed under GNU GPL v. 2 or later, like the rest of this source tree.
 */

package org.telegram.messenger.spidergram;

import org.telegram.messenger.ChatObject;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.voip.VoIPService;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.SerializedData;
import org.telegram.tgnet.TLRPC;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;

/**
 * Messages written in the voice chat of an encrypted group. They are sealed with the key of the group,
 * for this voice chat only. Telegram takes no more than 128 characters at a time, so a long text goes
 * out in parts. (The voices themselves are not encrypted by Spidergram.)
 */
public final class SpiderCalls {

    /** A message made longer ago (or later) than this is somebody repeating an old one: it is not shown. */
    private static final int MAX_AGE = 600;
    private static final int MAX_PARTS = 8;

    private SpiderCalls() {
    }

    /**
     * What goes to Telegram instead of this message. Null: this group sends readable texts. Empty: it
     * could not be encrypted, so nothing may go out.
     */
    public static ArrayList<TLRPC.TL_textWithEntities> seal(int account, long dialogId, long callId, long senderId, TLRPC.TL_textWithEntities message, int limit) {
        long uid = SpiderKeys.uidOf(account);
        if (dialogId == 0 || !Spidergram.isSupportedDialog(uid, dialogId)) {
            return null;
        }
        if (Spidergram.isExplicitlyPlainForCall(account, dialogId)) {
            return null;
        }
        ArrayList<TLRPC.TL_textWithEntities> out = new ArrayList<>();
        boolean v2 = SpiderV2Manager.isV2Chat(uid, dialogId);
        SpiderKeys.Key key = v2 ? null : SpiderKeys.currentForSending(uid, dialogId);
        if (v2 ? !SpiderKeys.canSendEncrypted(uid, dialogId, 0) : key == null) {
            // Fail closed: encryption is active here and no sendable key/epoch exists -> block send (empty list).
            return out;
        }
        try {
            int now = (int) SpiderV2Manager.serverNowSeconds(account);
            boolean ok = v2
                    ? sealV2(out, uid, dialogId, scope(uid, dialogId, callId), senderId, message, now, limit)
                    : seal(out, uid, key, scope(uid, dialogId, callId), senderId, message, now, limit);
            if (!ok) {
                out.clear();
            }
        } catch (Throwable e) {
            FileLog.e(e);
            out.clear();
        }
        return out;
    }

    private static boolean sealV2(ArrayList<TLRPC.TL_textWithEntities> out, long uid, long dialogId, long scope, long senderId,
                                  TLRPC.TL_textWithEntities message, int now, int limit) {
        byte[] body = concat(Spidergram.Body.pack(uid, message.text, message.entities, null, null), timePart(now));
        if (SpiderV2Codec.serviceWireLengthV2(body, true) <= limit) {
            String sealed = SpiderV2Manager.sealCallMessage(uid, dialogId, scope, senderId, body);
            if (sealed == null || sealed.length() > limit) {
                return false;
            }
            TLRPC.TL_textWithEntities part = new TLRPC.TL_textWithEntities();
            part.text = sealed;
            out.add(part);
            return out.size() <= MAX_PARTS;
        }
        int cut = cut(message);
        return cut > 0 && sealV2(out, uid, dialogId, scope, senderId, part(uid, message, 0, cut), now, limit)
                && sealV2(out, uid, dialogId, scope, senderId, part(uid, message, cut, message.text.length()), now, limit);
    }

    private static boolean seal(ArrayList<TLRPC.TL_textWithEntities> out, long uid, SpiderKeys.Key key, long scope, long senderId,
                                TLRPC.TL_textWithEntities message, int now, int limit) {
        byte[] body = concat(Spidergram.Body.pack(uid, message.text, message.entities, null, null), timePart(now));
        if (SpiderCodec.wireLength(body, false, true) <= limit) {
            TLRPC.TL_textWithEntities part = new TLRPC.TL_textWithEntities();
            part.text = SpiderCodec.seal(key.aeadKey, key.keyId, SpiderCodec.CONTEXT_CALL, scope, senderId, body, false, true);
            out.add(part);
            return out.size() <= MAX_PARTS;
        }
        int cut = cut(message);
        return cut > 0 && seal(out, uid, key, scope, senderId, part(uid, message, 0, cut), now, limit)
                && seal(out, uid, key, scope, senderId, part(uid, message, cut, message.text.length()), now, limit);
    }

    /** What this message says. Null: it must not be shown. */
    public static TLRPC.TL_textWithEntities open(int account, long callId, long senderId, TLRPC.TL_textWithEntities message) {
        if (message == null) {
            return null;
        }
        int kind = SpiderCodec.kind(message.text);
        if (kind != SpiderCodec.VERSION && kind != SpiderV2Codec.VERSION_SVC_V2) {
            return message;
        }
        int now = (int) SpiderV2Manager.serverNowSeconds(account);
        long uid = SpiderKeys.uidOf(account);
        if (kind == SpiderV2Codec.VERSION_SVC_V2) {
            long dialogId = dialogOf(account, callId);
            if (uid != 0 && dialogId != 0) {
                byte[] plain = SpiderV2Manager.openCallMessage(uid, dialogId, scope(uid, dialogId, callId), senderId, message.text);
                if (plain != null) {
                    try {
                        Spidergram.Body body = Spidergram.Body.unpack(plain);
                        if (Math.abs((long) now - body.sent) > MAX_AGE) {
                            return null;
                        }
                        TLRPC.TL_textWithEntities text = new TLRPC.TL_textWithEntities();
                        text.text = body.text;
                        text.entities = body.entities;
                        return text;
                    } catch (Throwable e) {
                        FileLog.e(e);
                    }
                }
            }
            TLRPC.TL_textWithEntities note = new TLRPC.TL_textWithEntities();
            note.text = SpiderStrings.CALL_NO_KEY;
            return note;
        }
        SpiderCodec.Envelope envelope = SpiderCodec.parse(message.text);
        SpiderKeys.Key key = envelope == null || uid == 0 ? null : SpiderKeys.byId(uid, envelope.keyId);
        if (key != null) {
            try {
                Spidergram.Body body = Spidergram.Body.unpack(SpiderCodec.open(envelope, key.aeadKey, SpiderCodec.CONTEXT_CALL, scope(uid, key.dialogId, callId), senderId));
                if (Math.abs((long) now - body.sent) > MAX_AGE) {
                    return null;
                }
                TLRPC.TL_textWithEntities text = new TLRPC.TL_textWithEntities();
                text.text = body.text;
                text.entities = body.entities;
                return text;
            } catch (SpiderCrypto.AuthenticationException e) {
                return null; // made for another voice chat or by somebody else
            } catch (Throwable e) {
                FileLog.e(e);
            }
        } else if (envelope != null && uid != 0) {
            long dialogId = dialogOf(account, callId);
            if (dialogId != 0 && !SpiderKeys.wasPruned(uid, envelope.keyId)) {
                SpiderAuto.onUnknownKey(uid, dialogId, envelope.keyId, now);
            }
        }
        TLRPC.TL_textWithEntities note = new TLRPC.TL_textWithEntities();
        note.text = SpiderStrings.CALL_NO_KEY;
        return note;
    }

    /** The group whose voice chat this phone is in, or 0. */
    private static long dialogOf(int account, long callId) {
        try {
            VoIPService service = VoIPService.getSharedInstance();
            ChatObject.Call call = service == null || service.getAccount() != account ? null : service.groupCall;
            return call == null || call.call == null || call.call.id != callId ? 0 : -call.chatId;
        } catch (Throwable e) {
            return 0;
        }
    }

    /** Stands for the chat in what is authenticated: a message of one voice chat does not open in another. */
    private static long scope(long uid, long dialogId, long callId) {
        byte[] where = ByteBuffer.allocate(16).putLong(Spidergram.wireChatId(uid, dialogId)).putLong(callId).array();
        return ByteBuffer.wrap(SpiderControl.sha256("spidergram/call/1".getBytes(StandardCharsets.US_ASCII), where)).getLong();
    }

    private static byte[] timePart(int now) {
        SerializedData data = new SerializedData();
        data.writeInt32(Spidergram.Body.PART_SENT);
        data.writeInt32(now);
        byte[] bytes = data.toByteArray();
        data.cleanup();
        return bytes;
    }

    private static byte[] concat(byte[] a, byte[] b) {
        return ByteBuffer.allocate(a.length + b.length).put(a).put(b).array();
    }

    private static boolean isWhole(TLRPC.MessageEntity e) {
        return e instanceof TLRPC.TL_messageEntityCustomEmoji;
    }

    /** Where a text is divided: at the space nearest to the middle, never inside a character or a custom emoji. 0: it cannot be. */
    static int cut(TLRPC.TL_textWithEntities message) {
        String t = message.text;
        int n = t.length();
        int at = n / 2;
        for (int d = 0; d <= n / 4; d++) {
            if (at - d > 0 && t.charAt(at - d - 1) == ' ') {
                at -= d;
                break;
            }
            if (at + d < n && at + d > 0 && t.charAt(at + d - 1) == ' ') {
                at += d;
                break;
            }
        }
        if (at > 0 && at < n && Character.isLowSurrogate(t.charAt(at))) {
            at--;
        }
        if (message.entities != null) {
            for (int i = 0; i <= message.entities.size(); i++) {
                boolean inside = false;
                for (TLRPC.MessageEntity e : message.entities) {
                    if (isWhole(e) && e.offset < at && at < e.offset + e.length) {
                        at = e.offset > 0 ? e.offset : e.offset + e.length;
                        inside = true;
                        break;
                    }
                }
                if (!inside) {
                    return at > 0 && at < n ? at : 0;
                }
            }
            return 0;
        }
        return at > 0 && at < n ? at : 0;
    }

    static TLRPC.TL_textWithEntities part(long uid, TLRPC.TL_textWithEntities message, int from, int to) {
        // Packing and unpacking gives copies of the formatting that may be moved.
        Spidergram.Body copy = Spidergram.Body.unpack(Spidergram.Body.pack(uid, message.text, message.entities, null, null));
        TLRPC.TL_textWithEntities part = new TLRPC.TL_textWithEntities();
        part.text = message.text.substring(from, to);
        for (TLRPC.MessageEntity e : copy.entities) {
            int begin = Math.max(e.offset, from), end = Math.min(e.offset + e.length, to);
            if (end > begin && (!isWhole(e) || begin == e.offset && end == e.offset + e.length)) {
                e.offset = begin - from;
                e.length = end - begin;
                part.entities.add(e);
            }
        }
        return part;
    }
}
