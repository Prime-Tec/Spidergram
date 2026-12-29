/*
 * Spidergram: files with a part of the history for one device (.spiderhistory) on their way through a chat.
 */

package org.telegram.messenger.spidergram;

import android.content.SharedPreferences;

import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.FileLoader;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.NotificationCenter;
import org.telegram.messenger.SendMessagesHelper;
import org.telegram.messenger.Utilities;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.TLRPC;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;

/**
 * The packet inside is signed and encrypted for one device ({@link SpiderHistoryTransfer}), so the file itself goes
 * as an ordinary document: the device it is for may not have the chat's keys yet. A packet that came before it is
 * known who manages the group, or before its sender is trusted, stays on the disk and is tried again.
 */
final class SpiderTransfers {

    /** What importing a packet has led to, if it is not a number of messages. */
    static final int REFUSED = -1;
    static final int WAITS = -2;

    private static final long MAX_BYTES = 64L * 1024 * 1024;
    private static final int MAX_WAITING = 8;
    private static final long WAITING_MS = 7L * 86400_000L;

    /** By account and document: being fetched, or of no use to this device. Forgotten with the process. */
    private static final Set<String> busy = Collections.synchronizedSet(new HashSet<>());

    private SpiderTransfers() {
    }

    // ---- sending --------------------------------------------------------------------------------------

    /** Sends the file as it is, then {@code line} (null = nothing) as a message of the chat, encrypted like any other. */
    static void send(int account, long dialogId, File file, String line) {
        AndroidUtilities.runOnUIThread(() -> FileLoader.getInstance(account).uploadFile(file.getAbsolutePath(), uploaded -> {
            if (uploaded == null) {
                Spidergram.toast("Spidergram: " + SpiderStrings.ADMIN_HISTORY_FAILED);
                file.delete();
                return;
            }
            TLRPC.TL_inputMediaUploadedDocument media = new TLRPC.TL_inputMediaUploadedDocument();
            media.file = uploaded;
            media.file.name = file.getName();
            media.mime_type = "application/octet-stream";
            media.force_file = true;
            TLRPC.TL_documentAttributeFilename name = new TLRPC.TL_documentAttributeFilename();
            name.file_name = file.getName();
            media.attributes.add(name);
            TLRPC.TL_messages_sendMedia r = new TLRPC.TL_messages_sendMedia();
            r.peer = MessagesController.getInstance(account).getInputPeer(dialogId);
            r.media = media;
            r.message = "";
            while (r.random_id == 0) {
                r.random_id = Utilities.random.nextLong();
            }
            SpiderOpenly.agree(dialogId, r.random_id);
            ConnectionsManager.getInstance(account).sendRequest(r, (response, error) -> {
                file.delete();
                if (error != null || !(response instanceof TLRPC.Updates)) {
                    Spidergram.toast("Spidergram: " + SpiderStrings.ADMIN_HISTORY_FAILED);
                    return;
                }
                MessagesController.getInstance(account).processUpdates((TLRPC.Updates) response, false);
                if (line != null) {
                    AndroidUtilities.runOnUIThread(() -> SendMessagesHelper.getInstance(account).sendMessage(SendMessagesHelper.SendMessageParams.of(line, dialogId)));
                }
            });
        }));
    }

    // ---- receiving --------------------------------------------------------------------------------------

    /** Both apps end the name with the device it is for; they name the rest differently. */
    static boolean isFor(String fileName, long userId, long deviceId) {
        return fileName != null && (fileName.endsWith("-" + userId + "_" + deviceId + SpiderBackup.HISTORY_EXTENSION)
                || fileName.endsWith("-" + userId + "_" + Long.toUnsignedString(deviceId) + SpiderBackup.HISTORY_EXTENSION));
    }

    /** Spidergram.onMessage: a readable document in a group. */
    static void onDocument(int account, long ownerUid, long dialogId, long senderId, TLRPC.Message message) {
        if (ownerUid == 0 || dialogId >= 0 || message == null || message.id <= 0 || message.media == null || message.media.document == null) {
            return;
        }
        final TLRPC.Document document = message.media.document;
        if (document.id == 0 || document.size > MAX_BYTES || !isFor(FileLoader.getDocumentFileName(document), ownerUid, SpiderAuto.myDeviceId(ownerUid))) {
            return;
        }
        final String key = ownerUid + ":" + document.id;
        if (isDone(ownerUid, document.id) || !busy.add(key)) {
            return;
        }
        final String name = FileLoader.getAttachFileName(document);
        final NotificationCenter center = NotificationCenter.getInstance(account);
        final NotificationCenter.NotificationCenterDelegate[] observer = new NotificationCenter.NotificationCenterDelegate[1];
        observer[0] = (id, acc, args) -> {
            if (args == null || args.length == 0 || !name.equals(args[0])) {
                return;
            }
            center.removeObserver(observer[0], NotificationCenter.fileLoaded);
            center.removeObserver(observer[0], NotificationCenter.fileLoadFailed);
            if (id == NotificationCenter.fileLoaded) {
                Utilities.globalQueue.postRunnable(() -> take(account, ownerUid, dialogId, senderId, document.id, FileLoader.getInstance(account).getPathToMessage(message)));
            } else {
                busy.remove(key); // once more when the message is read again
            }
        };
        AndroidUtilities.runOnUIThread(() -> {
            File here = FileLoader.getInstance(account).getPathToMessage(message);
            if (here != null && here.isFile() && here.length() == document.size) {
                Utilities.globalQueue.postRunnable(() -> take(account, ownerUid, dialogId, senderId, document.id, here));
                return;
            }
            center.addObserver(observer[0], NotificationCenter.fileLoaded);
            center.addObserver(observer[0], NotificationCenter.fileLoadFailed);
            FileLoader.getInstance(account).loadFile(document, message, FileLoader.PRIORITY_NORMAL, 0);
        });
    }

    private static void take(int account, long ownerUid, long dialogId, long senderId, long documentId, File file) {
        try {
            byte[] packet = read(file);
            if (packet == null) {
                busy.remove(ownerUid + ":" + documentId);
                return;
            }
            int result = SpiderAuto.importAdminHistoryTransfer(account, dialogId, senderId, packet);
            if (result >= 0) {
                markDone(ownerUid, documentId);
            } else if (result == WAITS) {
                keep(ownerUid, dialogId, senderId, documentId, packet);
            }
            // Refused: "busy" stays, so it is not fetched over and over while the app runs.
        } catch (Throwable e) {
            busy.remove(ownerUid + ":" + documentId);
            FileLog.e(e);
        }
    }

    // ---- packets that wait -------------------------------------------------------------------------------

    private static File waitingDir(long ownerUid) {
        return ApplicationLoader.applicationContext == null ? null : new File(ApplicationLoader.applicationContext.getFilesDir(), "spider_transfers_" + ownerUid);
    }

    /** Name of a waiting packet: chat_sender_document. */
    private static void keep(long ownerUid, long dialogId, long senderId, long documentId, byte[] packet) throws java.io.IOException {
        File dir = waitingDir(ownerUid);
        if (dir == null) {
            return;
        }
        dir.mkdirs();
        File to = new File(dir, dialogId + "_" + senderId + "_" + documentId);
        if (to.isFile()) {
            return;
        }
        File[] all = dir.listFiles();
        if (all != null && all.length >= MAX_WAITING) {
            File oldest = all[0];
            for (File f : all) {
                oldest = f.lastModified() < oldest.lastModified() ? f : oldest;
            }
            oldest.delete();
        }
        File part = new File(dir, "part");
        try (FileOutputStream out = new FileOutputStream(part)) {
            out.write(packet);
            out.getFD().sync();
        }
        if (!part.renameTo(to)) {
            part.delete();
        }
    }

    /** The admins are known now, or a device has been approved: tries what waits (dialogId 0 = in all chats). */
    static void retry(int account, long ownerUid, long dialogId) {
        if (account < 0 || ownerUid == 0) {
            return;
        }
        File dir = waitingDir(ownerUid);
        if (dir == null || !dir.isDirectory()) {
            return;
        }
        Utilities.globalQueue.postRunnable(() -> {
            File[] all = dir.listFiles();
            for (File f : all == null ? new File[0] : all) {
                try {
                    String[] parts = f.getName().split("_");
                    if (parts.length != 3 || System.currentTimeMillis() - f.lastModified() > WAITING_MS) {
                        f.delete();
                        continue;
                    }
                    long chat = Long.parseLong(parts[0]);
                    if (dialogId != 0 && chat != dialogId) {
                        continue;
                    }
                    byte[] packet = read(f);
                    int result = packet == null ? REFUSED : SpiderAuto.importAdminHistoryTransfer(account, chat, Long.parseLong(parts[1]), packet);
                    if (result == WAITS) {
                        continue;
                    }
                    if (result >= 0) {
                        markDone(ownerUid, Long.parseLong(parts[2]));
                    }
                    f.delete();
                } catch (Throwable e) {
                    FileLog.e(e);
                }
            }
        });
    }

    static void forgetAccount(long ownerUid) {
        prefs().edit().remove("done_" + ownerUid).apply();
        File dir = waitingDir(ownerUid);
        File[] all = dir == null ? null : dir.listFiles();
        for (File f : all == null ? new File[0] : all) {
            f.delete();
        }
        busy.removeIf(k -> k.startsWith(ownerUid + ":"));
    }

    // ---- helpers ---------------------------------------------------------------------------------------------

    private static SharedPreferences prefs() {
        return ApplicationLoader.applicationContext.getSharedPreferences("spider_transfers", 0);
    }

    private static boolean isDone(long ownerUid, long documentId) {
        return prefs().getStringSet("done_" + ownerUid, Collections.emptySet()).contains(Long.toString(documentId));
    }

    private static synchronized void markDone(long ownerUid, long documentId) {
        Set<String> done = new HashSet<>(prefs().getStringSet("done_" + ownerUid, Collections.emptySet()));
        done.add(Long.toString(documentId));
        prefs().edit().putStringSet("done_" + ownerUid, done).commit();
    }

    private static byte[] read(File f) {
        if (f == null || !f.isFile() || f.length() < 66 || f.length() > MAX_BYTES) {
            return null;
        }
        try (FileInputStream in = new FileInputStream(f)) {
            byte[] out = new byte[(int) f.length()];
            int at = 0;
            while (at < out.length) {
                int n = in.read(out, at, out.length - at);
                if (n < 0) {
                    return null;
                }
                at += n;
            }
            return out;
        } catch (Exception e) {
            FileLog.e(e);
            return null;
        }
    }
}
