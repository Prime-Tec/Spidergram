/*
 * Spidergram: end-to-end encryption for chosen Telegram group chats.
 * Licensed under GNU GPL v. 2 or later, like the rest of this source tree.
 */

package org.telegram.messenger.spidergram;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.text.TextUtils;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.FileLoader;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.NotificationCenter;
import org.telegram.messenger.SendMessagesHelper;
import org.telegram.messenger.UserConfig;
import org.telegram.messenger.Utilities;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.SerializedData;
import org.telegram.tgnet.TLObject;
import org.telegram.tgnet.TLRPC;
import org.telegram.tgnet.Vector;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Encrypted attachments.
 *
 * Sending: the file is encrypted while it is uploaded ({@link SpiderFile}, a fresh key per file) and
 * sent as a nameless document "spidergram" (application/octet-stream). Everything else, i.e. the
 * file key, what kind of media it is (photo, video, voice, sticker...), its attributes, the blurred
 * preview and the caption, goes into the caption, sealed like a text message with the chat key.
 * The server sees an opaque file of roughly the same size and the usual 🔒 ciphertext.
 *
 * Receiving: the deserializer replaces such a message by the media it describes (a "fake" photo or
 * document with the ids of the encrypted file), so the whole app shows it as usual. A record of the
 * file key, sealed with the chat key, is kept inside that media (a TL_photoSizeEmpty whose type is
 * the record), so it survives the app's database and dies with the chat key after 90 days. The
 * file loader downloads the encrypted file, checks and decrypts it ({@link #decrypt}) and only then
 * puts the plaintext where the app looks for it; playing a file while it downloads is disabled for
 * these files, because the player would read ciphertext.
 *
 * Locations, venues and contacts have no file: they go as an encrypted text message and turn back
 * into a location or contact on the receiving side.
 */
public final class SpiderMedia {

    public static final String CONTAINER_NAME = "spidergram";
    public static final String CONTAINER_MIME = "application/octet-stream";
    static final String MARKER_PREFIX = "spdr1:";
    /** 2 is a sticker (SpiderStickers), 3 is a part of a large file (SpiderParts). */
    static final String MARKER_ARCHIVE_PREFIX = "spdr4:";
    /** access_hash of decrypted geo points: no map preview is requested from Telegram for them. */
    public static final long GEO_HASH = 0x5350445247454f31L;
    /** access_hash of an attachment that lives in the backup channel's storage (file_reference = object id). */
    public static final long RELAY_HASH = 0x535044524f424a31L;

    static final int FORMAT = 1;
    /** The file was deflated before it was encrypted; only for chats where every phone knows this ({@link SpiderCaps}). */
    static final int FORMAT_PACKED = 2;
    static final int KIND_PHOTO = 1;
    static final int KIND_DOCUMENT = 2;
    static final int KIND_GEO = 3;
    static final int KIND_VENUE = 4;
    static final int KIND_CONTACT = 5;
    private static final int FLAG_SPOILER = 1;
    private static final int MAX_PREVIEW = 2048;
    private static final int MAX_ATTRIBUTES = 16;
    private static final long UPLOAD_MARK_MS = 6 * 3600 * 1000L;
    private static final long SOURCE_MS = 3600 * 1000L;

    private SpiderMedia() {
    }

    // ---- descriptor (inside the encrypted caption) ----------------------------------------------

    static final class Descriptor {
        int kind;
        int flags;
        byte[] fileKey;
        /** What is encrypted: the file itself, or its deflated copy. */
        long plainSize;
        long cipherSize;
        /** The size of a file that was deflated first, else -1. */
        long realSize = -1;
        int w;
        int h;
        String sizeType = "y";
        String mime = "";
        ArrayList<TLRPC.DocumentAttribute> attributes = new ArrayList<>();
        byte[] preview;
        double lat;
        double lon;
        int accuracy;
        String title = "";
        String address = "";
        String provider = "";
        String venueId = "";
        String venueType = "";
        String phone = "";
        String firstName = "";
        String lastName = "";
        String vcard = "";
        long userId;
        String caption = "";
        ArrayList<TLRPC.MessageEntity> entities = new ArrayList<>();
        /** What the message answers, if Telegram's reply id cannot say it. */
        Spidergram.Ref ref;
        SpiderExtras extras;
        /** A sticker: which one (it travels among the extras). */
        SpiderStickers.Info sticker;
        /** A piece of a file that is too large for one message (among the extras, too). */
        SpiderParts.Part part;

        boolean hasFile() {
            return kind == KIND_PHOTO || kind == KIND_DOCUMENT;
        }

        byte[] pack() {
            SerializedData data = new SerializedData();
            try {
                data.writeInt32(hasFile() && realSize >= 0 ? FORMAT_PACKED : FORMAT);
                data.writeInt32(kind);
                data.writeInt32(flags);
                if (hasFile()) {
                    data.writeByteArray(fileKey);
                    data.writeInt64(plainSize);
                    data.writeInt64(cipherSize);
                    if (realSize >= 0) {
                        data.writeInt64(realSize);
                    }
                    if (kind == KIND_PHOTO) {
                        data.writeInt32(w);
                        data.writeInt32(h);
                        data.writeString(sizeType);
                    } else {
                        data.writeString(mime);
                        Vector.serialize(data, part == null ? attributes : SpiderParts.named(attributes, part, true));
                    }
                    data.writeByteArray(preview == null ? new byte[0] : preview);
                } else if (kind == KIND_GEO || kind == KIND_VENUE) {
                    data.writeDouble(lat);
                    data.writeDouble(lon);
                    data.writeInt32(accuracy);
                    if (kind == KIND_VENUE) {
                        data.writeString(title);
                        data.writeString(address);
                        data.writeString(provider);
                        data.writeString(venueId);
                        data.writeString(venueType);
                    }
                } else if (kind == KIND_CONTACT) {
                    data.writeString(phone);
                    data.writeString(firstName);
                    data.writeString(lastName);
                    data.writeString(vcard);
                    data.writeInt64(userId);
                }
                SpiderExtras all = extras;
                if (sticker != null) {
                    if (all == null) {
                        all = new SpiderExtras();
                    }
                    all.sticker = sticker;
                }
                if (part != null) {
                    if (all == null) {
                        all = new SpiderExtras();
                    }
                    all.part = part;
                }
                data.writeByteArray(Spidergram.Body.pack(caption, entities, ref, all));
                return data.toByteArray();
            } finally {
                data.cleanup();
            }
        }

        /** Null unless the bytes are a well-formed descriptor with sane values. */
        static Descriptor unpack(byte[] bytes) {
            SerializedData data = new SerializedData(bytes);
            try {
                Descriptor d = new Descriptor();
                int format = data.readInt32(true);
                if (format != FORMAT && format != FORMAT_PACKED) {
                    return null;
                }
                d.kind = data.readInt32(true);
                d.flags = data.readInt32(true);
                if (d.hasFile()) {
                    d.fileKey = data.readByteArray(true);
                    d.plainSize = data.readInt64(true);
                    d.cipherSize = data.readInt64(true);
                    if (d.fileKey == null || d.fileKey.length != SpiderFile.KEY_BYTES || d.plainSize < 0
                            || d.plainSize > (8L << 30) || d.cipherSize != SpiderFile.encryptedLength(d.plainSize)) {
                        return null;
                    }
                    if (format == FORMAT_PACKED) {
                        d.realSize = data.readInt64(true);
                        if (d.realSize < 0 || d.realSize > (8L << 30)) {
                            return null;
                        }
                    }
                    if (d.kind == KIND_PHOTO) {
                        d.w = data.readInt32(true);
                        d.h = data.readInt32(true);
                        d.sizeType = data.readString(true);
                        if (d.w < 0 || d.h < 0 || d.w > 20000 || d.h > 20000 || d.sizeType == null
                                || d.sizeType.length() != 1 || "iyxwmsabcdj".indexOf(d.sizeType.charAt(0)) < 0) {
                            return null;
                        }
                        if ("i".equals(d.sizeType) || "j".equals(d.sizeType)) {
                            d.sizeType = "y";
                        }
                        if (d.cipherSize > Integer.MAX_VALUE) {
                            return null;
                        }
                    } else {
                        d.mime = data.readString(true);
                        if (d.mime == null || d.mime.length() > 128 || d.mime.indexOf('/') < 0) {
                            return null;
                        }
                        ArrayList<TLRPC.DocumentAttribute> raw = Vector.deserialize(data, TLRPC.DocumentAttribute::TLdeserialize, true);
                        if (raw.size() > MAX_ATTRIBUTES) {
                            return null;
                        }
                        d.attributes = cleanAttributes(raw);
                    }
                    d.preview = data.readByteArray(true);
                    if (d.preview != null && (d.preview.length == 0 || d.preview.length > MAX_PREVIEW
                            || d.preview[0] != 1 && !(d.kind == KIND_DOCUMENT && SpiderStickers.isOutline(d.preview)))) {
                        d.preview = null;
                    }
                } else if (d.kind == KIND_GEO || d.kind == KIND_VENUE) {
                    d.lat = data.readDouble(true);
                    d.lon = data.readDouble(true);
                    d.accuracy = data.readInt32(true);
                    if (!(Math.abs(d.lat) <= 90) || !(Math.abs(d.lon) <= 180)) {
                        return null;
                    }
                    if (d.kind == KIND_VENUE) {
                        d.title = data.readString(true);
                        d.address = data.readString(true);
                        d.provider = data.readString(true);
                        d.venueId = data.readString(true);
                        d.venueType = data.readString(true);
                    }
                } else if (d.kind == KIND_CONTACT) {
                    d.phone = data.readString(true);
                    d.firstName = data.readString(true);
                    d.lastName = data.readString(true);
                    d.vcard = data.readString(true);
                    d.userId = data.readInt64(true);
                } else {
                    return null;
                }
                Spidergram.Body body = Spidergram.Body.unpack(data.readByteArray(true));
                d.caption = body.text;
                d.entities = body.entities;
                d.ref = body.ref;
                d.extras = body.extras;
                d.sticker = body.extras == null || d.kind != KIND_DOCUMENT ? null : body.extras.sticker;
                d.part = body.extras == null ? null : SpiderParts.of(d, body.extras.part);
                return d;
            } catch (Throwable e) {
                return null;
            } finally {
                data.cleanup();
            }
        }
    }

    /** Only the attributes that describe the file itself; nothing that makes the app ask the server for more. */
    private static ArrayList<TLRPC.DocumentAttribute> cleanAttributes(ArrayList<TLRPC.DocumentAttribute> raw) {
        ArrayList<TLRPC.DocumentAttribute> out = new ArrayList<>();
        if (raw == null) {
            return out;
        }
        for (TLRPC.DocumentAttribute a : raw) {
            if (a instanceof TLRPC.TL_documentAttributeVideo) {
                a.supports_streaming = false;
                a.preload_prefix_size = 0;
                out.add(a);
            } else if (a instanceof TLRPC.TL_documentAttributeAudio
                    || a instanceof TLRPC.TL_documentAttributeFilename
                    || a instanceof TLRPC.TL_documentAttributeSticker
                    || a instanceof TLRPC.TL_documentAttributeAnimated
                    || a instanceof TLRPC.TL_documentAttributeImageSize) {
                out.add(a);
            }
        }
        return out;
    }

    // ---- file keys kept with the media ----------------------------------------------------------

    public static final class FileKey {
        public final byte[] key;
        public final long plainSize;
        public final long cipherSize;
        final long realSize;

        FileKey(byte[] key, long plainSize, long cipherSize, long realSize) {
            this.key = key;
            this.plainSize = plainSize;
            this.cipherSize = cipherSize;
            this.realSize = realSize;
        }

        /** The size of the file itself. */
        public long size() {
            return realSize >= 0 ? realSize : plainSize;
        }

        /** False for an encrypted attachment whose key is gone (older than 90 days, or not ours). */
        public boolean usable() {
            return key != null;
        }
    }

    public static final FileKey NO_KEY = new FileKey(null, -1, -1, -1);

    /** Markers of the encrypted attachments seen in this process, by document (= photo) id. */
    private static final ConcurrentHashMap<Long, String> markers = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<Long, FileKey> openedKeys = new ConcurrentHashMap<>();

    private static String makeMarker(long ownerUid, SpiderKeys.Key key, long id, Descriptor d) {
        ByteBuffer b = ByteBuffer.allocate(8 + 8 + 8 + SpiderFile.KEY_BYTES + (d.realSize >= 0 ? 8 : 0)).putLong(id).putLong(d.plainSize).putLong(d.cipherSize).put(d.fileKey);
        if (d.realSize >= 0) {
            b.putLong(d.realSize);
        }
        byte[] body = b.array();
        long uid = ownerUid != 0 ? ownerUid : (key == null ? 0 : key.ownerUid);
        if (uid != 0) {
            byte[] sealed = SpiderArchive.sealFileMarker(uid, id, body);
            if (sealed != null) {
                return MARKER_ARCHIVE_PREFIX + android.util.Base64.encodeToString(sealed, android.util.Base64.URL_SAFE | android.util.Base64.NO_PADDING | android.util.Base64.NO_WRAP);
            }
        }
        if (key == null) {
            return null;
        }
        return MARKER_PREFIX + SpiderCodec.seal(key.aeadKey, key.keyId, SpiderCodec.CONTEXT_FILE, Spidergram.wireChatId(key.ownerUid, key.dialogId), 0, body);
    }

    private static FileKey parseFileKeyPayload(byte[] body, long id) {
        if (body == null || (body.length != 24 + SpiderFile.KEY_BYTES && body.length != 32 + SpiderFile.KEY_BYTES)) {
            return null;
        }
        ByteBuffer b = ByteBuffer.wrap(body);
        long markedId = b.getLong();
        long plain = b.getLong();
        long cipher = b.getLong();
        byte[] fileKey = new byte[SpiderFile.KEY_BYTES];
        b.get(fileKey);
        if (markedId != id || cipher != SpiderFile.encryptedLength(plain)) {
            return null;
        }
        return new FileKey(fileKey, plain, cipher, b.remaining() == 8 ? b.getLong() : -1);
    }

    private static FileKey openMarker(String marker, long id) {
        if (marker == null || (!marker.startsWith(MARKER_PREFIX) && !marker.startsWith(MARKER_ARCHIVE_PREFIX))) {
            return null;
        }
        FileKey cached = openedKeys.get(id);
        if (cached != null) {
            return cached;
        }
        if (marker.startsWith(MARKER_ARCHIVE_PREFIX)) {
            try {
                byte[] blob = android.util.Base64.decode(marker.substring(MARKER_ARCHIVE_PREFIX.length()), android.util.Base64.URL_SAFE | android.util.Base64.NO_PADDING | android.util.Base64.NO_WRAP);
                long preferredUid = SpiderKeys.uidOf(Spidergram.deserializingAccount());
                if (preferredUid != 0) {
                    byte[] body = SpiderArchive.openFileMarker(preferredUid, id, blob);
                    FileKey res = parseFileKeyPayload(body, id);
                    if (res != null) {
                        openedKeys.put(id, res);
                        return res;
                    }
                }
                for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
                    long uid = SpiderKeys.uidOf(a);
                    if (uid == 0 || uid == preferredUid) {
                        continue;
                    }
                    byte[] body = SpiderArchive.openFileMarker(uid, id, blob);
                    FileKey res = parseFileKeyPayload(body, id);
                    if (res != null) {
                        openedKeys.put(id, res);
                        return res;
                    }
                }
            } catch (Throwable ignore) {
            }
            return NO_KEY;
        }
        SpiderCodec.Envelope envelope = SpiderCodec.parse(marker.substring(MARKER_PREFIX.length()));
        if (envelope == null) {
            return NO_KEY;
        }
        long ownerUid = SpiderKeys.uidOf(Spidergram.deserializingAccount());
        SpiderKeys.Key preferred = ownerUid == 0 ? null : SpiderKeys.byId(ownerUid, envelope.keyId);
        java.util.List<SpiderKeys.Key> candidates = new ArrayList<>(2);
        if (preferred != null) {
            candidates.add(preferred);
        }
        for (SpiderKeys.Key k : SpiderKeys.allById(envelope.keyId)) {
            if (k != preferred) {
                candidates.add(k);
            }
        }
        if (candidates.isEmpty()) {
            return NO_KEY;
        }
        for (SpiderKeys.Key key : candidates) {
            try {
                byte[] body = SpiderCodec.open(envelope, key.aeadKey, SpiderCodec.CONTEXT_FILE, Spidergram.wireChatId(key.ownerUid, key.dialogId), 0);
                FileKey result = parseFileKeyPayload(body, id);
                if (result != null) {
                    openedKeys.put(id, result);
                    return result;
                }
            } catch (Throwable ignore) {
            }
        }
        return NO_KEY;
    }

    private static String findMarker(ArrayList<TLRPC.PhotoSize> sizes) {
        if (sizes == null) {
            return null;
        }
        for (int i = sizes.size() - 1; i >= 0; i--) {
            TLRPC.PhotoSize s = sizes.get(i);
            if (s instanceof TLRPC.TL_photoSizeEmpty && s.type != null
                    && (s.type.startsWith(MARKER_PREFIX) || s.type.startsWith(MARKER_ARCHIVE_PREFIX))) {
                return s.type;
            }
        }
        return null;
    }

    /** Called by the TL deserializer for every document; cheap for anything that is not ours. */
    public static void onDeserialized(TLRPC.Document document) {
        if (document != null) {
            String marker = findMarker(document.thumbs);
            if (marker != null) {
                markers.put(document.id, marker);
                noteRelayObject(document.id, document.access_hash, document.file_reference);
            }
            SpiderStickers.onDeserialized(document);
        }
    }

    public static void onDeserialized(TLRPC.Photo photo) {
        if (photo != null) {
            String marker = findMarker(photo.sizes);
            if (marker != null) {
                markers.put(photo.id, marker);
                noteRelayObject(photo.id, photo.access_hash, photo.file_reference);
            }
        }
    }

    // ---- attachments in the backup channel's storage --------------------------------------------

    /** Object id (hex) of the attachments kept by the backup channel, by document (= photo) id. */
    private static final ConcurrentHashMap<Long, String> relayObjects = new ConcurrentHashMap<>();

    private static void noteRelayObject(long id, long accessHash, byte[] reference) {
        if (accessHash == RELAY_HASH && reference != null && reference.length == SpiderRelayCodec.OBJECT_ID_BYTES) {
            relayObjects.put(id, SpiderControl.toHex(reference));
        }
    }

    /** FileLoadOperation: the backup channel's object behind this document, or null for a Telegram file. */
    public static String relayObject(TLRPC.Document document) {
        if (document == null) {
            return null;
        }
        noteRelayObject(document.id, document.access_hash, document.file_reference);
        return relayObjects.get(document.id);
    }

    public static String relayObject(TLRPC.Photo photo) {
        if (photo == null) {
            return null;
        }
        noteRelayObject(photo.id, photo.access_hash, photo.file_reference);
        return relayObjects.get(photo.id);
    }

    public static String relayObject(long id) {
        return id == 0 ? null : relayObjects.get(id);
    }

    /**
     * SpiderRelay: the media of a message that came through the backup channel with its file in the
     * channel's storage. Its document (or photo) id is made from the object id; access_hash marks
     * it as such and file_reference holds the object id, so FileLoadOperation fetches it from there.
     */
    static TLRPC.MessageMedia relayMedia(Descriptor d, SpiderKeys.Key key, byte[] objectId, int date) {
        return relayMedia(key == null ? 0 : key.ownerUid, d, key, objectId, date);
    }

    static TLRPC.MessageMedia relayMedia(long ownerUid, Descriptor d, SpiderKeys.Key key, byte[] objectId, int date) {
        TLRPC.TL_document container = new TLRPC.TL_document();
        container.id = java.nio.ByteBuffer.wrap(objectId).getLong() & Long.MAX_VALUE | 1L << 62;
        container.access_hash = RELAY_HASH;
        container.file_reference = objectId.clone();
        container.date = date;
        container.dc_id = 2;
        container.size = d.cipherSize;
        String marker = makeMarker(ownerUid, key, container.id, d);
        if (marker == null) {
            return null;
        }
        TLRPC.MessageMedia media = d.kind == KIND_PHOTO ? fakePhoto(container, d, marker) : fakeDocument(container, d, marker);
        markers.put(container.id, marker);
        openedKeys.put(container.id, new FileKey(d.fileKey, d.plainSize, d.cipherSize, d.realSize));
        relayObjects.put(container.id, SpiderControl.toHex(objectId));
        if (mediaById.size() > MAX_REMEMBERED) {
            mediaById.clear();
        }
        mediaById.put(container.id, media); // it may be sent on at once
        return media;
    }

    /** SpiderRelay: a location or contact from the backup channel (no file). */
    static TLRPC.MessageMedia inlineMedia(Descriptor d) {
        TLRPC.TL_message m = new TLRPC.TL_message();
        m.media = new TLRPC.TL_messageMediaEmpty();
        return applyIncoming(m, d, 0, null, 0) ? m.media : null;
    }

    /** Null if this is not an encrypted attachment; {@link #NO_KEY} if it is one without a usable key. */
    public static FileKey forDocument(TLRPC.Document document) {
        if (document == null) {
            return null;
        }
        String marker = findMarker(document.thumbs);
        if (marker != null) {
            markers.put(document.id, marker);
            return openMarker(marker, document.id);
        }
        return forId(document.id);
    }

    public static FileKey forPhoto(TLRPC.Photo photo) {
        if (photo == null) {
            return null;
        }
        String marker = findMarker(photo.sizes);
        if (marker != null) {
            markers.put(photo.id, marker);
            return openMarker(marker, photo.id);
        }
        return forId(photo.id);
    }

    public static FileKey forId(long id) {
        if (id == 0) {
            return null;
        }
        String marker = markers.get(id);
        return marker == null ? null : openMarker(marker, id);
    }

    public static boolean isEncrypted(TLRPC.Document document) {
        return document != null && (findMarker(document.thumbs) != null || markers.containsKey(document.id));
    }

    public static boolean isEncrypted(TLRPC.Photo photo) {
        return photo != null && (findMarker(photo.sizes) != null || markers.containsKey(photo.id));
    }

    public static boolean isEncrypted(TLRPC.MessageMedia media) {
        if (media instanceof TLRPC.TL_messageMediaPhoto) {
            return isEncrypted(media.photo);
        } else if (media instanceof TLRPC.TL_messageMediaDocument) {
            return isEncrypted(media.document);
        }
        return false;
    }

    /** Decrypts a downloaded attachment; throws (and leaves no output) if it does not authenticate. */
    public static void decrypt(File cipher, File plain, FileKey key) throws Exception {
        if (key == null || !key.usable()) {
            throw new SpiderFile.AuthenticationException("no key");
        }
        if (cipher.length() != key.cipherSize) {
            throw new SpiderFile.AuthenticationException("size " + cipher.length() + " != " + key.cipherSize);
        }
        SpiderFile.decrypt(cipher, plain, key.key, key.plainSize, key.realSize);
    }

    /** The size to show for a file: what the person gets, not what is downloaded. */
    public static long shownSize(TLRPC.Document document) {
        FileKey key = document == null ? null : forDocument(document);
        return key != null && key.usable() ? key.size() : document == null ? 0 : document.size;
    }

    /**
     * The encrypted file of a photo is a document on the server, so photos are downloaded as one. The big
     * animation of a sticker is inside the sticker's file (SpiderStickers).
     */
    public static TLRPC.InputFileLocation documentLocation(TLRPC.InputFileLocation location) {
        if (!(location instanceof TLRPC.TL_inputPhotoFileLocation)
                && !(location instanceof TLRPC.TL_inputDocumentFileLocation && !TextUtils.isEmpty(location.thumb_size))) {
            return location;
        }
        TLRPC.TL_inputDocumentFileLocation out = new TLRPC.TL_inputDocumentFileLocation();
        out.id = location.id;
        out.access_hash = location.access_hash;
        out.file_reference = location.file_reference == null ? new byte[0] : location.file_reference;
        out.thumb_size = "";
        return out;
    }

    // ---- incoming -------------------------------------------------------------------------------

    /**
     * Turns a received attachment message into the media it describes. Returns false if the
     * message does not match its descriptor (then it is left alone).
     */
    static boolean applyIncoming(TLRPC.Message message, Descriptor d, long ownerUid, SpiderKeys.Key key, long dialogId) {
        TLRPC.MessageMedia media;
        if (d.hasFile()) {
            TLRPC.Document container = message.media == null ? null : message.media.document;
            if (!(message.media instanceof TLRPC.TL_messageMediaDocument) || container == null
                    || container.size != d.cipherSize || container.id == 0) {
                return false;
            }
            String marker = makeMarker(ownerUid, key, container.id, d);
            if (marker == null) {
                return false;
            }
            if (d.kind == KIND_PHOTO) {
                media = fakePhoto(container, d, marker);
            } else {
                media = fakeDocument(container, d, marker);
            }
            media.ttl_seconds = message.media.ttl_seconds;
            if (media.ttl_seconds != 0) {
                media.flags |= 4;
            }
            markers.put(container.id, marker);
            openedKeys.put(container.id, new FileKey(d.fileKey, d.plainSize, d.cipherSize, d.realSize));
        } else if (d.kind == KIND_GEO || d.kind == KIND_VENUE) {
            TLRPC.TL_geoPoint geo = new TLRPC.TL_geoPoint();
            geo.lat = d.lat;
            geo._long = d.lon;
            geo.access_hash = GEO_HASH;
            if (d.accuracy > 0) {
                geo.accuracy_radius = d.accuracy;
                geo.flags |= 1;
            }
            if (d.kind == KIND_VENUE) {
                TLRPC.TL_messageMediaVenue venue = new TLRPC.TL_messageMediaVenue();
                venue.geo = geo;
                venue.title = d.title;
                venue.address = d.address;
                venue.provider = d.provider;
                venue.venue_id = d.venueId;
                venue.venue_type = d.venueType;
                media = venue;
            } else {
                TLRPC.TL_messageMediaGeo point = new TLRPC.TL_messageMediaGeo();
                point.geo = geo;
                media = point;
            }
        } else {
            if (message.media != null && !(message.media instanceof TLRPC.TL_messageMediaEmpty) && !(message.media instanceof TLRPC.TL_messageMediaWebPage)) {
                return false;
            }
            TLRPC.TL_messageMediaContact contact = new TLRPC.TL_messageMediaContact();
            contact.phone_number = d.phone;
            contact.first_name = d.firstName;
            contact.last_name = d.lastName;
            contact.vcard = d.vcard;
            contact.user_id = d.userId;
            media = contact;
        }
        message.media = media;
        message.flags |= TLRPC.MESSAGE_FLAG_HAS_MEDIA;
        message.message = d.caption;
        message.entities = d.entities;
        if (d.entities.isEmpty()) {
            message.flags &= ~TLRPC.MESSAGE_FLAG_HAS_ENTITIES;
        } else {
            message.flags |= TLRPC.MESSAGE_FLAG_HAS_ENTITIES;
        }
        rememberMessage(ownerUid != 0 ? ownerUid : (key == null ? 0 : key.ownerUid), dialogId, message);
        return true;
    }

    private static TLRPC.TL_fileLocationToBeDeprecated location(long id, int localId) {
        TLRPC.TL_fileLocationToBeDeprecated l = new TLRPC.TL_fileLocationToBeDeprecated();
        l.volume_id = -id;
        l.local_id = localId;
        return l;
    }

    private static TLRPC.MessageMedia fakePhoto(TLRPC.Document container, Descriptor d, String marker) {
        TLRPC.TL_photo photo = new TLRPC.TL_photo();
        photo.id = container.id;
        photo.access_hash = container.access_hash;
        photo.file_reference = container.file_reference == null ? new byte[0] : container.file_reference;
        photo.date = container.date;
        photo.dc_id = container.dc_id;
        if (d.preview != null) {
            TLRPC.TL_photoStrippedSize stripped = new TLRPC.TL_photoStrippedSize();
            stripped.type = "i";
            stripped.bytes = d.preview;
            stripped.w = stripped.h = 50;
            stripped.location = location(photo.id, 'i');
            photo.sizes.add(stripped);
        }
        TLRPC.TL_photoSize full = new TLRPC.TL_photoSize();
        full.type = d.sizeType;
        full.w = d.w > 0 ? d.w : 1280;
        full.h = d.h > 0 ? d.h : 1280;
        full.size = (int) d.cipherSize;
        full.location = location(photo.id, d.sizeType.charAt(0));
        photo.sizes.add(full);
        TLRPC.TL_photoSizeEmpty mark = new TLRPC.TL_photoSizeEmpty();
        mark.type = marker;
        mark.location = location(photo.id, marker.charAt(0));
        photo.sizes.add(mark);

        TLRPC.TL_messageMediaPhoto media = new TLRPC.TL_messageMediaPhoto();
        media.photo = photo;
        media.flags |= 1;
        media.spoiler = (d.flags & FLAG_SPOILER) != 0;
        return media;
    }

    private static TLRPC.MessageMedia fakeDocument(TLRPC.Document container, Descriptor d, String marker) {
        TLRPC.TL_document doc = new TLRPC.TL_document();
        doc.id = container.id;
        doc.access_hash = container.access_hash;
        doc.file_reference = container.file_reference == null ? new byte[0] : container.file_reference;
        doc.date = container.date;
        doc.dc_id = container.dc_id;
        doc.size = d.cipherSize;
        doc.mime_type = d.mime;
        doc.attributes = d.attributes;
        TLRPC.TL_photoPathSize outline = SpiderStickers.outlineFrom(d.preview);
        if (outline != null) {
            doc.thumbs.add(outline);
        } else if (d.preview != null && !SpiderStickers.isOutline(d.preview)) {
            TLRPC.TL_photoStrippedSize stripped = new TLRPC.TL_photoStrippedSize();
            stripped.type = "i";
            stripped.bytes = d.preview;
            stripped.w = stripped.h = 50;
            stripped.location = location(doc.id, 1000 + 'i');
            doc.thumbs.add(stripped);
        }
        TLRPC.TL_photoSizeEmpty mark = new TLRPC.TL_photoSizeEmpty();
        mark.type = marker;
        mark.location = location(doc.id, 1000 + marker.charAt(0));
        doc.thumbs.add(mark);
        doc.flags |= 1;
        SpiderStickers.mark(doc, d.sticker);
        SpiderParts.mark(doc, d.part);

        TLRPC.TL_messageMediaDocument media = new TLRPC.TL_messageMediaDocument();
        media.document = doc;
        media.flags |= 1;
        media.spoiler = (d.flags & FLAG_SPOILER) != 0;
        boolean round = false;
        boolean video = false;
        boolean voice = false;
        boolean animated = false;
        for (TLRPC.DocumentAttribute a : d.attributes) {
            if (a instanceof TLRPC.TL_documentAttributeVideo) {
                video = true;
                round = a.round_message;
            } else if (a instanceof TLRPC.TL_documentAttributeAudio) {
                voice = a.voice;
            } else if (a instanceof TLRPC.TL_documentAttributeAnimated) {
                animated = true;
            }
        }
        media.round = round;
        media.voice = voice;
        media.video = video && !round && !animated;
        return media;
    }

    /** The descriptor of a decrypted attachment, to re-seal it (caption edits, sending it again). */
    static Descriptor fromMedia(TLRPC.MessageMedia media) {
        if (media instanceof TLRPC.TL_messageMediaPhoto && media.photo != null) {
            FileKey key = forPhoto(media.photo);
            if (key == null || !key.usable()) {
                return null;
            }
            Descriptor d = new Descriptor();
            d.kind = KIND_PHOTO;
            d.fileKey = key.key;
            d.plainSize = key.plainSize;
            d.cipherSize = key.cipherSize;
            d.realSize = key.realSize;
            for (TLRPC.PhotoSize s : media.photo.sizes) {
                if (s instanceof TLRPC.TL_photoStrippedSize) {
                    d.preview = s.bytes;
                } else if (!(s instanceof TLRPC.TL_photoSizeEmpty) && s.type != null && s.type.length() == 1 && s.w * s.h >= d.w * d.h) {
                    d.w = s.w;
                    d.h = s.h;
                    d.sizeType = s.type;
                }
            }
            if (media.spoiler) {
                d.flags |= FLAG_SPOILER;
            }
            return d;
        } else if (media instanceof TLRPC.TL_messageMediaDocument && media.document != null) {
            FileKey key = forDocument(media.document);
            if (key == null || !key.usable()) {
                return null;
            }
            Descriptor d = new Descriptor();
            d.kind = KIND_DOCUMENT;
            d.fileKey = key.key;
            d.plainSize = key.plainSize;
            d.cipherSize = key.cipherSize;
            d.realSize = key.realSize;
            d.mime = media.document.mime_type;
            d.attributes = cleanAttributes(media.document.attributes);
            for (TLRPC.PhotoSize s : media.document.thumbs) {
                if (s instanceof TLRPC.TL_photoStrippedSize) {
                    d.preview = s.bytes;
                }
            }
            if (d.preview == null) {
                d.preview = SpiderStickers.previewOf(media.document);
            }
            d.sticker = SpiderStickers.infoOf(media.document);
            d.part = SpiderParts.of(media.document);
            if (media.spoiler) {
                d.flags |= FLAG_SPOILER;
            }
            return d;
        }
        return null;
    }

    // ---- registry for caption edits -------------------------------------------------------------

    /** Encrypted attachments by message ("ownerUid:dialog:id"), so a caption edit re-seals the whole descriptor. */
    private static final ConcurrentHashMap<String, TLRPC.Message> messages = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<Long, TLRPC.MessageMedia> mediaById = new ConcurrentHashMap<>();
    /** Maps "ownerUid:docOrPhotoId" -> archive wireIdHex so decrypted cache files are indexed for A4 backup. */
    private static final ConcurrentHashMap<String, String> docToWireHex = new ConcurrentHashMap<>();
    private static final int MAX_REMEMBERED = 20000;

    static void forgetAccount(long ownerUid) {
        if (ownerUid == 0) {
            return;
        }
        // Flush cached decrypted file keys so a logged-out account's keys cannot stay usable in RAM.
        openedKeys.clear();
        SpiderStickers.forgetAccount();
        String prefix = ownerUid + ":";
        for (String k : messages.keySet()) {
            if (k.startsWith(prefix)) {
                messages.remove(k);
            }
        }
        for (String k : docToWireHex.keySet()) {
            if (k.startsWith(prefix)) {
                docToWireHex.remove(k);
            }
        }
    }

    /** Associates a message's document/photo id with its archive wireHex and records any already-present local file. */
    static void rememberWireForMessage(int account, long ownerUid, TLRPC.Message message, String wireHex) {
        if (ownerUid == 0 || message == null || TextUtils.isEmpty(wireHex)) {
            return;
        }
        if (message.media != null) {
            long id = message.media.photo != null ? message.media.photo.id
                    : (message.media.document != null ? message.media.document.id : 0);
            if (id != 0) {
                if (docToWireHex.size() > MAX_REMEMBERED) {
                    docToWireHex.clear();
                }
                docToWireHex.put(ownerUid + ":" + id, wireHex);
            }
        }
        if (!TextUtils.isEmpty(message.attachPath)) {
            File f = new File(message.attachPath);
            if (f.isFile() && f.length() > 0) {
                SpiderArchive.rememberMediaPath(ownerUid, wireHex, f.getAbsolutePath());
                return;
            }
        }
        try {
            File cached = FileLoader.getInstance(account).getPathToMessage(message);
            if (cached != null && cached.isFile() && cached.length() > 0) {
                SpiderArchive.rememberMediaPath(ownerUid, wireHex, cached.getAbsolutePath());
            }
        } catch (Throwable ignore) {
        }
    }

    /** FileLoadOperation hook: after decrypting an encrypted attachment to disk, index it for A4 backup. */
    public static void onDecryptedFile(int account, long documentId, File finalFile) {
        if (documentId == 0 || finalFile == null) {
            return;
        }
        long ownerUid = SpiderKeys.uidOf(account);
        if (ownerUid == 0) {
            return;
        }
        String wireHex = docToWireHex.get(ownerUid + ":" + documentId);
        if (wireHex != null && finalFile.isFile() && finalFile.length() > 0) {
            SpiderArchive.rememberMediaPath(ownerUid, wireHex, finalFile.getAbsolutePath());
        }
    }

    /** Looks up an already-decrypted cached file for a remembered encrypted message. */
    static File findCachedMediaForMessage(int account, long ownerUid, long dialogId, int msgId) {
        if (ownerUid == 0 || dialogId == 0 || msgId <= 0) {
            return null;
        }
        TLRPC.Message msg = messages.get(ownerUid + ":" + dialogId + ":" + msgId);
        if (msg == null) {
            msg = messages.get(dialogId + ":" + msgId);
        }
        if (msg == null) {
            return null;
        }
        if (!TextUtils.isEmpty(msg.attachPath)) {
            File ap = new File(msg.attachPath);
            if (ap.isFile() && ap.length() > 0) {
                return ap;
            }
        }
        try {
            File cached = FileLoader.getInstance(account).getPathToMessage(msg);
            if (cached != null && cached.isFile() && cached.length() > 0) {
                return cached;
            }
        } catch (Throwable ignore) {
        }
        return null;
    }

    /** Builds a local-file TLRPC.MessageMedia (id=0, paired with message.attachPath) for a backup-restored file. */
    static TLRPC.MessageMedia restoredLocalMedia(Descriptor d, File localFile, int date) {
        if (d == null || localFile == null || !localFile.isFile()) {
            return null;
        }
        if (d.kind == KIND_PHOTO) {
            TLRPC.TL_photo photo = new TLRPC.TL_photo();
            photo.id = 0;
            photo.access_hash = 0;
            photo.file_reference = new byte[0];
            photo.date = date;
            photo.dc_id = 0;
            if (d.preview != null) {
                TLRPC.TL_photoStrippedSize stripped = new TLRPC.TL_photoStrippedSize();
                stripped.type = "i";
                stripped.bytes = d.preview;
                stripped.w = stripped.h = 50;
                stripped.location = new TLRPC.TL_fileLocationUnavailable();
                photo.sizes.add(stripped);
            }
            TLRPC.TL_photoSize full = new TLRPC.TL_photoSize();
            full.type = TextUtils.isEmpty(d.sizeType) ? "y" : d.sizeType;
            full.w = d.w > 0 ? d.w : 1280;
            full.h = d.h > 0 ? d.h : 1280;
            full.size = (int) Math.min(Integer.MAX_VALUE, localFile.length());
            full.location = new TLRPC.TL_fileLocationUnavailable();
            photo.sizes.add(full);

            TLRPC.TL_messageMediaPhoto media = new TLRPC.TL_messageMediaPhoto();
            media.photo = photo;
            media.flags |= 1;
            media.spoiler = (d.flags & FLAG_SPOILER) != 0;
            return media;
        }
        TLRPC.TL_document doc = new TLRPC.TL_document();
        doc.id = 0;
        doc.access_hash = 0;
        doc.file_reference = new byte[0];
        doc.date = date;
        doc.dc_id = 0;
        doc.size = localFile.length();
        doc.mime_type = TextUtils.isEmpty(d.mime) ? "application/octet-stream" : d.mime;
        doc.attributes = d.attributes == null ? new ArrayList<>() : new ArrayList<>(d.attributes);
        if (d.preview != null && !SpiderStickers.isOutline(d.preview)) {
            TLRPC.TL_photoStrippedSize stripped = new TLRPC.TL_photoStrippedSize();
            stripped.type = "i";
            stripped.bytes = d.preview;
            stripped.w = stripped.h = 50;
            stripped.location = new TLRPC.TL_fileLocationUnavailable();
            doc.thumbs.add(stripped);
            doc.flags |= 1;
        }
        TLRPC.TL_messageMediaDocument media = new TLRPC.TL_messageMediaDocument();
        media.document = doc;
        media.flags |= 1;
        media.spoiler = (d.flags & FLAG_SPOILER) != 0;
        boolean round = false;
        boolean video = false;
        boolean voice = false;
        boolean animated = false;
        for (TLRPC.DocumentAttribute a : doc.attributes) {
            if (a instanceof TLRPC.TL_documentAttributeVideo) {
                video = true;
                round = a.round_message;
            } else if (a instanceof TLRPC.TL_documentAttributeAudio) {
                voice = a.voice;
            } else if (a instanceof TLRPC.TL_documentAttributeAnimated) {
                animated = true;
            }
        }
        media.round = round;
        media.voice = voice;
        media.video = video && !round && !animated;
        return media;
    }

    static void rememberMessage(long ownerUid, long dialogId, TLRPC.Message message) {
        if (message == null || message.id == 0 || !isEncrypted(message.media)) {
            return;
        }
        long id = message.media.photo != null ? message.media.photo.id : message.media.document.id;
        if (messages.size() > MAX_REMEMBERED) {
            messages.clear();
        }
        if (mediaById.size() > MAX_REMEMBERED) {
            mediaById.clear();
        }
        String key = ownerUid == 0 ? (dialogId + ":" + message.id) : (ownerUid + ":" + dialogId + ":" + message.id);
        messages.put(key, message);
        mediaById.put(id, message.media);
    }

    /** Called with every message read from the network or the database. */
    static void onMessageRead(long ownerUid, long dialogId, TLRPC.Message message) {
        if (message != null && message.media != null && (message.media.photo != null || message.media.document != null)) {
            rememberMessage(ownerUid, dialogId, message);
        }
    }

    /** The descriptor (with its current caption) of an encrypted attachment message, or null. */
    static Descriptor forEdit(long ownerUid, long dialogId, int messageId) {
        TLRPC.Message message = ownerUid == 0 ? null : messages.get(ownerUid + ":" + dialogId + ":" + messageId);
        if (message == null) {
            message = messages.get(dialogId + ":" + messageId);
        }
        if (message == null) {
            return null;
        }
        Descriptor d = fromMedia(message.media);
        if (d != null) {
            d.caption = message.message == null ? "" : message.message;
            d.entities = message.entities == null ? new ArrayList<>() : new ArrayList<>(message.entities);
        }
        return d;
    }

    /** The descriptor of a decrypted attachment by its id, to send it again without uploading. */
    static Descriptor forKnownMedia(long id) {
        TLRPC.MessageMedia media = mediaById.get(id);
        return media == null ? null : fromMedia(media);
    }

    public static void noteEdit(MessageObject messageObject) {
        if (messageObject != null && messageObject.messageOwner != null) {
            rememberMessage(SpiderKeys.uidOf(messageObject.currentAccount), messageObject.getDialogId(), messageObject.messageOwner);
            Spidergram.noteEdit(messageObject);
        }
    }

    // ---- outgoing: uploads ----------------------------------------------------------------------

    private static final ConcurrentHashMap<String, Long> uploadMarks = new ConcurrentHashMap<>();

    /** Of these: whether all the chats a file goes to can read files that were compressed first. */
    private static final ConcurrentHashMap<String, Boolean> packMarks = new ConcurrentHashMap<>();

    /** The next upload of this path goes to this encrypted chat. */
    public static void markUpload(int account, String path, long dialogId) {
        if (!TextUtils.isEmpty(path)) {
            if (!SpiderParts.isNote(path) && SpiderCaps.canPack(SpiderKeys.uidOf(account), dialogId)) {
                packMarks.putIfAbsent(path, true);
            } else {
                packMarks.put(path, false);
            }
            markUpload(path);
        }
    }

    private static void markUpload(String path) {
        uploadMarks.put(path, System.currentTimeMillis());
    }

    /** FileUploadOperation: may the file be compressed? Asked before that and once more after it: one upload serves several chats. */
    public static boolean mayPack(String path, boolean last) {
        Boolean mark = path == null ? null : packMarks.get(path);
        if (mark != null && (last || !mark)) {
            packMarks.remove(path);
        }
        return mark != null && mark;
    }

    /** A compressed copy of a file that is about to be encrypted, or null if it would save too little. Takes a while. */
    public static File pack(File file) {
        try {
            // The app's own folder, where other apps cannot look.
            File dir = new File(ApplicationLoader.applicationContext.getCacheDir(), "spiderpack");
            //noinspection ResultOfMethodCallIgnored
            dir.mkdirs();
            File[] old = dir.listFiles();
            for (int i = 0; old != null && i < old.length; i++) {
                if (System.currentTimeMillis() - old[i].lastModified() > 2 * UPLOAD_MARK_MS) {
                    //noinspection ResultOfMethodCallIgnored
                    old[i].delete(); // left by an upload that was never finished
                }
            }
            File packed = new File(dir, SpiderControl.toHex(SpiderCrypto.randomBytes(8)));
            return SpiderFile.pack(file, packed) ? packed : null;
        } catch (Throwable e) {
            FileLog.e(e);
            return null;
        }
    }

    /** Uploads that belong to encrypted messages forwarded into chats without encryption. */
    private static final ConcurrentHashMap<String, Boolean> forwardUploads = new ConcurrentHashMap<>();

    /** The next upload of this path is encrypted although its chat has no encryption: it is part of a sealed forward. */
    public static void markForwardUpload(String path) {
        if (!TextUtils.isEmpty(path)) {
            forwardUploads.put(path, true);
            packMarks.put(path, false);
            markUpload(path);
        }
    }

    public static boolean takeUploadMark(String path) {
        if (TextUtils.isEmpty(path)) {
            return false;
        }
        Long time = uploadMarks.remove(path);
        return time != null && System.currentTimeMillis() - time < UPLOAD_MARK_MS;
    }

    /** What is known about an encrypted upload until its message is sent. */
    static final class Sent {
        final byte[] key;
        final long plainSize;
        final long cipherSize;
        volatile int kind;
        volatile int w;
        volatile int h;
        volatile String sizeType = "y";
        volatile String mime;
        volatile ArrayList<TLRPC.DocumentAttribute> attributes;
        volatile byte[] preview;
        volatile SpiderStickers.Info sticker;
        volatile SpiderParts.Part part;
        volatile boolean spoiler;
        volatile boolean described;
        final long created = System.currentTimeMillis();
        /** The size of a file that was deflated first, else -1. */
        volatile long realSize = -1;
        /** The file that was encrypted (a copy for the backup channel is made from it). */
        volatile File source;
        /** The source is a deflated copy of ours: to be deleted when it is of no more use. */
        volatile boolean sourceIsCopy;
        /** Hex id of the object in the backup channel's storage, if it went there instead of Telegram. */
        volatile String relayObject;
        /** It belongs to an encrypted message forwarded into a chat without encryption (see SpiderForward). */
        volatile boolean forward;

        Sent(byte[] key, long plainSize, long cipherSize) {
            this.key = key;
            this.plainSize = plainSize;
            this.cipherSize = cipherSize;
        }

        void dropSource() {
            File f = source;
            source = null;
            if (sourceIsCopy && f != null) {
                //noinspection ResultOfMethodCallIgnored
                f.delete();
            }
        }

        void fillFrom(TLRPC.InputMedia media) {
            if (media instanceof TLRPC.TL_inputMediaUploadedPhoto) {
                kind = KIND_PHOTO;
            } else if (media instanceof TLRPC.TL_inputMediaUploadedDocument) {
                kind = KIND_DOCUMENT;
                mime = media.mime_type;
                attributes = cleanAttributes(media.attributes);
            }
            spoiler = media.spoiler;
        }

        Descriptor descriptor() {
            Descriptor d = new Descriptor();
            d.kind = kind;
            d.fileKey = key;
            d.plainSize = plainSize;
            d.cipherSize = cipherSize;
            d.realSize = realSize;
            d.w = w;
            d.h = h;
            d.sizeType = sizeType;
            d.mime = mime == null ? "application/octet-stream" : mime;
            d.attributes = attributes == null ? new ArrayList<>() : attributes;
            d.preview = preview;
            d.sticker = sticker;
            d.part = part;
            d.flags = spoiler ? FLAG_SPOILER : 0;
            return d;
        }
    }

    private static final ConcurrentHashMap<Long, Sent> sentByFile = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<Long, Sent> sentByDocument = new ConcurrentHashMap<>();

    /**
     * Called by the upload when the last part of an encrypted file is on the server. path is the file,
     * packed its deflated copy if that was encrypted (it belongs to this class from here on) and size the
     * file's own size, relayObject the object in the backup channel's storage it went to instead of
     * Telegram (null if it went to Telegram).
     */
    public static void onUploaded(long fileId, byte[] key, long plainSize, long cipherSize, String path, File packed, long size, String relayObject) {
        Sent sent = new Sent(key.clone(), plainSize, cipherSize);
        sent.relayObject = relayObject;
        sent.forward = path != null && forwardUploads.remove(path) != null;
        if (packed != null) {
            sent.realSize = size;
            sent.sourceIsCopy = true;
            sent.source = packed;
        } else if (path != null && !SpiderParts.isNote(path)) {
            sent.source = new File(path); // a piece of a large file has no copy in the mailbox
        }
        if (relayObject != null) {
            sent.dropSource(); // it is there already
        }
        sentByFile.put(fileId, sent);
        long now = System.currentTimeMillis();
        for (Iterator<Map.Entry<Long, Sent>> it = sentByFile.entrySet().iterator(); it.hasNext(); ) {
            Sent old = it.next().getValue();
            if (now - old.created > SOURCE_MS && old.sourceIsCopy) {
                old.dropSource(); // its message has been sent by now
            }
            if (now - old.created > 2 * UPLOAD_MARK_MS) {
                it.remove();
            }
        }
    }

    static Sent sentForFile(TLRPC.InputFile file) {
        return file == null ? null : sentByFile.get(file.id);
    }

    static Sent sentForDocument(long id) {
        return sentByDocument.get(id);
    }

    /** Albums upload each file with messages.uploadMedia first; remember which document it became. */
    public static void onUploadMediaResult(TLRPC.InputMedia uploaded, TLRPC.MessageMedia result) {
        if (uploaded == null || result == null || result.document == null) {
            return;
        }
        Sent s = sentForFile(uploaded.file);
        if (s != null) {
            sentByDocument.put(result.document.id, s);
        }
    }

    /** Whether messages.uploadMedia returned the encrypted container for this upload. */
    public static boolean isContainerResult(TLRPC.InputMedia uploaded, TLRPC.MessageMedia result) {
        return uploaded != null && result instanceof TLRPC.TL_messageMediaDocument && result.document != null
                && sentForFile(uploaded.file) != null;
    }

    /**
     * Adds what only the local message knows (photo size, blurred preview) to the uploads of a
     * request that is about to be sent. Runs on the UI thread, so it only reads small thumbnails.
     */
    public static void describeLocal(TLObject request, MessageObject single, ArrayList<MessageObject> multi) {
        try {
            if (single != null && single.messageOwner != null && single.messageOwner.random_id != 0) {
                Spidergram.noteTopic(single.currentAccount, single.getDialogId(), single.messageOwner.random_id, single.getTopicId());
            }
            if (multi != null) {
                for (int i = 0; i < multi.size(); i++) {
                    MessageObject m = multi.get(i);
                    if (m != null && m.messageOwner != null && m.messageOwner.random_id != 0) {
                        Spidergram.noteTopic(m.currentAccount, m.getDialogId(), m.messageOwner.random_id, m.getTopicId());
                    }
                }
            }
            if (request instanceof TLRPC.TL_messages_sendMedia) {
                describe(((TLRPC.TL_messages_sendMedia) request).media, single);
            } else if (request instanceof TLRPC.TL_messages_editMessage) {
                describe(((TLRPC.TL_messages_editMessage) request).media, single);
            } else if (request instanceof TLRPC.TL_messages_sendMultiMedia && multi != null) {
                ArrayList<TLRPC.TL_inputSingleMedia> items = ((TLRPC.TL_messages_sendMultiMedia) request).multi_media;
                for (int i = 0; i < items.size() && i < multi.size(); i++) {
                    describe(items.get(i).media, multi.get(i));
                }
            }
        } catch (Throwable e) {
            FileLog.e(e);
        }
    }

    private static void describe(TLRPC.InputMedia media, MessageObject local) {
        if (media == null || local == null || local.messageOwner == null) {
            return;
        }
        Sent s = null;
        if (media.file != null) {
            s = sentForFile(media.file);
            if (s != null) {
                s.fillFrom(media);
            }
        } else if (media instanceof TLRPC.TL_inputMediaDocument && ((TLRPC.TL_inputMediaDocument) media).id != null) {
            s = sentForDocument(((TLRPC.TL_inputMediaDocument) media).id.id);
        } else if (media instanceof TLRPC.TL_inputMediaPhoto && ((TLRPC.TL_inputMediaPhoto) media).id != null) {
            s = sentForDocument(((TLRPC.TL_inputMediaPhoto) media).id.id);
        }
        if (s == null || s.described) {
            return;
        }
        TLRPC.MessageMedia m = MessageObject.getMedia(local.messageOwner);
        int account = local.currentAccount;
        if (m instanceof TLRPC.TL_messageMediaPhoto && m.photo != null) {
            TLRPC.PhotoSize big = null;
            TLRPC.PhotoSize small = null;
            for (TLRPC.PhotoSize size : m.photo.sizes) {
                if (size instanceof TLRPC.TL_photoStrippedSize) {
                    s.preview = size.bytes;
                } else if (!(size instanceof TLRPC.TL_photoSizeEmpty) && !(size instanceof TLRPC.TL_photoPathSize)) {
                    if (big == null || size.w * size.h > big.w * big.h) {
                        big = size;
                    }
                    if (small == null || size.w * size.h < small.w * small.h) {
                        small = size;
                    }
                }
            }
            if (big != null) {
                s.w = big.w;
                s.h = big.h;
                if (big.type != null && big.type.length() == 1) {
                    s.sizeType = big.type;
                }
            }
            if (s.preview == null && small != null) {
                s.preview = previewFromFile(FileLoader.getInstance(account).getPathToAttach(small, true));
            }
            if (s.preview == null && !TextUtils.isEmpty(local.messageOwner.attachPath)) {
                s.preview = previewFromFile(new File(local.messageOwner.attachPath));
            }
        } else if (m != null && m.document != null) {
            TLRPC.Document doc = m.document;
            s.part = SpiderParts.of(doc);
            boolean sticker = MessageObject.isStickerDocument(doc) || MessageObject.isAnimatedStickerDocument(doc, true) || MessageObject.isVideoStickerDocument(doc);
            if (sticker) {
                s.preview = SpiderStickers.previewOf(doc);
                s.sticker = SpiderStickers.infoOf(doc);
            } else if (!MessageObject.isVoiceDocument(doc)) {
                for (TLRPC.PhotoSize size : doc.thumbs) {
                    if (size instanceof TLRPC.TL_photoStrippedSize) {
                        s.preview = size.bytes;
                        break;
                    }
                }
                if (s.preview == null) {
                    for (TLRPC.PhotoSize size : doc.thumbs) {
                        if (size instanceof TLRPC.TL_photoSize || size instanceof TLRPC.TL_photoCachedSize || size instanceof TLRPC.TL_photoSizeProgressive) {
                            if (size.bytes != null && size.bytes.length > 0) {
                                s.preview = previewFromBytes(size.bytes);
                            } else {
                                s.preview = previewFromFile(FileLoader.getInstance(account).getPathToAttach(size, true));
                            }
                            if (s.preview != null) {
                                break;
                            }
                        }
                    }
                }
            }
        }
        s.described = true;
    }

    private static byte[] previewFromFile(File file) {
        if (file == null || !file.exists() || file.length() > 20 * 1024 * 1024) {
            return null;
        }
        try {
            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            BitmapFactory.decodeFile(file.getAbsolutePath(), bounds);
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
                return null;
            }
            BitmapFactory.Options options = new BitmapFactory.Options();
            int sample = 1;
            while (Math.min(bounds.outWidth, bounds.outHeight) / (sample * 2) >= SpiderThumb.MAX_SIDE * 2) {
                sample *= 2;
            }
            options.inSampleSize = sample;
            return previewFromBitmap(BitmapFactory.decodeFile(file.getAbsolutePath(), options));
        } catch (Throwable e) {
            FileLog.e(e);
            return null;
        }
    }

    private static byte[] previewFromBytes(byte[] bytes) {
        try {
            return previewFromBitmap(BitmapFactory.decodeByteArray(bytes, 0, bytes.length));
        } catch (Throwable e) {
            return null;
        }
    }

    private static byte[] previewFromBitmap(Bitmap bitmap) {
        if (bitmap == null) {
            return null;
        }
        try {
            int[] size = SpiderThumb.previewSize(bitmap.getWidth(), bitmap.getHeight());
            Bitmap small = Bitmap.createScaledBitmap(bitmap, size[0], size[1], true);
            int[] pixels = new int[size[0] * size[1]];
            small.getPixels(pixels, 0, size[0], 0, 0, size[0], size[1]);
            if (small != bitmap) {
                small.recycle();
            }
            return SpiderThumb.encode(pixels, size[0], size[1]);
        } finally {
            bitmap.recycle();
        }
    }

    // ---- outgoing: stickers, GIFs and other files that are already on the server ----------------

    /**
     * A sticker or GIF from the panels is normally sent as a reference to the server's copy, which
     * tells the server exactly what was sent. For an encrypted chat it is re-uploaded encrypted
     * from the local cache instead, like secret chats do.
     */
    /**
     * Spidergram's part of SendMessagesHelper.sendMessage. Returns true if it took the message
     * over (refused it, or sends it again once the file is ready to be encrypted).
     */
    public static boolean beforeSend(int account, SendMessagesHelper.SendMessageParams params) {
        if (params == null || params.retryMessageObject != null || !Spidergram.isEncrypted(account, params.peer, topicOf(params))) {
            return false; // no key here, or this topic's lock is open: Telegram sends it as usual
        }
        if (SpiderOpenly.isBuilding(params.peer)) {
            return false; // the user agreed to send it readable
        }
        // Covers and live photos are made by the server from the file in the clear: not here.
        params.cover = null;
        params.isLivePhoto = false;
        if (params.location instanceof TLRPC.TL_messageMediaGeoLive) {
            SpiderOpenly.offer(account, params.peer, "live_location", () -> SendMessagesHelper.getInstance(account).sendMessage(params));
            return true;
        }
        if (params.location != null && params.location.geo != null) {
            params.location.geo.access_hash = GEO_HASH; // no map preview of it from Telegram's servers
        }
        if (needsReupload(params.document)) {
            sendReuploaded(account, params);
            return true;
        }
        return false;
    }

    /** A file already on the server in the clear (sticker, GIF...) that must go up again, encrypted. */
    private static boolean needsReupload(TLRPC.TL_document document) {
        return document != null && document.access_hash != 0 && document.id != 0 && !isEncrypted(document);
    }

    /** The forum topic a message being sent goes to (0 if unknown: the chat's own lock state then). */
    private static long topicOf(SendMessagesHelper.SendMessageParams params) {
        return topicOf(params.replyToMsg, params.replyToTopMsg);
    }

    static long topicOf(MessageObject replyToMsg, MessageObject replyToTopMsg) {
        if (replyToTopMsg != null) {
            return replyToTopMsg.getId();
        }
        if (replyToMsg != null) {
            return replyToMsg.isTopicMainMessage ? replyToMsg.getId() : replyToMsg.getTopicId();
        }
        return 0;
    }

    private static final int DOWNLOAD_TIMEOUT_MS = 60_000;

    /** Sends the params again with a local, encrypted copy of params.document (downloads it first if needed). */
    public static void sendReuploaded(int account, SendMessagesHelper.SendMessageParams params) {
        TLRPC.TL_document original = params.document;
        File source = cachedFile(account, original);
        if (source != null) {
            sendCopy(account, params, original, source);
            return;
        }
        final String name = FileLoader.getAttachFileName(original);
        final NotificationCenter center = NotificationCenter.getInstance(account);
        final boolean[] done = new boolean[1];
        final NotificationCenter.NotificationCenterDelegate[] observer = new NotificationCenter.NotificationCenterDelegate[1];
        final Runnable[] timeout = new Runnable[1];
        observer[0] = (id, acc, args) -> {
            if (done[0] || args.length == 0 || !name.equals(args[0])) {
                return;
            }
            done[0] = true;
            center.removeObserver(observer[0], NotificationCenter.fileLoaded);
            center.removeObserver(observer[0], NotificationCenter.fileLoadFailed);
            AndroidUtilities.cancelRunOnUIThread(timeout[0]);
            File file = id == NotificationCenter.fileLoaded ? cachedFile(account, original) : null;
            if (file != null) {
                sendCopy(account, params, original, file);
            } else {
                Spidergram.toast(SpiderStrings.REUPLOAD_FAILED);
            }
        };
        timeout[0] = () -> {
            if (!done[0]) {
                done[0] = true;
                center.removeObserver(observer[0], NotificationCenter.fileLoaded);
                center.removeObserver(observer[0], NotificationCenter.fileLoadFailed);
                Spidergram.toast(SpiderStrings.REUPLOAD_FAILED);
            }
        };
        center.addObserver(observer[0], NotificationCenter.fileLoaded);
        center.addObserver(observer[0], NotificationCenter.fileLoadFailed);
        AndroidUtilities.runOnUIThread(timeout[0], DOWNLOAD_TIMEOUT_MS);
        FileLoader.getInstance(account).loadFile(original, params.parentObject, FileLoader.PRIORITY_HIGH, 1);
    }

    private static File cachedFile(int account, TLRPC.Document document) {
        SpiderGifs.restore(account, document); // the only copy of a GIF may be the one kept on this phone
        FileLoader loader = FileLoader.getInstance(account);
        File[] candidates = {loader.getPathToAttach(document, true), loader.getPathToAttach(document, false)};
        for (File f : candidates) {
            if (f != null && f.exists() && f.length() > 0) {
                return f;
            }
        }
        return null;
    }

    private static void sendCopy(int account, SendMessagesHelper.SendMessageParams params, TLRPC.TL_document original, File source) {
        sendCopy(account, params, original, source, 15);
    }

    /** SendMessagesHelper: only a picture that is a file of its own is uploaded as the thumb of a document. */
    public static boolean isThumbFile(TLRPC.PhotoSize size) {
        return !(size instanceof TLRPC.TL_photoStrippedSize) && !(size instanceof TLRPC.TL_photoPathSize) && !SpiderStickers.isMarker(size) && !SpiderParts.isMark(size);
    }

    private static void sendCopy(int account, SendMessagesHelper.SendMessageParams params, TLRPC.TL_document original, File source, int waits) {
        if (waits > 0 && SpiderStickers.effectIsComing(account, original)) {
            // The panel has just shown it: its big animation will be here in a moment.
            Utilities.globalQueue.postRunnable(() -> sendCopy(account, params, original, source, waits - 1), 100);
            return;
        }
        Utilities.globalQueue.postRunnable(() -> {
            File copy = null;
            try {
                String ext = FileLoader.getAttachFileName(original);
                int dot = ext.lastIndexOf('.');
                ext = dot >= 0 ? ext.substring(dot) : "";
                copy = new File(FileLoader.getDirectory(FileLoader.MEDIA_DIR_CACHE), "spider_" + Utilities.random.nextLong() + ext);
                TLRPC.TL_document local = new TLRPC.TL_document();
                local.id = 0;
                local.access_hash = 0;
                local.dc_id = 0;
                local.date = ConnectionsManager.getInstance(account).getCurrentTime();
                local.file_reference = new byte[0];
                local.mime_type = original.mime_type;
                local.attributes = copyAttributes(original.attributes);
                if (!SpiderStickers.copy(original, source, copy, local, true)) {
                    try (InputStream in = new FileInputStream(source);
                         OutputStream out = new FileOutputStream(copy)) {
                        byte[] buf = new byte[64 * 1024];
                        int n;
                        while ((n = in.read(buf)) > 0) {
                            out.write(buf, 0, n);
                        }
                    }
                    local.size = copy.length();
                }
                for (TLRPC.PhotoSize size : original.thumbs) {
                    if (size instanceof TLRPC.TL_photoStrippedSize && size.bytes != null) {
                        TLRPC.TL_photoStrippedSize stripped = new TLRPC.TL_photoStrippedSize();
                        stripped.type = size.type;
                        stripped.bytes = size.bytes;
                        stripped.w = size.w;
                        stripped.h = size.h;
                        stripped.location = size.location;
                        local.thumbs.add(stripped);
                    }
                }
                if (!local.thumbs.isEmpty()) {
                    local.flags |= 1;
                }
                final String path = copy.getAbsolutePath();
                AndroidUtilities.runOnUIThread(() -> {
                    params.document = local;
                    params.path = path;
                    params.videoEditedInfo = null;
                    params.cover = null;
                    SendMessagesHelper.getInstance(account).sendMessage(params);
                });
            } catch (Throwable e) {
                FileLog.e(e);
                if (copy != null) {
                    //noinspection ResultOfMethodCallIgnored
                    copy.delete();
                }
                Spidergram.toast(SpiderStrings.REUPLOAD_FAILED);
            }
        });
    }

    static ArrayList<TLRPC.DocumentAttribute> copyAttributes(ArrayList<TLRPC.DocumentAttribute> attributes) {
        ArrayList<TLRPC.DocumentAttribute> out = new ArrayList<>();
        if (attributes == null) {
            return out;
        }
        for (TLRPC.DocumentAttribute a : attributes) {
            try {
                SerializedData data = new SerializedData(a.getObjectSize());
                a.serializeToStream(data);
                SerializedData in = new SerializedData(data.toByteArray());
                TLRPC.DocumentAttribute copy = TLRPC.DocumentAttribute.TLdeserialize(in, in.readInt32(true), true);
                data.cleanup();
                in.cleanup();
                if (copy != null) {
                    out.add(copy);
                }
            } catch (Throwable e) {
                FileLog.e(e);
            }
        }
        return out;
    }

    static int selectedAccount() {
        return UserConfig.selectedAccount;
    }
}
