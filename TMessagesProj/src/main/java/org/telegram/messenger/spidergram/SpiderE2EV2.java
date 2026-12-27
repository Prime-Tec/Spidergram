/*
 * Spidergram: end-to-end tests for Release B (v2 protocol wiring, storage, UI, upgrade, benchmark).
 * Test branch only (spider-e2e).
 * Licensed under GNU GPL v. 2 or later, like the rest of this source tree.
 */

package org.telegram.messenger.spidergram;

import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.util.Base64;

import org.json.JSONObject;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.MessagesStorage;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ChatActivity;
import org.telegram.ui.Components.RecyclerListView;
import org.telegram.ui.LaunchActivity;

import java.io.File;
import java.io.FileInputStream;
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
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Release B (Part 2) on-device verification suite executed inside Android emulator (spider-e2e).
 */
final class SpiderE2EV2 {

    private static final long GROUP_V2_ID = 1999000110L;
    private static final long GROUP_V2 = -GROUP_V2_ID;
    private static final long GROUP_OFFLINE_ID = 1999000111L;
    private static final long GROUP_OFFLINE = -GROUP_OFFLINE_ID;
    private static final long GROUP_UPGRADE_ID = 1999000112L;
    private static final long GROUP_UPGRADE = -GROUP_UPGRADE_ID;
    private static final long GROUP_KILL_ID = 1999000113L;
    private static final long GROUP_KILL = -GROUP_KILL_ID;
    private static final long GROUP_BENCH_ID = 1999000114L;
    private static final long GROUP_BENCH = -GROUP_BENCH_ID;

    private static final long PEER_BOB = 777055L;
    private static final long PEER_CAROL = 777056L;
    private static final long PEER_OLD = 777057L;
    private static final long PEER_DAVE = 777058L;

    private SpiderE2EV2() {
    }

    /** In-memory v2 storage for fictional peer devices talking over mock transport + local relay. */
    private static final class MemStorage implements SpiderV2Engine.Storage {
        byte[] deviceMeta;
        final Map<Integer, byte[]> preKeys = new HashMap<>();
        final Map<Long, byte[]> chatMetas = new HashMap<>();
        final Map<String, SpiderV2Engine.EpochKeyRow> epochKeys = new HashMap<>();
        final Map<String, SpiderV2Engine.ArchiveEntry> archive = new HashMap<>();
        final Set<Long> backfillComplete = new HashSet<>();

        private static String ekKey(long chatId, byte[] epochId, byte kind, int senderIdx, int msgIndex) {
            return chatId + ":" + SpiderControl.toHex(epochId) + ":" + kind + ":" + senderIdx + ":" + msgIndex;
        }

        @Override public byte[] loadDeviceMeta() { return deviceMeta == null ? null : deviceMeta.clone(); }
        @Override public byte[] loadPreKey(int preKeyId) { byte[] b = preKeys.get(preKeyId); return b == null ? null : b.clone(); }
        @Override public byte[] loadChatMeta(long chatId) { byte[] b = chatMetas.get(chatId); return b == null ? null : b.clone(); }
        @Override public List<Long> listChatIds() { return new ArrayList<>(chatMetas.keySet()); }
        @Override public boolean isDialogBackfillComplete(long chatId) { return backfillComplete.contains(chatId); }

        @Override
        public SpiderV2Engine.EpochKeyRow getEpochKey(long chatId, byte[] epochId, byte kind, int senderIdx, int msgIndex) {
            SpiderV2Engine.EpochKeyRow r = epochKeys.get(ekKey(chatId, epochId, kind, senderIdx, msgIndex));
            return r == null ? null : r.copy();
        }

        @Override
        public SpiderV2Engine.EpochKeyRow findEpochKeyByWireId(long chatId, byte kind, byte[] wireId) {
            if (wireId == null) return null;
            for (SpiderV2Engine.EpochKeyRow r : epochKeys.values()) {
                if (r.chatId == chatId && r.kind == kind && r.wireId != null && Arrays.equals(r.wireId, wireId)) {
                    return r.copy();
                }
            }
            return null;
        }

        @Override
        public List<SpiderV2Engine.EpochKeyRow> listEpochKeys(long chatId, byte[] epochIdOrNull, byte kindOrZero) {
            List<SpiderV2Engine.EpochKeyRow> out = new ArrayList<>();
            for (SpiderV2Engine.EpochKeyRow r : epochKeys.values()) {
                if (r.chatId != chatId) continue;
                if (epochIdOrNull != null && !Arrays.equals(r.epochId, epochIdOrNull)) continue;
                if (kindOrZero != 0 && r.kind != kindOrZero) continue;
                out.add(r.copy());
            }
            return out;
        }

        @Override
        public SpiderV2Engine.ArchiveEntry getArchive(byte[] wireId) {
            return wireId == null ? null : archive.get(SpiderControl.toHex(wireId));
        }

        @Override
        public boolean commitBatch(String stage, SpiderV2Engine.Durability durability, List<SpiderV2Engine.WriteOp> ops) {
            for (SpiderV2Engine.WriteOp op : ops) {
                switch (op.type) {
                    case SAVE_DEVICE_META: deviceMeta = op.data.clone(); break;
                    case SAVE_PREKEY: preKeys.put(op.preKeyId, op.data.clone()); break;
                    case DELETE_PREKEY: preKeys.remove(op.preKeyId); break;
                    case SAVE_CHAT_META: chatMetas.put(op.chatId, op.data.clone()); break;
                    case PUT_EPOCH_KEY:
                        epochKeys.put(ekKey(op.row.chatId, op.row.epochId, op.row.kind, op.row.senderIdx, op.row.msgIndex),
                                op.row.copy());
                        break;
                    case DELETE_EPOCH_KEY:
                        epochKeys.remove(ekKey(op.chatId, op.epochId, op.kind, op.senderIdx, op.msgIndex));
                        break;
                    case DELETE_ALL_EPOCH_KEYS: {
                        String pref = op.chatId + ":" + SpiderControl.toHex(op.epochId) + ":";
                        epochKeys.keySet().removeIf(k -> k.startsWith(pref));
                        break;
                    }
                    case PUT_ARCHIVE:
                        archive.put(SpiderControl.toHex(op.archiveEntry.wireId), op.archiveEntry);
                        break;
                }
            }
            return true;
        }
    }

    /** A fictional v2 device backed by SpiderV2Engine that communicates over mock transport + local relay. */
    private static final class FictionalV2Peer {
        final long uid;
        final MemStorage storage = new MemStorage();
        final SpiderV2Engine engine;
        long clockOverrideSec = 0L;

        FictionalV2Peer(long uid, long explicitDeviceId) {
            this.uid = uid;
            this.engine = new SpiderV2Engine(uid, storage, () ->
                    clockOverrideSec > 0L ? clockOverrideSec : SpiderV2Manager.serverNowSeconds(0));
            this.engine.ensureInitialized(explicitDeviceId);
        }

        long deviceId() {
            return engine.deviceState().deviceId;
        }

        String key() {
            return uid + ":" + deviceId();
        }

        byte[] ed25519Pub() {
            return engine.deviceState().ed25519Pub.clone();
        }

        SpiderControl.Bundle asControlBundle() {
            SpiderV2Engine.DeviceState ds = engine.deviceState();
            SpiderV2Engine.PreKeyMeta pk = engine.currentPreKeyMeta();
            return new SpiderControl.Bundle(uid, ds.deviceId, ds.ed25519Pub.clone(), pk.x25519Pub.clone(), pk.mlkemPub.clone());
        }

        String announceWire(long wireChatId, boolean needEpoch) {
            return engine.buildAnnounce(wireChatId, needEpoch);
        }

        /** Posts a v2 control packet into an epoch's mailbox on the local relay server (10.0.2.2:8099). */
        void postControlToRelay(SpiderV2Engine.EpochState targetBoxEpoch, String controlWire) throws Exception {
            SpiderRelayCodec.Item item = new SpiderRelayCodec.Item();
            item.type = SpiderRelayCodec.TYPE_CONTROL;
            item.flags = SpiderRelayCodec.FLAG_RELAY_ONLY;
            item.userId = uid;
            item.deviceId = deviceId();
            item.date = SpiderV2Manager.serverNowSeconds(0);
            item.envelope = SpiderCodec.unwrapBytes(controlWire);
            byte[] sealed = SpiderRelayCodec.seal(item, targetBoxEpoch.relayKey, engine.deviceState().ed25519Priv);
            byte[] hidden = SpiderRelayCodec.hide(sealed, targetBoxEpoch.relayKey, targetBoxEpoch.relayItemKey);
            SpiderE2E.http(new JSONObject()
                    .put("op", "send")
                    .put("k", Base64.encodeToString(targetBoxEpoch.relayKey, Base64.NO_WRAP))
                    .put("d", Base64.encodeToString(hidden, Base64.NO_WRAP)));
        }
    }

    private static final class SimulatedCrash extends RuntimeException {
        SimulatedCrash(String stage) {
            super(stage);
        }
    }

    // ---- 1. Upgrade over live spider.35 data ----------------------------------------------------

    static void verifyUpgradeFromSpider35(SpiderE2E.Peer legacyPeer) {
        SpiderE2E.log("== Release B: verifying live upgrade from spider.35");
        SpiderE2E.check("B-upgrade: PEER/GROUP/FORUM remain enabled with keys",
                SpiderAuto.isAuto(0, SpiderE2E.PEER) && SpiderAuto.isAuto(0, SpiderE2E.GROUP)
                        && SpiderAuto.isAuto(0, SpiderE2E.FORUM)
                        && SpiderKeys.hasKeys(0, SpiderE2E.PEER)
                        && SpiderKeys.hasKeys(0, SpiderE2E.GROUP)
                        && SpiderKeys.hasKeys(0, SpiderE2E.FORUM), null);

        boolean peerVerified = false;
        for (SpiderAuto.Device d : SpiderAuto.devices(0, SpiderE2E.PEER)) {
            if (d.key.equals(legacyPeer.id.bundle.key())) {
                peerVerified = d.verified;
            }
        }
        SpiderE2E.check("B-upgrade: PEER safety verification survives code format update", peerVerified, null);

        String myCode = SpiderAuto.myDeviceCode(0);
        int digits = myCode == null ? 0 : myCode.replaceAll("[^0-9]", "").length();
        SpiderE2E.check("B-upgrade: device code updated to 24-digit Ed25519 format with 1-line notice",
                digits == 24 && SpiderV2Manager.hasCodeFormatNotice(SpiderE2E.ME),
                "code=" + myCode + " digits=" + digits + " notice=" + SpiderV2Manager.hasCodeFormatNotice(SpiderE2E.ME));

        SpiderE2E.check("B-upgrade: zero new pending device decisions",
                SpiderAuto.needsDecision(0, SpiderE2E.PEER).isEmpty()
                        && SpiderAuto.needsDecision(0, SpiderE2E.GROUP).isEmpty(),
                "peer=" + SpiderAuto.needsDecision(0, SpiderE2E.PEER).size()
                        + " group=" + SpiderAuto.needsDecision(0, SpiderE2E.GROUP).size());

        SpiderE2E.open(SpiderE2E.PEER);
        SpiderE2E.sleep(900);
        final boolean[] hasDialog = new boolean[1];
        SpiderE2E.ui(() -> {
            BaseFragment f = LaunchActivity.getLastFragment();
            hasDialog[0] = f != null && f.getVisibleDialog() != null;
        });
        SpiderE2E.check("B-upgrade: opening migrated chat shows zero new prompts", !hasDialog[0], null);
        SpiderE2E.back();

        SpiderE2E.check("B-upgrade: spider.35 history intact in PEER",
                SpiderE2E.find(SpiderE2E.PEER, "Ответ из приложения, исправленный") != null
                        && SpiderE2E.find(SpiderE2E.PEER, "Письмо после обновления") != null, null);
    }

    // ---- 2. Main Release B suite ----------------------------------------------------------------

    static void runAll(SpiderE2E.Peer legacyPeer, boolean upgraded) throws Exception {
        SpiderE2E.log("== Release B (Part 2): full Android v2 verification suite");
        SpiderV2Manager.setTestFreshServerTime(true);
        SpiderV2Manager.setTestClockOffsetSeconds(0L);
        try {
            testStorageSecureDeleteAndWal();
            testCrashAtEveryWritePoint();
            FictionalV2Peer bob = testTwoDevicesAndAllTenPoints();
            testOffline35Days();
            benchV2(bob);
            testV1ToV2UpgradeAndScreenshots(bob);
            prepareRealSigkill();
        } finally {
            SpiderV2Manager.setTestClockOffsetSeconds(0L);
            SpiderV2Manager.setTestFreshServerTime(true);
        }
    }

    // ---- Step 1 on-device: SQLite PRAGMA secure_delete=ON + WAL byte scan + Keystore ------------

    private static void testStorageSecureDeleteAndWal() throws Exception {
        SpiderE2E.log("== B-Step1: SQLite secure_delete=ON + WAL byte-scan on Android");
        final long testUid = 888777101L;
        SpiderArchive.forgetAccount(testUid);
        try {
            SpiderV2Store store = new SpiderV2Store(testUid);
            byte[] epochId = new byte[16];
            for (int i = 0; i < 16; i++) epochId[i] = (byte) (0xA1 + i);
            byte[] secretKey = new byte[32];
            for (int i = 0; i < 32; i++) secretKey[i] = (byte) (0x5A ^ (i * 7 + 3));
            byte[] wireId = new byte[16];
            for (int i = 0; i < 16; i++) wireId[i] = (byte) (0xC0 + i);
            byte[] wireHexAscii = SpiderControl.toHex(wireId).getBytes(StandardCharsets.US_ASCII);

            SpiderV2Engine.EpochKeyRow row = new SpiderV2Engine.EpochKeyRow(
                    777L, epochId, (byte) 1, 0, 7, secretKey, wireId, 1800000000L);
            store.commitBatch("test_put", SpiderV2Engine.Durability.FULL,
                    Collections.singletonList(SpiderV2Engine.WriteOp.putEpochKey(row)));

            File dbFile = SpiderArchive.dbFile(testUid);
            File walFile = new File(dbFile.getAbsolutePath() + "-wal");

            int secureDelete = -1;
            SpiderArchive.AccountDb liveAdb = SpiderArchive.openAccountDb(testUid);
            if (liveAdb != null) {
                try (Cursor c = liveAdb.db.rawQuery("PRAGMA secure_delete", null)) {
                    if (c.moveToFirst()) secureDelete = c.getInt(0);
                }
            }
            boolean rawSecretInDbOrWal = fileContains(dbFile, secretKey) || fileContains(walFile, secretKey);
            boolean wirePresentBefore = fileContains(dbFile, wireHexAscii) || fileContains(walFile, wireHexAscii);

            SpiderE2E.check("B-Step1: PRAGMA secure_delete=ON and raw msgKey never plaintext in .db/-wal",
                    secureDelete == 1 && !rawSecretInDbOrWal,
                    "dbExists=" + dbFile.exists() + " pragma=" + secureDelete + " rawFound=" + rawSecretInDbOrWal);
            SpiderE2E.check("B-Step1: row marker present in .db/-wal before delete",
                    wirePresentBefore, "dbLen=" + dbFile.length() + " walLen=" + walFile.length());

            store.commitBatch("test_del", SpiderV2Engine.Durability.FULL, Collections.singletonList(
                    SpiderV2Engine.WriteOp.deleteEpochKey(777L, epochId, (byte) 1, 0, 7)));
            store.checkpointNow();

            boolean wireAfterDb = fileContains(dbFile, wireHexAscii);
            boolean wireAfterWal = fileContains(walFile, wireHexAscii);
            long walLenAfter = walFile.exists() ? walFile.length() : 0L;
            SpiderE2E.check("B-Step1: deleted key row absent from .db AND -wal after checkpoint",
                    !wireAfterDb && !wireAfterWal && walLenAfter == 0L,
                    "inDb=" + wireAfterDb + " inWal=" + wireAfterWal + " walLen=" + walLenAfter);

            byte[] pkBlob = new byte[64];
            Arrays.fill(pkBlob, (byte) 0x3C);
            store.commitBatch("test_pk_put", SpiderV2Engine.Durability.FULL,
                    Collections.singletonList(SpiderV2Engine.WriteOp.savePreKey(42, pkBlob)));
            byte[] loadedPk = store.loadPreKey(42);
            SpiderE2E.check("B-Step1: pre-key roundtrips via Keystore/SQLite",
                    loadedPk != null && Arrays.equals(pkBlob, loadedPk), null);
            store.commitBatch("test_pk_del", SpiderV2Engine.Durability.FULL,
                    Collections.singletonList(SpiderV2Engine.WriteOp.deletePreKey(42)));
            store.checkpointNow();
            boolean aliasStillInKs = false;
            try {
                KeyStore ks = KeyStore.getInstance("AndroidKeyStore");
                ks.load(null);
                aliasStillInKs = ks.containsAlias("spidergram-prekey-" + testUid + "-42");
            } catch (Throwable ignore) {
            }
            SpiderE2E.check("B-Step1: deleted pre-key removed from SQLite and Keystore",
                    store.loadPreKey(42) == null && !aliasStillInKs, "aliasStill=" + aliasStillInKs);
        } finally {
            SpiderArchive.forgetAccount(testUid);
        }
    }

    // ---- Step 4: Crash at EVERY write point (5 stages x before/after = 10 boundaries) -----------

    private static void testCrashAtEveryWritePoint() throws Exception {
        SpiderE2E.log("== B-Step4: crash recovery at every write stage (real Android SQLite)");
        final long aliceUid = 888777102L;
        final long bobUid = 888777103L;
        final long chatId = -1999111222L;
        SpiderArchive.forgetAccount(aliceUid);
        try {
            final long[] clk = new long[]{1800000000L};
            FictionalV2Peer bob = new FictionalV2Peer(bobUid, 2002L);
            bob.clockOverrideSec = clk[0];
            bob.storage.backfillComplete.add(chatId);
            bob.engine.initFreshV2Chat(chatId, false);

            SpiderV2Store[] storeRef = new SpiderV2Store[1];
            SpiderV2Engine[] engRef = new SpiderV2Engine[1];
            Runnable reopenAlice = () -> {
                SpiderArchive.forgetInMemoryOnlyForTest(aliceUid);
                storeRef[0] = new SpiderV2Store(aliceUid);
                storeRef[0].rememberDialogMapping(chatId, chatId);
                engRef[0] = new SpiderV2Engine(aliceUid, storeRef[0], () -> clk[0]);
                engRef[0].ensureInitialized(1001L);
            };

            storeRef[0] = new SpiderV2Store(aliceUid);
            storeRef[0].rememberDialogMapping(chatId, chatId);
            engRef[0] = new SpiderV2Engine(aliceUid, storeRef[0], () -> clk[0]);
            engRef[0].ensureInitialized(1001L);
            engRef[0].initFreshV2Chat(chatId, false);
            bob.engine.onAnnounceV2(chatId, engRef[0].buildAnnounce(chatId, false), true);
            engRef[0].onAnnounceV2(chatId, bob.engine.buildAnnounce(chatId, false), true);

            // 1. prekey_rotate: beforeCommit & afterCommit
            int pkBefore = engRef[0].currentPreKeyMeta().preKeyId;
            clk[0] += 8L * 86400L;
            bob.clockOverrideSec = clk[0];
            storeRef[0].setCrashHook((stage, after) -> {
                if ("prekey_rotate".equals(stage) && !after) throw new SimulatedCrash("prekey_before");
            });
            boolean threw = false;
            try { engRef[0].maybeRotatePreKey(true); } catch (SimulatedCrash c) { threw = true; }
            reopenAlice.run();
            SpiderE2E.check("B-crash: prekey_rotate beforeCommit leaves previous preKey intact",
                    threw && engRef[0].currentPreKeyMeta().preKeyId == pkBefore
                            && storeRef[0].loadPreKey(pkBefore) != null, null);

            storeRef[0].setCrashHook((stage, after) -> {
                if ("prekey_rotate".equals(stage) && after) throw new SimulatedCrash("prekey_after");
            });
            threw = false;
            try { engRef[0].maybeRotatePreKey(true); } catch (SimulatedCrash c) { threw = true; }
            reopenAlice.run();
            int pkAfter = engRef[0].currentPreKeyMeta().preKeyId;
            SpiderE2E.check("B-crash: prekey_rotate afterCommit persists new preKey",
                    threw && pkAfter == pkBefore + 1 && storeRef[0].loadPreKey(pkAfter) != null, null);
            bob.engine.onAnnounceV2(chatId, engRef[0].buildAnnounce(chatId, false), true);

            // 2. epoch_rotate: beforeCommit & afterCommit
            storeRef[0].setCrashHook((stage, after) -> {
                if ("epoch_rotate".equals(stage) && !after) throw new SimulatedCrash("rot_before");
            });
            threw = false;
            try { engRef[0].rotateEpoch(chatId, true); } catch (SimulatedCrash c) { threw = true; }
            reopenAlice.run();
            SpiderE2E.check("B-crash: epoch_rotate beforeCommit leaves zero half-written epochs",
                    threw && engRef[0].chat(chatId).epochs.isEmpty(), null);

            storeRef[0].setCrashHook((stage, after) -> {
                if ("epoch_rotate".equals(stage) && after) throw new SimulatedCrash("rot_after");
            });
            threw = false;
            try { engRef[0].rotateEpoch(chatId, true); } catch (SimulatedCrash c) { threw = true; }
            reopenAlice.run();
            List<SpiderV2Engine.PendingEpochOutbox> outbox = engRef[0].pendingEpochPackets(chatId);
            boolean bobInstalledFromOutbox = false;
            for (SpiderV2Engine.PendingEpochOutbox p : outbox) {
                for (String pktWire : p.packets) {
                    SpiderV2Engine.ControlResult kr = bob.engine.onKeysV2(chatId, pktWire, true);
                    if (kr.accepted) bobInstalledFromOutbox = true;
                }
                engRef[0].confirmEpochPacketsSent(chatId, p.epochId);
            }
            SpiderE2E.check("B-crash: epoch_rotate afterCommit recovers outbox from SQLite and delivers to Bob",
                    threw && !outbox.isEmpty() && bobInstalledFromOutbox, "outbox=" + outbox.size());

            // 3. epoch_install: beforeCommit & afterCommit
            SpiderV2Engine.RotateResult bobRot = bob.engine.rotateEpoch(chatId, true);
            String bobKeysWire = bobRot.packets.get(0);
            storeRef[0].setCrashHook((stage, after) -> {
                if ("epoch_install".equals(stage) && !after) throw new SimulatedCrash("inst_before");
            });
            threw = false;
            try { engRef[0].onKeysV2(chatId, bobKeysWire, true); } catch (SimulatedCrash c) { threw = true; }
            reopenAlice.run();
            storeRef[0].setCrashHook((stage, after) -> {
                if ("epoch_install".equals(stage) && after) throw new SimulatedCrash("inst_after");
            });
            boolean threwAfter = false;
            try { engRef[0].onKeysV2(chatId, bobKeysWire, true); } catch (SimulatedCrash c) { threwAfter = true; }
            reopenAlice.run();
            SpiderV2Engine.ControlResult retryInst = engRef[0].onKeysV2(chatId, bobKeysWire, true);
            SpiderE2E.check("B-crash: epoch_install before/after rollback & replay consistency",
                    threw && threwAfter && "epoch_replay".equals(retryInst.reason),
                    "reason=" + retryInst.reason);

            // 4. pre_send_commit: beforeCommit & afterCommit
            int nextBefore = engRef[0].activeSendEpoch(chatId).sendChain.nextIndex;
            SpiderV2Store.ArchiveContext sCtx = new SpiderV2Store.ArchiveContext();
            sCtx.dialogId = chatId;
            sCtx.date = (int) clk[0];
            sCtx.out = true;
            sCtx.sentCacheKey = "crash-send-key-1";
            storeRef[0].setSingleArchiveContext(sCtx);
            storeRef[0].setCrashHook((stage, after) -> {
                if ("pre_send_commit".equals(stage) && !after) throw new SimulatedCrash("send_before");
            });
            threw = false;
            try {
                engRef[0].sendMessage(chatId, SpiderCodec.CONTEXT_MESSAGE, "До сбоя отправки".getBytes(StandardCharsets.UTF_8), false, false, true);
            } catch (SimulatedCrash c) { threw = true; }
            reopenAlice.run();
            int nextAfterRollback = engRef[0].activeSendEpoch(chatId).sendChain.nextIndex;
            SpiderE2E.check("B-crash: pre_send_commit beforeCommit preserves sendChain index",
                    threw && nextAfterRollback == nextBefore && storeRef[0].getSentCache("crash-send-key-1") == null,
                    "before=" + nextBefore + " after=" + nextAfterRollback);

            storeRef[0].setSingleArchiveContext(sCtx);
            storeRef[0].setCrashHook((stage, after) -> {
                if ("pre_send_commit".equals(stage) && after) throw new SimulatedCrash("send_after");
            });
            threwAfter = false;
            try {
                engRef[0].sendMessage(chatId, SpiderCodec.CONTEXT_MESSAGE, "После коммита отправки".getBytes(StandardCharsets.UTF_8), false, false, true);
            } catch (SimulatedCrash c) { threwAfter = true; }
            reopenAlice.run();
            int nextAfterCommit = engRef[0].activeSendEpoch(chatId).sendChain.nextIndex;
            List<SpiderArchiveCodec.Record> aliceArc = SpiderArchive.exportForDialog(aliceUid, chatId, 0);
            boolean sentRecInArchive = false;
            for (SpiderArchiveCodec.Record ar : aliceArc) {
                if (ar.body != null && "После коммита отправки".equals(new String(ar.body, StandardCharsets.UTF_8))) {
                    sentRecInArchive = true;
                }
            }
            SpiderE2E.check("B-crash: pre_send_commit afterCommit atomically commits chain advance + archive record",
                    threwAfter && nextAfterCommit == nextBefore + 1 && sentRecInArchive,
                    "next=" + nextAfterCommit + " arc=" + sentRecInArchive);

            // 5. recv_commit: beforeCommit & afterCommit
            SpiderV2Engine.SendResult bobMsg = bob.engine.sendMessage(
                    chatId, SpiderCodec.CONTEXT_MESSAGE, "Проверка recv_commit".getBytes(StandardCharsets.UTF_8), false, false, true);
            SpiderV2Store.ArchiveContext rCtx = new SpiderV2Store.ArchiveContext();
            rCtx.dialogId = chatId;
            rCtx.msgId = 55001;
            rCtx.date = (int) clk[0];
            storeRef[0].setSingleArchiveContext(rCtx);
            storeRef[0].setCrashHook((stage, after) -> {
                if ("recv_commit".equals(stage) && !after) throw new SimulatedCrash("recv_before");
            });
            threw = false;
            try {
                engRef[0].receiveMessage(chatId, SpiderCodec.CONTEXT_MESSAGE, bobMsg.wire, bobUid, false);
            } catch (SimulatedCrash c) { threw = true; }
            reopenAlice.run();
            storeRef[0].setSingleArchiveContext(rCtx);
            storeRef[0].setCrashHook((stage, after) -> {
                if ("recv_commit".equals(stage) && after) throw new SimulatedCrash("recv_after");
            });
            threwAfter = false;
            try {
                engRef[0].receiveMessage(chatId, SpiderCodec.CONTEXT_MESSAGE, bobMsg.wire, bobUid, false);
            } catch (SimulatedCrash c) { threwAfter = true; }
            reopenAlice.run();
            SpiderV2Engine.RecvResult fromArc = engRef[0].receiveMessage(chatId, SpiderCodec.CONTEXT_MESSAGE, bobMsg.wire, bobUid, false);
            SpiderE2E.check("B-crash: recv_commit before keeps key, after serves FROM_ARCHIVE",
                    threw && threwAfter && fromArc.status == SpiderV2Engine.RecvStatus.FROM_ARCHIVE
                            && "Проверка recv_commit".equals(new String(fromArc.body, StandardCharsets.UTF_8)),
                    fromArc.status);
        } finally {
            SpiderArchive.forgetAccount(aliceUid);
        }
    }

    // ---- Step 2 (all 10 items) + 2 fictional devices over mock transport + B4 + Admin 30d -------

    private static FictionalV2Peer testTwoDevicesAndAllTenPoints() throws Exception {
        SpiderE2E.log("== B-Step2: 2 fictional devices over mock transport + all 10 integration points");
        registerGroupInApp(GROUP_V2_ID, "Тест v2 чат", PEER_BOB, "Боб", "Тестов");

        SpiderAuto.enable(0, GROUP_V2);
        long wireChatId = Spidergram.wireChatId(SpiderE2E.ME, GROUP_V2);

        FictionalV2Peer bob = new FictionalV2Peer(PEER_BOB, 90011L);
        bob.storage.backfillComplete.add(wireChatId);
        bob.engine.initFreshV2Chat(wireChatId, false);

        // Exchange ANNOUNCE_V2 over mock transport (NOT Telegram)
        SpiderV2Engine.DeviceState meDs = SpiderV2Manager.deviceState(SpiderE2E.ME);
        String meAnnWire = SpiderV2Manager.buildAnnounceWireForTest(SpiderE2E.ME, GROUP_V2);
        bob.engine.onAnnounceV2(wireChatId, meAnnWire, true);

        String bobAnnWire = bob.announceWire(wireChatId, false);
        SpiderV2Manager.onControlV2(0, SpiderE2E.ME, GROUP_V2, PEER_BOB, bobAnnWire, SpiderE2E.now(), false, null);
        // Pin Bob in SpiderAuto via a mock control TLRPC.Message and approve him
        TLRPC.TL_message pinAnn = SpiderE2E.message(GROUP_V2, PEER_BOB, 98001, SpiderControl.announce(
                new SpiderControl.Identity(bob.asControlBundle(), bob.engine.deviceState().ed25519Priv,
                        new byte[32], new byte[0]),
                wireChatId, SpiderE2E.now()), SpiderE2E.now());
        SpiderAuto.onControl(SpiderE2E.ME, pinAnn, GROUP_V2, PEER_BOB);
        SpiderAuto.approve(0, GROUP_V2, bob.key());

        SpiderV2Manager.rotateEpoch(0, SpiderE2E.ME, GROUP_V2, true, null);
        List<SpiderV2Engine.PendingEpochOutbox> mePkts = SpiderV2Manager.peekAllEpochPacketsForTest(SpiderE2E.ME, GROUP_V2);
        boolean bobGotMeEpoch = false;
        for (SpiderV2Engine.PendingEpochOutbox p : mePkts) {
            for (String pktWire : p.packets) {
                SpiderV2Engine.ControlResult kr = bob.engine.onKeysV2(wireChatId, pktWire, true);
                if (kr.accepted) bobGotMeEpoch = true;
            }
        }
        SpiderV2Engine.RotateResult bobRot1 = bob.engine.rotateEpoch(wireChatId, true);
        for (String pktWire : bobRot1.packets) {
            SpiderV2Manager.onControlV2(0, SpiderE2E.ME, GROUP_V2, PEER_BOB, pktWire, SpiderE2E.now(), false, null);
        }
        if (bobRot1.ok && bobRot1.epochId != null) {
            bob.engine.confirmEpochPacketsSent(wireChatId, bobRot1.epochId);
        }
        SpiderV2Engine.EpochState bobEp1 = bob.engine.activeSendEpoch(wireChatId);
        SpiderE2E.check("B-2dev: fresh v2 chat established between ME and fictional Bob",
                SpiderV2Manager.isV2Chat(SpiderE2E.ME, GROUP_V2)
                        && SpiderV2Manager.hasSendableV2Epoch(SpiderE2E.ME, GROUP_V2)
                        && bobEp1 != null && (bobGotMeEpoch || bobRot1.ok),
                "isV2=" + SpiderV2Manager.isV2Chat(SpiderE2E.ME, GROUP_V2));

        // Batch receive (Item 8): 5 messages in reverse order in one beginMessageBatch/endMessageBatch
        String[] batchWires = new String[5];
        for (int i = 0; i < 5; i++) {
            byte[] body = Spidergram.Body.pack(SpiderE2E.ME, "Пакетное v2 сообщение #" + i, new ArrayList<>(), null, null);
            batchWires[i] = bob.engine.sendMessage(wireChatId, SpiderCodec.CONTEXT_MESSAGE, body, false, false, true).wire;
        }
        int baseDate = SpiderE2E.now() - 120;
        TLRPC.TL_message[] batchMsgs = new TLRPC.TL_message[5];
        Spidergram.beginMessageBatch(0);
        try {
            int prev = Spidergram.pushAccount(0);
            try {
                for (int i = 4; i >= 0; i--) {
                    batchMsgs[i] = SpiderE2E.message(GROUP_V2, PEER_BOB, 98010 + i, batchWires[i], baseDate + i);
                    Spidergram.onMessage(batchMsgs[i]);
                }
            } finally {
                Spidergram.popAccount(prev);
            }
        } finally {
            Spidergram.endMessageBatch(0);
        }
        boolean allBatchOk = true;
        for (int i = 0; i < 5; i++) {
            if (!("Пакетное v2 сообщение #" + i).equals(batchMsgs[i].message)) allBatchOk = false;
        }
        SpiderE2E.check("B-Item8: reverse-order batch receive decrypts all 5 v2 messages atomically",
                allBatchOk && SpiderMarks.isEncrypted(0, GROUP_V2, 98010), batchMsgs[0].message);

        // Item 2: KEYS_V2 over backup channel (local relay 10.0.2.2:8099) with 2-hop epoch chaining (Telegram down)
        SpiderV2Engine.RotateResult bobRot2 = bob.engine.rotateEpoch(wireChatId, true);
        SpiderV2Engine.EpochState bobEp2 = bob.engine.activeSendEpoch(wireChatId);
        for (String pktWire : bobRot2.packets) {
            bob.postControlToRelay(bobEp1, pktWire);
        }
        bob.engine.confirmEpochPacketsSent(wireChatId, bobRot2.epochId);

        SpiderV2Engine.RotateResult bobRot3 = bob.engine.rotateEpoch(wireChatId, true);
        SpiderV2Engine.EpochState bobEp3 = bob.engine.activeSendEpoch(wireChatId);
        for (String pktWire : bobRot3.packets) {
            bob.postControlToRelay(bobEp2, pktWire);
        }
        bob.engine.confirmEpochPacketsSent(wireChatId, bobRot3.epochId);

        SpiderRelay.pollDialogForKeys(SpiderE2E.ME, GROUP_V2);
        byte[] e3Body = Spidergram.Body.pack(SpiderE2E.ME, "Через цепочку эпох в запасном канале", new ArrayList<>(), null, null);
        String e3Wire = bob.engine.sendMessage(wireChatId, SpiderCodec.CONTEXT_MESSAGE, e3Body, false, false, true).wire;
        TLRPC.Message e3Msg = SpiderE2E.fromTelegram(0, GROUP_V2, PEER_BOB, 98050, e3Wire, SpiderE2E.now());
        SpiderE2E.check("B-Item2: KEYS_V2 chain-hops E1->E2->E3 via backup channel without Telegram",
                "Через цепочку эпох в запасном канале".equals(e3Msg.message), e3Msg.message);

        // Item 3: UNKNOWN_EPOCH arrives first -> waits -> KEYS_V2 placed on relay -> auto-decrypts into archive
        SpiderV2Engine.RotateResult bobRot4 = bob.engine.rotateEpoch(wireChatId, true);
        // Mark E4 confirmed on Bob (as if Bob sent KEYS_V2(E4), but ME hasn't received it yet!) so Bob sends in E4!
        bob.engine.confirmEpochPacketsSent(wireChatId, bobRot4.epochId);
        byte[] e4Body = Spidergram.Body.pack(SpiderE2E.ME, "Открылось само после прихода ключа E4", new ArrayList<>(), null, null);
        String e4Wire = bob.engine.sendMessage(wireChatId, SpiderCodec.CONTEXT_MESSAGE, e4Body, false, false, true).wire;
        TLRPC.Message waitingMsg = SpiderE2E.fromTelegram(0, GROUP_V2, PEER_BOB, 98100, e4Wire, SpiderE2E.now());
        SpiderE2E.check("B-Item3: unknown epoch initially shows waiting placeholder",
                SpiderStrings.V2_WAITING_KEY.equals(waitingMsg.message), waitingMsg.message);
        for (String pktWire : bobRot4.packets) {
            bob.postControlToRelay(bobEp3, pktWire);
        }
        SpiderRelay.pollDialogForKeys(SpiderE2E.ME, GROUP_V2);
        SpiderE2E.await("B-Item3: pending unknown-epoch wire auto-decrypts into archive on key arrival", 10000, () -> {
            SpiderArchiveCodec.Record r = SpiderArchive.get(SpiderE2E.ME, SpiderRelayCodec.wireIdBytes(e4Wire));
            if (r == null || r.body == null) return false;
            Spidergram.Body b = Spidergram.Body.unpack(r.body);
            return b != null && "Открылось само после прихода ключа E4".equals(b.text);
        }, () -> "pending not yet decrypted");

        // Item 4: Retry / resend reuses identical wire without advancing sendChain
        TLRPC.InputPeer gPeer = MessagesController.getInstance(0).getInputPeer(GROUP_V2);
        int sendIdxBefore = SpiderV2Manager.activeSendIndexForTest(SpiderE2E.ME, GROUP_V2);
        TLRPC.TL_messages_sendMessage req1 = new TLRPC.TL_messages_sendMessage();
        req1.peer = gPeer;
        req1.random_id = 555001122L;
        req1.message = "Идемпотентный повтор отправки";
        Runnable undo1 = Spidergram.beforeWire(req1, 0);
        String wire1 = req1.message;
        if (undo1 != null) undo1.run();
        int sendIdxAfter1 = SpiderV2Manager.activeSendIndexForTest(SpiderE2E.ME, GROUP_V2);

        TLRPC.TL_messages_sendMessage req2 = new TLRPC.TL_messages_sendMessage();
        req2.peer = gPeer;
        req2.random_id = 555001122L;
        req2.message = "Идемпотентный повтор отправки";
        Runnable undo2 = Spidergram.beforeWire(req2, 0);
        String wire2 = req2.message;
        if (undo2 != null) undo2.run();
        int sendIdxAfter2 = SpiderV2Manager.activeSendIndexForTest(SpiderE2E.ME, GROUP_V2);
        notifySent(GROUP_V2, 98150, 555001122L, "Идемпотентный повтор отправки");
        SpiderE2E.check("B-Item4: resend reuses identical wire and does not advance sendChain",
                wire1 != null && wire1.equals(wire2) && sendIdxAfter1 == sendIdxBefore + 1 && sendIdxAfter2 == sendIdxAfter1,
                "idx=" + sendIdxBefore + "->" + sendIdxAfter1 + "->" + sendIdxAfter2);

        // Item 5: Edit arriving BEFORE original leaves 1 record with edited text
        byte[] origBody = Spidergram.Body.pack(SpiderE2E.ME, "Старый оригинал", new ArrayList<>(), null, null);
        String origWire = bob.engine.sendMessage(wireChatId, SpiderCodec.CONTEXT_MESSAGE, origBody, false, false, true).wire;
        byte[] editBody = Spidergram.Body.pack(SpiderE2E.ME, "Свежая правка раньше оригинала", new ArrayList<>(), null, null);
        String editWire = bob.engine.sendMessage(wireChatId, SpiderCodec.CONTEXT_MESSAGE, editBody, false, false, true).wire;
        int tOrig = SpiderE2E.now() - 20;
        int tEdit = tOrig + 15;
        SpiderE2E.fromTelegram(0, GROUP_V2, PEER_BOB, 98200, editWire, tOrig, tEdit);
        SpiderE2E.fromTelegram(0, GROUP_V2, PEER_BOB, 98200, origWire, tOrig, 0);
        SpiderArchive.flushBatchSync(SpiderE2E.ME);
        List<SpiderArchiveCodec.Record> allGroupRecs = SpiderArchive.exportForDialog(SpiderE2E.ME, GROUP_V2, 0);
        int countFor98200 = 0;
        String textFor98200 = null;
        for (SpiderArchiveCodec.Record r : allGroupRecs) {
            if (r.msgId == 98200) {
                countFor98200++;
                Spidergram.Body b = Spidergram.Body.unpack(r.body);
                textFor98200 = b == null ? null : b.text;
            }
        }
        SpiderE2E.check("B-Item5: edit arriving before original keeps 1 record with edited text",
                countFor98200 == 1 && "Свежая правка раньше оригинала".equals(textFor98200),
                "count=" + countFor98200 + " text=" + textFor98200);

        // Subsystems (§7): SERVICE_V2 draft & call (run BEFORE Item 7 clock-skew test!)
        String draftWire = SpiderV2Manager.sealDraft(SpiderE2E.ME, GROUP_V2, "Секретный черновик v2".getBytes(StandardCharsets.UTF_8));
        byte[] openedDraft = draftWire == null ? null : SpiderV2Manager.openDraft(SpiderE2E.ME, draftWire);
        String callWire = SpiderV2Manager.sealCallMessage(SpiderE2E.ME, GROUP_V2, 12345L, SpiderE2E.ME, "Привет в звонке".getBytes(StandardCharsets.UTF_8));
        byte[] openedCall = callWire == null ? null : SpiderV2Manager.openCallMessage(SpiderE2E.ME, GROUP_V2, 12345L, SpiderE2E.ME, callWire);
        SpiderE2E.check("B-§7: SERVICE_V2 draft and call message roundtrip",
                openedDraft != null && "Секретный черновик v2".equals(new String(openedDraft, StandardCharsets.UTF_8))
                        && openedCall != null && "Привет в звонке".equals(new String(openedCall, StandardCharsets.UTF_8)),
                "draft=" + (draftWire != null) + "/" + (openedDraft != null) + " call=" + (callWire != null) + "/" + (openedCall != null));

        // Item 7: Server clock guard (without fresh server time, neither markSynced nor partial maintenance runs)
        SpiderV2Manager.setTestBlockServerTimeForTest(true);
        SpiderV2Manager.setTestFreshServerTime(false);
        SpiderV2Manager.setTestClockOffsetSeconds(40L * 86400L);
        int pkBeforeClockTest = SpiderV2Manager.deviceState(SpiderE2E.ME).preKeys.size();
        int curPkBeforeClockTest = SpiderV2Manager.deviceState(SpiderE2E.ME).currentPreKeyId;
        try {
            SpiderV2Manager.onTelegramSynced(0);
            SpiderV2Manager.onRelayPollFinished(SpiderE2E.ME, true);
            SpiderE2E.sleep(300);
        } finally {
            SpiderV2Manager.setTestClockOffsetSeconds(0L);
            SpiderV2Manager.setTestFreshServerTime(true);
            SpiderV2Manager.setTestBlockServerTimeForTest(false);
        }
        int pkAfterClockTest = SpiderV2Manager.deviceState(SpiderE2E.ME).preKeys.size();
        int curPkAfterClockTest = SpiderV2Manager.deviceState(SpiderE2E.ME).currentPreKeyId;
        SpiderE2E.check("B-Item7: unverified clock jump does not rotate or prune pre-keys",
                pkAfterClockTest == pkBeforeClockTest && curPkAfterClockTest == curPkBeforeClockTest,
                "count=" + pkBeforeClockTest + "->" + pkAfterClockTest + " cur=" + curPkBeforeClockTest + "->" + curPkAfterClockTest);

        // Item 8: Concurrency (8 threads simultaneously sending through single per-account engine)
        CountDownLatch concLatch = new CountDownLatch(8);
        AtomicInteger concErrs = new AtomicInteger(0);
        for (int t = 0; t < 8; t++) {
            final int tid = t;
            new Thread(() -> {
                try {
                    for (int k = 0; k < 5; k++) {
                        TLRPC.TL_messages_sendMessage r = new TLRPC.TL_messages_sendMessage();
                        r.peer = gPeer;
                        r.random_id = 660000L + tid * 100L + k;
                        r.message = "Параллельно " + tid + "-" + k;
                        Runnable u = Spidergram.beforeWire(r, 0);
                        if (u != null) u.run();
                        notifySent(GROUP_V2, 98600 + tid * 10 + k, r.random_id, "Параллельно " + tid + "-" + k);
                    }
                } catch (Throwable e) {
                    concErrs.incrementAndGet();
                } finally {
                    concLatch.countDown();
                }
            }).start();
        }
        boolean concDone = concLatch.await(30, TimeUnit.SECONDS);
        SpiderE2E.check("B-Item8: 8 concurrent threads send through single per-account engine cleanly",
                concDone && concErrs.get() == 0, "done=" + concDone + " errs=" + concErrs.get());

        // Item 9: Hidden places after v2 key erasure (re-open from archive, search dialog list, SpiderPush)
        byte[] hiddenBody = Spidergram.Body.pack(SpiderE2E.ME, "Текст после стирания ключа v2", new ArrayList<>(), null, null);
        String hiddenWire = bob.engine.sendMessage(wireChatId, SpiderCodec.CONTEXT_MESSAGE, hiddenBody, false, false, true).wire;
        TLRPC.Message hiddenFirst = SpiderE2E.fromTelegram(0, GROUP_V2, PEER_BOB, 98250, hiddenWire, SpiderE2E.now());
        TLRPC.Message hiddenSecond = SpiderE2E.fromTelegram(0, GROUP_V2, PEER_BOB, 98250, hiddenWire, SpiderE2E.now());
        TLRPC.TL_message rawCipherMsg = SpiderE2E.message(GROUP_V2, PEER_BOB, 98251, hiddenWire, SpiderE2E.now());
        MessageObject rawMo = new MessageObject(0, rawCipherMsg, false, false);
        String pushText = SpiderPush.textOf(rawMo);
        boolean v2InAllEncrypted = false;
        for (SpiderKeys.ChatRef ref : SpiderKeys.allEncryptedDialogs()) {
            if (ref.ownerUid == SpiderE2E.ME && ref.dialogId == GROUP_V2) {
                v2InAllEncrypted = true;
                break;
            }
        }
        SpiderE2E.check("B-Item9: archive serves reopened/reply/pinned, search includes v2 chat, push hides ciphertext",
                "Текст после стирания ключа v2".equals(hiddenFirst.message)
                        && "Текст после стирания ключа v2".equals(hiddenSecond.message)
                        && pushText != null && !pushText.equals(hiddenWire)
                        && pushText.contains("Шифрованное сообщение")
                        && v2InAllEncrypted,
                "first=" + hiddenFirst.message + " second=" + hiddenSecond.message + " push=" + pushText + " inAll=" + v2InAllEncrypted);

        // Subsystems (§7): view-once, CONTEXT_FORWARD

        byte[] voBody = Spidergram.Body.pack(SpiderE2E.ME, "Исчезающий секрет", new ArrayList<>(), null, null);
        String voWire = bob.engine.sendMessage(wireChatId, SpiderCodec.CONTEXT_MESSAGE, voBody, false, true, true).wire;
        TLRPC.TL_message voRaw1 = SpiderE2E.message(GROUP_V2, PEER_BOB, 98300, voWire, SpiderE2E.now());
        voRaw1.media = new TLRPC.TL_messageMediaPhoto();
        voRaw1.media.ttl_seconds = 10;
        int prevAcc = Spidergram.pushAccount(0);
        try { Spidergram.onMessage(voRaw1); } finally { Spidergram.popAccount(prevAcc); }
        TLRPC.TL_message voRaw2 = SpiderE2E.message(GROUP_V2, PEER_BOB, 98300, voWire, SpiderE2E.now());
        voRaw2.media = new TLRPC.TL_messageMediaPhoto();
        voRaw2.media.ttl_seconds = 10;
        prevAcc = Spidergram.pushAccount(0);
        try { Spidergram.onMessage(voRaw2); } finally { Spidergram.popAccount(prevAcc); }
        SpiderV2Manager.consumeViewOnce(0, GROUP_V2, 98300);
        TLRPC.TL_message voRaw3 = SpiderE2E.message(GROUP_V2, PEER_BOB, 98300, voWire, SpiderE2E.now());
        voRaw3.media = new TLRPC.TL_messageMediaPhoto();
        voRaw3.media.ttl_seconds = 10;
        prevAcc = Spidergram.pushAccount(0);
        try { Spidergram.onMessage(voRaw3); } finally { Spidergram.popAccount(prevAcc); }
        SpiderE2E.check("B-§7: view-once opens before view, never archived, erased on consumeViewOnce",
                "Исчезающий секрет".equals(voRaw1.message)
                        && "Исчезающий секрет".equals(voRaw2.message)
                        && SpiderStrings.V2_UNAVAILABLE.equals(voRaw3.message)
                        && SpiderArchive.get(SpiderE2E.ME, SpiderRelayCodec.wireIdBytes(voWire)) == null,
                "r1=" + voRaw1.message + " r3=" + voRaw3.message);

        byte[] fwdBody = Spidergram.Body.pack(SpiderE2E.ME, "Пересланное из v2", new ArrayList<>(), null, null);
        String fwdWire = bob.engine.sendMessage(wireChatId, SpiderCodec.CONTEXT_FORWARD, fwdBody, false, false, true).wire;
        SpiderV2Manager.ForwardedOpenResult fwdRes = SpiderV2Manager.openForwardedV2(
                SpiderE2E.ME, fwdWire, SpiderE2E.PEER, PEER_BOB, 98310, SpiderE2E.now(), false, 0);
        SpiderE2E.check("B-§7: CONTEXT_FORWARD v2 message opens across chats",
                fwdRes != null && fwdRes.sourceDialogId == GROUP_V2 && fwdRes.result.body != null
                        && "Пересланное из v2".equals(Spidergram.Body.unpack(fwdRes.result.body).text), null);

        // B4: Unsent message lock matches actual send path even after toggling topic lock!
        long b4Rand1 = 777111221L;
        long b4Rand2 = 777111222L;
        TLRPC.TL_message unsent1 = SpiderE2E.message(GROUP_V2, SpiderE2E.ME, -5001, "Неотправленное 1", SpiderE2E.now());
        unsent1.out = true;
        unsent1.random_id = b4Rand1;
        MessageObject mo1 = new MessageObject(0, unsent1, false, false);
        SpiderMarks.noteOutgoingEncryption(SpiderE2E.ME, b4Rand1, true);
        SpiderKeys.setTopicPlain(0, GROUP_V2, 0L, true);
        boolean b4Ui1 = SpidergramUi.wasEncrypted(mo1);
        TLRPC.TL_messages_sendMessage b4Req1 = new TLRPC.TL_messages_sendMessage();
        b4Req1.peer = gPeer;
        b4Req1.random_id = b4Rand1;
        b4Req1.message = "Неотправленное 1";
        Runnable b4Undo1 = Spidergram.beforeWire(b4Req1, 0);
        boolean b4WireEnc1 = SpiderCodec.looksEncrypted(b4Req1.message);
        if (b4Undo1 != null) b4Undo1.run();
        notifySent(GROUP_V2, 98320, b4Rand1, "Неотправленное 1");

        TLRPC.TL_message unsent2 = SpiderE2E.message(GROUP_V2, SpiderE2E.ME, -5002, "Неотправленное 2", SpiderE2E.now());
        unsent2.out = true;
        unsent2.random_id = b4Rand2;
        MessageObject mo2 = new MessageObject(0, unsent2, false, false);
        SpiderMarks.noteOutgoingEncryption(SpiderE2E.ME, b4Rand2, false);
        SpiderKeys.setTopicPlain(0, GROUP_V2, 0L, false);
        boolean b4Ui2 = SpidergramUi.wasEncrypted(mo2);
        TLRPC.TL_messages_sendMessage b4Req2 = new TLRPC.TL_messages_sendMessage();
        b4Req2.peer = gPeer;
        b4Req2.random_id = b4Rand2;
        b4Req2.message = "Неотправленное 2";
        Runnable b4Undo2 = Spidergram.beforeWire(b4Req2, 0);
        boolean b4WireEnc2 = SpiderCodec.looksEncrypted(b4Req2.message);
        if (b4Undo2 != null) b4Undo2.run();
        SpiderE2E.check("B-B4: unsent message lock matches actual wire encryption in both directions",
                b4Ui1 && b4WireEnc1 && !b4Ui2 && !b4WireEnc2,
                "ui1=" + b4Ui1 + " w1=" + b4WireEnc1 + " ui2=" + b4Ui2 + " w2=" + b4WireEnc2);

        // Admin explicit 30-day group history transfer (signed vs unsigned vs forged vs view-once)
        SpiderArchiveCodec.Record unsignedRec = new SpiderArchiveCodec.Record();
        unsignedRec.wireId = new byte[16];
        Arrays.fill(unsignedRec.wireId, (byte) 0x7E);
        unsignedRec.dialogId = GROUP_V2;
        unsignedRec.msgId = 98340;
        unsignedRec.senderId = PEER_BOB;
        unsignedRec.date = SpiderE2E.now() - 30;
        unsignedRec.body = Spidergram.Body.pack(SpiderE2E.ME, "Старое без подписи v1", new ArrayList<>(), null, null);
        unsignedRec.v2Auth = null;
        SpiderArchive.putSync(SpiderE2E.ME, unsignedRec);

        byte[] adminPkt = SpiderAuto.buildAdminHistoryTransfer(0, GROUP_V2, bob.key());
        SpiderV2Engine.PreKeyMeta meCurPk = meDs.preKeys.get(meDs.currentPreKeyId);
        SpiderControl.Bundle meBundle = new SpiderControl.Bundle(
                SpiderE2E.ME, meDs.deviceId, meDs.ed25519Pub.clone(),
                meCurPk.x25519Pub.clone(), meCurPk.mlkemPub.clone());
        SpiderV2Engine.PreKeyMeta bobPk = bob.engine.currentPreKeyMeta();
        byte[] bobPkBlob = bob.storage.loadPreKey(bobPk.preKeyId);
        SpiderV2Codec.PreKeySecret bobPkSec = SpiderV2Engine.decodePreKeySecret(bobPkBlob, bobPk.preKeyId, bobPk.x25519Pub, bobPk.mlkemPub);
        SpiderControl.Identity bobTransferId = new SpiderControl.Identity(
                bob.asControlBundle(), bob.engine.deviceState().ed25519Priv, bobPkSec.x25519Priv, bobPkSec.mlkemPriv);
        SpiderHistoryTransfer.OpenedTransfer openedAdmin = adminPkt == null ? null
                : SpiderHistoryTransfer.open(adminPkt, bobTransferId, meBundle);
        boolean hasSignedVerified = false;
        boolean hasUnsigned = false;
        boolean hasViewOnce = false;
        boolean forgedRejected = false;
        if (openedAdmin != null) {
            for (SpiderArchiveCodec.Record r : openedAdmin.records) {
                Spidergram.Body b = Spidergram.Body.unpack(r.body);
                String t = b == null ? "" : b.text;
                if ("Исчезающий секрет".equals(t)) hasViewOnce = true;
                if (r.msgId == 98340 && (r.v2Auth == null || r.v2Auth.length == 0)) {
                    hasUnsigned = true;
                }
                if (r.v2Auth != null && r.v2Auth.length > 0 && r.senderId == PEER_BOB) {
                    SpiderV2Codec.V2AuthVerifyResult vr = bob.engine.verifyImportedAuth(wireChatId, r.senderId, r.body, r.isMedia(), r.v2Auth);
                    if (vr.status == SpiderV2Codec.V2AuthVerifyStatus.VERIFIED_PINNED) {
                        hasSignedVerified = true;
                    }
                    byte[] tampered = r.body.clone();
                    tampered[tampered.length - 1] ^= 0x01;
                    SpiderV2Codec.V2AuthVerifyResult vrBad = bob.engine.verifyImportedAuth(wireChatId, r.senderId, tampered, r.isMedia(), r.v2Auth);
                    if (vrBad.status == SpiderV2Codec.V2AuthVerifyStatus.INVALID) {
                        forgedRejected = true;
                    }
                }
            }
        }
        String auditLine = String.format(SpiderStrings.ADMIN_HISTORY_LINE, "Дима Тестов", "Боб Тестов", SpiderV2Manager.safetyCode16(bob.ed25519Pub()));
        SpiderE2E.check("B-Admin30d: signed verifies, unsigned flagged, forged rejected, view-once excluded, audit line formatted",
                openedAdmin != null && openedAdmin.kind == SpiderHistoryTransfer.KIND_ADMIN_GROUP
                        && hasSignedVerified && hasUnsigned && !hasViewOnce && forgedRejected
                        && auditLine.contains("Дима Тестов") && auditLine.contains("Боб Тестов"),
                "signed=" + hasSignedVerified + " unsig=" + hasUnsigned + " vo=" + hasViewOnce + " forgedRej=" + forgedRejected);

        return bob;
    }

    // ---- Step 4: Phone "off" 35 days ------------------------------------------------------------

    private static void testOffline35Days() throws Exception {
        SpiderE2E.log("== B-Step4: phone offline 35 days");
        registerGroupInApp(GROUP_OFFLINE_ID, "Тест 35 дней офлайн", PEER_CAROL, "Кэрол", "Отпуск");
        SpiderAuto.enable(0, GROUP_OFFLINE);
        long wireChatId = Spidergram.wireChatId(SpiderE2E.ME, GROUP_OFFLINE);

        FictionalV2Peer carol = new FictionalV2Peer(PEER_CAROL, 90022L);
        carol.storage.backfillComplete.add(wireChatId);
        carol.engine.initFreshV2Chat(wireChatId, false);

        String meAnnDay0 = SpiderV2Manager.buildAnnounceWireForTest(SpiderE2E.ME, GROUP_OFFLINE);
        int preKeyDay0 = SpiderV2Manager.deviceState(SpiderE2E.ME).currentPreKeyId;
        carol.engine.onAnnounceV2(wireChatId, meAnnDay0, true);
        SpiderV2Manager.onControlV2(0, SpiderE2E.ME, GROUP_OFFLINE, PEER_CAROL, carol.announceWire(wireChatId, false), SpiderE2E.now(), false, null);
        // Pin & approve Carol so ME trusts Carol's KEYS_V2 when waking up after 35 days!
        TLRPC.TL_message pinCarol = SpiderE2E.message(GROUP_OFFLINE, PEER_CAROL, 98390, SpiderControl.announce(
                new SpiderControl.Identity(carol.asControlBundle(), carol.engine.deviceState().ed25519Priv, new byte[32], new byte[0]),
                wireChatId, SpiderE2E.now()), SpiderE2E.now());
        SpiderAuto.onControl(SpiderE2E.ME, pinCarol, GROUP_OFFLINE, PEER_CAROL);
        SpiderAuto.approve(0, GROUP_OFFLINE, carol.key());

        long day0 = SpiderV2Manager.serverNowSeconds(0);
        carol.clockOverrideSec = day0 + 25L * 86400L;
        SpiderV2Engine.RotateResult carolRot = carol.engine.rotateEpoch(wireChatId, true);
        carol.engine.confirmEpochPacketsSent(wireChatId, carolRot.epochId);
        byte[] body35 = Spidergram.Body.pack(SpiderE2E.ME, "Сообщение после 35 дней отпуска", new ArrayList<>(), null, null);
        String wire35 = carol.engine.sendMessage(wireChatId, SpiderCodec.CONTEXT_MESSAGE, body35, false, false, true).wire;

        SpiderV2Manager.resetSyncFlagsForTest(SpiderE2E.ME);
        SpiderV2Manager.setTestClockOffsetSeconds(35L * 86400L);
        SpiderV2Manager.onRelayPollFinished(SpiderE2E.ME, true);
        SpiderE2E.sleep(300);
        boolean preKeyAliveBeforeKeys = SpiderV2Manager.storeFor(SpiderE2E.ME).loadPreKey(preKeyDay0) != null;

        for (String pktWire : carolRot.packets) {
            SpiderV2Manager.onControlV2(0, SpiderE2E.ME, GROUP_OFFLINE, PEER_CAROL, pktWire, (int) (day0 + 25L * 86400L), false, null);
        }
        TLRPC.Message opened35 = SpiderE2E.fromTelegram(0, GROUP_OFFLINE, PEER_CAROL, 98400, wire35, (int) (day0 + 25L * 86400L));

        SpiderV2Manager.completeTelegramSyncForTest(0);
        SpiderE2E.await("B-35days: pre-key rotates and lastSyncedAt advances once full sync completes", 8000,
                () -> SpiderV2Manager.deviceState(SpiderE2E.ME).currentPreKeyId > preKeyDay0
                        && SpiderV2Manager.deviceState(SpiderE2E.ME).lastSyncedAt >= day0 + 34L * 86400L,
                () -> "pk=" + SpiderV2Manager.deviceState(SpiderE2E.ME).currentPreKeyId
                        + " lastSync=" + SpiderV2Manager.deviceState(SpiderE2E.ME).lastSyncedAt);
        int preKeyAfterWake = SpiderV2Manager.deviceState(SpiderE2E.ME).currentPreKeyId;
        long syncedAfterWake = SpiderV2Manager.deviceState(SpiderE2E.ME).lastSyncedAt;

        SpiderV2Manager.setTestClockOffsetSeconds(0L);
        SpiderE2E.check("B-35days: pre-key kept until sync finishes, 35-day old KEYS_V2 opens message, then rotates",
                preKeyAliveBeforeKeys
                        && "Сообщение после 35 дней отпуска".equals(opened35.message)
                        && preKeyAfterWake > preKeyDay0
                        && syncedAfterWake >= day0 + 34L * 86400L,
                "alive=" + preKeyAliveBeforeKeys + " text=" + opened35.message + " pk=" + preKeyDay0 + "->" + preKeyAfterWake);
    }

    // ---- Step 3 & Step 4: v1 -> v2 upgrade with 1 un-updated peer + 360dp & font_scale=1.3 shots -

    private static void testV1ToV2UpgradeAndScreenshots(FictionalV2Peer bob) throws Exception {
        SpiderE2E.log("== B-Step3/4: v1->v2 transition with 1 un-updated peer + UI screenshots (1.0 & 1.3)");
        registerGroupInApp(GROUP_UPGRADE_ID, "Переход на защиту", PEER_OLD, "Олег", "СтараяВерсия");

        SpiderControl.Identity oldId = SpiderControl.Identity.generate(PEER_OLD);
        SpiderAuto.e2eJoin(GROUP_UPGRADE, SpiderE2E.ME, bob.asControlBundle(), oldId.bundle);
        long upWireChat = Spidergram.wireChatId(SpiderE2E.ME, GROUP_UPGRADE);
        SpiderKeys.Key v1Key = SpiderKeys.keys(SpiderE2E.ME, GROUP_UPGRADE).get(0);
        SpiderV2Manager.seedV1ChatForTest(SpiderE2E.ME, GROUP_UPGRADE, v1Key.keyId, v1Key.aeadKey,
                bob.uid, bob.deviceId(), bob.ed25519Pub(), bob.asControlBundle().x25519, bob.asControlBundle().mlkem,
                PEER_OLD, oldId.bundle.deviceId, oldId.bundle.ed25519, SpiderV2Manager.serverNowSeconds(0) - 12L * 86400L);

        // Item 6: premature KEYS_V2 from Bob while OldPeer is still active v1 MUST NOT upgrade chat to v2!
        bob.engine.initFreshV2Chat(upWireChat, false);
        bob.engine.onAnnounceV2(upWireChat, SpiderV2Manager.buildAnnounceWireForTest(SpiderE2E.ME, GROUP_UPGRADE), true);
        SpiderV2Engine.RotateResult prematureRot = bob.engine.rotateEpoch(upWireChat, true);
        for (String pktWire : prematureRot.packets) {
            SpiderV2Manager.onControlV2(0, SpiderE2E.ME, GROUP_UPGRADE, PEER_BOB, pktWire, SpiderE2E.now(), false, null);
        }
        SpiderV2Manager.UpgradeStatus stBefore = SpiderV2Manager.upgradeStatus(0, GROUP_UPGRADE);
        SpiderE2E.check("B-Item6/Upgrade: chat stays v1 with un-updated peer and lists silent >10d peer",
                !SpiderV2Manager.isV2Chat(SpiderE2E.ME, GROUP_UPGRADE)
                        && !stBefore.onV2
                        && stBefore.waitingPeers.size() == 1
                        && stBefore.waitingPeers.get(0).silentOver10Days
                        && stBefore.waitingPeers.get(0).silentDays >= 12,
                "onV2=" + stBefore.onV2 + " waiting=" + stBefore.waitingPeers.size());

        seedBadgeMessagesInChat(GROUP_V2);

        // --- Screenshots at normal font (1.0) on 360dp narrow screen ---
        SpiderE2E.ui(() -> LaunchActivity.instance.getActionBarLayout().presentFragment(new SpiderEncryptionActivity(GROUP_UPGRADE)));
        SpiderE2E.sleep(2000);
        String waitTexts = SpiderE2E.windowTexts().toString();
        SpiderE2E.check("B-UI: chat security shows waiting peer, silent >10d Disable button",
                waitTexts.contains(SpiderStrings.V2_UPGRADE_WAITING_HEADER)
                        && waitTexts.contains(SpiderStrings.V2_UPGRADE_DISABLE_BTN), waitTexts);
        SpiderE2E.shot("b2-01-upgrade-wait");
        SpiderE2E.ui(() -> LaunchActivity.getLastFragment().finishFragment());
        SpiderE2E.sleep(700);

        SpiderE2E.ui(() -> LaunchActivity.instance.getActionBarLayout().presentFragment(new SpiderEncryptionActivity(GROUP_V2)));
        SpiderE2E.sleep(2000);
        String activeTexts = SpiderE2E.windowTexts().toString();
        SpiderE2E.check("B-UI: active v2 chat security shows v2 status title",
                activeTexts.contains(SpiderStrings.V2_ACTIVE_TITLE), activeTexts);
        SpiderE2E.shot("b2-02-v2-active");

        List<SpiderAuto.Device> g2Devs = SpiderAuto.devices(0, GROUP_V2);
        final SpiderAuto.Device bobDev = g2Devs.isEmpty() ? null : g2Devs.get(0);
        if (bobDev != null) {
            SpiderE2E.ui(() -> SpidergramUi.showDevice(LaunchActivity.getLastFragment(), 0, GROUP_V2, bobDev));
            SpiderE2E.sleep(1000);
            String dlgTexts = SpiderE2E.windowTexts().toString();
            SpiderE2E.check("B-UI: admin device dialog shows 30-day history button",
                    dlgTexts.contains(SpiderStrings.ADMIN_HISTORY_BTN), dlgTexts);
            SpiderE2E.shot("b2-04-admin-history-dlg");
            SpiderE2E.ui(() -> {
                BaseFragment f = LaunchActivity.getLastFragment();
                if (f != null && f.getVisibleDialog() != null) f.getVisibleDialog().dismiss();
            });
            SpiderE2E.sleep(500);
        }
        SpiderE2E.ui(() -> LaunchActivity.getLastFragment().finishFragment());
        SpiderE2E.sleep(700);

        SpiderE2E.open(GROUP_V2);
        SpiderE2E.sleep(1000);
        SpiderE2E.shot("b2-03-badges-chat");
        SpiderE2E.back();

        SpiderE2E.ui(() -> LaunchActivity.instance.getActionBarLayout().presentFragment(new SpiderSecurityActivity()));
        SpiderE2E.sleep(1800);
        SpiderE2E.ui(() -> {
            ArrayList<RecyclerListView> lists = new ArrayList<>();
            SpiderE2E.collect(LaunchActivity.getLastFragment().getFragmentView(), RecyclerListView.class, lists);
            if (!lists.isEmpty() && lists.get(0).getAdapter() != null) {
                lists.get(0).scrollToPosition(Math.max(0, lists.get(0).getAdapter().getItemCount() - 1));
            }
        });
        SpiderE2E.sleep(1000);
        SpiderE2E.shot("b2-05-security-code-notice");
        SpiderE2E.ui(() -> LaunchActivity.getLastFragment().finishFragment());
        SpiderE2E.sleep(700);

        // --- Screenshots at LARGE font (system font_scale=1.3 + Telegram fontSize=22) on 360dp narrow screen ---
        SpiderE2E.setFontScale("1.3");
        SpiderE2E.ui(() -> {
            org.telegram.messenger.SharedConfig.fontSize = 22;
            org.telegram.ui.ActionBar.Theme.chat_msgTextPaint.setTextSize(org.telegram.messenger.AndroidUtilities.dp(22));
        });
        try {
            SpiderE2E.ui(() -> LaunchActivity.instance.getActionBarLayout().presentFragment(new SpiderEncryptionActivity(GROUP_UPGRADE)));
            SpiderE2E.sleep(2000);
            SpiderE2E.shot("b2-06-upgrade-wait-large");
            SpiderE2E.ui(() -> LaunchActivity.getLastFragment().finishFragment());
            SpiderE2E.sleep(700);

            SpiderE2E.open(GROUP_V2);
            SpiderE2E.sleep(1000);
            SpiderE2E.shot("b2-07-badges-chat-large");
            SpiderE2E.back();

            if (bobDev != null) {
                SpiderE2E.ui(() -> LaunchActivity.instance.getActionBarLayout().presentFragment(new SpiderEncryptionActivity(GROUP_V2)));
                SpiderE2E.sleep(1500);
                SpiderE2E.ui(() -> SpidergramUi.showDevice(LaunchActivity.getLastFragment(), 0, GROUP_V2, bobDev));
                SpiderE2E.sleep(1000);
                SpiderE2E.shot("b2-08-admin-history-dlg-large");
                SpiderE2E.ui(() -> {
                    BaseFragment f = LaunchActivity.getLastFragment();
                    if (f != null && f.getVisibleDialog() != null) f.getVisibleDialog().dismiss();
                    if (f != null) f.finishFragment();
                });
                SpiderE2E.sleep(700);
            }
        } finally {
            SpiderE2E.ui(() -> {
                org.telegram.messenger.SharedConfig.fontSize = 16;
                org.telegram.ui.ActionBar.Theme.chat_msgTextPaint.setTextSize(org.telegram.messenger.AndroidUtilities.dp(16));
            });
            SpiderE2E.setFontScale("1.0");
        }

        // Complete B5 transition: disable silent >10d peer -> start 7-day grace -> +8d -> transitions to v2 -> post-v2 legacy v1 flagged!
        SpiderAuto.disableSilentDevice(0, GROUP_UPGRADE, oldId.bundle.key());
        SpiderV2Manager.runCheckV2UpgradeForTest(0, SpiderE2E.ME, GROUP_UPGRADE);
        SpiderV2Manager.UpgradeStatus stAfterDisable = SpiderV2Manager.upgradeStatus(0, GROUP_UPGRADE);
        SpiderV2Manager.setTestClockOffsetSeconds(8L * 86400L);
        boolean upgradedNow = SpiderV2Manager.runCheckV2UpgradeForTest(0, SpiderE2E.ME, GROUP_UPGRADE);
        byte[] legBody = Spidergram.Body.pack(SpiderE2E.ME, "Запоздавшее старое v1 сообщение", new ArrayList<>(), null, null);
        String legWire = SpiderCodec.seal(v1Key.aeadKey, v1Key.keyId, SpiderCodec.CONTEXT_MESSAGE, upWireChat, PEER_BOB, legBody, false, true);
        // Timestamp strictly past the 5-minute in-flight grace window after v2UpgradedAt -> DOWNGRADE_LEGACY_V1 ("старый формат", no lock)
        int postUpgradeDate = (int) (SpiderV2Manager.serverNowSeconds(0) + 600L);
        TLRPC.Message legMsg = SpiderE2E.fromTelegram(0, GROUP_UPGRADE, PEER_BOB, 98500, legWire, postUpgradeDate);
        int legFlags = SpiderMarks.flagsOf(0, GROUP_UPGRADE, 98500);
        boolean legHasLock = SpidergramUi.wasEncrypted(new MessageObject(0, legMsg, false, false));
        SpiderV2Manager.setTestClockOffsetSeconds(0L);

        SpiderE2E.check("B-B5: disabling silent peer unblocks v1->v2 upgrade and marks post-v2 v1 as legacy without lock",
                stAfterDisable.waitingPeers.isEmpty()
                        && upgradedNow
                        && SpiderV2Manager.isV2Chat(SpiderE2E.ME, GROUP_UPGRADE)
                        && "Запоздавшее старое v1 сообщение".equals(legMsg.message)
                        && (legFlags & SpiderMarks.FLAG_LEGACY_FORMAT) != 0
                        && !legHasLock,
                "upgraded=" + upgradedNow + " flags=" + legFlags + " lock=" + legHasLock + " txt=" + legMsg.message);
    }

    // ---- Step 4: Speed benchmark (v2 after vs spider.35 before) ---------------------------------

    private static void benchV2(FictionalV2Peer bob) throws Exception {
        SpiderE2E.log("== B-Step4: speed benchmark (v2 send 20 & open chat 50)");
        registerGroupInApp(GROUP_BENCH_ID, "Бенчмарк v2", PEER_BOB, "Боб", "Тестов");
        SpiderAuto.enable(0, GROUP_BENCH);
        long wireChatId = Spidergram.wireChatId(SpiderE2E.ME, GROUP_BENCH);
        bob.storage.backfillComplete.add(wireChatId);
        bob.engine.initFreshV2Chat(wireChatId, false);
        bob.engine.onAnnounceV2(wireChatId, SpiderV2Manager.buildAnnounceWireForTest(SpiderE2E.ME, GROUP_BENCH), true);
        SpiderV2Manager.onControlV2(0, SpiderE2E.ME, GROUP_BENCH, PEER_BOB, bob.announceWire(wireChatId, false), SpiderE2E.now(), false, null);
        TLRPC.TL_message pinBenchBob = SpiderE2E.message(GROUP_BENCH, PEER_BOB, 99001, SpiderControl.announce(
                new SpiderControl.Identity(bob.asControlBundle(), bob.engine.deviceState().ed25519Priv, new byte[32], new byte[0]),
                wireChatId, SpiderE2E.now()), SpiderE2E.now());
        SpiderAuto.onControl(SpiderE2E.ME, pinBenchBob, GROUP_BENCH, PEER_BOB);
        SpiderAuto.approve(0, GROUP_BENCH, bob.key());
        SpiderV2Manager.rotateEpoch(0, SpiderE2E.ME, GROUP_BENCH, true, null);
        for (SpiderV2Engine.PendingEpochOutbox p : SpiderV2Manager.peekAllEpochPacketsForTest(SpiderE2E.ME, GROUP_BENCH)) {
            for (String pktWire : p.packets) bob.engine.onKeysV2(wireChatId, pktWire, true);
        }
        SpiderV2Engine.RotateResult bRot = bob.engine.rotateEpoch(wireChatId, true);
        for (String pktWire : bRot.packets) {
            SpiderV2Manager.onControlV2(0, SpiderE2E.ME, GROUP_BENCH, PEER_BOB, pktWire, SpiderE2E.now(), false, null);
        }
        if (bRot.ok && bRot.epochId != null) bob.engine.confirmEpochPacketsSent(wireChatId, bRot.epochId);
        SpiderE2E.sleep(400);

        TLRPC.InputPeer inputPeer = MessagesController.getInstance(0).getInputPeer(GROUP_BENCH);
        String payload = "Тестовое сообщение для замера скорости шифрования отправки в чате Spidergram!";
        long[] sendNs = new long[20];
        for (int i = -3; i < 20; i++) {
            TLRPC.TL_messages_sendMessage req = new TLRPC.TL_messages_sendMessage();
            req.peer = inputPeer;
            req.random_id = 8900000L + i;
            req.message = payload + " #" + i;
            long t0 = System.nanoTime();
            Runnable undo = Spidergram.beforeWire(req, 0);
            if (undo != null) undo.run();
            long dt = System.nanoTime() - t0;
            if (i >= 0) sendNs[i] = dt;
            notifySent(GROUP_BENCH, 99100 + i, req.random_id, payload + " #" + i);
        }
        long sendTotalNs = 0L;
        for (long v : sendNs) sendTotalNs += v;
        Arrays.sort(sendNs);
        double sendTotalMs = sendTotalNs / 1e6;
        double sendAvgMs = sendTotalMs / 20.0;
        double sendP95Ms = sendNs[18] / 1e6;

        String[] wires50 = new String[50];
        int baseDate = SpiderE2E.now() - 600;
        for (int i = 0; i < 50; i++) {
            byte[] b = Spidergram.Body.pack(SpiderE2E.ME, "Входящее сообщение замера скорости открытия чата №" + i, new ArrayList<>(), null, null);
            wires50[i] = bob.engine.sendMessage(wireChatId, SpiderCodec.CONTEXT_MESSAGE, b, false, false, true).wire;
        }
        long tRecv0 = System.nanoTime();
        Spidergram.beginMessageBatch(0);
        try {
            int prev = Spidergram.pushAccount(0);
            try {
                for (int i = 0; i < 50; i++) {
                    TLRPC.TL_message m = SpiderE2E.message(GROUP_BENCH, PEER_BOB, 99200 + i, wires50[i], baseDate + i);
                    Spidergram.onMessage(m);
                }
            } finally {
                Spidergram.popAccount(prev);
            }
        } finally {
            Spidergram.endMessageBatch(0);
        }
        double recv50Ms = (System.nanoTime() - tRecv0) / 1e6;

        ArrayList<TLRPC.Message> stored50 = new ArrayList<>(50);
        long tReopen0 = System.nanoTime();
        Spidergram.beginMessageBatch(0);
        try {
            int prev = Spidergram.pushAccount(0);
            try {
                for (int i = 0; i < 50; i++) {
                    TLRPC.TL_message m = SpiderE2E.message(GROUP_BENCH, PEER_BOB, 99200 + i, wires50[i], baseDate + i);
                    Spidergram.onMessage(m);
                    stored50.add(m);
                }
            } finally {
                Spidergram.popAccount(prev);
            }
        } finally {
            Spidergram.endMessageBatch(0);
        }
        double reopen50Ms = (System.nanoTime() - tReopen0) / 1e6;

        // Store the 50 messages in MessagesStorage synchronously & update dialog top_message so UI opens from SQLite
        putMessagesSync(GROUP_BENCH, stored50);

        long openUiTotalNs = 0L;
        String diag = null;
        for (int r = 0; r < 3; r++) {
            long tUi0 = System.nanoTime();
            SpiderE2E.ui(() -> LaunchActivity.instance.getActionBarLayout().presentFragment(ChatActivity.of(GROUP_BENCH)));
            long deadline = System.nanoTime() + 10_000_000_000L;
            final boolean[] ready = new boolean[1];
            while (System.nanoTime() < deadline) {
                SpiderE2E.ui(() -> {
                    BaseFragment f = LaunchActivity.getLastFragment();
                    if (f instanceof ChatActivity) {
                        ChatActivity c = (ChatActivity) f;
                        ready[0] = c.getDialogId() == GROUP_BENCH && !c.messages.isEmpty()
                                && c.getChatListView() != null && c.getChatListView().getChildCount() > 0;
                    }
                });
                if (ready[0]) break;
                SpiderE2E.sleep(15);
            }
            if (!ready[0]) {
                final String[] d = new String[1];
                SpiderE2E.ui(() -> {
                    BaseFragment f = LaunchActivity.getLastFragment();
                    if (f instanceof ChatActivity) {
                        ChatActivity c = (ChatActivity) f;
                        d[0] = "ChatActivity did=" + c.getDialogId() + " msgs=" + c.messages.size()
                                + " kids=" + (c.getChatListView() == null ? -1 : c.getChatListView().getChildCount());
                    } else {
                        d[0] = "frag=" + (f == null ? "null" : f.getClass().getSimpleName());
                    }
                });
                diag = d[0] + " stored0=" + (stored50.isEmpty() ? "empty" : stored50.get(0).message);
            }
            openUiTotalNs += (System.nanoTime() - tUi0);
            SpiderE2E.back();
            SpiderE2E.sleep(300);
        }
        double openUiAvgMs = (openUiTotalNs / 3.0) / 1e6;
        SpiderE2E.log(String.format(Locale.US,
                "BENCH_V2 send20_total_ms=%.2f send_avg_ms=%.2f send_p95_ms=%.2f recv50_ms=%.2f reopen50_ms=%.2f open_ui_avg_ms=%.2f",
                sendTotalMs, sendAvgMs, sendP95Ms, recv50Ms, reopen50Ms, openUiAvgMs));
        SpiderE2E.check("B-Bench: v2 send & open benchmarks completed",
                sendTotalMs > 0 && recv50Ms > 0 && openUiAvgMs > 0 && openUiAvgMs < 8000.0,
                "open_ui_avg_ms=" + openUiAvgMs + (diag != null ? " " + diag : ""));
        SpiderV2Manager.forgetChatKeys(SpiderE2E.ME, GROUP_BENCH);
    }

    // ---- Step 4: Real OS SIGKILL (-9) right after epoch_rotate commit ---------------------------

    private static void prepareRealSigkill() throws Exception {
        SpiderE2E.log("== B-Step4: preparing real OS SIGKILL (-9) after epoch_rotate commit");
        registerGroupInApp(GROUP_KILL_ID, "Тест SIGKILL", PEER_DAVE, "Дэйв", "Краш");
        SpiderAuto.enable(0, GROUP_KILL);
        long wireChatId = Spidergram.wireChatId(SpiderE2E.ME, GROUP_KILL);

        FictionalV2Peer dave = new FictionalV2Peer(PEER_DAVE, 90033L);
        dave.storage.backfillComplete.add(wireChatId);
        dave.engine.initFreshV2Chat(wireChatId, false);
        dave.engine.onAnnounceV2(wireChatId, SpiderV2Manager.buildAnnounceWireForTest(SpiderE2E.ME, GROUP_KILL), true);
        SpiderV2Manager.onControlV2(0, SpiderE2E.ME, GROUP_KILL, PEER_DAVE, dave.announceWire(wireChatId, false), SpiderE2E.now(), false, null);
        // Pin & approve Dave so ME includes him in the new epoch rotated right before real kill -9!
        TLRPC.TL_message pinDave = SpiderE2E.message(GROUP_KILL, PEER_DAVE, 98590, SpiderControl.announce(
                new SpiderControl.Identity(dave.asControlBundle(), dave.engine.deviceState().ed25519Priv, new byte[32], new byte[0]),
                wireChatId, SpiderE2E.now()), SpiderE2E.now());
        SpiderAuto.onControl(SpiderE2E.ME, pinDave, GROUP_KILL, PEER_DAVE);
        String appRes = SpiderAuto.approve(0, GROUP_KILL, dave.key());
        SpiderE2E.sleep(300);

        String killMsgWire = SpiderV2Manager.rotateUnconfirmedAndSendForTest(
                SpiderE2E.ME, GROUP_KILL, "Выжило после настоящего SIGKILL");

        SpiderV2Engine.PreKeyMeta dpk = dave.engine.currentPreKeyMeta();
        byte[] dpkBlob = dave.storage.loadPreKey(dpk.preKeyId);
        SpiderE2E.prefs().edit()
                .putString("sigkill_dave_dev", Base64.encodeToString(dave.storage.loadDeviceMeta(), Base64.NO_WRAP))
                .putInt("sigkill_dave_pkid", dpk.preKeyId)
                .putString("sigkill_dave_pk", Base64.encodeToString(dpkBlob, Base64.NO_WRAP))
                .putString("sigkill_dave_chat", Base64.encodeToString(dave.storage.loadChatMeta(wireChatId), Base64.NO_WRAP))
                .putString("sigkill_wire", killMsgWire)
                .putLong("sigkill_wire_chat", wireChatId)
                .commit();
        SpiderE2E.check("B-SIGKILL: unconfirmed epoch outbox persisted before kill -9",
                appRes == null && killMsgWire != null && !SpiderV2Manager.peekAllEpochPacketsForTest(SpiderE2E.ME, GROUP_KILL).isEmpty(),
                "approve=" + appRes + " wire=" + (killMsgWire != null));
    }

    static void afterSigkill() {
        SpiderE2E.log("== B-Step4: verifying recovery after real OS SIGKILL (-9)");
        long wireChatId = SpiderE2E.prefs().getLong("sigkill_wire_chat", 0L);
        String killWire = SpiderE2E.prefs().getString("sigkill_wire", null);
        List<SpiderV2Engine.PendingEpochOutbox> outbox = SpiderV2Manager.peekAllEpochPacketsForTest(SpiderE2E.ME, GROUP_KILL);

        boolean daveDecrypted = false;
        String daveText = null;
        if (wireChatId != 0 && killWire != null && !outbox.isEmpty()) {
            MemStorage ds = new MemStorage();
            ds.deviceMeta = Base64.decode(SpiderE2E.prefs().getString("sigkill_dave_dev", ""), Base64.NO_WRAP);
            int pkId = SpiderE2E.prefs().getInt("sigkill_dave_pkid", 1);
            ds.preKeys.put(pkId, Base64.decode(SpiderE2E.prefs().getString("sigkill_dave_pk", ""), Base64.NO_WRAP));
            ds.chatMetas.put(wireChatId, Base64.decode(SpiderE2E.prefs().getString("sigkill_dave_chat", ""), Base64.NO_WRAP));
            ds.backfillComplete.add(wireChatId);
            SpiderV2Engine dave = new SpiderV2Engine(PEER_DAVE, ds, () -> SpiderV2Manager.serverNowSeconds(0));
            for (SpiderV2Engine.PendingEpochOutbox p : outbox) {
                for (String pktWire : p.packets) {
                    dave.onKeysV2(wireChatId, pktWire, true);
                }
            }
            SpiderV2Engine.RecvResult res = dave.receiveMessage(wireChatId, SpiderCodec.CONTEXT_MESSAGE, killWire, SpiderE2E.ME, false);
            if (res.status == SpiderV2Engine.RecvStatus.OK && res.body != null) {
                Spidergram.Body b = Spidergram.Body.unpack(res.body);
                daveText = b == null ? null : b.text;
                daveDecrypted = "Выжило после настоящего SIGKILL".equals(daveText);
            }
        }
        SpiderE2E.check("B-SIGKILL: epoch outbox survived real kill -9 and unlocked message on Dave",
                !outbox.isEmpty() && daveDecrypted, "outbox=" + outbox.size() + " text=" + daveText);

        SpiderV2Manager.forgetChatKeys(SpiderE2E.ME, GROUP_KILL);
        SpiderV2Manager.forgetChatKeys(SpiderE2E.ME, GROUP_UPGRADE);
        SpiderV2Manager.forgetChatKeys(SpiderE2E.ME, GROUP_OFFLINE);
    }

    static void verifyLogoutWipedV2() {
        File dbMe = SpiderArchive.dbFile(SpiderE2E.ME);
        SpiderE2E.check("B-Item10: real logout wiped account 0 v2 runtime and unified SQLite DB",
                !SpiderV2Manager.hasAnyV2(SpiderE2E.ME) && !dbMe.exists(),
                "hasV2=" + SpiderV2Manager.hasAnyV2(SpiderE2E.ME) + " dbExists=" + dbMe.exists());
    }

    // ---- Helpers --------------------------------------------------------------------------------

    private static void notifySent(long dialogId, int msgId, long randomId, String text) {
        TLRPC.TL_message m = SpiderE2E.message(dialogId, SpiderE2E.ME, msgId, text, SpiderE2E.now());
        m.random_id = randomId;
        m.out = true;
        Spidergram.onSent(0, null, m);
    }

    private static void registerGroupInApp(long channelId, String title, long peerUid, String first, String last) {
        final long dialogId = -channelId;
        final int seedDate = SpiderE2E.now() - 3600;
        final TLRPC.TL_channel ch = SpiderE2E.group();
        ch.id = channelId;
        ch.title = title;
        ch.creator = true;
        final TLRPC.TL_user peerUser = SpiderE2E.user(peerUid, first, last, "user_" + peerUid);

        final TLRPC.TL_messages_dialogs pack = new TLRPC.TL_messages_dialogs();
        pack.chats.add(ch);
        pack.users.add(peerUser);
        final TLRPC.TL_dialog d = new TLRPC.TL_dialog();
        d.id = dialogId;
        d.peer = new TLRPC.TL_peerChannel();
        d.peer.channel_id = channelId;
        d.pts = 1;
        d.flags |= 1;
        d.top_message = 1;
        d.read_inbox_max_id = 1;
        d.read_outbox_max_id = 1;
        d.notify_settings = new TLRPC.TL_peerNotifySettings();
        d.last_message_date = seedDate;
        pack.dialogs.add(d);
        pack.messages.add(SpiderE2E.message(dialogId, peerUid, 1, "Чат создан", seedDate));

        MessagesStorage storage = MessagesStorage.getInstance(0);
        storage.putUsersAndChats(pack.users, pack.chats, true, true);
        SpiderE2E.ui(() -> {
            MessagesController.getInstance(0).putChats(pack.chats, false);
            MessagesController.getInstance(0).putUsers(pack.users, false);
            MessagesController.getInstance(0).dialogs_dict.put(dialogId, d);
        });
        storage.putDialogs(pack, 0);
        CountDownLatch latch = new CountDownLatch(1);
        storage.getStorageQueue().postRunnable(latch::countDown);
        try {
            latch.await(10, TimeUnit.SECONDS);
        } catch (InterruptedException ignore) {
        }
        SpiderE2E.sleep(150);
    }

    private static void seedBadgeMessagesInChat(long dialogId) throws Exception {
        int base = SpiderE2E.now() - 300;
        ArrayList<TLRPC.Message> list = new ArrayList<>();

        TLRPC.TL_message m1 = SpiderE2E.message(dialogId, PEER_BOB, 98901, "Обычное защищённое v2 сообщение", base);
        SpiderMarks.mark(SpiderE2E.ME, dialogId, 98901);
        list.add(m1);

        TLRPC.TL_message m2 = SpiderE2E.message(dialogId, PEER_BOB, 98902, "Пришло со старого телефона", base + 10);
        SpiderMarks.replaceFlags(SpiderE2E.ME, dialogId, 98902, SpiderMarks.FLAG_LEGACY_FORMAT);
        list.add(m2);

        TLRPC.TL_message m3 = SpiderE2E.message(dialogId, PEER_BOB, 98903, SpiderStrings.V2_AUTHOR_UNVERIFIED, base + 20);
        SpiderMarks.replaceFlags(SpiderE2E.ME, dialogId, 98903, SpiderMarks.FLAG_AUTHOR_UNVERIFIED);
        list.add(m3);

        TLRPC.TL_message m4 = SpiderE2E.message(dialogId, PEER_BOB, 98904, "История из архива админа без подписи", base + 30);
        SpiderMarks.replaceFlags(SpiderE2E.ME, dialogId, 98904, SpiderMarks.FLAG_ADMIN_TRANSFERRED);
        list.add(m4);

        TLRPC.TL_message m5 = SpiderE2E.message(dialogId, PEER_BOB, 98905, SpiderStrings.V2_UNAVAILABLE, base + 40);
        list.add(m5);

        putMessagesSync(dialogId, list);
    }

    private static void putMessagesSync(long dialogId, ArrayList<TLRPC.Message> list) throws Exception {
        MessagesStorage storage = MessagesStorage.getInstance(0);
        CountDownLatch latch = new CountDownLatch(1);
        storage.getStorageQueue().postRunnable(() -> {
            try {
                storage.putMessages(list, false, false, false, 0, 0, 0);
                if (!list.isEmpty()) {
                    int lastId = list.get(list.size() - 1).id;
                    try {
                        storage.getDatabase().executeFast(
                                "UPDATE dialogs SET unread_count = 0, inbox_max = " + lastId
                                        + ", outbox_max = " + lastId + " WHERE did = " + dialogId
                        ).stepThis().dispose();
                    } catch (Throwable ignore) {
                    }
                }
            } finally {
                latch.countDown();
            }
        });
        latch.await(15, TimeUnit.SECONDS);
        if (!list.isEmpty()) {
            final TLRPC.Message last = list.get(list.size() - 1);
            SpiderE2E.ui(() -> {
                TLRPC.Dialog d = MessagesController.getInstance(0).dialogs_dict.get(dialogId);
                if (d != null) {
                    d.top_message = last.id;
                    d.read_inbox_max_id = last.id;
                    d.read_outbox_max_id = last.id;
                    d.last_message_date = last.date;
                    d.unread_count = 0;
                }
            });
        }
        SpiderE2E.sleep(200);
    }

    private static boolean fileContains(File f, byte[] needle) throws Exception {
        if (f == null || !f.exists() || f.length() == 0 || needle == null || needle.length == 0) {
            return false;
        }
        byte[] data = new byte[(int) f.length()];
        try (FileInputStream fis = new FileInputStream(f)) {
            int off = 0;
            while (off < data.length) {
                int r = fis.read(data, off, data.length - off);
                if (r < 0) break;
                off += r;
            }
        }
        outer:
        for (int i = 0; i <= data.length - needle.length; i++) {
            for (int j = 0; j < needle.length; j++) {
                if (data[i + j] != needle[j]) continue outer;
            }
            return true;
        }
        return false;
    }
}
