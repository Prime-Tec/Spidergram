/*
 * Spidergram: end-to-end encryption for chosen Telegram group chats.
 * Licensed under GNU GPL v. 2 or later, like the rest of this source tree.
 */

package org.telegram.messenger.spidergram;

import android.content.Context;
import android.content.SharedPreferences;

import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.DownloadController;
import org.telegram.messenger.FileLoader;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.ImageLocation;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.SvgHelper;
import org.telegram.messenger.Utilities;
import org.telegram.tgnet.TLRPC;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.concurrent.ConcurrentHashMap;
import java.util.zip.CRC32;
import java.util.zip.Deflater;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/**
 * Stickers in encrypted chats. A sticker goes there as an encrypted file like any other
 * ({@link SpiderMedia}), so what Telegram keeps next to a sticker has to travel with it:
 *
 * <ul>
 * <li>its outline, drawn while the file is on its way (in the place of the blurred preview);</li>
 * <li>the big animation of a Premium sticker. It sits in the header of the sticker's own gzip file,
 * a part that every program skips: builds before spider.34 show the sticker without it;</li>
 * <li>which sticker it is ({@link Info}, inside the encrypted caption). A phone that has the same
 * file already, from its own panel, an ordinary chat or an earlier message, shows it at once.</li>
 * </ul>
 *
 * Telegram is never asked for the big animation of a sticker that is being sent: that would tell it
 * which one it is. The animations are fetched while the panel shows the stickers, all of them alike.
 */
public final class SpiderStickers {

    static final String MARKER_PREFIX = "spdr2:";
    /** The first byte of {@link SpiderMedia.Descriptor#preview} if it is an outline and not a blurred picture. */
    static final byte OUTLINE = 2;

    private static final String TGS = "application/x-tgsticker";
    private static final int HASH_BYTES = 16;
    /** An animation, unpacked: what Telegram's own loader accepts. */
    private static final int MAX_ANIMATION = 2 * 1024 * 1024;
    private static final int MAX_PACKED_EFFECT = 1024 * 1024;
    private static final int EFFECT_LOCAL_ID = 1000 + 'f';
    private static final int MAX_KNOWN = 400;
    private static final long ASK_AGAIN_MS = 60_000;

    private SpiderStickers() {
    }

    // ---- which sticker it is ----------------------------------------------------------------------

    static final class Info {
        /** Of the animation or picture itself, not of the way it is packed. */
        byte[] hash;
        /** The same of the big animation, null if there is none. */
        byte[] effect;
        int effectSize;
        /** The sticker's document on Telegram: a phone may have its file under this name. */
        int dc;
        long id;

        boolean hasEffect() {
            return effect != null;
        }

        byte[] pack() {
            ByteBuffer b = ByteBuffer.allocate(4 + HASH_BYTES + 4 + 8 + (effect == null ? 0 : HASH_BYTES + 4));
            b.putInt(effect == null ? 0 : 1).put(hash).putInt(dc).putLong(id);
            if (effect != null) {
                b.put(effect).putInt(effectSize);
            }
            return b.array();
        }

        /** Null unless it is well formed; newer builds may append something. */
        static Info unpack(byte[] bytes) {
            if (bytes == null || bytes.length < 4 + HASH_BYTES + 4 + 8) {
                return null;
            }
            ByteBuffer b = ByteBuffer.wrap(bytes);
            Info info = new Info();
            int flags = b.getInt();
            b.get(info.hash = new byte[HASH_BYTES]);
            info.dc = b.getInt();
            info.id = b.getLong();
            if ((flags & 1) != 0) {
                if (b.remaining() < HASH_BYTES + 4) {
                    return null;
                }
                b.get(info.effect = new byte[HASH_BYTES]);
                info.effectSize = Math.max(0, b.getInt());
            }
            return info;
        }
    }

    /** By document id, for the file loader. */
    private static final ConcurrentHashMap<Long, Info> infos = new ConcurrentHashMap<>();

    static boolean isSticker(TLRPC.Document document) {
        if (document != null && document.attributes != null) {
            for (TLRPC.DocumentAttribute a : document.attributes) {
                if (a instanceof TLRPC.TL_documentAttributeSticker) {
                    return true;
                }
            }
        }
        return false;
    }

    static boolean isMarker(TLRPC.PhotoSize size) {
        return size instanceof TLRPC.TL_photoSizeEmpty && size.type != null && size.type.startsWith(MARKER_PREFIX);
    }

    static Info infoOf(TLRPC.Document document) {
        if (document != null && document.thumbs != null) {
            for (TLRPC.PhotoSize s : document.thumbs) {
                if (isMarker(s)) {
                    return Info.unpack(SpiderRelay.fromHex(s.type.substring(MARKER_PREFIX.length())));
                }
            }
        }
        return null;
    }

    /** A sticker of an encrypted chat. */
    public static boolean isOurs(TLRPC.Document document) {
        return infoOf(document) != null;
    }

    /**
     * Makes this document, put together on the phone, the sticker the record describes. The app then
     * takes it for a Premium sticker of Telegram's if it has a big animation.
     */
    static void mark(TLRPC.Document document, Info info) {
        if (document == null || info == null || infoOf(document) != null || !isSticker(document)) {
            return;
        }
        TLRPC.TL_photoSizeEmpty mark = new TLRPC.TL_photoSizeEmpty();
        mark.type = MARKER_PREFIX + SpiderControl.toHex(info.pack());
        mark.location = new TLRPC.TL_fileLocationUnavailable();
        document.thumbs.add(mark);
        document.flags |= 1;
        if (info.hasEffect() && TGS.equals(document.mime_type)) {
            TLRPC.TL_videoSize effect = new TLRPC.TL_videoSize();
            effect.type = "f";
            effect.w = effect.h = 512;
            effect.size = info.effectSize;
            effect.location = effectLocation(info);
            document.video_thumbs.add(effect);
            document.flags |= 2;
        }
        remember(document.id, info);
    }

    private static void remember(long id, Info info) {
        if (id != 0) {
            if (infos.size() > 20000) {
                infos.clear();
            }
            infos.put(id, info);
        }
    }

    /** SpiderMedia, for every document that is read: cheap for anything that is not ours. */
    static void onDeserialized(TLRPC.Document document) {
        Info info = infoOf(document);
        if (info == null) {
            return;
        }
        remember(document.id, info);
        if (info.hasEffect()) {
            for (TLRPC.VideoSize v : document.video_thumbs) {
                if ("f".equals(v.type)) {
                    v.location = effectLocation(info);
                }
            }
        }
    }

    // ---- outlines ---------------------------------------------------------------------------------

    /** Null if there is none, or if it cannot be drawn (the app would trip over it each time it reads the message). */
    static TLRPC.TL_photoPathSize outline(byte[] path) {
        if (path == null || path.length == 0) {
            return null;
        }
        try {
            TLRPC.TL_photoPathSize size = new TLRPC.TL_photoPathSize();
            size.type = "j";
            size.bytes = path;
            size.w = size.h = 512;
            size.svgPath = SvgHelper.doPath(SvgHelper.decompress(path));
            size.location = new TLRPC.TL_fileLocationUnavailable();
            return size;
        } catch (Throwable e) {
            return null;
        }
    }

    /** The outline of a sticker as it travels in the place of the blurred preview, or null. */
    static byte[] previewOf(TLRPC.Document document) {
        if (document != null && document.thumbs != null) {
            for (TLRPC.PhotoSize s : document.thumbs) {
                if (s instanceof TLRPC.TL_photoPathSize && s.bytes != null && s.bytes.length > 0) {
                    byte[] out = new byte[1 + s.bytes.length];
                    out[0] = OUTLINE;
                    System.arraycopy(s.bytes, 0, out, 1, s.bytes.length);
                    return out;
                }
            }
        }
        return null;
    }

    static boolean isOutline(byte[] preview) {
        return preview != null && preview.length > 1 && preview[0] == OUTLINE;
    }

    static TLRPC.TL_photoPathSize outlineFrom(byte[] preview) {
        return isOutline(preview) ? outline(Arrays.copyOfRange(preview, 1, preview.length)) : null;
    }

    // ---- files --------------------------------------------------------------------------------------

    private static File cache() {
        return FileLoader.getDirectory(FileLoader.MEDIA_DIR_CACHE);
    }

    private static long effectVolume(Info info) {
        long n = ByteBuffer.wrap(info.effect).getLong() & Long.MAX_VALUE;
        return -Math.max(1, n);
    }

    /** One file for all messages with the same sticker, whatever their documents are called. */
    private static TLRPC.FileLocation effectLocation(Info info) {
        TLRPC.TL_fileLocationToBeDeprecated l = new TLRPC.TL_fileLocationToBeDeprecated();
        l.volume_id = effectVolume(info);
        l.local_id = EFFECT_LOCAL_ID;
        return l;
    }

    private static File effectFile(Info info) {
        return new File(cache(), effectVolume(info) + "_" + EFFECT_LOCAL_ID + ".tgs");
    }

    /** Where the app keeps the big animation of a sticker of an ordinary chat or of the panel. */
    private static String telegramEffectName(long documentId) {
        return -documentId + "_" + EFFECT_LOCAL_ID + ".tgs";
    }

    /** The big animation of a sticker that is about to be sent, if this phone has it. */
    private static File effectOf(TLRPC.Document document) {
        Info info = infoOf(document);
        File f = info != null ? info.hasEffect() ? effectFile(info) : null
                : MessageObject.getPremiumStickerAnimation(document) != null ? new File(cache(), telegramEffectName(document.id)) : null;
        return f != null && f.isFile() && f.length() > 0 ? f : null;
    }

    /** Telegram's files are packed, the copies in the app's cache are not. */
    private static InputStream open(InputStream raw) throws IOException {
        BufferedInputStream in = new BufferedInputStream(raw, 64 * 1024);
        in.mark(2);
        int a = in.read();
        int b = in.read();
        in.reset();
        return a == 0x1f && b == 0x8b ? new GZIPInputStream(in, 64 * 1024) : in;
    }

    private static byte[] read(InputStream raw) throws IOException {
        try (InputStream in = open(raw)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream(64 * 1024);
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) {
                if (out.size() + n > MAX_ANIMATION) {
                    throw new IOException("too big for a sticker");
                }
                out.write(buf, 0, n);
            }
            return out.toByteArray();
        }
    }

    /** What is in the file, unpacked. */
    static byte[] read(File file) throws IOException {
        return read(new FileInputStream(file));
    }

    static byte[] hash(byte[] content) throws IOException {
        try {
            return Arrays.copyOf(MessageDigest.getInstance("SHA-256").digest(content), HASH_BYTES);
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IOException(e);
        }
    }

    private static void write(File target, byte[] content) throws IOException {
        File part = new File(target.getPath() + "." + Integer.toHexString(Utilities.random.nextInt()) + ".part");
        try {
            try (FileOutputStream out = new FileOutputStream(part)) {
                out.write(content);
            }
            if (!part.renameTo(target) && !(target.delete() && part.renameTo(target))) {
                throw new IOException("cannot rename");
            }
        } finally {
            //noinspection ResultOfMethodCallIgnored
            part.delete();
        }
    }

    // ---- the sticker's file with the big animation in its header --------------------------------------

    private static final int GZIP_EXTRA = 4;
    private static final int GZIP_NAME = 8;
    private static final int GZIP_COMMENT = 16;
    private static final int MAX_EXTRA = 0xffff - 4;

    /**
     * gzip whose header holds the packed big animation: the first 64 KB in the "extra field" (which is
     * skipped in one go), the rest, if any, in the "comment", which must not contain zeros.
     */
    static byte[] container(byte[] sticker, byte[] effect) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(sticker.length / 4 + 1024);
        int first = effect == null ? 0 : Math.min(effect.length, MAX_EXTRA);
        boolean more = effect != null && effect.length > first;
        out.write(new byte[]{0x1f, (byte) 0x8b, 8, (byte) ((effect == null ? 0 : GZIP_EXTRA) | (more ? GZIP_COMMENT : 0)), 0, 0, 0, 0, 2, (byte) 0xff});
        if (effect != null) {
            le(out, first + 4, 2);
            out.write('S');
            out.write('P');
            le(out, first, 2);
            out.write(effect, 0, first);
            if (more) {
                for (int i = first; i < effect.length; i++) {
                    int b = effect[i] & 0xff;
                    if (b < 2) {
                        out.write(1);
                        b++;
                    }
                    out.write(b);
                }
                out.write(0);
            }
        }
        Deflater deflater = new Deflater(Deflater.BEST_COMPRESSION, true);
        try {
            deflater.setInput(sticker);
            deflater.finish();
            byte[] buf = new byte[16 * 1024];
            while (!deflater.finished()) {
                out.write(buf, 0, deflater.deflate(buf));
            }
        } finally {
            deflater.end();
        }
        CRC32 crc = new CRC32();
        crc.update(sticker);
        le(out, crc.getValue(), 4);
        le(out, sticker.length, 4);
        return out.toByteArray();
    }

    private static void le(OutputStream out, long value, int bytes) throws IOException {
        for (int i = 0; i < bytes; i++) {
            out.write((int) (value >> 8 * i) & 0xff);
        }
    }

    /** The packed big animation from the header of a sticker's file, or null if it has none. */
    static byte[] hidden(InputStream container) throws IOException {
        try (DataInputStream in = new DataInputStream(new BufferedInputStream(container, 64 * 1024))) {
            if (in.read() != 0x1f || in.read() != 0x8b || in.read() != 8) {
                return null;
            }
            int flags = in.readUnsignedByte();
            in.readFully(new byte[6]);
            ByteArrayOutputStream out = null;
            if ((flags & GZIP_EXTRA) != 0) {
                int left = in.readUnsignedByte() | in.readUnsignedByte() << 8;
                while (left >= 4) {
                    boolean ours = in.readUnsignedByte() == 'S' & in.readUnsignedByte() == 'P';
                    int length = in.readUnsignedByte() | in.readUnsignedByte() << 8;
                    left -= 4 + length;
                    if (left < 0) {
                        return null;
                    }
                    byte[] data = new byte[length];
                    in.readFully(data);
                    if (ours) {
                        out = new ByteArrayOutputStream(length);
                        out.write(data);
                    }
                }
                in.readFully(new byte[left]);
            }
            if (out == null) {
                return null;
            }
            if ((flags & GZIP_NAME) != 0) {
                //noinspection StatementWithEmptyBody
                while (in.readUnsignedByte() != 0) {
                }
            }
            if ((flags & GZIP_COMMENT) != 0) {
                int b;
                while ((b = in.readUnsignedByte()) != 0) {
                    if (b == 1) {
                        b = in.readUnsignedByte() - 1;
                    }
                    if (b < 0 || out.size() >= MAX_PACKED_EFFECT) {
                        return null;
                    }
                    out.write(b);
                }
            }
            return out.toByteArray();
        }
    }

    private static byte[] packed(byte[] content) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(content.length / 4 + 64);
        try (OutputStream gzip = new GZIPOutputStream(out)) {
            gzip.write(content);
        }
        return out.toByteArray();
    }

    // ---- sending ------------------------------------------------------------------------------------

    /**
     * The file of a sticker that goes to an encrypted chat, and everything its new document needs to
     * be shown like the original. False if this is not a sticker: then it is a file like any other.
     * One that is forwarded out of an encrypted chat into an ordinary one (not sealed) is just packed again.
     */
    static boolean copy(TLRPC.Document original, File source, File target, TLRPC.Document document, boolean sealed) {
        if (!isSticker(original)) {
            return false;
        }
        TLRPC.TL_photoPathSize outline = outlineFrom(previewOf(original));
        if (outline != null) {
            document.thumbs.add(outline);
            document.flags |= 1;
        }
        try {
            Info old = infoOf(original);
            Info info = new Info();
            info.dc = old != null ? old.dc : original.dc_id;
            info.id = old != null ? old.id : original.id;
            byte[] content = read(source);
            info.hash = hash(content);
            if (TGS.equals(original.mime_type)) {
                byte[] effect = null;
                File big = sealed ? effectOf(original) : null;
                if (big != null) {
                    byte[] animation = read(big);
                    effect = packed(animation);
                    if (effect.length <= MAX_PACKED_EFFECT) {
                        info.effect = hash(animation);
                        info.effectSize = effect.length;
                        File here = effectFile(info);
                        if (!here.exists()) {
                            write(here, animation); // this phone plays it too
                        }
                    } else {
                        effect = null;
                    }
                }
                write(target, container(content, effect));
            } else {
                write(target, content);
            }
            if (sealed) {
                mark(document, info);
            }
            document.size = target.length();
            return true;
        } catch (Throwable e) {
            FileLog.e(e);
            return false;
        }
    }

    /** SendMessagesHelper: a sticker has been sent, its document is known now. */
    public static void onSent(TLRPC.Document local, TLRPC.Document sent) {
        Info info = infoOf(sent);
        if (local == null || info == null) {
            return;
        }
        local.thumbs = sent.thumbs;
        local.video_thumbs = sent.video_thumbs;
        local.flags |= sent.flags & 3;
        know(info, sent.dc_id + "_" + sent.id);
    }

    /** True while the big animation of this sticker is being fetched for the panel. */
    static boolean effectIsComing(int account, TLRPC.Document original) {
        return isSticker(original) && MessageObject.getPremiumStickerAnimation(original) != null && !SpiderMedia.isEncrypted(original)
                && effectOf(original) == null && FileLoader.getInstance(account).isLoadingFile(telegramEffectName(original.id));
    }

    private static final ConcurrentHashMap<Long, Long> asked = new ConcurrentHashMap<>();

    /** EmojiView: the panel of an encrypted chat shows this sticker. */
    public static void onShown(int account, TLRPC.Document sticker, Object parent) {
        TLRPC.VideoSize effect = MessageObject.getPremiumStickerAnimation(sticker);
        if (effect == null || sticker.id == 0 || infoOf(sticker) != null) {
            return;
        }
        long now = System.currentTimeMillis();
        Long before = asked.get(sticker.id);
        if (before != null && now - before < ASK_AGAIN_MS) {
            return;
        }
        asked.put(sticker.id, now);
        if (effectOf(sticker) == null && DownloadController.getInstance(account).canDownloadMedia(DownloadController.AUTODOWNLOAD_TYPE_PHOTO, effect.size)) {
            // Not "low": such a download waits until all the others are over, one that hangs would hold it up for ever.
            FileLoader.getInstance(account).loadFile(ImageLocation.getForDocument(effect, sticker), parent, "tgs", FileLoader.PRIORITY_NORMAL, 1);
        }
    }

    // ---- receiving ------------------------------------------------------------------------------------

    /**
     * FileLoadOperation, before it downloads an encrypted sticker (or its big animation): the same file may
     * be on this phone already. What is found is compared with what the sender said about it.
     */
    public static boolean fromPhone(long documentId, boolean effect, File target) {
        Info info = documentId == 0 ? null : infos.get(documentId);
        if (info == null || target == null || effect && !info.hasEffect()) {
            return false;
        }
        File telegramEffect = new File(cache(), telegramEffectName(info.id));
        if (effect) {
            return take(telegramEffect, info.effect, target);
        }
        int dot = target.getName().lastIndexOf('.');
        String ext = dot < 0 ? "" : target.getName().substring(dot);
        String known = known(info);
        if (!take(new File(cache(), info.dc + "_" + info.id + ext), info.hash, target)
                && (known == null || !take(new File(cache(), known + ext), info.hash, target))) {
            return false;
        }
        if (info.hasEffect() && !effectFile(info).exists()) {
            take(telegramEffect, info.effect, effectFile(info));
        }
        return true;
    }

    private static boolean take(File from, byte[] hash, File target) {
        try {
            if (!from.isFile() || from.length() == 0 || from.equals(target)) {
                return false;
            }
            byte[] content = read(from);
            if (!Arrays.equals(hash(content), hash)) {
                return false;
            }
            write(target, content);
            return true;
        } catch (Throwable e) {
            FileLog.e(e);
            return false;
        }
    }

    /** FileLoadOperation: this encrypted file has been downloaded and decrypted; it will be called name. */
    public static void onDecrypted(long documentId, File plain, String name) {
        Info info = documentId == 0 ? null : infos.get(documentId);
        if (info == null) {
            return;
        }
        try {
            int dot = name == null ? -1 : name.lastIndexOf('.');
            if (dot > 0) {
                know(info, name.substring(0, dot));
            }
            if (info.hasEffect() && !effectFile(info).exists()) {
                write(effectFile(info), effectIn(plain, info));
            }
        } catch (Throwable e) {
            FileLog.e(e); // the sticker itself is all right
        }
    }

    /** The same for a download that was started for the big animation alone: only it is left of the file. */
    public static void leaveEffect(long documentId, File plain) throws IOException {
        Info info = infos.get(documentId);
        if (info == null || !info.hasEffect()) {
            throw new IOException("no big animation");
        }
        write(plain, effectIn(plain, info));
    }

    private static byte[] effectIn(File sticker, Info info) throws IOException {
        byte[] packed = hidden(new FileInputStream(sticker));
        byte[] animation = packed == null ? null : read(new ByteArrayInputStream(packed));
        if (animation == null || !Arrays.equals(hash(animation), info.effect)) {
            throw new IOException("no big animation in the file");
        }
        return animation;
    }

    // ---- stickers of encrypted chats this phone has seen -------------------------------------------------

    private static SharedPreferences prefs() {
        return ApplicationLoader.applicationContext.getSharedPreferences("spider_stickers", Context.MODE_PRIVATE);
    }

    private static String known(Info info) {
        return prefs().getString(SpiderControl.toHex(info.hash), null);
    }

    private static void know(Info info, String name) {
        try {
            SharedPreferences prefs = prefs();
            if (prefs.getAll().size() >= MAX_KNOWN) {
                prefs.edit().clear().apply();
            }
            prefs.edit().putString(SpiderControl.toHex(info.hash), name).apply();
        } catch (Throwable e) {
            FileLog.e(e);
        }
    }

    static void forgetAccount() {
        prefs().edit().clear().apply();
    }

    // ---- the big animation in a chat ------------------------------------------------------------------------

    /**
     * EmojiAnimationsOverlay: messages of the backup channel have numbers below zero like messages that
     * are still being sent.
     */
    public static boolean canPlay(MessageObject message) {
        return message != null && (message.getId() > 0 || message.isSent() && SpiderPremium.isSealed(message));
    }

    /**
     * The same: the big animation would start now, but the sticker is still being downloaded (which takes longer
     * here than in an ordinary chat). It is played when the sticker appears instead of never.
     */
    public static boolean waits(MessageObject message, boolean stickerIsThere) {
        return !stickerIsThere && message != null && message.isPremiumSticker() && SpiderPremium.isSealed(message);
    }
}
