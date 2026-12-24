/*
 * This is the source code of Telegram for Android v. 5.x.x.
 * It is licensed under GNU GPL v. 2 or later.
 * You should have received a copy of the license in this archive (see LICENSE).
 *
 * Copyright Nikolai Kudashov, 2013-2018.
 */

package org.telegram.messenger;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.SharedPreferences;
import android.util.Log;
import android.util.SparseArray;
import android.util.SparseIntArray;

import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.NativeByteBuffer;
import org.telegram.tgnet.TLObject;
import org.telegram.tgnet.TLRPC;

import java.io.File;
import java.io.FileDescriptor;
import java.io.RandomAccessFile;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;

public class FileUploadOperation {

    private static class UploadCachedResult {
        private long bytesOffset;
        private byte[] iv;
    }

    private int currentAccount;
    private boolean isLastPart;
    private boolean nextPartFirst;
    private int operationGuid;
    private static final int minUploadChunkSize = 128;
    // Big files use the largest part the server accepts: each part costs roughly fixed time on the server.
    private static final int minUploadChunkSizeBig = 512;
    private static final int minUploadChunkSlowNetworkSize = 32;
    private static final int initialRequestsCount = 8;
    private static final int initialRequestsSlowNetworkCount = 1;
    private static final int maxUploadingKBytes = 1024 * 8;
    private static final int maxUploadingSlowNetworkKBytes = 32;

    private int maxRequestsCount;
    private int uploadConnectionsCount = 4;
    private final int[] uploadRequestsPerConnection = new int[ConnectionsManager.UploadConnectionsCountPremium];
    private int uploadChunkSize = 64 * 1024;
    private boolean slowNetwork;
    private ArrayList<byte[]> freeRequestIvs;
    private int requestNum;
    private String uploadingFilePath;
    private int state;
    private byte[] readBuffer;
    private FileUploadOperationDelegate delegate;
    public final SparseIntArray requestTokens = new SparseIntArray();
    public final ArrayList<Integer> uiRequestTokens = new ArrayList<>();
    private int currentPartNum;
    private long currentFileId;
    private long totalFileSize;
    private int totalPartsCount;
    private long readBytesCount;
    private long uploadedBytesCount;
    private int saveInfoTimes;
    private byte[] key;
    private byte[] iv;
    private byte[] ivChange;
    private boolean isEncrypted;
    private int fingerprint;
    private boolean isBigFile;
    private boolean forceSmallFile;
    private String fileKey;
    private long estimatedSize;
    private int uploadStartTime;
    private RandomAccessFile stream;
    private boolean started;
    private int currentUploadRequetsCount;
    private SharedPreferences preferences;
    private int currentType;
    private int lastSavedPartNum;
    private long availableSize;
    private boolean uploadFirstPartLater;
    private SparseArray<UploadCachedResult> cachedResults = new SparseArray<>();
    private boolean[] recalculatedEstimatedSize = {false, false};
    protected long lastProgressUpdateTime;

    public volatile boolean caughtPremiumFloodWait;

    /**
     * Spidergram: the file goes to an encrypted chat. It is encrypted part by part while it is read
     * (a new key for every attempt), never resumed from an earlier attempt, and uploaded only once
     * it is complete, so the end of the file is known when its last chunk is sealed.
     */
    private final boolean spider;
    private byte[] spiderKey;
    private org.telegram.messenger.spidergram.SpiderFile.Encryptor spiderStream;
    /** Spidergram: Telegram was not connected when the upload began, so it goes to the backup channel's storage. */
    private boolean spiderRelay;
    private boolean spiderRelayDecided;
    private boolean spiderRelayStarted;
    /** Spidergram: the compressed copy of the file, if that saves enough; it is encrypted instead of the file. */
    private File spiderPacked;
    private long spiderUnpackedSize;
    private boolean spiderPackDecided;
    private boolean spiderPacking;
    /** Spidergram: the path is a note about a piece of a large file: that piece is read, encrypted and uploaded, never the note. */
    private final boolean spiderNote;
    private final org.telegram.messenger.spidergram.SpiderParts.Piece spiderPiece;

    public interface FileUploadOperationDelegate {
        void didFinishUploadingFile(FileUploadOperation operation, TLRPC.InputFile inputFile, TLRPC.InputEncryptedFile inputEncryptedFile, byte[] key, byte[] iv);
        void didFailedUploadingFile(FileUploadOperation operation);
        void didChangedUploadProgress(FileUploadOperation operation, long uploadedSize, long totalSize);
    }

    public FileUploadOperation(int instance, String location, boolean encrypted, long estimated, int type) {
        currentAccount = instance;
        uploadingFilePath = location;
        isEncrypted = encrypted;
        estimatedSize = estimated;
        currentType = type;
        spider = !encrypted && org.telegram.messenger.spidergram.SpiderMedia.takeUploadMark(location);
        spiderNote = org.telegram.messenger.spidergram.SpiderParts.isNote(location);
        spiderPiece = org.telegram.messenger.spidergram.SpiderParts.piece(location);
        uploadFirstPartLater = estimated != 0 && !isEncrypted && !spider;
    }

    public long getTotalFileSize() {
        return totalFileSize;
    }

    public void setDelegate(FileUploadOperationDelegate fileUploadOperationDelegate) {
        delegate = fileUploadOperationDelegate;
    }

    public void start() {
        if (state != 0) {
            return;
        }
        state = 1;
        AutoDeleteMediaTask.lockFile(uploadingFilePath);
        Utilities.stageQueue.postRunnable(() -> {
            preferences = ApplicationLoader.applicationContext.getSharedPreferences("uploadinfo", Activity.MODE_PRIVATE);
            slowNetwork = ApplicationLoader.isConnectionSlow();
            if (BuildVars.LOGS_ENABLED) {
                FileLog.d("start upload on slow network = " + slowNetwork);
            }
            for (int a = 0, count = (slowNetwork ? initialRequestsSlowNetworkCount : initialRequestsCount); a < count; a++) {
                startUploadRequest();
            }
            startUploadRequests();
        });
    }

    // Keeps the whole budget in flight. Parts used to be added one per answer, plus one per
    // socket write, which is rarely reported, so uploads stayed at the initial request count.
    private void startUploadRequests() {
        while (state == 1 && currentUploadRequetsCount < maxRequestsCount) {
            int count = currentUploadRequetsCount;
            startUploadRequest();
            if (currentUploadRequetsCount == count) {
                break;
            }
        }
    }

    protected void onNetworkChanged(final boolean slow) {
        if (state != 1) {
            return;
        }
        Utilities.stageQueue.postRunnable(() -> {
            if (slowNetwork != slow) {
                slowNetwork = slow;
                if (BuildVars.LOGS_ENABLED) {
                    FileLog.d("network changed to slow = " + slowNetwork);
                }
                for (int a = 0; a < requestTokens.size(); a++) {
                    ConnectionsManager.getInstance(currentAccount).cancelRequest(requestTokens.valueAt(a), true);
                }
                requestTokens.clear();
                cleanup();
                isLastPart = false;
                nextPartFirst = false;
                requestNum = 0;
                currentPartNum = 0;
                readBytesCount = 0;
                uploadedBytesCount = 0;
                saveInfoTimes = 0;
                key = null;
                iv = null;
                ivChange = null;
                currentUploadRequetsCount = 0;
                Arrays.fill(uploadRequestsPerConnection, 0);
                lastSavedPartNum = 0;
                uploadFirstPartLater = false;
                cachedResults.clear();

                operationGuid++;
                for (int a = 0, count = (slowNetwork ? initialRequestsSlowNetworkCount : initialRequestsCount); a < count; a++) {
                    startUploadRequest();
                }
            }
        });
        AndroidUtilities.runOnUIThread(() -> uiRequestTokens.clear());
    }

    public void cancel() {
        if (state == 3) {
            return;
        }
        state = 2;
        Utilities.stageQueue.postRunnable(() -> {
            for (int a = 0; a < requestTokens.size(); a++) {
                ConnectionsManager.getInstance(currentAccount).cancelRequest(requestTokens.valueAt(a), true);
            }
        });
        AutoDeleteMediaTask.unlockFile(uploadingFilePath);
        delegate.didFailedUploadingFile(this);
        cleanup();
    }

    private void cleanup() {
        if (preferences == null) {
            preferences = ApplicationLoader.applicationContext.getSharedPreferences("uploadinfo", Activity.MODE_PRIVATE);
        }
        preferences.edit().remove(fileKey + "_time").
                remove(fileKey + "_size").
                remove(fileKey + "_uploaded").
                remove(fileKey + "_id").
                remove(fileKey + "_iv").
                remove(fileKey + "_key").
                remove(fileKey + "_ivc").commit();
        try {
            if (stream != null) {
                stream.close();
                stream = null;
            }
        } catch (Exception e) {
            FileLog.e(e);
        }
        try {
            if (spiderStream != null) {
                spiderStream.close();
                spiderStream = null;
            }
        } catch (Exception e) {
            FileLog.e(e);
        }
        if (spiderPacked != null && state != 1) {
            spiderPacked.delete();
            spiderPacked = null;
        }
        AutoDeleteMediaTask.unlockFile(uploadingFilePath);
    }

    protected void checkNewDataAvailable(final long newAvailableSize, final long finalSize, final Float progress) {
        Utilities.stageQueue.postRunnable(() -> {
            if (progress != null && estimatedSize != 0 && finalSize == 0) {
                boolean needRecalculation = false;
                if (progress > 0.75f && !recalculatedEstimatedSize[0]) {
                    recalculatedEstimatedSize[0] = true;
                    needRecalculation = true;
                }
                if (progress > 0.95f && !recalculatedEstimatedSize[1]) {
                    recalculatedEstimatedSize[1] = true;
                    needRecalculation = true;
                }
                if (needRecalculation) {
                    estimatedSize = (long) (newAvailableSize / progress);
                }
            }

            if (spider) {
                if (estimatedSize != 0 && finalSize != 0) {
                    estimatedSize = 0;
                    availableSize = finalSize;
                    if (state != 1 || started) {
                        return;
                    }
                    for (int a = 0, count = (slowNetwork ? initialRequestsSlowNetworkCount : initialRequestsCount); a < count; a++) {
                        startUploadRequest();
                    }
                    startUploadRequests();
                }
                return;
            }
            if (estimatedSize != 0 && finalSize != 0) {
                estimatedSize = 0;
                totalFileSize = finalSize;
                calcTotalPartsCount();
                if (!uploadFirstPartLater && started) {
                    storeFileUploadInfo();
                }
            }
            availableSize = finalSize > 0 ? finalSize : newAvailableSize;
            if (currentUploadRequetsCount < maxRequestsCount) {
                startUploadRequest();
            }
        });
    }

    private void storeFileUploadInfo() {
        SharedPreferences.Editor editor = preferences.edit();
        editor.putInt(fileKey + "_time", uploadStartTime);
        editor.putLong(fileKey + "_size", totalFileSize);
        editor.putLong(fileKey + "_id", currentFileId);
        editor.remove(fileKey + "_uploaded");
        if (isEncrypted) {
            editor.putString(fileKey + "_iv", Utilities.bytesToHex(iv));
            editor.putString(fileKey + "_ivc", Utilities.bytesToHex(ivChange));
            editor.putString(fileKey + "_key", Utilities.bytesToHex(key));
        }
        editor.commit();
    }

    private void calcTotalPartsCount() {
        if (uploadFirstPartLater) {
            if (isBigFile) {
                totalPartsCount = 1 + (int) (((totalFileSize - uploadChunkSize) + uploadChunkSize - 1) / uploadChunkSize);
            } else {
                totalPartsCount = 1 + (int) (((totalFileSize - 1024) + uploadChunkSize - 1) / uploadChunkSize);
            }
        } else {
            totalPartsCount = (int) ((totalFileSize + uploadChunkSize - 1) / uploadChunkSize);
        }
    }

    public void setForceSmallFile() {
        forceSmallFile = true;
    }

    /** Spidergram: tries to compress the file on a thread of its own, then the upload begins. */
    private void startSpiderPacking() {
        spiderPacking = true;
        new Thread(() -> {
            final File file = new File(uploadingFilePath);
            final long size = file.length();
            final File packed = org.telegram.messenger.spidergram.SpiderMedia.pack(file);
            Utilities.stageQueue.postRunnable(() -> {
                spiderPacking = false;
                final boolean use = state == 1 && org.telegram.messenger.spidergram.SpiderMedia.mayPack(uploadingFilePath, true);
                if (packed != null && !use) {
                    packed.delete();
                }
                if (state != 1) {
                    return;
                }
                spiderPacked = use ? packed : null;
                spiderUnpackedSize = size;
                for (int a = 0, count = (slowNetwork ? initialRequestsSlowNetworkCount : initialRequestsCount); a < count; a++) {
                    startUploadRequest();
                }
                startUploadRequests();
            });
        }, "spiderPack").start();
    }

    /** Spidergram: what is encrypted. */
    private File spiderSource() {
        return spiderPacked != null ? spiderPacked : new File(uploadingFilePath);
    }

    /**
     * Spidergram: the whole encrypted file goes to the backup channel's storage in chunks, on a
     * thread of its own; Telegram never sees it. The result is an InputFile that only Spidergram
     * understands (SpiderRelay takes the message that carries it).
     */
    private void startRelayUpload() {
        if (spiderRelayStarted || state != 1) {
            return;
        }
        spiderRelayStarted = true;
        started = true;
        final File file = spiderSource();
        new Thread(() -> {
            final byte[] key = org.telegram.messenger.spidergram.SpiderCrypto.randomBytes(org.telegram.messenger.spidergram.SpiderFile.KEY_BYTES);
            try (org.telegram.messenger.spidergram.SpiderFile.Encryptor enc = new org.telegram.messenger.spidergram.SpiderFile.Encryptor(file, key)) {
                final long total = enc.length();
                final long plain = enc.plainLength();
                final String object = org.telegram.messenger.spidergram.SpiderRelay.uploadObject(enc, (done, all) -> {
                    Utilities.stageQueue.postRunnable(() -> {
                        if (state == 1) {
                            delegate.didChangedUploadProgress(FileUploadOperation.this, done, all);
                        }
                    });
                    return state == 1;
                });
                Utilities.stageQueue.postRunnable(() -> {
                    if (state != 1) {
                        return;
                    }
                    state = 3;
                    if (currentFileId == 0) {
                        currentFileId = Utilities.random.nextLong();
                    }
                    TLRPC.TL_inputFile result = new TLRPC.TL_inputFile();
                    result.md5_checksum = "";
                    result.parts = (int) ((total + org.telegram.messenger.spidergram.SpiderRelay.CHUNK - 1) / org.telegram.messenger.spidergram.SpiderRelay.CHUNK);
                    result.id = currentFileId;
                    result.name = org.telegram.messenger.spidergram.SpiderMedia.CONTAINER_NAME;
                    org.telegram.messenger.spidergram.SpiderMedia.onUploaded(currentFileId, key, plain, total, uploadingFilePath, spiderPacked, spiderUnpackedSize, object);
                    spiderPacked = null;
                    delegate.didFinishUploadingFile(FileUploadOperation.this, result, null, null, null);
                    cleanup();
                });
            } catch (Throwable e) {
                FileLog.e(e);
                org.telegram.messenger.spidergram.SpiderRelay.onUploadFailed(e);
                Utilities.stageQueue.postRunnable(() -> {
                    if (state != 1) {
                        return;
                    }
                    state = 4;
                    delegate.didFailedUploadingFile(FileUploadOperation.this);
                    cleanup();
                });
            }
        }, "spiderRelayUpload").start();
    }

    private void startUploadRequest() {
        if (state != 1) {
            return;
        }

        final TLObject finalRequest;
        final int currentRequestPartNum;

        final int currentRequestBytes;
        final byte[] currentRequestIv;
        if (spider && estimatedSize != 0) {
            return; // Spidergram: still being written (recording, converting); see checkNewDataAvailable
        }
        if (spider && !spiderPackDecided) {
            spiderPackDecided = true;
            if (org.telegram.messenger.spidergram.SpiderMedia.mayPack(uploadingFilePath, false)) {
                startSpiderPacking();
            }
        }
        if (spiderPacking) {
            return;
        }
        if (spider && !spiderRelayDecided && stream == null) {
            spiderRelayDecided = true;
            spiderRelay = !spiderNote && org.telegram.messenger.spidergram.SpiderRelay.uploadViaRelay(currentAccount, spiderSource().length());
        }
        if (spiderRelay) {
            startRelayUpload();
            return;
        }
        try {
            started = true;
            if (stream == null) {
                if (spiderNote && (!spider || spiderPiece == null)) {
                    throw new Exception("a piece of a large file goes up encrypted or not at all");
                }
                File cacheFile = spiderPiece != null ? spiderPiece.source : new File(uploadingFilePath);
//                if (AndroidUtilities.isInternalUri(Uri.fromFile(cacheFile))) {
//                    throw new FileLog.IgnoreSentException("trying to upload internal file");
//                }
                stream = new RandomAccessFile(cacheFile, "r");
                boolean isInternalFile = false;
                try {
                    @SuppressLint("DiscouragedPrivateApi") Method getInt = FileDescriptor.class.getDeclaredMethod("getInt$");
                    int fdint = (Integer) getInt.invoke(stream.getFD());
                    if (AndroidUtilities.isInternalUri(fdint)) {
                        isInternalFile = true;
                    }
                } catch (Throwable e) {
                    FileLog.e(e);
                }
                if (isInternalFile) {
                    throw new Exception("trying to upload internal file");
                }
                if (spider) {
                    spiderKey = org.telegram.messenger.spidergram.SpiderCrypto.randomBytes(org.telegram.messenger.spidergram.SpiderFile.KEY_BYTES);
                    spiderStream = spiderPiece != null ? spiderPiece.encryptor(spiderKey) : new org.telegram.messenger.spidergram.SpiderFile.Encryptor(spiderSource(), spiderKey);
                    totalFileSize = spiderStream.length();
                } else if (estimatedSize != 0) {
                    totalFileSize = estimatedSize;
                } else {
                    totalFileSize = cacheFile.length();
                }
                if (!forceSmallFile && totalFileSize > 10 * 1024 * 1024) {
                    isBigFile = true;
                }

                long maxUploadParts = MessagesController.getInstance(currentAccount).config.uploadMaxFileParts.get();
                if (AccountInstance.getInstance(currentAccount).getUserConfig().isPremium() && totalFileSize > FileLoader.DEFAULT_MAX_FILE_SIZE) {
                    maxUploadParts = MessagesController.getInstance(currentAccount).config.uploadMaxFilePartsPremium.get();
                }
                uploadChunkSize = (int) Math.max(slowNetwork ? minUploadChunkSlowNetworkSize : isBigFile ? minUploadChunkSizeBig : minUploadChunkSize, (totalFileSize + 1024L * maxUploadParts - 1) / (1024L * maxUploadParts));
                if (1024 % uploadChunkSize != 0) {
                    int chunkSize = 64;
                    while (uploadChunkSize > chunkSize) {
                        chunkSize *= 2;
                    }
                    uploadChunkSize = chunkSize;
                }
                maxRequestsCount = Math.max(1, (slowNetwork ? maxUploadingSlowNetworkKBytes : maxUploadingKBytes) / uploadChunkSize);
                // TDLib uploads premium files over 8 sessions.
                uploadConnectionsCount = AccountInstance.getInstance(currentAccount).getUserConfig().isPremium() ? ConnectionsManager.UploadConnectionsCountPremium : 4;

                if (isEncrypted) {
                    freeRequestIvs = new ArrayList<>(maxRequestsCount);
                    for (int a = 0; a < maxRequestsCount; a++) {
                        freeRequestIvs.add(new byte[32]);
                    }
                }

                uploadChunkSize *= 1024;
                calcTotalPartsCount();
                readBuffer = new byte[uploadChunkSize];

                fileKey = Utilities.MD5(uploadingFilePath + (isEncrypted ? "enc" : ""));
                long fileSize = preferences.getLong(fileKey + "_size", 0);
                uploadStartTime = (int)(System.currentTimeMillis() / 1000);
                boolean rewrite = false;
                if (!spider && !uploadFirstPartLater && !nextPartFirst && estimatedSize == 0 && fileSize == totalFileSize) {
                    currentFileId = preferences.getLong(fileKey + "_id", 0);
                    int date = preferences.getInt(fileKey + "_time", 0);
                    long uploadedSize = preferences.getLong(fileKey + "_uploaded", 0);
                    if (isEncrypted) {
                        String ivString = preferences.getString(fileKey + "_iv", null);
                        String keyString = preferences.getString(fileKey + "_key", null);
                        if (ivString != null && keyString != null) {
                            key = Utilities.hexToBytes(keyString);
                            iv = Utilities.hexToBytes(ivString);
                            if (key != null && iv != null && key.length == 32 && iv.length == 32) {
                                ivChange = new byte[32];
                                System.arraycopy(iv, 0, ivChange, 0, 32);
                            } else {
                                rewrite = true;
                            }
                        } else {
                            rewrite = true;
                        }
                    }
                    if (!rewrite && date != 0) {
                        if (isBigFile && date < uploadStartTime - 60 * 60 * 24) {
                            date = 0;
                        } else if (!isBigFile && date < uploadStartTime - 60 * 60 * 1.5f) {
                            date = 0;
                        }
                        if (date != 0) {
                            if (uploadedSize > 0) {
                                readBytesCount = uploadedSize;
                                currentPartNum = (int) (uploadedSize / uploadChunkSize);
                                if (!isBigFile) {
                                    for (int b = 0; b < readBytesCount / uploadChunkSize; b++) {
                                        int bytesRead = stream.read(readBuffer);
                                        int toAdd = 0;
                                        if (isEncrypted && bytesRead % 16 != 0) {
                                            toAdd += 16 - bytesRead % 16;
                                        }
                                        NativeByteBuffer sendBuffer = new NativeByteBuffer(bytesRead + toAdd);
                                        if (bytesRead != uploadChunkSize || totalPartsCount == currentPartNum + 1) {
                                            isLastPart = true;
                                        }
                                        sendBuffer.writeBytes(readBuffer, 0, bytesRead);
                                        if (isEncrypted) {
                                            for (int a = 0; a < toAdd; a++) {
                                                sendBuffer.writeByte(0);
                                            }
                                            Utilities.aesIgeEncryption(sendBuffer.buffer, key, ivChange, true, true, 0, bytesRead + toAdd);
                                        }
                                        sendBuffer.reuse();
                                    }
                                } else {
                                    stream.seek(uploadedSize);
                                    if (isEncrypted) {
                                        String ivcString = preferences.getString(fileKey + "_ivc", null);
                                        if (ivcString != null) {
                                            ivChange = Utilities.hexToBytes(ivcString);
                                            if (ivChange == null || ivChange.length != 32) {
                                                rewrite = true;
                                                readBytesCount = 0;
                                                currentPartNum = 0;
                                            }
                                        } else {
                                            rewrite = true;
                                            readBytesCount = 0;
                                            currentPartNum = 0;
                                        }
                                    }
                                }
                            } else {
                                rewrite = true;
                            }
                        }
                    } else {
                        rewrite = true;
                    }
                } else {
                    rewrite = true;
                }
                if (rewrite) {
                    if (isEncrypted) {
                        iv = new byte[32];
                        key = new byte[32];
                        ivChange = new byte[32];
                        Utilities.random.nextBytes(iv);
                        Utilities.random.nextBytes(key);
                        System.arraycopy(iv, 0, ivChange, 0, 32);
                    }
                    currentFileId = Utilities.random.nextLong();
                    if (!spider && !nextPartFirst && !uploadFirstPartLater && estimatedSize == 0) {
                        storeFileUploadInfo();
                    }
                }

                if (isEncrypted) {
                    try {
                        java.security.MessageDigest md = java.security.MessageDigest.getInstance("MD5");
                        byte[] arr = new byte[64];
                        System.arraycopy(key, 0, arr, 0, 32);
                        System.arraycopy(iv, 0, arr, 32, 32);
                        byte[] digest = md.digest(arr);
                        for (int a = 0; a < 4; a++) {
                            fingerprint |= ((digest[a] ^ digest[a + 4]) & 0xFF) << (a * 8);
                        }
                    } catch (Exception e) {
                        FileLog.e(e);
                    }
                }
                uploadedBytesCount = readBytesCount;
                lastSavedPartNum = currentPartNum;

                if (uploadFirstPartLater) {
                    if (isBigFile) {
                        stream.seek(uploadChunkSize);
                        readBytesCount = uploadChunkSize;
                    } else {
                        stream.seek(1024);
                        readBytesCount = 1024;
                    }
                    currentPartNum = 1;
                }
            }

            if (estimatedSize != 0) {
                if (readBytesCount + uploadChunkSize > availableSize) {
                    return;
                }
            }

            if (nextPartFirst) {
                stream.seek(0);
                if (isBigFile) {
                    currentRequestBytes = stream.read(readBuffer);
                } else {
                    currentRequestBytes = stream.read(readBuffer, 0, 1024);
                }
                currentPartNum = 0;
            } else if (spiderStream != null) {
                currentRequestBytes = spiderStream.read(readBuffer);
            } else {
                currentRequestBytes = stream.read(readBuffer);
            }
            if (currentRequestBytes == -1) {
                return;
            }
            int toAdd = 0;
            if (isEncrypted && currentRequestBytes % 16 != 0) {
                toAdd += 16 - currentRequestBytes % 16;
            }
            NativeByteBuffer sendBuffer = new NativeByteBuffer(currentRequestBytes + toAdd);
            if (nextPartFirst || currentRequestBytes != uploadChunkSize || estimatedSize == 0 && totalPartsCount == currentPartNum + 1) {
                if (uploadFirstPartLater) {
                    nextPartFirst = true;
                    uploadFirstPartLater = false;
                } else {
                    isLastPart = true;
                }
            }
            sendBuffer.writeBytes(readBuffer, 0, currentRequestBytes);
            if (isEncrypted) {
                for (int a = 0; a < toAdd; a++) {
                    sendBuffer.writeByte(0);
                }
                Utilities.aesIgeEncryption(sendBuffer.buffer, key, ivChange, true, true, 0, currentRequestBytes + toAdd);
                currentRequestIv = freeRequestIvs.get(0);
                System.arraycopy(ivChange, 0, currentRequestIv, 0, 32);
                freeRequestIvs.remove(0);
            } else {
                currentRequestIv = null;
            }
            if (isBigFile) {
                TLRPC.TL_upload_saveBigFilePart req = new TLRPC.TL_upload_saveBigFilePart();
                req.file_part = currentRequestPartNum = currentPartNum;
                req.file_id = currentFileId;
                if (estimatedSize != 0) {
                    req.file_total_parts = -1;
                } else {
                    req.file_total_parts = totalPartsCount;
                }
                req.bytes = sendBuffer;
                finalRequest = req;
            } else {
                TLRPC.TL_upload_saveFilePart req = new TLRPC.TL_upload_saveFilePart();
                req.file_part = currentRequestPartNum = currentPartNum;
                req.file_id = currentFileId;
                req.bytes = sendBuffer;
                finalRequest = req;
            }
            if (isLastPart && nextPartFirst) {
                nextPartFirst = false;
                currentPartNum = totalPartsCount - 1;
                stream.seek(totalFileSize);
            }
            readBytesCount += currentRequestBytes;
        } catch (Exception e) {
            FileLog.e(e);
            state = 4;
            delegate.didFailedUploadingFile(this);
            cleanup();
            return;
        }
        currentPartNum++;
        currentUploadRequetsCount++;
        final int requestNumFinal = requestNum++;
        final long currentRequestBytesOffset = currentRequestPartNum + currentRequestBytes;
        final int requestSize = finalRequest.getObjectSize() + 4;
        final int currentOperationGuid = operationGuid;

        int connectionType;
        if (slowNetwork) {
            connectionType = ConnectionsManager.ConnectionTypeUpload;
        } else {
            // Like TDLib's SessionMultiProxy: the connection with the fewest parts in flight, so a slow
            // connection gets fewer parts instead of every Nth one holding up the whole upload.
            int connectionNum = requestNumFinal % uploadConnectionsCount;
            for (int a = 1; a < uploadConnectionsCount; a++) {
                int num = (requestNumFinal + a) % uploadConnectionsCount;
                if (uploadRequestsPerConnection[num] < uploadRequestsPerConnection[connectionNum]) {
                    connectionNum = num;
                }
            }
            connectionType = ConnectionsManager.ConnectionTypeUpload | (connectionNum << 16);
        }
        final int requestConnectionNum = connectionType >> 16;
        uploadRequestsPerConnection[requestConnectionNum]++;
        long time = System.currentTimeMillis();
        int[] requestToken = new int[1];
        requestToken[0] = ConnectionsManager.getInstance(currentAccount).sendRequest(finalRequest, (response, error) -> {
            if (currentOperationGuid != operationGuid) {
                return;
            }
            uploadRequestsPerConnection[requestConnectionNum]--;
            if (BuildVars.LOGS_ENABLED) {
                FileLog.d("debug_uploading: " + " response reqId " + requestToken[0] + " time" + uploadingFilePath);
            }
            int networkType = response != null ? response.networkType : ApplicationLoader.getCurrentNetworkType();
            if (currentType == ConnectionsManager.FileTypeAudio) {
                StatsController.getInstance(currentAccount).incrementSentBytesCount(networkType, StatsController.TYPE_AUDIOS, requestSize);
            } else if (currentType == ConnectionsManager.FileTypeVideo) {
                StatsController.getInstance(currentAccount).incrementSentBytesCount(networkType, StatsController.TYPE_VIDEOS, requestSize);
            } else if (currentType == ConnectionsManager.FileTypePhoto) {
                StatsController.getInstance(currentAccount).incrementSentBytesCount(networkType, StatsController.TYPE_PHOTOS, requestSize);
            } else if (currentType == ConnectionsManager.FileTypeFile) {
                if (uploadingFilePath != null && (uploadingFilePath.toLowerCase().endsWith("mp3") || uploadingFilePath.toLowerCase().endsWith("m4a"))) {
                    StatsController.getInstance(currentAccount).incrementSentBytesCount(networkType, StatsController.TYPE_MUSIC, requestSize);
                } else {
                    StatsController.getInstance(currentAccount).incrementSentBytesCount(networkType, StatsController.TYPE_FILES, requestSize);
                }
            }
            if (currentRequestIv != null) {
                freeRequestIvs.add(currentRequestIv);
            }
            requestTokens.delete(requestNumFinal);
            AndroidUtilities.runOnUIThread(() -> uiRequestTokens.remove((Integer) requestToken[0]));
            if (response instanceof TLRPC.TL_boolTrue) {
                if (state != 1) {
                    return;
                }
                uploadedBytesCount += currentRequestBytes;
                long size;
                if (estimatedSize != 0) {
                    size = Math.max(availableSize, estimatedSize);
                } else {
                    size = totalFileSize;
                }
                delegate.didChangedUploadProgress(FileUploadOperation.this, uploadedBytesCount, size);
                currentUploadRequetsCount--;
                if (isLastPart && currentUploadRequetsCount == 0 && state == 1) {
                    state = 3;
                    if (key == null) {
                        TLRPC.InputFile result;
                        if (isBigFile) {
                            result = new TLRPC.TL_inputFileBig();
                        } else {
                            result = new TLRPC.TL_inputFile();
                            result.md5_checksum = "";
                        }
                        result.parts = currentPartNum;
                        result.id = currentFileId;
                        if (spider && spiderStream != null) {
                            // Spidergram: nothing about the file is sent in the clear, not even its name.
                            result.name = org.telegram.messenger.spidergram.SpiderMedia.CONTAINER_NAME;
                            org.telegram.messenger.spidergram.SpiderMedia.onUploaded(currentFileId, spiderKey, spiderStream.plainLength(), totalFileSize, uploadingFilePath, spiderPacked, spiderUnpackedSize, null);
                            spiderPacked = null;
                        } else {
                            result.name = uploadingFilePath.substring(uploadingFilePath.lastIndexOf("/") + 1);
                        }
                        delegate.didFinishUploadingFile(FileUploadOperation.this, result, null, null, null);
                        cleanup();
                    } else {
                        TLRPC.InputEncryptedFile result;
                        if (isBigFile) {
                            result = new TLRPC.TL_inputEncryptedFileBigUploaded();
                        } else {
                            result = new TLRPC.TL_inputEncryptedFileUploaded();
                            result.md5_checksum = "";
                        }
                        result.parts = currentPartNum;
                        result.id = currentFileId;
                        result.key_fingerprint = fingerprint;
                        delegate.didFinishUploadingFile(FileUploadOperation.this, null, result, key, iv);
                        cleanup();
                    }
                    if (currentType == ConnectionsManager.FileTypeAudio) {
                        StatsController.getInstance(currentAccount).incrementSentItemsCount(ApplicationLoader.getCurrentNetworkType(), StatsController.TYPE_AUDIOS, 1);
                    } else if (currentType == ConnectionsManager.FileTypeVideo) {
                        StatsController.getInstance(currentAccount).incrementSentItemsCount(ApplicationLoader.getCurrentNetworkType(), StatsController.TYPE_VIDEOS, 1);
                    } else if (currentType == ConnectionsManager.FileTypePhoto) {
                        StatsController.getInstance(currentAccount).incrementSentItemsCount(ApplicationLoader.getCurrentNetworkType(), StatsController.TYPE_PHOTOS, 1);
                    } else if (currentType == ConnectionsManager.FileTypeFile) {
                        if (uploadingFilePath != null && (uploadingFilePath.toLowerCase().endsWith("mp3") || uploadingFilePath.toLowerCase().endsWith("m4a"))) {
                            StatsController.getInstance(currentAccount).incrementSentItemsCount(ApplicationLoader.getCurrentNetworkType(), StatsController.TYPE_MUSIC, 1);
                        } else {
                            StatsController.getInstance(currentAccount).incrementSentItemsCount(ApplicationLoader.getCurrentNetworkType(), StatsController.TYPE_FILES, 1);
                        }
                    }
                } else if (currentUploadRequetsCount < maxRequestsCount) {
                    if (!spider && estimatedSize == 0 && !uploadFirstPartLater && !nextPartFirst) {
                        if (saveInfoTimes >= 4) {
                            saveInfoTimes = 0;
                        }
                        if (currentRequestPartNum == lastSavedPartNum) {
                            lastSavedPartNum++;
                            long offsetToSave = currentRequestBytesOffset;
                            byte[] ivToSave = currentRequestIv;
                            UploadCachedResult result;
                            while ((result = cachedResults.get(lastSavedPartNum)) != null) {
                                offsetToSave = result.bytesOffset;
                                ivToSave = result.iv;
                                cachedResults.remove(lastSavedPartNum);
                                lastSavedPartNum++;
                            }
                            if (isBigFile && offsetToSave % (1024 * 1024) == 0 || !isBigFile && saveInfoTimes == 0) {
                                SharedPreferences.Editor editor = preferences.edit();
                                editor.putLong(fileKey + "_uploaded", offsetToSave);
                                if (isEncrypted) {
                                    editor.putString(fileKey + "_ivc", Utilities.bytesToHex(ivToSave));
                                }
                                editor.commit();
                            }
                        } else {
                            UploadCachedResult result = new UploadCachedResult();
                            result.bytesOffset = currentRequestBytesOffset;
                            if (currentRequestIv != null) {
                                result.iv = new byte[32];
                                System.arraycopy(currentRequestIv, 0, result.iv, 0, 32);
                            }
                            cachedResults.put(currentRequestPartNum, result);
                        }
                        saveInfoTimes++;
                    }
                    startUploadRequests();
                }
            } else {
                state = 4;
                delegate.didFailedUploadingFile(FileUploadOperation.this);
                cleanup();
            }
        }, null, () -> Utilities.stageQueue.postRunnable(() -> {
            startUploadRequests();
        }), forceSmallFile ? ConnectionsManager.RequestFlagCanCompress : 0, ConnectionsManager.DEFAULT_DATACENTER_ID, connectionType, true);
        if (BuildVars.LOGS_ENABLED) {
            FileLog.d("debug_uploading: " + " send reqId " + requestToken[0] + " " + uploadingFilePath + " file_part=" + currentRequestPartNum + " isBig=" + isBigFile + " file_id=" + currentFileId);
        }
        requestTokens.put(requestNumFinal, requestToken[0]);
        AndroidUtilities.runOnUIThread(() -> uiRequestTokens.add(requestToken[0]));
    }
}
