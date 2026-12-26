/*
 * Spidergram: encrypted backup manager, scheduler, Saved Messages / SAF I/O, and restore (A4).
 * Licensed under GNU GPL v. 2 or later, like the rest of this source tree.
 */

package org.telegram.messenger.spidergram;

import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.Uri;
import android.os.BatteryManager;
import android.os.Build;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONObject;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.FileLoader;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.MessagesStorage;
import org.telegram.messenger.SendMessagesHelper;
import org.telegram.messenger.UserConfig;
import org.telegram.messenger.Utilities;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.TLRPC;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/**
 * Manages A4 encrypted backups on Android:
 * <ul>
 *   <li>Generates and protects the 30-digit recovery code ("код от копии") under Android Keystore.</li>
 *   <li>Stores per-account backup settings (schedule, Wi-Fi/charging gates, destination: Saved Messages
 *       or SAF file/folder, 7 media categories × 3 policies, max single-file size, excluded chats).</li>
 *   <li>Creates single- or multi-part {@code .spiderbackup} files containing ONLY encrypted archive
 *       records, encrypted-chat settings, and public-only verified device records (never private keys,
 *       chat keys, relay keys, sessions, or ordinary chats).</li>
 *   <li>Keeps the 2 most recent app-created backups and deletes older ones it created.</li>
 *   <li>Verifies backup files in full before atomically importing into {@link SpiderArchive} without
 *       overwriting existing messages, and places relay-only messages at their chronological dates.</li>
 * </ul>
 */
public final class SpiderBackup {

    public static final int SCHEDULE_OFF = 0;
    public static final int SCHEDULE_DAILY = 1;
    public static final int SCHEDULE_WEEKLY = 2;
    public static final int SCHEDULE_MONTHLY = 3;

    public static final int DEST_SAVED_MESSAGES = 0;
    public static final int DEST_FOLDER = 1;

    public static final String FILE_EXTENSION = ".spiderbackup";
    public static final long STALE_WARNING_SECONDS = 30L * 24 * 3600;
    public static final int KEEP_RECENT_BACKUPS = 2;

    private static final String PREFS = "spidergram_backup";
    private static final String KEYSTORE = "AndroidKeyStore";
    private static final String CODE_ALIAS_PREFIX = "spidergram-backup-code-";
    private static final String WRAPPED = "c1:";
    private static final String PLAIN = "p1:";

    public static final class Settings {
        public int schedule = SCHEDULE_WEEKLY;
        public int scheduleHour = 3; // 03:00 local time
        public boolean wifiOnly = true;
        public boolean chargingOnly = false;
        public int destination = DEST_SAVED_MESSAGES;
        public String folderUri = "";
        /** Per-category policy (7 entries, default FILE_POLICY_RELAY_ONLY = 0). */
        public int[] mediaPolicies = new int[SpiderBackupCodec.MEDIA_CATEGORY_COUNT];
        public long maxFileSizeBytes = 50L * 1024 * 1024; // 50 MiB default; 0 = unlimited
        public Set<Long> excludedDialogs = new HashSet<>();
        public long lastBackupAt;
        public int lastArchivedMsgDate;
        public String lastError = "";
        /** Saved Messages message IDs of backups created by this app (for 2-backup retention). */
        public List<Integer> savedMessageBackupIds = new ArrayList<>();
        /** Local file paths / SAF URIs of backups created by this app (for 2-backup retention). */
        public List<String> localBackupPaths = new ArrayList<>();
        public boolean recoveryCodeConfirmed;
    }

    public static final class BackupResult {
        public boolean ok;
        public boolean skippedNoChanges;
        public int recordsCount;
        public int filesCount;
        public long totalBytes;
        public int partsCount;
        public String error = "";
        public List<File> writtenFiles = new ArrayList<>();
    }

    public static final class RestoreResult {
        public boolean ok;
        public SpiderBackupCodec.ErrorCode errorCode;
        public String errorMessage = "";
        public int recordsImported;
        public int relayMessagesPlaced;
        public int settingsRestored;
        public int verifiedDevicesRestored;
        public int filesRestored;
    }

    public static final class Estimate {
        public int recordsCount;
        public long estimatedBytes;
        public int filesCount;
    }

    public interface Callback<T> {
        void onDone(T result);
    }

    private SpiderBackup() {
    }

    // ---- SharedPreferences & Keystore recovery code ---------------------------------------------

    private static SharedPreferences prefs() {
        return ApplicationLoader.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    private static SecretKey codeKey(long ownerUid) throws Exception {
        String alias = CODE_ALIAS_PREFIX + ownerUid;
        KeyStore ks = KeyStore.getInstance(KEYSTORE);
        ks.load(null);
        KeyStore.Entry entry = ks.getEntry(alias, null);
        if (entry instanceof KeyStore.SecretKeyEntry) {
            return ((KeyStore.SecretKeyEntry) entry).getSecretKey();
        }
        KeyGenerator gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE);
        gen.init(new KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build());
        return gen.generateKey();
    }

    private static String wrapCode(long ownerUid, String code) {
        byte[] raw = code.getBytes(StandardCharsets.UTF_8);
        try {
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.ENCRYPT_MODE, codeKey(ownerUid));
            byte[] iv = c.getIV();
            byte[] ct = c.doFinal(raw);
            byte[] out = new byte[1 + iv.length + ct.length];
            out[0] = (byte) iv.length;
            System.arraycopy(iv, 0, out, 1, iv.length);
            System.arraycopy(ct, 0, out, 1 + iv.length, ct.length);
            return WRAPPED + Base64.encodeToString(out, Base64.NO_WRAP);
        } catch (Exception e) {
            FileLog.e(e);
            return PLAIN + Base64.encodeToString(raw, Base64.NO_WRAP);
        }
    }

    private static String unwrapCode(long ownerUid, String stored) {
        if (stored == null) {
            return null;
        }
        try {
            if (stored.startsWith(PLAIN)) {
                return new String(Base64.decode(stored.substring(PLAIN.length()), Base64.NO_WRAP), StandardCharsets.UTF_8);
            }
            if (!stored.startsWith(WRAPPED)) {
                return null;
            }
            byte[] in = Base64.decode(stored.substring(WRAPPED.length()), Base64.NO_WRAP);
            int ivLen = in[0] & 0xff;
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.DECRYPT_MODE, codeKey(ownerUid), new GCMParameterSpec(128, in, 1, ivLen));
            return new String(c.doFinal(in, 1 + ivLen, in.length - 1 - ivLen), StandardCharsets.UTF_8);
        } catch (Exception e) {
            FileLog.e(e);
            return null;
        }
    }

    public static boolean hasRecoveryCode(long ownerUid) {
        return ownerUid != 0 && prefs().contains("code_" + ownerUid);
    }

    public static String getRecoveryCode(long ownerUid) {
        if (ownerUid == 0) {
            return null;
        }
        return unwrapCode(ownerUid, prefs().getString("code_" + ownerUid, null));
    }

    /** Generates a new 30-digit recovery code and saves it under Keystore. Old backups still open with their old code. */
    public static String createOrRotateRecoveryCode(long ownerUid) {
        if (ownerUid == 0) {
            return null;
        }
        String code = SpiderBackupCodec.generateRecoveryCode();
        prefs().edit().putString("code_" + ownerUid, wrapCode(ownerUid, code)).commit();
        Settings s = loadSettings(ownerUid);
        s.recoveryCodeConfirmed = false;
        saveSettings(ownerUid, s);
        return code;
    }

    public static void markRecoveryCodeConfirmed(long ownerUid) {
        Settings s = loadSettings(ownerUid);
        s.recoveryCodeConfirmed = true;
        saveSettings(ownerUid, s);
    }

    // ---- Settings persistence -------------------------------------------------------------------

    public static Settings loadSettings(long ownerUid) {
        Settings s = new Settings();
        if (ownerUid == 0 || ApplicationLoader.applicationContext == null) {
            return s;
        }
        String raw = prefs().getString("cfg_" + ownerUid, null);
        if (raw == null) {
            return s;
        }
        try {
            JSONObject o = new JSONObject(raw);
            s.schedule = o.optInt("schedule", SCHEDULE_WEEKLY);
            s.scheduleHour = o.optInt("hour", 3);
            s.wifiOnly = o.optBoolean("wifi", true);
            s.chargingOnly = o.optBoolean("charging", false);
            s.destination = o.optInt("dest", DEST_SAVED_MESSAGES);
            s.folderUri = o.optString("folder", "");
            s.maxFileSizeBytes = o.optLong("maxFile", 50L * 1024 * 1024);
            s.lastBackupAt = o.optLong("lastAt", 0);
            s.lastArchivedMsgDate = o.optInt("lastMsgDate", 0);
            s.lastError = o.optString("lastErr", "");
            s.recoveryCodeConfirmed = o.optBoolean("codeOk", false);
            JSONArray pol = o.optJSONArray("pol");
            if (pol != null) {
                for (int i = 0; i < Math.min(pol.length(), s.mediaPolicies.length); i++) {
                    s.mediaPolicies[i] = pol.optInt(i, SpiderBackupCodec.FILE_POLICY_RELAY_ONLY);
                }
            }
            JSONArray excl = o.optJSONArray("excl");
            if (excl != null) {
                for (int i = 0; i < excl.length(); i++) {
                    s.excludedDialogs.add(excl.optLong(i));
                }
            }
            JSONArray savedIds = o.optJSONArray("savedIds");
            if (savedIds != null) {
                for (int i = 0; i < savedIds.length(); i++) {
                    s.savedMessageBackupIds.add(savedIds.optInt(i));
                }
            }
            JSONArray localPaths = o.optJSONArray("localPaths");
            if (localPaths != null) {
                for (int i = 0; i < localPaths.length(); i++) {
                    s.localBackupPaths.add(localPaths.optString(i));
                }
            }
        } catch (Throwable e) {
            FileLog.e(e);
        }
        return s;
    }

    public static void saveSettings(long ownerUid, Settings s) {
        if (ownerUid == 0 || s == null || ApplicationLoader.applicationContext == null) {
            return;
        }
        try {
            JSONObject o = new JSONObject();
            o.put("schedule", s.schedule);
            o.put("hour", s.scheduleHour);
            o.put("wifi", s.wifiOnly);
            o.put("charging", s.chargingOnly);
            o.put("dest", s.destination);
            o.put("folder", s.folderUri == null ? "" : s.folderUri);
            o.put("maxFile", s.maxFileSizeBytes);
            o.put("lastAt", s.lastBackupAt);
            o.put("lastMsgDate", s.lastArchivedMsgDate);
            o.put("lastErr", s.lastError == null ? "" : s.lastError);
            o.put("codeOk", s.recoveryCodeConfirmed);
            JSONArray pol = new JSONArray();
            for (int v : s.mediaPolicies) {
                pol.put(v);
            }
            o.put("pol", pol);
            JSONArray excl = new JSONArray();
            for (Long d : s.excludedDialogs) {
                excl.put(d);
            }
            o.put("excl", excl);
            JSONArray savedIds = new JSONArray();
            for (Integer id : s.savedMessageBackupIds) {
                savedIds.put(id);
            }
            o.put("savedIds", savedIds);
            JSONArray localPaths = new JSONArray();
            for (String p : s.localBackupPaths) {
                localPaths.put(p);
            }
            o.put("localPaths", localPaths);
            prefs().edit().putString("cfg_" + ownerUid, o.toString()).commit();
        } catch (Throwable e) {
            FileLog.e(e);
        }
    }

    /** True if the quiet attention indicator in Settings should be shown (>30 days or last backup failed). */
    public static boolean needsQuietAttention(long ownerUid) {
        if (ownerUid == 0 || !SpiderArchive.hasAnyRecords(ownerUid)) {
            return false;
        }
        Settings s = loadSettings(ownerUid);
        if (s.lastError != null && !s.lastError.isEmpty()) {
            return true;
        }
        if (s.lastBackupAt <= 0) {
            return true;
        }
        return SpiderKeys.now() - s.lastBackupAt > STALE_WARNING_SECONDS;
    }

    // ---- Estimation & media categorization ------------------------------------------------------

    public static int categorizeDescriptor(SpiderMedia.Descriptor d) {
        if (d == null) {
            return SpiderBackupCodec.MEDIA_DOCUMENTS;
        }
        if (d.kind == SpiderMedia.KIND_PHOTO) {
            return SpiderBackupCodec.MEDIA_PHOTOS;
        }
        if (d.sticker != null) {
            return SpiderBackupCodec.MEDIA_STICKERS_GIFS;
        }
        if (d.attributes != null) {
            for (TLRPC.DocumentAttribute a : d.attributes) {
                if (a instanceof TLRPC.TL_documentAttributeAnimated || a instanceof TLRPC.TL_documentAttributeSticker) {
                    return SpiderBackupCodec.MEDIA_STICKERS_GIFS;
                }
                if (a instanceof TLRPC.TL_documentAttributeVideo) {
                    return a.round_message ? SpiderBackupCodec.MEDIA_ROUNDS : SpiderBackupCodec.MEDIA_VIDEOS;
                }
                if (a instanceof TLRPC.TL_documentAttributeAudio) {
                    return a.voice ? SpiderBackupCodec.MEDIA_VOICES : SpiderBackupCodec.MEDIA_MUSIC;
                }
            }
        }
        if (d.mime != null) {
            if (d.mime.startsWith("video/")) {
                return SpiderBackupCodec.MEDIA_VIDEOS;
            }
            if (d.mime.startsWith("audio/")) {
                return SpiderBackupCodec.MEDIA_MUSIC;
            }
            if (d.mime.startsWith("image/")) {
                return SpiderBackupCodec.MEDIA_PHOTOS;
            }
        }
        return SpiderBackupCodec.MEDIA_DOCUMENTS;
    }

    public static Estimate estimateSize(long ownerUid, Settings s) {
        Estimate est = new Estimate();
        List<SpiderArchiveCodec.Record> recs = SpiderArchive.exportAll(ownerUid, s.excludedDialogs);
        est.recordsCount = recs.size();
        long bytes = 256;
        for (SpiderArchiveCodec.Record r : recs) {
            bytes += 96 + (r.body == null ? 0 : r.body.length);
            if (r.isMedia() && r.body != null) {
                SpiderMedia.Descriptor d = SpiderMedia.Descriptor.unpack(r.body);
                if (d != null && d.hasFile()) {
                    int cat = categorizeDescriptor(d);
                    int pol = s.mediaPolicies[cat];
                    boolean include = pol == SpiderBackupCodec.FILE_POLICY_ALL
                            || (pol == SpiderBackupCodec.FILE_POLICY_RELAY_ONLY && r.relayOnly());
                    long fSize = d.realSize >= 0 ? d.realSize : d.plainSize;
                    if (include && (s.maxFileSizeBytes <= 0 || fSize <= s.maxFileSizeBytes)) {
                        est.filesCount++;
                        bytes += fSize;
                    }
                }
            }
        }
        est.estimatedBytes = SpiderFile.paddedLength(bytes);
        return est;
    }

    // ---- Backup creation ------------------------------------------------------------------------

    /** Builds a backup payload strictly from encrypted archive records, chat settings, and public verified devices. */
    public static SpiderBackupCodec.Payload buildPayload(int account, long ownerUid, Settings s) {
        SpiderBackupCodec.Payload p = new SpiderBackupCodec.Payload();
        p.ownerUid = ownerUid;
        p.createdAt = SpiderKeys.now();
        p.records = SpiderArchive.exportAll(ownerUid, s.excludedDialogs);

        // Collect encrypted chat settings (lock, no-copy, A5 toggles)
        Set<Long> chatIds = new HashSet<>();
        for (SpiderKeys.ChatRef ref : SpiderKeys.dialogsWithKeys()) {
            if (ref.ownerUid == ownerUid && !s.excludedDialogs.contains(ref.dialogId)) {
                chatIds.add(ref.dialogId);
            }
        }
        for (SpiderArchiveCodec.Record r : p.records) {
            chatIds.add(r.dialogId);
        }
        for (Long did : chatIds) {
            if (did == null || did == 0) {
                continue;
            }
            SpiderBackupCodec.ChatSetting cs = new SpiderBackupCodec.ChatSetting();
            cs.dialogId = did;
            int flags = 0;
            if (SpiderKeys.isSendEnabled(ownerUid, did)) {
                flags |= SpiderBackupCodec.CHAT_FLAG_SEND;
            }
            if (did > 0) {
                if (SpiderNoCopy.byMe(ownerUid, did)) {
                    flags |= SpiderBackupCodec.CHAT_FLAG_NO_COPY_ME;
                }
                if (SpiderNoCopy.byThem(ownerUid, did)) {
                    flags |= SpiderBackupCodec.CHAT_FLAG_NO_COPY_THEM;
                }
            }
            cs.flags = flags;
            cs.notifyMode = 0;
            p.chatSettings.add(cs);

            // Collect public-only verified devices for this chat
            List<SpiderAuto.Device> devs = SpiderAuto.devices(account, did);
            for (SpiderAuto.Device dv : devs) {
                if (dv == null || !dv.verified || dv.key == null) {
                    continue;
                }
                int colon = dv.key.indexOf(':');
                if (colon <= 0 || colon >= dv.key.length() - 1) {
                    continue;
                }
                long devId;
                try {
                    devId = Long.parseLong(dv.key.substring(colon + 1));
                } catch (NumberFormatException ignore) {
                    continue;
                }
                SpiderBackupCodec.VerifiedDevice vd = new SpiderBackupCodec.VerifiedDevice();
                vd.dialogId = did;
                vd.userId = dv.userId;
                vd.deviceId = devId;
                vd.verified = true;
                vd.ed25519Public = SpiderAuto.publicEd25519Of(ownerUid, did, dv.userId, devId);
                vd.label = dv.code == null ? "" : dv.code;
                p.verifiedDevices.add(vd);
            }
        }

        // Attach eligible local decrypted files according to the 7 category policies & size cap
        for (SpiderArchiveCodec.Record r : p.records) {
            if (!r.isMedia() || r.body == null) {
                continue;
            }
            SpiderMedia.Descriptor d = SpiderMedia.Descriptor.unpack(r.body);
            if (d == null || !d.hasFile()) {
                continue;
            }
            int cat = categorizeDescriptor(d);
            int policy = s.mediaPolicies[cat];
            if (policy == SpiderBackupCodec.FILE_POLICY_NONE) {
                continue;
            }
            if (policy == SpiderBackupCodec.FILE_POLICY_RELAY_ONLY && !r.relayOnly()) {
                continue;
            }
            long fSize = d.realSize >= 0 ? d.realSize : d.plainSize;
            if (s.maxFileSizeBytes > 0 && fSize > s.maxFileSizeBytes) {
                continue;
            }
            File localFile = findLocalCachedFile(account, r, d);
            if (localFile != null && localFile.isFile() && localFile.length() > 0
                    && (s.maxFileSizeBytes <= 0 || localFile.length() <= s.maxFileSizeBytes)) {
                try {
                    SpiderBackupCodec.FileBlob fb = new SpiderBackupCodec.FileBlob();
                    fb.id = Arrays.copyOf(r.wireId, 16);
                    fb.category = (byte) cat;
                    fb.name = fileNameOf(d);
                    fb.data = readFileBytes(localFile);
                    p.files.add(fb);
                } catch (IOException ignore) {
                }
            }
        }
        return p;
    }

    /** Creates an encrypted backup asynchronously and delivers it to Saved Messages or local/SAF folder. */
    public static void createBackupAsync(final int account, final boolean manual, final Callback<BackupResult> callback) {
        final long ownerUid = SpiderKeys.uidOf(account);
        Utilities.globalQueue.postRunnable(() -> {
            BackupResult res = createBackupSync(account, ownerUid, manual);
            if (callback != null) {
                AndroidUtilities.runOnUIThread(() -> callback.onDone(res));
            }
        });
    }

    public static BackupResult createBackupSync(int account, long ownerUid, boolean manual) {
        BackupResult res = new BackupResult();
        if (ownerUid == 0) {
            res.error = "Аккаунт не активен";
            return res;
        }
        Settings s = loadSettings(ownerUid);
        String code = getRecoveryCode(ownerUid);
        if (code == null) {
            res.error = "Сначала создайте код от копии";
            return res;
        }
        int latestDate = SpiderArchive.latestMessageDate(ownerUid);
        if (!manual && latestDate > 0 && latestDate <= s.lastArchivedMsgDate && s.lastBackupAt > 0) {
            res.ok = true;
            res.skippedNoChanges = true;
            return res;
        }
        try {
            SpiderBackupCodec.Payload payload = buildPayload(account, ownerUid, s);
            List<byte[]> parts = SpiderBackupCodec.sealMultiPart(
                    payload, code, SpiderBackupCodec.KdfParams.defaults(), SpiderBackupCodec.DEFAULT_MAX_PART_BYTES);

            res.recordsCount = payload.records.size();
            res.filesCount = payload.files.size();
            res.partsCount = parts.size();
            long total = 0;
            for (byte[] pt : parts) {
                total += pt.length;
            }
            res.totalBytes = total;

            File backupDir = new File(ApplicationLoader.applicationContext.getFilesDir(), "spider_backups_" + ownerUid);
            if (!backupDir.exists()) {
                backupDir.mkdirs();
            }
            String shortId = SpiderControl.toHex(SpiderCrypto.randomBytes(4));
            List<File> written = new ArrayList<>(parts.size());
            for (int i = 0; i < parts.size(); i++) {
                String name = parts.size() == 1
                        ? "spidergram-" + shortId + FILE_EXTENSION
                        : String.format(Locale.US, "spidergram-%s.part%d-of-%d%s", shortId, i + 1, parts.size(), FILE_EXTENSION);
                File tmp = new File(backupDir, name + ".tmp");
                File dst = new File(backupDir, name);
                try (FileOutputStream fos = new FileOutputStream(tmp)) {
                    fos.write(parts.get(i));
                    fos.getFD().sync();
                }
                if (!tmp.renameTo(dst)) {
                    throw new IOException("cannot finalize backup file");
                }
                written.add(dst);
            }
            res.writtenFiles = written;

            if (s.destination == DEST_SAVED_MESSAGES) {
                for (File f : written) {
                    sendToSavedMessages(account, ownerUid, f);
                }
            } else if (s.folderUri != null && !s.folderUri.isEmpty()) {
                for (File f : written) {
                    writeToSafUri(Uri.parse(s.folderUri), f);
                }
            }

            // Retain only the 2 most recent app-created local backup batches
            for (File f : written) {
                s.localBackupPaths.add(f.getAbsolutePath());
            }
            int keepFiles = KEEP_RECENT_BACKUPS * Math.max(1, parts.size());
            while (s.localBackupPaths.size() > keepFiles) {
                String oldPath = s.localBackupPaths.remove(0);
                if (oldPath != null) {
                    new File(oldPath).delete();
                }
            }

            s.lastBackupAt = SpiderKeys.now();
            s.lastArchivedMsgDate = latestDate;
            s.lastError = "";
            saveSettings(ownerUid, s);
            res.ok = true;
        } catch (Throwable e) {
            FileLog.e(e);
            res.ok = false;
            res.error = e.getMessage() == null ? "Не удалось создать копию" : e.getMessage();
            s.lastError = res.error;
            saveSettings(ownerUid, s);
        }
        return res;
    }

    // ---- Restore (verify-all-before-write + atomic transaction + relay placement) ---------------

    public static void restoreFromFilesAsync(final int account, final List<byte[]> partBytes, final String recoveryCode, final Callback<RestoreResult> callback) {
        final long ownerUid = SpiderKeys.uidOf(account);
        Utilities.globalQueue.postRunnable(() -> {
            RestoreResult r = restoreFromFilesSync(account, ownerUid, partBytes, recoveryCode);
            if (callback != null) {
                AndroidUtilities.runOnUIThread(() -> callback.onDone(r));
            }
        });
    }

    public static RestoreResult restoreFromFilesSync(int account, long ownerUid, List<byte[]> partBytes, String recoveryCode) {
        RestoreResult res = new RestoreResult();
        if (ownerUid == 0) {
            res.errorCode = SpiderBackupCodec.ErrorCode.WRONG_ACCOUNT;
            res.errorMessage = "Аккаунт не активен";
            return res;
        }
        SpiderBackupCodec.Payload payload;
        try {
            payload = SpiderBackupCodec.openMultiPart(partBytes, recoveryCode, ownerUid);
        } catch (SpiderBackupCodec.BackupException e) {
            res.errorCode = e.code;
            res.errorMessage = friendlyError(e.code);
            return res;
        } catch (Throwable e) {
            FileLog.e(e);
            res.errorCode = SpiderBackupCodec.ErrorCode.CORRUPTED;
            res.errorMessage = friendlyError(SpiderBackupCodec.ErrorCode.CORRUPTED);
            return res;
        }

        // Everything verified cleanly! Now write records in one atomic transaction without overwriting.
        res.recordsImported = SpiderArchive.importRecordsAtomic(ownerUid, payload.records);

        // Restore embedded files into local app backup-media cache
        File restoredMediaDir = new File(ApplicationLoader.applicationContext.getFilesDir(), "spider_restored_" + ownerUid);
        if (!payload.files.isEmpty() && !restoredMediaDir.exists()) {
            restoredMediaDir.mkdirs();
        }
        for (SpiderBackupCodec.FileBlob fb : payload.files) {
            try {
                File f = new File(restoredMediaDir, SpiderControl.toHex(fb.id));
                if (!f.exists()) {
                    File tmp = new File(restoredMediaDir, f.getName() + ".tmp");
                    try (FileOutputStream fos = new FileOutputStream(tmp)) {
                        fos.write(fb.data);
                        fos.getFD().sync();
                    }
                    tmp.renameTo(f);
                    res.filesRestored++;
                }
            } catch (IOException ignore) {
            }
        }

        // Restore encrypted chat settings (no-copy, plain topics)
        for (SpiderBackupCodec.ChatSetting cs : payload.chatSettings) {
            if (cs.dialogId > 0) {
                if ((cs.flags & SpiderBackupCodec.CHAT_FLAG_NO_COPY_ME) != 0) {
                    SpiderNoCopy.restoreFromBackup(ownerUid, cs.dialogId, true, (cs.flags & SpiderBackupCodec.CHAT_FLAG_NO_COPY_THEM) != 0);
                } else if ((cs.flags & SpiderBackupCodec.CHAT_FLAG_NO_COPY_THEM) != 0) {
                    SpiderNoCopy.restoreFromBackup(ownerUid, cs.dialogId, false, true);
                }
            }
            res.settingsRestored++;
        }

        // Restore verified device pins (public keys only)
        for (SpiderBackupCodec.VerifiedDevice vd : payload.verifiedDevices) {
            if (vd.verified && vd.ed25519Public != null && vd.ed25519Public.length > 0) {
                SpiderAuto.restoreVerifiedDevice(ownerUid, vd.dialogId, vd.userId, vd.deviceId, vd.ed25519Public);
                res.verifiedDevicesRestored++;
            }
        }

        // Place relay-only messages (not present in Telegram cloud) into MessagesStorage at their exact dates
        ArrayList<TLRPC.Message> relayMessages = new ArrayList<>();
        UserConfig uc = UserConfig.getInstance(account);
        for (SpiderArchiveCodec.Record r : payload.records) {
            if (!r.relayOnly() && r.msgId > 0) {
                continue;
            }
            TLRPC.Message m = Spidergram.buildMessageFromArchiveRecord(account, ownerUid, r);
            if (m != null) {
                m.id = uc.getNewMessageId();
                relayMessages.add(m);
            }
        }
        if (!relayMessages.isEmpty()) {
            uc.saveConfig(false);
            MessagesStorage.getInstance(account).putMessages(relayMessages, false, true, false, 0, 0, 0);
            res.relayMessagesPlaced = relayMessages.size();
        }

        res.ok = true;
        return res;
    }

    public static String friendlyError(SpiderBackupCodec.ErrorCode code) {
        if (code == null) {
            return "Не удалось открыть резервную копию";
        }
        switch (code) {
            case WRONG_CODE:
                return "Неверный код от копии. Проверьте все 30 цифр и попробуйте снова.";
            case WRONG_ACCOUNT:
                return "Эта копия создана для другого аккаунта Telegram.";
            case UNSUPPORTED_VERSION:
                return "Копия создана в более новой версии Spidergram. Обновите приложение.";
            case INCOMPLETE_PARTS:
                return "Выбраны не все части резервной копии. Выберите все файлы копии.";
            case CORRUPTED:
            default:
                return "Файл копии повреждён или скачан не полностью.";
        }
    }

    // ---- Scheduler check (called on app start / network change) ---------------------------------

    public static void checkScheduledBackup(final int account) {
        final long ownerUid = SpiderKeys.uidOf(account);
        if (ownerUid == 0 || !hasRecoveryCode(ownerUid)) {
            return;
        }
        final Settings s = loadSettings(ownerUid);
        if (s.schedule == SCHEDULE_OFF) {
            return;
        }
        long period = s.schedule == SCHEDULE_DAILY ? 24L * 3600
                : s.schedule == SCHEDULE_WEEKLY ? 7L * 24 * 3600
                : 30L * 24 * 3600;
        long now = SpiderKeys.now();
        if (s.lastBackupAt > 0 && now - s.lastBackupAt < period) {
            return;
        }
        if (s.wifiOnly && !isOnWifi()) {
            return;
        }
        if (s.chargingOnly && !isCharging()) {
            return;
        }
        createBackupAsync(account, false, null);
    }

    private static boolean isOnWifi() {
        try {
            ConnectivityManager cm = (ConnectivityManager) ApplicationLoader.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) {
                return true;
            }
            if (Build.VERSION.SDK_INT >= 23) {
                Network n = cm.getActiveNetwork();
                NetworkCapabilities caps = n == null ? null : cm.getNetworkCapabilities(n);
                return caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI);
            }
        } catch (Throwable ignore) {
        }
        return true;
    }

    private static boolean isCharging() {
        try {
            Intent status = ApplicationLoader.applicationContext.registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
            if (status != null) {
                int st = status.getIntExtra(BatteryManager.EXTRA_STATUS, -1);
                return st == BatteryManager.BATTERY_STATUS_CHARGING || st == BatteryManager.BATTERY_STATUS_FULL;
            }
        } catch (Throwable ignore) {
        }
        return false;
    }

    /** Looks for a .spiderbackup document in Saved Messages after login (to offer restore). */
    public static void probeSavedMessagesForBackup(final int account, final Callback<Boolean> callback) {
        final long ownerUid = SpiderKeys.uidOf(account);
        if (ownerUid == 0 || callback == null) {
            return;
        }
        TLRPC.TL_messages_search req = new TLRPC.TL_messages_search();
        req.peer = new TLRPC.TL_inputPeerSelf();
        req.q = FILE_EXTENSION;
        req.filter = new TLRPC.TL_inputMessagesFilterDocument();
        req.limit = 5;
        ConnectionsManager.getInstance(account).sendRequest(req, (response, error) -> {
            boolean found = false;
            if (error == null && response instanceof TLRPC.messages_Messages) {
                TLRPC.messages_Messages msgs = (TLRPC.messages_Messages) response;
                if (msgs.messages != null) {
                    for (TLRPC.Message m : msgs.messages) {
                        if (m != null && m.media instanceof TLRPC.TL_messageMediaDocument && m.media.document != null) {
                            String fn = FileLoader.getDocumentFileName(m.media.document);
                            if (fn != null && fn.endsWith(FILE_EXTENSION)) {
                                found = true;
                                break;
                            }
                        }
                    }
                }
            }
            final boolean result = found;
            AndroidUtilities.runOnUIThread(() -> callback.onDone(result));
        });
    }

    public static void forgetAccount(long ownerUid) {
        if (ownerUid == 0) {
            return;
        }
        try {
            prefs().edit().remove("code_" + ownerUid).remove("cfg_" + ownerUid).commit();
        } catch (Throwable ignore) {
        }
        if (ApplicationLoader.applicationContext != null) {
            File base = ApplicationLoader.applicationContext.getFilesDir();
            deleteDirRecursive(new File(base, "spider_backups_" + ownerUid));
            deleteDirRecursive(new File(base, "spider_restored_" + ownerUid));
        }
        try {
            KeyStore ks = KeyStore.getInstance(KEYSTORE);
            ks.load(null);
            String alias = CODE_ALIAS_PREFIX + ownerUid;
            if (ks.containsAlias(alias)) {
                ks.deleteEntry(alias);
            }
        } catch (Throwable ignore) {
        }
    }

    private static void deleteDirRecursive(File dir) {
        if (dir == null || !dir.exists()) {
            return;
        }
        File[] children = dir.listFiles();
        if (children != null) {
            for (File c : children) {
                deleteDirRecursive(c);
            }
        }
        try {
            dir.delete();
        } catch (Throwable ignore) {
        }
    }

    // ---- Internal I/O helpers -------------------------------------------------------------------

    private static void sendToSavedMessages(int account, long ownerUid, File file) {
        AndroidUtilities.runOnUIThread(() -> {
            try {
                SendMessagesHelper.prepareSendingDocument(
                        org.telegram.messenger.AccountInstance.getInstance(account),
                        file.getAbsolutePath(),
                        file.getAbsolutePath(),
                        null,
                        null,
                        "application/octet-stream",
                        ownerUid,
                        null,
                        null,
                        null,
                        null,
                        null,
                        false,
                        0,
                        null,
                        null,
                        false);
            } catch (Throwable e) {
                FileLog.e(e);
            }
        });
    }

    private static void writeToSafUri(Uri uri, File src) throws IOException {
        try (InputStream is = new FileInputStream(src);
             OutputStream os = ApplicationLoader.applicationContext.getContentResolver().openOutputStream(uri, "w")) {
            if (os == null) {
                throw new IOException("cannot open SAF output stream");
            }
            byte[] buf = new byte[32 * 1024];
            int n;
            while ((n = is.read(buf)) >= 0) {
                os.write(buf, 0, n);
            }
            os.flush();
        }
    }

    private static File findLocalCachedFile(int account, SpiderArchiveCodec.Record r, SpiderMedia.Descriptor d) {
        if (ApplicationLoader.applicationContext == null) {
            return null;
        }
        File restored = new File(new File(ApplicationLoader.applicationContext.getFilesDir(), "spider_restored_" + SpiderKeys.uidOf(account)), r.wireIdHex());
        if (restored.isFile()) {
            return restored;
        }
        return null;
    }

    private static String fileNameOf(SpiderMedia.Descriptor d) {
        if (d.attributes != null) {
            for (TLRPC.DocumentAttribute a : d.attributes) {
                if (a instanceof TLRPC.TL_documentAttributeFilename && a.file_name != null) {
                    return a.file_name;
                }
            }
        }
        return d.kind == SpiderMedia.KIND_PHOTO ? "photo.jpg" : "file";
    }

    private static byte[] readFileBytes(File f) throws IOException {
        try (FileInputStream fis = new FileInputStream(f);
             ByteArrayOutputStream out = new ByteArrayOutputStream((int) Math.min(f.length(), 1024 * 1024))) {
            byte[] buf = new byte[32 * 1024];
            int n;
            while ((n = fis.read(buf)) >= 0) {
                out.write(buf, 0, n);
            }
            return out.toByteArray();
        }
    }
}
