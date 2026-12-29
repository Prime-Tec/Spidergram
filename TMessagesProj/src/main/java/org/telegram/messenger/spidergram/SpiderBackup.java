/*
 * Spidergram: streaming encrypted backup manager, scheduler, Saved Messages / SAF I/O,
 * own-device history transfer receiver, and restore (A4 + A2).
 * Licensed under GNU GPL v. 2 or later, like the rest of this source tree.
 */

package org.telegram.messenger.spidergram;

import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.res.AssetFileDescriptor;
import android.database.Cursor;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.Uri;
import android.os.BatteryManager;
import android.os.Build;
import android.provider.DocumentsContract;
import android.provider.OpenableColumns;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.text.TextUtils;
import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONObject;
import org.telegram.messenger.AccountInstance;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.FileLoader;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.MessagesStorage;
import org.telegram.messenger.NotificationCenter;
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
import java.util.Calendar;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/**
 * Manages A4 streaming encrypted backups and A2 own-device history transfer import on Android:
 * <ul>
 *   <li>Protects the 30-digit recovery code ("код от копии") under Android Keystore.</li>
 *   <li>Streams backup creation disk-to-disk with O(64 KiB) working RAM directly from SQLite cursor
 *       and real decrypted / cached / relay media files (all 7 categories × 3 policies).</li>
 *   <li>Supports Saved Messages (marking success ONLY after real server message ID confirmation and
 *       retaining only the 2 most recent app-created batches) and SAF folder tree (creating documents
 *       via {@link DocumentsContract#createDocument} and pruning older app-created URIs).</li>
 *   <li>Runs automatic scheduled backups honoring {@code scheduleHour}, Wi-Fi, charging, and missed-slot
 *       catch-up on app resume; probes Saved Messages for existing backups on fresh installs; and
 *       automatically imports {@code .spiderhistory} transfers sent from another own device.</li>
 *   <li>Two-pass streaming restore (Verify all parts -> Apply without overwriting existing messages,
 *       streaming files directly to disk and preventing duplicate relay placement).</li>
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
    public static final String HISTORY_EXTENSION = ".spiderhistory";
    public static final long STALE_WARNING_SECONDS = 30L * 24 * 3600;
    public static final int KEEP_RECENT_BACKUPS = 2;

    private static final String PREFS = "spidergram_backup";
    private static final String KEYSTORE = "AndroidKeyStore";
    private static final String CODE_ALIAS_PREFIX = "spidergram-backup-code-";
    private static final String WRAPPED = "c1:";
    private static final String PLAIN = "p1:";

    private static final long RESUME_CHECK_INTERVAL_MS = 10L * 60L * 1000L;
    private static final long SAVED_DELIVERY_TIMEOUT_SEC = 180L;

    private static final ConcurrentHashMap<Long, Long> lastResumeCheckMs = new ConcurrentHashMap<>();
    private static final Set<Long> backupInFlight = Collections.newSetFromMap(new ConcurrentHashMap<>());
    private static final Set<String> historyImportsInFlight = Collections.newSetFromMap(new ConcurrentHashMap<>());
    private static final Set<Long> probedThisSession = Collections.newSetFromMap(new ConcurrentHashMap<>());

    public static final class Settings {
        public int schedule = SCHEDULE_WEEKLY;
        public int scheduleHour = 3; // 03:00 local time
        public boolean wifiOnly = true;
        public boolean chargingOnly = false;
        public int destination = DEST_SAVED_MESSAGES;
        public String folderUri = "";
        public String folderLabel = "";
        /** Per-category policy (7 entries, default FILE_POLICY_RELAY_ONLY = 0). */
        public int[] mediaPolicies = new int[SpiderBackupCodec.MEDIA_CATEGORY_COUNT];
        public long maxFileSizeBytes = 50L * 1024 * 1024; // 50 MiB default; 0 = unlimited
        public Set<Long> excludedDialogs = new HashSet<>();
        public long lastBackupAt;
        public int lastArchivedMsgDate;
        public String lastError = "";
        /** Flat list of Saved Messages IDs (kept in sync with savedMessageBackupBatches). */
        public List<Integer> savedMessageBackupIds = new ArrayList<>();
        /** Per-backup batches of Saved Messages IDs for clean 2-backup retention across multi-part backups. */
        public List<List<Integer>> savedMessageBackupBatches = new ArrayList<>();
        /** Per-backup batches of SAF document URIs / local file paths created by this app. */
        public List<List<String>> localBackupBatches = new ArrayList<>();
        public boolean recoveryCodeConfirmed;
        /** Set when Saved Messages probe finds an existing .spiderbackup on a fresh install. */
        public boolean backupFoundInSavedMessages;
        public boolean restorePromptDismissed;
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
        public List<Integer> deliveredMsgIds = new ArrayList<>();
        public List<String> writtenUris = new ArrayList<>();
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

    public static void dismissRestorePrompt(long ownerUid) {
        if (ownerUid == 0) return;
        Settings s = loadSettings(ownerUid);
        s.restorePromptDismissed = true;
        s.backupFoundInSavedMessages = false;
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
            s.scheduleHour = Math.max(0, Math.min(23, o.optInt("hour", 3)));
            s.wifiOnly = o.optBoolean("wifi", true);
            s.chargingOnly = o.optBoolean("charging", false);
            s.destination = o.optInt("dest", DEST_SAVED_MESSAGES);
            s.folderUri = o.optString("folder", "");
            s.folderLabel = o.optString("folderLabel", "");
            s.maxFileSizeBytes = o.optLong("maxFile", 50L * 1024 * 1024);
            s.lastBackupAt = o.optLong("lastAt", 0);
            s.lastArchivedMsgDate = o.optInt("lastMsgDate", 0);
            s.lastError = o.optString("lastErr", "");
            s.recoveryCodeConfirmed = o.optBoolean("codeOk", false);
            s.backupFoundInSavedMessages = o.optBoolean("foundSaved", false);
            s.restorePromptDismissed = o.optBoolean("promptDismissed", false);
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
            JSONArray savedBatches = o.optJSONArray("savedBatches");
            if (savedBatches != null) {
                for (int i = 0; i < savedBatches.length(); i++) {
                    JSONArray b = savedBatches.optJSONArray(i);
                    if (b == null) continue;
                    List<Integer> batch = new ArrayList<>();
                    for (int j = 0; j < b.length(); j++) {
                        int mid = b.optInt(j, 0);
                        if (mid > 0) {
                            batch.add(mid);
                            s.savedMessageBackupIds.add(mid);
                        }
                    }
                    if (!batch.isEmpty()) {
                        s.savedMessageBackupBatches.add(batch);
                    }
                }
            } else {
                JSONArray savedIds = o.optJSONArray("savedIds");
                if (savedIds != null) {
                    for (int i = 0; i < savedIds.length(); i++) {
                        int mid = savedIds.optInt(i, 0);
                        if (mid > 0) {
                            s.savedMessageBackupIds.add(mid);
                            s.savedMessageBackupBatches.add(Collections.singletonList(mid));
                        }
                    }
                }
            }
            JSONArray localBatches = o.optJSONArray("localBatches");
            if (localBatches != null) {
                for (int i = 0; i < localBatches.length(); i++) {
                    JSONArray b = localBatches.optJSONArray(i);
                    if (b == null) continue;
                    List<String> batch = new ArrayList<>();
                    for (int j = 0; j < b.length(); j++) {
                        String u = b.optString(j, "");
                        if (!u.isEmpty()) batch.add(u);
                    }
                    if (!batch.isEmpty()) {
                        s.localBackupBatches.add(batch);
                    }
                }
            } else {
                JSONArray localPaths = o.optJSONArray("localPaths");
                if (localPaths != null) {
                    for (int i = 0; i < localPaths.length(); i++) {
                        String p = localPaths.optString(i, "");
                        if (!p.isEmpty()) {
                            s.localBackupBatches.add(Collections.singletonList(p));
                        }
                    }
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
            o.put("hour", Math.max(0, Math.min(23, s.scheduleHour)));
            o.put("wifi", s.wifiOnly);
            o.put("charging", s.chargingOnly);
            o.put("dest", s.destination);
            o.put("folder", s.folderUri == null ? "" : s.folderUri);
            o.put("folderLabel", s.folderLabel == null ? "" : s.folderLabel);
            o.put("maxFile", s.maxFileSizeBytes);
            o.put("lastAt", s.lastBackupAt);
            o.put("lastMsgDate", s.lastArchivedMsgDate);
            o.put("lastErr", s.lastError == null ? "" : s.lastError);
            o.put("codeOk", s.recoveryCodeConfirmed);
            o.put("foundSaved", s.backupFoundInSavedMessages);
            o.put("promptDismissed", s.restorePromptDismissed);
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
            JSONArray savedBatches = new JSONArray();
            JSONArray flatSavedIds = new JSONArray();
            for (List<Integer> batch : s.savedMessageBackupBatches) {
                JSONArray ba = new JSONArray();
                for (Integer mid : batch) {
                    if (mid != null && mid > 0) {
                        ba.put(mid);
                        flatSavedIds.put(mid);
                    }
                }
                if (ba.length() > 0) savedBatches.put(ba);
            }
            o.put("savedBatches", savedBatches);
            o.put("savedIds", flatSavedIds);
            JSONArray localBatches = new JSONArray();
            for (List<String> batch : s.localBackupBatches) {
                JSONArray ba = new JSONArray();
                for (String u : batch) {
                    if (u != null && !u.isEmpty()) ba.put(u);
                }
                if (ba.length() > 0) localBatches.put(ba);
            }
            o.put("localBatches", localBatches);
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

    // ---- Calendar scheduler (honors scheduleHour + catch-up after offline/sleep) ----------------

    /**
     * Computes the most recent scheduled slot timestamp (Unix seconds) at {@code scheduleHour}:00
     * local time that is {@code <= nowSec}. Returns 0 if {@code schedule == SCHEDULE_OFF}.
     */
    public static long lastScheduledSlotUnix(long nowSec, int schedule, int scheduleHour) {
        if (schedule == SCHEDULE_OFF) {
            return 0;
        }
        int hour = Math.max(0, Math.min(23, scheduleHour));
        Calendar cal = Calendar.getInstance();
        cal.setTimeInMillis(nowSec * 1000L);
        cal.set(Calendar.MINUTE, 0);
        cal.set(Calendar.SECOND, 0);
        cal.set(Calendar.MILLISECOND, 0);
        cal.set(Calendar.HOUR_OF_DAY, hour);

        if (schedule == SCHEDULE_DAILY) {
            if (cal.getTimeInMillis() / 1000L > nowSec) {
                cal.add(Calendar.DAY_OF_MONTH, -1);
            }
        } else if (schedule == SCHEDULE_WEEKLY) {
            cal.set(Calendar.DAY_OF_WEEK, Calendar.SUNDAY);
            if (cal.getTimeInMillis() / 1000L > nowSec) {
                cal.add(Calendar.DAY_OF_YEAR, -7);
            }
        } else if (schedule == SCHEDULE_MONTHLY) {
            cal.set(Calendar.DAY_OF_MONTH, 1);
            if (cal.getTimeInMillis() / 1000L > nowSec) {
                cal.add(Calendar.MONTH, -1);
            }
        } else {
            return 0;
        }
        return cal.getTimeInMillis() / 1000L;
    }

    /** True if a scheduled backup should run now (including missed-slot catch-up when phone was off). */
    public static boolean isDueForScheduledBackup(long ownerUid, long nowSec) {
        if (ownerUid == 0 || !hasRecoveryCode(ownerUid)) {
            return false;
        }
        Settings s = loadSettings(ownerUid);
        if (!s.recoveryCodeConfirmed || s.schedule == SCHEDULE_OFF) {
            return false;
        }
        long slot = lastScheduledSlotUnix(nowSec, s.schedule, s.scheduleHour);
        return slot > 0 && s.lastBackupAt < slot;
    }

    /**
     * App-resume hook wired from {@code LaunchActivity.onResume}: drives scheduled backups,
     * incomplete archive backfill resume, Saved Messages {@code .spiderhistory} import, and
     * fresh-install {@code .spiderbackup} probe. Throttled to avoid redundant work.
     */
    public static void onAppResumed() {
        if (ApplicationLoader.applicationContext == null) {
            return;
        }
        long nowMs = System.currentTimeMillis();
        for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
            UserConfig uc = UserConfig.getInstance(a);
            if (uc == null || !uc.isClientActivated()) {
                continue;
            }
            final int account = a;
            final long uid = SpiderKeys.uidOf(account);
            if (uid == 0) {
                continue;
            }
            Long prev = lastResumeCheckMs.get(uid);
            if (prev != null && nowMs - prev < RESUME_CHECK_INTERVAL_MS) {
                continue;
            }
            lastResumeCheckMs.put(uid, nowMs);
            Utilities.globalQueue.postRunnable(() -> {
                SpiderArchive.scheduleBackfill(account);
                checkScheduledBackup(account);
                checkSavedMessagesHistoryTransfers(account);
                SpiderTransfers.retry(account, uid, 0);
                maybeProbeSavedMessagesForBackup(account);
            });
        }
    }

    public static void checkScheduledBackup(final int account) {
        final long ownerUid = SpiderKeys.uidOf(account);
        if (ownerUid == 0 || !isDueForScheduledBackup(ownerUid, SpiderKeys.now())) {
            return;
        }
        final Settings s = loadSettings(ownerUid);
        if (s.wifiOnly && !isOnWifi()) {
            return;
        }
        if (s.chargingOnly && !isCharging()) {
            return;
        }
        if (s.destination == DEST_SAVED_MESSAGES
                && ConnectionsManager.getInstance(account).getConnectionState() != ConnectionsManager.ConnectionStateConnected) {
            return;
        }
        createBackupAsync(account, false, null);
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
        final long[] bytes = new long[]{256};
        try {
            SpiderArchive.forEachRecord(ownerUid, s.excludedDialogs, r -> {
                est.recordsCount++;
                bytes[0] += 96 + (r.body == null ? 0 : r.body.length);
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
                            bytes[0] += fSize;
                        }
                    }
                }
            });
        } catch (IOException ignore) {
        }
        est.estimatedBytes = SpiderFile.paddedLength(bytes[0]);
        return est;
    }

    // ---- Strict settings & verified devices collection (Item 8) ---------------------------------

    public static List<SpiderBackupCodec.ChatSetting> collectChatSettings(long ownerUid, Settings s, Set<Long> extraDialogs) {
        List<SpiderBackupCodec.ChatSetting> out = new ArrayList<>();

        // 1. Global A5 defaults (dialogId == 0)
        SpiderSecurityPrefs.GlobalConfig gc = SpiderSecurityPrefs.getGlobal(ownerUid);
        SpiderBackupCodec.ChatSetting globalCs = new SpiderBackupCodec.ChatSetting();
        globalCs.dialogId = 0L;
        int gFlags = 0;
        if (gc.alwaysEncrypt) gFlags |= SpiderBackupCodec.CHAT_FLAG_ALWAYS_ENCRYPT;
        if (gc.noScreenshots) gFlags |= SpiderBackupCodec.CHAT_FLAG_NO_SCREENSHOTS;
        if (gc.noKeyboardLearning) gFlags |= SpiderBackupCodec.CHAT_FLAG_NO_KB_LEARN;
        if (gc.maxProtection) gFlags |= SpiderBackupCodec.CHAT_FLAG_MAX_PROTECTION;
        if (gc.confirmNewDevices) gFlags |= SpiderBackupCodec.CHAT_FLAG_CONFIRM_DEVICES;
        globalCs.flags = gFlags;
        globalCs.notifyMode = (byte) gc.notifyMode;
        out.add(globalCs);

        // 2. Per-chat settings: keys + archive + explicit A5 overrides
        Set<Long> chatIds = new HashSet<>();
        for (SpiderKeys.ChatRef ref : SpiderKeys.allEncryptedDialogs()) {
            if (ref.ownerUid == ownerUid && !s.excludedDialogs.contains(ref.dialogId)) {
                chatIds.add(ref.dialogId);
            }
        }
        for (Long did : SpiderKeys.switchedOff(ownerUid)) {
            if (!s.excludedDialogs.contains(did)) {
                chatIds.add(did);
            }
        }
        for (Long did : SpiderSecurityPrefs.listOverriddenDialogs(ownerUid)) {
            if (did != null && did != 0 && !s.excludedDialogs.contains(did)) {
                chatIds.add(did);
            }
        }
        if (extraDialogs != null) {
            for (Long did : extraDialogs) {
                if (did != null && did != 0 && !s.excludedDialogs.contains(did)) {
                    chatIds.add(did);
                }
            }
        }

        for (Long did : chatIds) {
            SpiderBackupCodec.ChatSetting cs = new SpiderBackupCodec.ChatSetting();
            cs.dialogId = did;
            int flags = 0;
            if (!SpiderKeys.isSendExplicitlyDisabled(ownerUid, did)) { // a chat that waits for its key is not one that was switched off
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
            SpiderSecurityPrefs.ChatOverride ov = SpiderSecurityPrefs.getChatOverride(ownerUid, did);
            flags |= SpiderBackupCodec.packChatOverrideBits(
                    ov.alwaysEncrypt,
                    ov.noScreenshots,
                    ov.noKeyboardLearning,
                    ov.maxProtection,
                    ov.confirmNewDevices
            );
            cs.flags = flags;
            cs.notifyMode = (byte) ov.notifyMode;
            cs.plainTopics = SpiderKeys.plainTopicsOf(ownerUid, did);
            out.add(cs);
        }
        return out;
    }

    private static List<SpiderBackupCodec.VerifiedDevice> collectVerifiedDevices(int account, long ownerUid, List<SpiderBackupCodec.ChatSetting> chatSettings) {
        List<SpiderBackupCodec.VerifiedDevice> out = new ArrayList<>();
        for (SpiderBackupCodec.ChatSetting cs : chatSettings) {
            if (cs.dialogId == 0) continue;
            List<SpiderAuto.Device> devs = SpiderAuto.devices(account, cs.dialogId);
            for (SpiderAuto.Device dv : devs) {
                if (dv == null || !dv.verified || dv.key == null) continue;
                int colon = dv.key.indexOf(':');
                if (colon <= 0 || colon >= dv.key.length() - 1) continue;
                long devId;
                try {
                    devId = Long.parseLong(dv.key.substring(colon + 1));
                } catch (NumberFormatException ignore) {
                    continue;
                }
                byte[] pub = SpiderAuto.publicEd25519Of(ownerUid, cs.dialogId, dv.userId, devId);
                if (pub == null || pub.length == 0) continue;
                SpiderBackupCodec.VerifiedDevice vd = new SpiderBackupCodec.VerifiedDevice();
                vd.dialogId = cs.dialogId;
                vd.userId = dv.userId;
                vd.deviceId = devId;
                vd.verified = true;
                vd.ed25519Public = pub;
                vd.label = dv.code == null ? "" : dv.code;
                out.add(vd);
            }
        }
        return out;
    }

    // ---- Streaming Backup Creation (Items 1, 3, 4, 6, 8) ----------------------------------------

    /** Creates an encrypted backup asynchronously and delivers it to Saved Messages or SAF folder. */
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
        return createBackupSync(account, ownerUid, manual, SpiderBackupCodec.KdfParams.defaults(), null);
    }

    /**
     * Streaming disk-to-disk backup creation.
     * Optional {@code overrideTargetDir} writes parts directly to that directory (used by local E2E tests).
     */
    public static BackupResult createBackupSync(
            int account,
            long ownerUid,
            boolean manual,
            SpiderBackupCodec.KdfParams kdf,
            File overrideTargetDir
    ) {
        BackupResult res = new BackupResult();
        if (ownerUid == 0) {
            res.error = "Аккаунт не активен";
            return res;
        }
        if (!backupInFlight.add(ownerUid)) {
            res.error = "Копия уже создаётся";
            return res;
        }
        Settings s = loadSettings(ownerUid);
        List<SpiderBackupCodec.FileEntrySource> resolvedFiles = new ArrayList<>();
        try {
            String code = getRecoveryCode(ownerUid);
            if (code == null) {
                res.error = "Сначала создайте код от копии";
                return res;
            }
            if (overrideTargetDir == null && s.destination == DEST_FOLDER && TextUtils.isEmpty(s.folderUri)) {
                res.error = "Выберите папку на телефоне для сохранения резервной копии";
                s.lastError = res.error;
                saveSettings(ownerUid, s);
                return res;
            }
            if (overrideTargetDir == null && s.destination == DEST_SAVED_MESSAGES
                    && ConnectionsManager.getInstance(account).getConnectionState() != ConnectionsManager.ConnectionStateConnected) {
                res.error = "Нет подключения к Telegram. Повторим при появлении сети.";
                s.lastError = res.error;
                saveSettings(ownerUid, s);
                return res;
            }

            // Flush any batched archive writes before snapshotting
            if (!SpiderArchive.flushBatchSync(ownerUid)) {
                res.error = "Не удалось сохранить ожидающие сообщения в архив. Проверьте свободное место.";
                s.lastError = res.error;
                saveSettings(ownerUid, s);
                return res;
            }

            int latestDate = SpiderArchive.latestMessageDate(ownerUid);
            if (!manual && latestDate > 0 && latestDate <= s.lastArchivedMsgDate && s.lastBackupAt > 0) {
                res.ok = true;
                res.skippedNoChanges = true;
                return res;
            }

            // Pass A over SQLite cursor (O(1) RAM per record): count records, collect dialogs, and resolve media entries
            final int[] recordCount = new int[1];
            final long[] coreBytes = new long[]{256};
            final Set<Long> archiveDialogs = new HashSet<>();
            SpiderArchive.forEachRecord(ownerUid, s.excludedDialogs, r -> {
                recordCount[0]++;
                archiveDialogs.add(r.dialogId);
                coreBytes[0] += 128 + (r.body == null ? 0 : r.body.length);
                if (!r.isMedia() || r.body == null) return;
                SpiderMedia.Descriptor d = SpiderMedia.Descriptor.unpack(r.body);
                if (d == null || !d.hasFile()) return;
                int cat = categorizeDescriptor(d);
                int policy = s.mediaPolicies[cat];
                if (policy == SpiderBackupCodec.FILE_POLICY_NONE) return;
                if (policy == SpiderBackupCodec.FILE_POLICY_RELAY_ONLY && !r.relayOnly()) return;
                long fSize = d.realSize >= 0 ? d.realSize : d.plainSize;
                if (s.maxFileSizeBytes > 0 && fSize > s.maxFileSizeBytes) return;

                SpiderBackupCodec.FileEntrySource entry = resolveMediaEntryForBackup(account, ownerUid, r, d, cat, s.maxFileSizeBytes);
                if (entry != null) {
                    resolvedFiles.add(entry);
                }
            });

            List<SpiderBackupCodec.ChatSetting> chatSettings = collectChatSettings(ownerUid, s, archiveDialogs);
            List<SpiderBackupCodec.VerifiedDevice> verifiedDevices = collectVerifiedDevices(account, ownerUid, chatSettings);
            coreBytes[0] += chatSettings.size() * 64L + verifiedDevices.size() * 128L;

            List<List<SpiderBackupCodec.FileEntrySource>> buckets = SpiderBackupCodec.partitionFilesForParts(
                    coreBytes[0], resolvedFiles, SpiderBackupCodec.DEFAULT_MAX_PART_BYTES);

            final int partCount = buckets.size();
            final long createdAt = SpiderKeys.now();
            final byte[] backupId = SpiderCrypto.randomBytes(SpiderBackupCodec.BACKUP_ID_BYTES);
            final String shortId = SpiderControl.toHex(SpiderCrypto.randomBytes(4));
            final SpiderBackupCodec.KdfParams effectiveKdf = kdf == null ? SpiderBackupCodec.KdfParams.defaults() : kdf;

            res.recordsCount = recordCount[0];
            res.filesCount = resolvedFiles.size();
            res.partsCount = partCount;

            if (overrideTargetDir != null) {
                if (!overrideTargetDir.exists()) overrideTargetDir.mkdirs();
                List<File> written = streamPartsToDirectory(
                        ownerUid, createdAt, s.excludedDialogs, chatSettings, verifiedDevices,
                        buckets, code, effectiveKdf, backupId, shortId, overrideTargetDir, res);
                res.writtenFiles = written;
                s.lastBackupAt = createdAt;
                s.lastArchivedMsgDate = latestDate;
                s.lastError = "";
                saveSettings(ownerUid, s);
                res.ok = true;
                return res;
            }

            if (s.destination == DEST_FOLDER) {
                List<String> createdUris = streamPartsToSafFolder(
                        ownerUid, createdAt, s.excludedDialogs, chatSettings, verifiedDevices,
                        buckets, code, effectiveKdf, backupId, shortId, Uri.parse(s.folderUri), res);
                res.writtenUris = createdUris;

                // Retain only the 2 most recent app-created SAF batches
                s.localBackupBatches.add(createdUris);
                while (s.localBackupBatches.size() > KEEP_RECENT_BACKUPS) {
                    List<String> oldBatch = s.localBackupBatches.remove(0);
                    deleteSafBatch(oldBatch);
                }
                s.lastBackupAt = createdAt;
                s.lastArchivedMsgDate = latestDate;
                s.lastError = "";
                saveSettings(ownerUid, s);
                res.ok = true;
                return res;
            }

            // DEST_SAVED_MESSAGES: stream to temp staging dir, upload & WAIT for real server msgId > 0!
            File stageDir = new File(ApplicationLoader.applicationContext.getFilesDir(), "spider_backups_" + ownerUid);
            if (!stageDir.exists()) {
                stageDir.mkdirs();
            }
            List<File> staged = streamPartsToDirectory(
                    ownerUid, createdAt, s.excludedDialogs, chatSettings, verifiedDevices,
                    buckets, code, effectiveKdf, backupId, shortId, stageDir, res);
            res.writtenFiles = staged;

            List<Integer> deliveredIds = new ArrayList<>(staged.size());
            try {
                for (File partFile : staged) {
                    int serverMsgId = sendToSavedMessagesSync(account, ownerUid, partFile);
                    if (serverMsgId <= 0) {
                        throw new IOException("Не удалось доставить копию в Избранное");
                    }
                    deliveredIds.add(serverMsgId);
                }
            } catch (Throwable deliveryErr) {
                // Clean up staged files and any partially delivered parts so we never lie about success
                if (!deliveredIds.isEmpty()) {
                    deleteSavedMessagesBatch(account, ownerUid, deliveredIds);
                }
                for (File f : staged) {
                    //noinspection ResultOfMethodCallIgnored
                    f.delete();
                }
                throw deliveryErr;
            }

            // All parts confirmed delivered by Telegram server! Clean staged copies and prune old batches > 2
            for (File f : staged) {
                //noinspection ResultOfMethodCallIgnored
                f.delete();
            }
            res.deliveredMsgIds = deliveredIds;
            s.savedMessageBackupBatches.add(deliveredIds);
            while (s.savedMessageBackupBatches.size() > KEEP_RECENT_BACKUPS) {
                List<Integer> oldBatch = s.savedMessageBackupBatches.remove(0);
                deleteSavedMessagesBatch(account, ownerUid, oldBatch);
            }
            s.savedMessageBackupIds.clear();
            for (List<Integer> batch : s.savedMessageBackupBatches) {
                s.savedMessageBackupIds.addAll(batch);
            }
            s.lastBackupAt = createdAt;
            s.lastArchivedMsgDate = latestDate;
            s.lastError = "";
            saveSettings(ownerUid, s);
            res.ok = true;
        } catch (Throwable e) {
            FileLog.e(e);
            res.ok = false;
            res.error = e.getMessage() == null || e.getMessage().isEmpty() ? "Не удалось создать копию" : e.getMessage();
            s.lastError = res.error;
            saveSettings(ownerUid, s);
        } finally {
            // Ensure any unconsumed temp relay files are deleted
            for (SpiderBackupCodec.FileEntrySource entry : resolvedFiles) {
                try {
                    entry.onFinished();
                } catch (Throwable ignore) {
                }
            }
            backupInFlight.remove(ownerUid);
        }
        return res;
    }

    private static List<File> streamPartsToDirectory(
            long ownerUid,
            long createdAt,
            Set<Long> excludedDialogs,
            List<SpiderBackupCodec.ChatSetting> chatSettings,
            List<SpiderBackupCodec.VerifiedDevice> verifiedDevices,
            List<List<SpiderBackupCodec.FileEntrySource>> buckets,
            String code,
            SpiderBackupCodec.KdfParams kdf,
            byte[] backupId,
            String shortId,
            File targetDir,
            BackupResult res
    ) throws IOException {
        List<File> written = new ArrayList<>(buckets.size());
        long totalBytes = 0;
        try {
            for (int i = 0; i < buckets.size(); i++) {
                final int partIdx = i;
                final List<SpiderBackupCodec.FileEntrySource> partFiles = buckets.get(i);
                String name = partFileName(shortId, i, buckets.size());
                File tmp = new File(targetDir, name + ".tmp");
                File dst = new File(targetDir, name);
                byte[] salt = SpiderCrypto.randomBytes(SpiderBackupCodec.SALT_BYTES);
                try (FileOutputStream fos = new FileOutputStream(tmp)) {
                    SpiderBackupCodec.sealPartStream(
                            ownerUid,
                            createdAt,
                            emitter -> emitPartItems(ownerUid, excludedDialogs, partIdx, chatSettings, verifiedDevices, partFiles, emitter),
                            code,
                            kdf,
                            salt,
                            backupId,
                            partIdx,
                            buckets.size(),
                            fos
                    );
                    fos.getFD().sync();
                } catch (IOException e) {
                    //noinspection ResultOfMethodCallIgnored
                    tmp.delete();
                    throw e;
                }
                if (dst.exists()) {
                    //noinspection ResultOfMethodCallIgnored
                    dst.delete();
                }
                if (!tmp.renameTo(dst)) {
                    //noinspection ResultOfMethodCallIgnored
                    tmp.delete();
                    throw new IOException("cannot finalize backup file");
                }
                written.add(dst);
                totalBytes += dst.length();
            }
            res.totalBytes = totalBytes;
            return written;
        } catch (IOException e) {
            for (File f : written) {
                //noinspection ResultOfMethodCallIgnored
                f.delete();
            }
            throw e;
        }
    }

    private static List<String> streamPartsToSafFolder(
            long ownerUid,
            long createdAt,
            Set<Long> excludedDialogs,
            List<SpiderBackupCodec.ChatSetting> chatSettings,
            List<SpiderBackupCodec.VerifiedDevice> verifiedDevices,
            List<List<SpiderBackupCodec.FileEntrySource>> buckets,
            String code,
            SpiderBackupCodec.KdfParams kdf,
            byte[] backupId,
            String shortId,
            Uri treeUri,
            BackupResult res
    ) throws IOException {
        ContentResolver cr = ApplicationLoader.applicationContext.getContentResolver();
        String treeDocId;
        try {
            treeDocId = DocumentsContract.getTreeDocumentId(treeUri);
        } catch (Throwable e) {
            throw new IOException("Нет доступа к выбранной папке. Выберите папку заново.");
        }
        Uri parentDocUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, treeDocId);
        List<String> createdUris = new ArrayList<>(buckets.size());
        long totalBytes = 0;
        try {
            for (int i = 0; i < buckets.size(); i++) {
                final int partIdx = i;
                final List<SpiderBackupCodec.FileEntrySource> partFiles = buckets.get(i);
                String name = partFileName(shortId, i, buckets.size());
                Uri docUri = DocumentsContract.createDocument(cr, parentDocUri, "application/octet-stream", name);
                if (docUri == null) {
                    throw new IOException("Не удалось создать файл в выбранной папке");
                }
                createdUris.add(docUri.toString());
                byte[] salt = SpiderCrypto.randomBytes(SpiderBackupCodec.SALT_BYTES);
                CountingOutputStream countingOut;
                try (OutputStream os = cr.openOutputStream(docUri, "w")) {
                    if (os == null) {
                        throw new IOException("Не удалось открыть файл в выбранной папке для записи");
                    }
                    countingOut = new CountingOutputStream(os);
                    SpiderBackupCodec.sealPartStream(
                            ownerUid,
                            createdAt,
                            emitter -> emitPartItems(ownerUid, excludedDialogs, partIdx, chatSettings, verifiedDevices, partFiles, emitter),
                            code,
                            kdf,
                            salt,
                            backupId,
                            partIdx,
                            buckets.size(),
                            countingOut
                    );
                    countingOut.flush();
                }
                totalBytes += countingOut.count;
            }
            res.totalBytes = totalBytes;
            return createdUris;
        } catch (Throwable e) {
            deleteSafBatch(createdUris);
            if (e instanceof IOException) throw (IOException) e;
            throw new IOException(e.getMessage() == null ? "Ошибка записи в папку" : e.getMessage(), e);
        }
    }

    private static void emitPartItems(
            long ownerUid,
            Set<Long> excludedDialogs,
            int partIdx,
            List<SpiderBackupCodec.ChatSetting> chatSettings,
            List<SpiderBackupCodec.VerifiedDevice> verifiedDevices,
            List<SpiderBackupCodec.FileEntrySource> partFiles,
            SpiderBackupCodec.ItemEmitter emitter
    ) throws IOException {
        if (partIdx == 0) {
            for (SpiderBackupCodec.ChatSetting cs : chatSettings) {
                emitter.emitChatSetting(cs);
            }
            for (SpiderBackupCodec.VerifiedDevice vd : verifiedDevices) {
                emitter.emitVerifiedDevice(vd);
            }
            final IOException[] ioErr = new IOException[1];
            SpiderArchive.forEachRecord(ownerUid, excludedDialogs, rec -> {
                if (ioErr[0] != null) return;
                try {
                    emitter.emitRecord(rec);
                } catch (IOException e) {
                    ioErr[0] = e;
                }
            });
            if (ioErr[0] != null) {
                throw ioErr[0];
            }
        }
        for (SpiderBackupCodec.FileEntrySource f : partFiles) {
            emitter.emitFile(f);
        }
    }

    private static String partFileName(String shortId, int index, int count) {
        return count == 1
                ? "spidergram-" + shortId + FILE_EXTENSION
                : String.format(Locale.US, "spidergram-%s.part%d-of-%d%s", shortId, index + 1, count, FILE_EXTENSION);
    }

    // ---- Two-pass Streaming Restore (Items 1, 6, 8, 9) ------------------------------------------

    /** Streaming restore directly from SAF content URIs (never buffers backup parts in RAM). */
    public static void restoreFromUrisAsync(
            final int account,
            final List<Uri> uris,
            final String recoveryCode,
            final Callback<RestoreResult> callback
    ) {
        final long ownerUid = SpiderKeys.uidOf(account);
        Utilities.globalQueue.postRunnable(() -> {
            List<SpiderBackupCodec.PartSource> sources = new ArrayList<>();
            if (uris != null) {
                for (Uri u : uris) {
                    if (u != null) {
                        sources.add(uriPartSource(u));
                    }
                }
            }
            RestoreResult r = restoreFromPartSourcesSync(account, ownerUid, sources, recoveryCode);
            if (callback != null) {
                AndroidUtilities.runOnUIThread(() -> callback.onDone(r));
            }
        });
    }

    /** Streaming restore directly from local disk files (used by E2E and CLI/tests). */
    public static RestoreResult restoreFromFileListSync(int account, long ownerUid, List<File> files, String recoveryCode) {
        List<SpiderBackupCodec.PartSource> sources = new ArrayList<>();
        if (files != null) {
            for (File f : files) {
                if (f != null) {
                    sources.add(SpiderBackupCodec.filePartSource(f));
                }
            }
        }
        return restoreFromPartSourcesSync(account, ownerUid, sources, recoveryCode);
    }

    public static RestoreResult restoreFromPartSourcesSync(
            int account,
            long ownerUid,
            List<SpiderBackupCodec.PartSource> partSources,
            String recoveryCode
    ) {
        RestoreResult res = new RestoreResult();
        if (ownerUid == 0) {
            res.errorCode = SpiderBackupCodec.ErrorCode.WRONG_ACCOUNT;
            res.errorMessage = "Аккаунт не активен";
            return res;
        }

        // Pass 1: Verify every part in full (headers, SHA-256, Argon2id once per part, all GCM/zlib/TLV, ownerUid)
        SpiderBackupCodec.VerifiedBackup verified;
        try {
            verified = SpiderBackupCodec.verifyBackupStream(partSources, recoveryCode, ownerUid);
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

        // Pass 2: Stream-apply verified parts using cached keys
        File restoredMediaDir = new File(ApplicationLoader.applicationContext.getFilesDir(), "spider_restored_" + ownerUid);
        List<SpiderArchiveCodec.Record> allRecords = new ArrayList<>();
        List<SpiderBackupCodec.ChatSetting> allSettings = new ArrayList<>();
        List<SpiderBackupCodec.VerifiedDevice> allDevices = new ArrayList<>();
        Map<String, File> pendingTmpFiles = new HashMap<>();

        try (SpiderBackupCodec.VerifiedBackup v = verified) {
            SpiderBackupCodec.applyVerifiedBackupStream(v, new SpiderBackupCodec.RestoreSink() {
                @Override
                public void onChatSetting(SpiderBackupCodec.ChatSetting cs) {
                    allSettings.add(cs);
                }

                @Override
                public void onVerifiedDevice(SpiderBackupCodec.VerifiedDevice vd) {
                    allDevices.add(vd);
                }

                @Override
                public void onRecord(SpiderArchiveCodec.Record rec) {
                    allRecords.add(rec);
                }

                @Override
                public OutputStream openFileSink(byte[] id, byte category, String name, long dataSize) throws IOException {
                    String wireHex = SpiderControl.toHex(id);
                    File existing = restoredMediaFile(ownerUid, wireHex);
                    if (existing != null && existing.isFile() && existing.length() > 0) {
                        return null; // already restored
                    }
                    if (!restoredMediaDir.exists()) {
                        restoredMediaDir.mkdirs();
                    }
                    String ext = safeExtension(name, category);
                    File tmp = new File(restoredMediaDir, wireHex + ext + ".tmp");
                    pendingTmpFiles.put(wireHex, tmp);
                    return new FileOutputStream(tmp);
                }

                @Override
                public void onFileCommitted(byte[] id, byte category, String name) throws IOException {
                    String wireHex = SpiderControl.toHex(id);
                    File tmp = pendingTmpFiles.remove(wireHex);
                    if (tmp == null) return;
                    String ext = safeExtension(name, category);
                    File dst = new File(restoredMediaDir, wireHex + ext);
                    try (FileInputStream fis = new FileInputStream(tmp)) {
                        fis.getFD().sync();
                    } catch (Throwable ignore) {
                    }
                    if (dst.exists()) {
                        //noinspection ResultOfMethodCallIgnored
                        dst.delete();
                    }
                    if (tmp.renameTo(dst)) {
                        SpiderArchive.rememberMediaPath(ownerUid, wireHex, dst.getAbsolutePath());
                        res.filesRestored++;
                    } else {
                        //noinspection ResultOfMethodCallIgnored
                        tmp.delete();
                    }
                }

                @Override
                public void onFileAborted(byte[] id) {
                    String wireHex = SpiderControl.toHex(id);
                    File tmp = pendingTmpFiles.remove(wireHex);
                    if (tmp != null && tmp.exists()) {
                        //noinspection ResultOfMethodCallIgnored
                        tmp.delete();
                    }
                }
            });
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

        // Write archive records in one atomic transaction; fail honestly if storage/keystore failed (< 0)!
        int imported = SpiderArchive.importRecordsAtomic(ownerUid, allRecords);
        if (imported < 0) {
            res.ok = false;
            res.errorCode = SpiderBackupCodec.ErrorCode.CORRUPTED;
            res.errorMessage = "Не удалось записать сообщения в локальный архив";
            return res;
        }
        res.recordsImported = imported;

        // Restore global + per-chat strict A5 settings, lock, NoCopy, and plain topics (Item 8)
        for (SpiderBackupCodec.ChatSetting cs : allSettings) {
            if (cs.dialogId == 0) {
                SpiderSecurityPrefs.GlobalConfig gc = new SpiderSecurityPrefs.GlobalConfig();
                gc.alwaysEncrypt = (cs.flags & SpiderBackupCodec.CHAT_FLAG_ALWAYS_ENCRYPT) != 0;
                gc.noScreenshots = (cs.flags & SpiderBackupCodec.CHAT_FLAG_NO_SCREENSHOTS) != 0;
                gc.noKeyboardLearning = (cs.flags & SpiderBackupCodec.CHAT_FLAG_NO_KB_LEARN) != 0;
                gc.maxProtection = (cs.flags & SpiderBackupCodec.CHAT_FLAG_MAX_PROTECTION) != 0;
                gc.confirmNewDevices = (cs.flags & SpiderBackupCodec.CHAT_FLAG_CONFIRM_DEVICES) != 0;
                int nm = cs.notifyMode & 0xff;
                gc.notifyMode = (nm >= SpiderSecurityPrefs.NOTIFY_NAME_AND_TEXT && nm <= SpiderSecurityPrefs.NOTIFY_NOTHING)
                        ? nm : SpiderSecurityPrefs.NOTIFY_NAME_AND_TEXT;
                SpiderSecurityPrefs.setGlobal(ownerUid, gc);
                res.settingsRestored++;
                continue;
            }
            if (cs.dialogId > 0) {
                boolean byMe = (cs.flags & SpiderBackupCodec.CHAT_FLAG_NO_COPY_ME) != 0;
                boolean byThem = (cs.flags & SpiderBackupCodec.CHAT_FLAG_NO_COPY_THEM) != 0;
                if (byMe || byThem) {
                    SpiderNoCopy.restoreFromBackup(ownerUid, cs.dialogId, byMe, byThem);
                }
            }
            SpiderSecurityPrefs.ChatOverride ov = SpiderSecurityPrefs.getChatOverride(ownerUid, cs.dialogId);
            ov.alwaysEncrypt = SpiderBackupCodec.extractChatOverride(cs.flags, SpiderBackupCodec.CHAT_OV_SHIFT_ALWAYS_ENCRYPT);
            ov.noScreenshots = SpiderBackupCodec.extractChatOverride(cs.flags, SpiderBackupCodec.CHAT_OV_SHIFT_NO_SCREENSHOTS);
            ov.noKeyboardLearning = SpiderBackupCodec.extractChatOverride(cs.flags, SpiderBackupCodec.CHAT_OV_SHIFT_NO_KB_LEARN);
            ov.maxProtection = SpiderBackupCodec.extractChatOverride(cs.flags, SpiderBackupCodec.CHAT_OV_SHIFT_MAX_PROTECTION);
            ov.confirmNewDevices = SpiderBackupCodec.extractChatOverride(cs.flags, SpiderBackupCodec.CHAT_OV_SHIFT_CONFIRM_DEVICES);
            int nm = cs.notifyMode & 0xff;
            if (nm >= SpiderSecurityPrefs.NOTIFY_INHERIT && nm <= SpiderSecurityPrefs.NOTIFY_NOTHING) {
                ov.notifyMode = nm;
            }
            SpiderSecurityPrefs.setChatOverride(ownerUid, cs.dialogId, ov);
            SpiderKeys.setSendEnabled(ownerUid, cs.dialogId, (cs.flags & SpiderBackupCodec.CHAT_FLAG_SEND) != 0);
            if (cs.plainTopics != null) {
                for (Long tid : cs.plainTopics) {
                    if (tid != null && tid > 0) {
                        SpiderKeys.setTopicPlain(ownerUid, cs.dialogId, tid, true);
                    }
                }
            }
            res.settingsRestored++;
        }

        // Restore verified device pins (public keys only)
        for (SpiderBackupCodec.VerifiedDevice vd : allDevices) {
            if (vd.verified && vd.ed25519Public != null && vd.ed25519Public.length > 0) {
                SpiderAuto.restoreVerifiedDevice(ownerUid, vd.dialogId, vd.userId, vd.deviceId, vd.ed25519Public);
                res.verifiedDevicesRestored++;
            }
        }

        // Place relay-only messages idempotently (skip already-placed records so repeat restore creates 0 duplicates!)
        res.relayMessagesPlaced = placeRelayRecordsIdempotent(account, ownerUid, allRecords);

        // Clear any fresh-install Saved Messages restore prompt once restore succeeds
        Settings s = loadSettings(ownerUid);
        if (s.backupFoundInSavedMessages) {
            s.backupFoundInSavedMessages = false;
            saveSettings(ownerUid, s);
        }

        res.ok = true;
        return res;
    }

    private static int placeRelayRecordsIdempotent(int account, long ownerUid, List<SpiderArchiveCodec.Record> records) {
        if (records == null || records.isEmpty()) {
            return 0;
        }
        ArrayList<TLRPC.Message> relayMessages = new ArrayList<>();
        ArrayList<String> placedWires = new ArrayList<>();
        UserConfig uc = UserConfig.getInstance(account);
        for (SpiderArchiveCodec.Record r : records) {
            if (!r.relayOnly() || r.msgId > 0) {
                continue;
            }
            String wireHex = r.wireIdHex();
            if (SpiderArchive.isRelayPlaced(ownerUid, wireHex)) {
                continue;
            }
            TLRPC.Message m = Spidergram.buildMessageFromArchiveRecord(account, ownerUid, r);
            if (m != null) {
                m.id = uc.getNewMessageId();
                relayMessages.add(m);
                placedWires.add(wireHex);
            }
        }
        if (relayMessages.isEmpty()) {
            return 0;
        }
        uc.saveConfig(false);
        MessagesStorage.getInstance(account).putMessages(relayMessages, false, true, false, 0, 0, 0);
        for (int i = 0; i < relayMessages.size(); i++) {
            SpiderArchive.markRelayPlaced(ownerUid, placedWires.get(i), relayMessages.get(i).id);
        }
        return relayMessages.size();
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

    // ---- Saved Messages probe & .spiderhistory receiver (Item 5) --------------------------------

    /** Looks for a .spiderbackup document in Saved Messages on fresh install (empty archive). */
    public static void maybeProbeSavedMessagesForBackup(final int account) {
        final long ownerUid = SpiderKeys.uidOf(account);
        if (ownerUid == 0 || !probedThisSession.add(ownerUid)) {
            return;
        }
        Settings s = loadSettings(ownerUid);
        if (s.restorePromptDismissed || s.lastBackupAt > 0 || SpiderArchive.hasAnyRecords(ownerUid)) {
            return;
        }
        probeSavedMessagesForBackup(account, found -> {
            if (found) {
                Settings cur = loadSettings(ownerUid);
                if (!cur.restorePromptDismissed && !SpiderArchive.hasAnyRecords(ownerUid)) {
                    cur.backupFoundInSavedMessages = true;
                    saveSettings(ownerUid, cur);
                }
            }
        });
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

    /** Called when an unencrypted document appears in Saved Messages: auto-imports .spiderhistory packets. */
    public static void onSavedMessagesDocument(final int account, final long ownerUid, final TLRPC.Message msg) {
        if (ownerUid == 0 || msg == null || msg.id <= 0
                || !(msg.media instanceof TLRPC.TL_messageMediaDocument) || msg.media.document == null) {
            return;
        }
        String fn = FileLoader.getDocumentFileName(msg.media.document);
        if (fn == null || !fn.endsWith(HISTORY_EXTENSION)) {
            return;
        }
        Utilities.globalQueue.postRunnable(() -> processHistoryTransferMessage(account, ownerUid, msg));
    }

    /** Scans Saved Messages for .spiderhistory packets sent by another own device and imports them. */
    public static void checkSavedMessagesHistoryTransfers(final int account) {
        final long ownerUid = SpiderKeys.uidOf(account);
        if (ownerUid == 0) {
            return;
        }
        TLRPC.TL_messages_search req = new TLRPC.TL_messages_search();
        req.peer = new TLRPC.TL_inputPeerSelf();
        req.q = HISTORY_EXTENSION;
        req.filter = new TLRPC.TL_inputMessagesFilterDocument();
        req.limit = 10;
        ConnectionsManager.getInstance(account).sendRequest(req, (response, error) -> {
            if (error != null || !(response instanceof TLRPC.messages_Messages)) {
                return;
            }
            TLRPC.messages_Messages msgs = (TLRPC.messages_Messages) response;
            if (msgs.messages == null) {
                return;
            }
            for (TLRPC.Message m : msgs.messages) {
                onSavedMessagesDocument(account, ownerUid, m);
            }
        });
    }

    private static void processHistoryTransferMessage(final int account, final long ownerUid, final TLRPC.Message msg) {
        String key = ownerUid + ":" + msg.id;
        if (isHistoryMsgImported(ownerUid, msg.id) || !historyImportsInFlight.add(key)) {
            return;
        }
        try {
            File local = FileLoader.getInstance(account).getPathToMessage(msg);
            if (local != null && local.isFile() && local.length() > 0) {
                importHistoryTransferFile(account, ownerUid, msg.id, local);
                historyImportsInFlight.remove(key);
                return;
            }
            final String attachName = FileLoader.getAttachFileName(msg.media.document);
            final NotificationCenter nc = NotificationCenter.getInstance(account);
            final NotificationCenter.NotificationCenterDelegate[] obs = new NotificationCenter.NotificationCenterDelegate[1];
            obs[0] = (id, acc, args) -> {
                if (args == null || args.length == 0 || !attachName.equals(args[0])) {
                    return;
                }
                nc.removeObserver(obs[0], NotificationCenter.fileLoaded);
                nc.removeObserver(obs[0], NotificationCenter.fileLoadFailed);
                Utilities.globalQueue.postRunnable(() -> {
                    try {
                        if (id == NotificationCenter.fileLoaded) {
                            File f = FileLoader.getInstance(account).getPathToMessage(msg);
                            if (f != null && f.isFile() && f.length() > 0) {
                                importHistoryTransferFile(account, ownerUid, msg.id, f);
                            }
                        }
                    } finally {
                        historyImportsInFlight.remove(key);
                    }
                });
            };
            AndroidUtilities.runOnUIThread(() -> {
                nc.addObserver(obs[0], NotificationCenter.fileLoaded);
                nc.addObserver(obs[0], NotificationCenter.fileLoadFailed);
                FileLoader.getInstance(account).loadFile(msg.media.document, msg, FileLoader.PRIORITY_NORMAL, 1);
            });
        } catch (Throwable e) {
            historyImportsInFlight.remove(key);
            FileLog.e(e);
        }
    }

    private static void importHistoryTransferFile(int account, long ownerUid, int msgId, File file) {
        if (file.length() <= 0 || file.length() > 64L * 1024L * 1024L) {
            return;
        }
        try {
            byte[] packet;
            try (FileInputStream fis = new FileInputStream(file);
                 ByteArrayOutputStream bos = new ByteArrayOutputStream((int) file.length())) {
                byte[] buf = new byte[16 * 1024];
                int n;
                while ((n = fis.read(buf)) >= 0) {
                    bos.write(buf, 0, n);
                }
                packet = bos.toByteArray();
            }
            int imported = SpiderAuto.importOwnHistoryTransfer(account, packet);
            if (imported >= 0) {
                markHistoryMsgImported(ownerUid, msgId);
                if (imported > 0) {
                    Spidergram.toast("Перенесено сообщений со старого устройства: " + imported);
                }
            }
        } catch (Throwable e) {
            FileLog.e(e);
        }
    }

    private static boolean isHistoryMsgImported(long ownerUid, int msgId) {
        Set<String> set = prefs().getStringSet("hist_done_" + ownerUid, Collections.emptySet());
        return set != null && set.contains(String.valueOf(msgId));
    }

    private static void markHistoryMsgImported(long ownerUid, int msgId) {
        Set<String> cur = prefs().getStringSet("hist_done_" + ownerUid, null);
        Set<String> next = cur == null ? new HashSet<>() : new HashSet<>(cur);
        next.add(String.valueOf(msgId));
        prefs().edit().putStringSet("hist_done_" + ownerUid, next).commit();
    }

    // ---- Account wipe on logout (Item 14) -------------------------------------------------------

    public static void forgetAccount(long ownerUid) {
        if (ownerUid == 0) {
            return;
        }
        lastResumeCheckMs.remove(ownerUid);
        probedThisSession.remove(ownerUid);
        try {
            prefs().edit()
                    .remove("code_" + ownerUid)
                    .remove("cfg_" + ownerUid)
                    .remove("hist_done_" + ownerUid)
                    .commit();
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
            //noinspection ResultOfMethodCallIgnored
            dir.delete();
        } catch (Throwable ignore) {
        }
    }

    // ---- Real media discovery & relay fallback (Item 1) -----------------------------------------

    /** Finds a restored or remembered local media file for a given wireIdHex. */
    public static File restoredMediaFile(long ownerUid, String wireHex) {
        if (ownerUid == 0 || TextUtils.isEmpty(wireHex) || ApplicationLoader.applicationContext == null) {
            return null;
        }
        String indexed = SpiderArchive.getMediaPath(ownerUid, wireHex);
        if (!TextUtils.isEmpty(indexed)) {
            File f = new File(indexed);
            if (f.isFile() && f.length() > 0) {
                return f;
            }
        }
        File dir = new File(ApplicationLoader.applicationContext.getFilesDir(), "spider_restored_" + ownerUid);
        if (!dir.isDirectory()) {
            return null;
        }
        File exact = new File(dir, wireHex);
        if (exact.isFile() && exact.length() > 0) {
            return exact;
        }
        File[] matches = dir.listFiles((d, name) -> name != null && name.startsWith(wireHex + ".") && !name.endsWith(".tmp"));
        if (matches != null && matches.length > 0 && matches[0].isFile() && matches[0].length() > 0) {
            return matches[0];
        }
        return null;
    }

    private static SpiderBackupCodec.FileEntrySource resolveMediaEntryForBackup(
            int account,
            long ownerUid,
            SpiderArchiveCodec.Record r,
            SpiderMedia.Descriptor d,
            int cat,
            long maxFileSizeBytes
    ) {
        String wireHex = r.wireIdHex();
        String name = fileNameOf(d);

        // 1. Restored media dir or SpiderArchive indexed media path (outgoing / decrypted incoming / relay)
        File found = restoredMediaFile(ownerUid, wireHex);

        // 2. Remembered decrypted message in SpiderMedia cache
        if (found == null && r.msgId > 0) {
            found = SpiderMedia.findCachedMediaForMessage(account, ownerUid, r.dialogId, r.msgId);
        }

        // 3. MessagesStorage lookup -> FileLoader decrypted cache path
        if (found == null && r.msgId > 0) {
            try {
                TLRPC.Message msg = MessagesStorage.getInstance(account).getMessage(r.dialogId, r.msgId);
                if (msg != null) {
                    if (!TextUtils.isEmpty(msg.attachPath)) {
                        File ap = new File(msg.attachPath);
                        if (ap.isFile() && ap.length() > 0) {
                            found = ap;
                        }
                    }
                    if (found == null) {
                        File cached = FileLoader.getInstance(account).getPathToMessage(msg);
                        if (cached != null && cached.isFile() && cached.length() > 0) {
                            found = cached;
                        }
                    }
                }
            } catch (Throwable ignore) {
            }
        }

        if (found != null && found.isFile() && found.length() > 0) {
            if (maxFileSizeBytes > 0 && found.length() > maxFileSizeBytes) {
                return null;
            }
            return SpiderBackupCodec.diskFileEntry(Arrays.copyOf(r.wireId, 16), (byte) cat, name, found, false);
        }

        // 4. Relay-only file missing locally: download & decrypt from Yandex backup channel on the fly!
        if (r.relayObjectId != null && r.relayObjectId.length == SpiderArchiveCodec.OBJECT_ID_BYTES && d.fileKey != null) {
            File tmpDir = new File(ApplicationLoader.applicationContext.getCacheDir(), "spider_bk_tmp");
            if (!tmpDir.exists()) tmpDir.mkdirs();
            File tmpCipher = new File(tmpDir, wireHex + ".enc");
            File tmpPlain = new File(tmpDir, wireHex + ".plain");
            try {
                long cipherSize = r.relayObjectSize > 0 ? r.relayObjectSize : d.cipherSize;
                SpiderRelay.downloadObject(SpiderControl.toHex(r.relayObjectId), cipherSize, tmpCipher, null);
                SpiderFile.decrypt(tmpCipher, tmpPlain, d.fileKey, d.plainSize, d.realSize);
                if (tmpPlain.isFile() && tmpPlain.length() > 0
                        && (maxFileSizeBytes <= 0 || tmpPlain.length() <= maxFileSizeBytes)) {
                    return SpiderBackupCodec.diskFileEntry(Arrays.copyOf(r.wireId, 16), (byte) cat, name, tmpPlain, true);
                }
                //noinspection ResultOfMethodCallIgnored
                tmpPlain.delete();
            } catch (Throwable e) {
                FileLog.e(e);
                //noinspection ResultOfMethodCallIgnored
                tmpPlain.delete();
            } finally {
                //noinspection ResultOfMethodCallIgnored
                tmpCipher.delete();
            }
        }
        return null;
    }

    // ---- Confirmed Saved Messages delivery & cleanup (Item 4) -----------------------------------

    private static int sendToSavedMessagesSync(final int account, final long ownerUid, final File file) throws IOException {
        final String targetName = file.getName();
        final String targetPath = file.getAbsolutePath();
        final CountDownLatch latch = new CountDownLatch(1);
        final AtomicInteger confirmedId = new AtomicInteger(0);
        final AtomicInteger trackedLocalId = new AtomicInteger(0);
        final AtomicReference<String> errorMsg = new AtomicReference<>(null);
        final NotificationCenter nc = NotificationCenter.getInstance(account);

        final NotificationCenter.NotificationCenterDelegate delegate = (id, acc, args) -> {
            if (args == null) return;
            if (id == NotificationCenter.didReceiveNewMessages && args.length >= 2) {
                long did = (Long) args[0];
                if (did != ownerUid) return;
                @SuppressWarnings("unchecked")
                ArrayList<org.telegram.messenger.MessageObject> list = (ArrayList<org.telegram.messenger.MessageObject>) args[1];
                if (list == null) return;
                for (org.telegram.messenger.MessageObject mo : list) {
                    if (mo == null || mo.messageOwner == null) continue;
                    TLRPC.Message m = mo.messageOwner;
                    if (matchesBackupMessage(m, targetName, targetPath)) {
                        if (m.id < 0) {
                            trackedLocalId.compareAndSet(0, m.id);
                        } else if (m.id > 0) {
                            confirmedId.compareAndSet(0, m.id);
                            latch.countDown();
                        }
                    }
                }
            } else if (id == NotificationCenter.messageReceivedByServer && args.length >= 4) {
                int oldId = (Integer) args[0];
                int newId = (Integer) args[1];
                TLRPC.Message m = args[2] instanceof TLRPC.Message ? (TLRPC.Message) args[2] : null;
                long peer = args[3] instanceof Long ? (Long) args[3] : 0L;
                if (peer != ownerUid) return;
                int local = trackedLocalId.get();
                if ((local != 0 && oldId == local) || matchesBackupMessage(m, targetName, targetPath)) {
                    if (newId > 0) {
                        confirmedId.set(newId);
                        latch.countDown();
                    }
                }
            } else if (id == NotificationCenter.messageSendError && args.length >= 1) {
                int failedId = (Integer) args[0];
                int local = trackedLocalId.get();
                if (local != 0 && failedId == local) {
                    errorMsg.set("Ошибка отправки копии в Избранное");
                    latch.countDown();
                }
            }
        };

        AndroidUtilities.runOnUIThread(() -> {
            nc.addObserver(delegate, NotificationCenter.didReceiveNewMessages);
            nc.addObserver(delegate, NotificationCenter.messageReceivedByServer);
            nc.addObserver(delegate, NotificationCenter.messageSendError);
            try {
                SendMessagesHelper.prepareSendingDocument(
                        AccountInstance.getInstance(account),
                        targetPath,
                        targetPath,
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
                errorMsg.set(e.getMessage() == null ? "Не удалось запустить отправку копии" : e.getMessage());
                latch.countDown();
            }
        });

        try {
            boolean done = latch.await(SAVED_DELIVERY_TIMEOUT_SEC, TimeUnit.SECONDS);
            if (!done) {
                throw new IOException("Время ожидания доставки копии в Избранное истекло");
            }
            if (errorMsg.get() != null) {
                throw new IOException(errorMsg.get());
            }
            return confirmedId.get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Отправка копии прервана");
        } finally {
            AndroidUtilities.runOnUIThread(() -> {
                nc.removeObserver(delegate, NotificationCenter.didReceiveNewMessages);
                nc.removeObserver(delegate, NotificationCenter.messageReceivedByServer);
                nc.removeObserver(delegate, NotificationCenter.messageSendError);
            });
        }
    }

    private static boolean matchesBackupMessage(TLRPC.Message m, String targetName, String targetPath) {
        if (m == null) return false;
        if (!TextUtils.isEmpty(m.attachPath) && (m.attachPath.equals(targetPath) || m.attachPath.endsWith("/" + targetName))) {
            return true;
        }
        if (m.media instanceof TLRPC.TL_messageMediaDocument && m.media.document != null) {
            String fn = FileLoader.getDocumentFileName(m.media.document);
            return targetName.equals(fn);
        }
        return false;
    }

    private static void deleteSavedMessagesBatch(final int account, final long ownerUid, final List<Integer> msgIds) {
        if (msgIds == null || msgIds.isEmpty()) return;
        ArrayList<Integer> copy = new ArrayList<>();
        for (Integer mid : msgIds) {
            if (mid != null && mid > 0) copy.add(mid);
        }
        if (copy.isEmpty()) return;
        AndroidUtilities.runOnUIThread(() -> {
            try {
                MessagesController.getInstance(account).deleteMessages(copy, null, null, ownerUid, 0, true, 0);
            } catch (Throwable e) {
                FileLog.e(e);
            }
        });
    }

    private static void deleteSafBatch(List<String> uris) {
        if (uris == null || ApplicationLoader.applicationContext == null) return;
        ContentResolver cr = ApplicationLoader.applicationContext.getContentResolver();
        for (String u : uris) {
            if (TextUtils.isEmpty(u)) continue;
            try {
                if (u.startsWith("content://")) {
                    DocumentsContract.deleteDocument(cr, Uri.parse(u));
                } else {
                    //noinspection ResultOfMethodCallIgnored
                    new File(u).delete();
                }
            } catch (Throwable ignore) {
            }
        }
    }

    // ---- SAF URI PartSource & helpers -----------------------------------------------------------

    private static SpiderBackupCodec.PartSource uriPartSource(final Uri uri) {
        return new SpiderBackupCodec.PartSource() {
            private long cachedSize = -1;

            @Override
            public long size() throws IOException {
                if (cachedSize >= 0) return cachedSize;
                ContentResolver cr = ApplicationLoader.applicationContext.getContentResolver();
                try (Cursor c = cr.query(uri, new String[]{OpenableColumns.SIZE}, null, null, null)) {
                    if (c != null && c.moveToFirst() && !c.isNull(0)) {
                        long sz = c.getLong(0);
                        if (sz > 0) {
                            cachedSize = sz;
                            return sz;
                        }
                    }
                } catch (Throwable ignore) {
                }
                try (AssetFileDescriptor afd = cr.openAssetFileDescriptor(uri, "r")) {
                    if (afd != null && afd.getLength() > 0) {
                        cachedSize = afd.getLength();
                        return cachedSize;
                    }
                } catch (Throwable ignore) {
                }
                // Fallback: count bytes streaming without buffering
                long total = 0;
                byte[] buf = new byte[32 * 1024];
                try (InputStream in = cr.openInputStream(uri)) {
                    if (in == null) throw new IOException("cannot open URI");
                    int n;
                    while ((n = in.read(buf)) >= 0) {
                        total += n;
                    }
                }
                cachedSize = total;
                return total;
            }

            @Override
            public InputStream open() throws IOException {
                InputStream in = ApplicationLoader.applicationContext.getContentResolver().openInputStream(uri);
                if (in == null) {
                    throw new IOException("cannot open backup URI");
                }
                return in;
            }
        };
    }

    private static final class CountingOutputStream extends OutputStream {
        private final OutputStream inner;
        long count;

        CountingOutputStream(OutputStream inner) {
            this.inner = inner;
        }

        @Override
        public void write(int b) throws IOException {
            inner.write(b);
            count++;
        }

        @Override
        public void write(byte[] b, int off, int len) throws IOException {
            inner.write(b, off, len);
            count += len;
        }

        @Override
        public void flush() throws IOException {
            inner.flush();
        }
    }

    private static boolean isOnWifi() {
        try {
            ConnectivityManager cm = (ConnectivityManager) ApplicationLoader.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return true;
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

    private static String fileNameOf(SpiderMedia.Descriptor d) {
        if (d.attributes != null) {
            for (TLRPC.DocumentAttribute a : d.attributes) {
                if (a instanceof TLRPC.TL_documentAttributeFilename && a.file_name != null) {
                    return a.file_name;
                }
            }
        }
        if (d.kind == SpiderMedia.KIND_PHOTO) return "photo.jpg";
        if (d.mime != null) {
            if (d.mime.contains("ogg")) return "voice.ogg";
            if (d.mime.contains("mp4")) return "video.mp4";
            if (d.mime.contains("mpeg") || d.mime.contains("mp3")) return "audio.mp3";
            if (d.mime.contains("webp")) return "sticker.webp";
            if (d.mime.contains("pdf")) return "document.pdf";
        }
        return "file";
    }

    private static String safeExtension(String name, byte category) {
        if (name != null) {
            int dot = name.lastIndexOf('.');
            if (dot >= 0 && dot < name.length() - 1) {
                String ext = name.substring(dot).toLowerCase(Locale.US);
                if (ext.length() <= 10 && ext.matches("\\.[a-z0-9]+")) {
                    return ext;
                }
            }
        }
        switch (category) {
            case SpiderBackupCodec.MEDIA_PHOTOS: return ".jpg";
            case SpiderBackupCodec.MEDIA_VIDEOS:
            case SpiderBackupCodec.MEDIA_ROUNDS: return ".mp4";
            case SpiderBackupCodec.MEDIA_VOICES: return ".ogg";
            case SpiderBackupCodec.MEDIA_MUSIC: return ".mp3";
            case SpiderBackupCodec.MEDIA_STICKERS_GIFS: return ".webp";
            default: return "";
        }
    }
}
