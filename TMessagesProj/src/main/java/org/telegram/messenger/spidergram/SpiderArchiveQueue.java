/*
 * Spidergram: single-writer ordered archive queue with crash-safe retry and poison-record isolation.
 * Pure Java (no Android classes), shared between Android SQLite archive and JVM fault-injection tests.
 * Licensed under GNU GPL v. 2 or later, like the rest of this source tree.
 */

package org.telegram.messenger.spidergram;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Serialises all mutations of one account's archive through a single worker queue.
 *
 * <p>Key guarantees:
 * <ul>
 *   <li>Records remain in the queue until their SQLite transaction actually commits; a failed
 *       transaction never drops queued records and never adds them to {@code knownWireIds}.</li>
 *   <li>If a batched transaction fails, each operation is retried individually in FIFO order so
 *       one invalid/poison record cannot abort or lose valid neighbours.</li>
 *   <li>{@code putBatched}, {@code putSync}, {@code updateMsgId}, and exclusive delete/import/meta
 *       tasks all execute in strict FIFO order on one writer thread, preventing lost {@code msgId}
 *       updates and stale-batch overwrites.</li>
 *   <li>{@link #flushSync(long)} reports {@code true} only when every queued operation has
 *       committed cleanly within the timeout and no write errors occurred.</li>
 *   <li>Lock-free visibility invariant: writer commits to DB before removing from queue; reader
 *       snapshots queue before reading DB, so in-flight records never vanish during a flush.</li>
 * </ul>
 */
public final class SpiderArchiveQueue {

    public static final int DEFAULT_BATCH_THRESHOLD = 64;
    public static final long DEFAULT_BATCH_DELAY_MS = 40L;
    public static final long DEFAULT_SYNC_TIMEOUT_MS = 10_000L;
    private static final int MAX_FAILED_QUEUE_SIZE = 4096;

    /** Thrown by a backend when a single record itself is malformed/unsealable (not a storage failure). */
    public static final class PoisonRecordException extends RuntimeException {
        public PoisonRecordException(String message) {
            super(message);
        }

        public PoisonRecordException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    public interface Backend {
        boolean isOpen();

        void beginTx();

        void setTxSuccessful();

        void endTx();

        /**
         * Seals and inserts/replaces the record inside the active transaction, replacing any
         * previous wire_hex with the same {@code (dialogId, msgId)} when {@code msgId > 0}.
         *
         * @return wireHexes deleted as replaced older versions (may be empty, never null)
         */
        List<String> putInTx(SpiderArchiveCodec.Record record) throws Exception;

        /** Deletes one record by wireHex inside the active transaction (e.g. relay-only edit replacement). */
        void deleteByWireHexInTx(String wireHex) throws Exception;

        /** Reads a record from DB (inside a transaction sees uncommitted writes of the same tx). */
        SpiderArchiveCodec.Record getFromDb(byte[] wireId) throws Exception;

        /** Reads a record from DB by {@code (dialogId, msgId)}. */
        SpiderArchiveCodec.Record getByDialogMsgFromDb(long dialogId, int msgId) throws Exception;

        /** Checks whether a record exists on disk. */
        boolean existsInDb(String wireHex) throws Exception;
    }

    public interface Scheduler {
        void post(Runnable task);

        void postDelayed(Runnable task, long delayMs);

        boolean isWorkerThread();
    }

    public interface ErrorListener {
        void onError(Throwable error);
    }

    public interface TxCallable<T> {
        T call() throws Exception;
    }

    private enum OpKind {
        PUT,
        UPDATE_MSG_ID,
        EXCLUSIVE
    }

    private static final class SyncResult {
        final CountDownLatch latch = new CountDownLatch(1);
        final AtomicBoolean ok = new AtomicBoolean(false);
        final AtomicReference<Object> value = new AtomicReference<>();
        final AtomicReference<Throwable> error = new AtomicReference<>();
        final AtomicBoolean completed = new AtomicBoolean(false);

        void complete(boolean success, Object val, Throwable err) {
            if (completed.compareAndSet(false, true)) {
                ok.set(success);
                value.set(val);
                error.set(err);
                latch.countDown();
            }
        }
    }

    private static final class ExclusiveHandle {
        static final int STATE_PENDING = 0;
        static final int STATE_RUNNING = 1;
        static final int STATE_CANCELLED = 2;
        static final int STATE_DONE = 3;

        final Object lock = new Object();
        int state = STATE_PENDING;
        boolean ok;
        Object value;
        Throwable error;
    }

    private static final class Op {
        final long seq;
        final OpKind kind;
        final String wireHex;
        final byte[] wireId;
        final SpiderArchiveCodec.Record record;
        final String replacesWireHex;
        final long dialogId;
        final int msgId;
        final TxCallable<?> exclusiveTask;
        final ExclusiveHandle exclusiveHandle;
        volatile SyncResult syncResult;

        static Op put(long seq, SpiderArchiveCodec.Record record, String wireHex, String replacesWireHex, SyncResult result) {
            return new Op(seq, OpKind.PUT, wireHex, record.wireId, record, replacesWireHex, record.dialogId, record.msgId, null, null, result);
        }

        static Op updateMsgId(long seq, byte[] wireId, String wireHex, long dialogId, int msgId, SyncResult result) {
            return new Op(seq, OpKind.UPDATE_MSG_ID, wireHex, wireId, null, null, dialogId, msgId, null, null, result);
        }

        static Op exclusive(long seq, TxCallable<?> task, ExclusiveHandle handle) {
            return new Op(seq, OpKind.EXCLUSIVE, null, null, null, null, 0L, 0, task, handle, null);
        }

        private Op(long seq, OpKind kind, String wireHex, byte[] wireId, SpiderArchiveCodec.Record record,
                   String replacesWireHex, long dialogId, int msgId, TxCallable<?> exclusiveTask,
                   ExclusiveHandle exclusiveHandle, SyncResult syncResult) {
            this.seq = seq;
            this.kind = kind;
            this.wireHex = wireHex;
            this.wireId = wireId;
            this.record = record;
            this.replacesWireHex = replacesWireHex;
            this.dialogId = dialogId;
            this.msgId = msgId;
            this.exclusiveTask = exclusiveTask;
            this.exclusiveHandle = exclusiveHandle;
            this.syncResult = syncResult;
        }
    }

    private final Backend backend;
    private final Scheduler scheduler;
    private final ErrorListener errorListener;
    private final int batchThreshold;
    private final long batchDelayMs;
    /** Strictly tracks wireHex values that have been durably committed to the DB. */
    private final Set<String> knownWireIds = Collections.newSetFromMap(new ConcurrentHashMap<>());
    private final Object queueLock = new Object();
    private final Object drainLock = new Object();
    private final ArrayDeque<Op> queue = new ArrayDeque<>();
    private long nextSeq = 1L;
    private boolean flushScheduled;
    private volatile boolean closed;
    private volatile String lastWriteError;

    public SpiderArchiveQueue(Backend backend, Scheduler scheduler, ErrorListener errorListener) {
        this(backend, scheduler, errorListener, DEFAULT_BATCH_THRESHOLD, DEFAULT_BATCH_DELAY_MS);
    }

    public SpiderArchiveQueue(Backend backend, Scheduler scheduler, ErrorListener errorListener,
                              int batchThreshold, long batchDelayMs) {
        this.backend = backend;
        this.scheduler = scheduler;
        this.errorListener = errorListener;
        this.batchThreshold = Math.max(1, batchThreshold);
        this.batchDelayMs = Math.max(0L, batchDelayMs);
    }

    /** Seeds known committed wireHex values loaded from disk when the DB opens. */
    public void seedKnownWireId(String wireHex) {
        if (wireHex != null && wireHex.length() == SpiderArchiveCodec.WIRE_ID_BYTES * 2) {
            knownWireIds.add(wireHex);
        }
    }

    public void addKnownWireIds(Iterable<String> hexes) {
        if (hexes == null) {
            return;
        }
        for (String h : hexes) {
            if (h != null) {
                knownWireIds.add(h);
            }
        }
    }

    public void removeKnownWireId(String wireHex) {
        if (wireHex != null) {
            knownWireIds.remove(wireHex);
        }
    }

    public void clearKnownWireIds() {
        knownWireIds.clear();
    }

    public String lastWriteError() {
        return lastWriteError;
    }

    public int pendingCount() {
        synchronized (queueLock) {
            return queue.size();
        }
    }

    // ---- Write operations (all serialised through queueLock + single worker thread) -------------

    /** Queues a record for batched write. Does NOT add to knownWireIds until committed on disk. */
    public void putBatched(SpiderArchiveCodec.Record record) {
        if (closed || !isValidWireId(record)) {
            return;
        }
        SpiderArchiveCodec.Record copy = record.copy();
        String wireHex = copy.wireIdHex();
        boolean flushNow;
        boolean schedule;
        synchronized (queueLock) {
            if (closed) {
                return;
            }
            if (queue.size() >= MAX_FAILED_QUEUE_SIZE && replaceTailIfPresentLocked(wireHex, copy)) {
                flushNow = true;
                schedule = false;
            } else {
                queue.addLast(Op.put(nextSeq++, copy, wireHex, null, null));
                flushNow = queue.size() >= batchThreshold;
                schedule = !flushScheduled;
                if (flushNow || schedule) {
                    flushScheduled = true;
                }
            }
        }
        if (flushNow) {
            scheduler.post(this::drainQuietly);
        } else if (schedule) {
            scheduler.postDelayed(this::drainQuietly, batchDelayMs);
        }
    }

    /** Queues a record and waits for durable commit on the writer queue. */
    public boolean putSync(SpiderArchiveCodec.Record record, long timeoutMs) {
        return putSync(record, null, timeoutMs);
    }

    /**
     * Queues a record (optionally deleting {@code replacesWireHex} in the same transaction, e.g.
     * when editing a relay-only record) and waits for durable commit.
     */
    public boolean putSync(SpiderArchiveCodec.Record record, String replacesWireHex, long timeoutMs) {
        if (closed || !isValidWireId(record)) {
            return false;
        }
        SpiderArchiveCodec.Record copy = record.copy();
        String wireHex = copy.wireIdHex();
        String normReplace = (replacesWireHex != null && !replacesWireHex.isEmpty() && !replacesWireHex.equals(wireHex))
                ? replacesWireHex : null;
        SyncResult res = new SyncResult();
        synchronized (queueLock) {
            if (closed) {
                return false;
            }
            queue.addLast(Op.put(nextSeq++, copy, wireHex, normReplace, res));
            flushScheduled = true;
        }
        if (scheduler.isWorkerThread()) {
            drainOnce();
            return res.completed.get() && res.ok.get();
        }
        scheduler.post(this::drainQuietly);
        return awaitBoolean(res, timeoutMs);
    }

    /** Queues a Telegram msgId update in FIFO order behind any preceding queued puts. */
    public void updateMsgIdAsync(byte[] wireId, long dialogId, int msgId) {
        if (closed || wireId == null || wireId.length != SpiderArchiveCodec.WIRE_ID_BYTES || msgId <= 0) {
            return;
        }
        byte[] idCopy = wireId.clone();
        String wireHex = SpiderControl.toHex(idCopy);
        synchronized (queueLock) {
            if (closed) {
                return;
            }
            queue.addLast(Op.updateMsgId(nextSeq++, idCopy, wireHex, dialogId, msgId, null));
            flushScheduled = true;
        }
        scheduler.post(this::drainQuietly);
    }

    /** Queues a Telegram msgId update and waits for commit. */
    public boolean updateMsgIdSync(byte[] wireId, long dialogId, int msgId, long timeoutMs) {
        if (closed || wireId == null || wireId.length != SpiderArchiveCodec.WIRE_ID_BYTES || msgId <= 0) {
            return false;
        }
        byte[] idCopy = wireId.clone();
        String wireHex = SpiderControl.toHex(idCopy);
        SyncResult res = new SyncResult();
        synchronized (queueLock) {
            if (closed) {
                return false;
            }
            queue.addLast(Op.updateMsgId(nextSeq++, idCopy, wireHex, dialogId, msgId, res));
            flushScheduled = true;
        }
        if (scheduler.isWorkerThread()) {
            drainOnce();
            return res.completed.get() && res.ok.get();
        }
        scheduler.post(this::drainQuietly);
        return awaitBoolean(res, timeoutMs);
    }

    /**
     * Runs an exclusive DB task (delete, atomic import, v2 transaction) strictly on the single
     * writer thread after draining preceding queued operations.
     *
     * <p>Timeout semantics are strictly mutually exclusive:
     * <ul>
     *   <li>If the timeout expires before the worker starts executing {@code task}, the task is
     *       atomically transitioned {@code PENDING -> CANCELLED}, removed from the queue, and
     *       guaranteed NEVER to run later; returns {@code fallbackOnFailure}.</li>
     *   <li>If the worker has already started executing {@code task} ({@code STATE_RUNNING}), the
     *       caller waits for that in-flight transaction to finish and returns its true commit
     *       outcome so memory and SQLite never diverge.</li>
     * </ul>
     */
    @SuppressWarnings("unchecked")
    public <T> T runExclusiveSync(long timeoutMs, T fallbackOnFailure, TxCallable<T> task) {
        if (closed || task == null) {
            return fallbackOnFailure;
        }
        ExclusiveHandle handle = new ExclusiveHandle();
        final long seq;
        synchronized (queueLock) {
            if (closed) {
                return fallbackOnFailure;
            }
            seq = nextSeq++;
            queue.addLast(Op.exclusive(seq, task, handle));
            flushScheduled = true;
        }
        if (scheduler.isWorkerThread()) {
            drainOnce();
            synchronized (handle.lock) {
                return handle.state == ExclusiveHandle.STATE_DONE && handle.ok ? (T) handle.value : fallbackOnFailure;
            }
        }
        scheduler.post(this::drainQuietly);

        long deadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(Math.max(1L, timeoutMs));
        boolean cancelled = false;
        boolean interrupted = false;
        synchronized (handle.lock) {
            while (handle.state == ExclusiveHandle.STATE_PENDING) {
                long remNs = deadlineNs - System.nanoTime();
                if (remNs <= 0L) {
                    handle.state = ExclusiveHandle.STATE_CANCELLED;
                    cancelled = true;
                    break;
                }
                long remMs = remNs / 1_000_000L;
                int remNanos = (int) (remNs % 1_000_000L);
                try {
                    handle.lock.wait(remMs, remNanos);
                } catch (InterruptedException e) {
                    interrupted = true;
                    if (handle.state == ExclusiveHandle.STATE_PENDING) {
                        handle.state = ExclusiveHandle.STATE_CANCELLED;
                        cancelled = true;
                        break;
                    }
                }
            }
            if (!cancelled) {
                // Worker already transitioned PENDING -> RUNNING: wait for the active SQLite tx to finish
                // so the caller observes its true commit/rollback result instead of rolling back RAM on a committed DB.
                while (handle.state == ExclusiveHandle.STATE_RUNNING) {
                    try {
                        handle.lock.wait();
                    } catch (InterruptedException e) {
                        interrupted = true;
                    }
                }
            }
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
        if (cancelled) {
            if (SpiderE2E.isOn()) {
                SpiderE2E.log("note: a write to the archive was given up"); // test branch
            }
            removeSeqs(Collections.singleton(seq));
            return fallbackOnFailure;
        }
        synchronized (handle.lock) {
            return handle.state == ExclusiveHandle.STATE_DONE && handle.ok ? (T) handle.value : fallbackOnFailure;
        }
    }

    /**
     * Flushes all pending writes on the writer thread and waits up to {@code timeoutMs}.
     *
     * @return {@code true} ONLY if every queued operation committed cleanly within the timeout and
     *         the queue is empty; {@code false} on any write failure, poison record, or timeout.
     */
    public boolean flushSync(long timeoutMs) {
        if (closed) {
            return false;
        }
        if (scheduler.isWorkerThread()) {
            return drainOnce();
        }
        CountDownLatch latch = new CountDownLatch(1);
        AtomicBoolean ok = new AtomicBoolean(false);
        scheduler.post(() -> {
            try {
                ok.set(drainOnce());
            } finally {
                latch.countDown();
            }
        });
        try {
            boolean done = latch.await(Math.max(1L, timeoutMs), TimeUnit.MILLISECONDS);
            return done && ok.get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /** Removes queued (e.g. failed-retry) PUT/UPDATE_MSG_ID ops matching a predicate during a delete task. */
    public void purgePending(PendingPredicate predicate) {
        if (predicate == null) {
            return;
        }
        synchronized (queueLock) {
            for (Iterator<Op> it = queue.iterator(); it.hasNext(); ) {
                Op op = it.next();
                if (op.kind == OpKind.PUT && predicate.matchesPut(op.wireHex, op.record)) {
                    completeFailure(op, new IllegalStateException("deleted while pending"));
                    it.remove();
                } else if (op.kind == OpKind.UPDATE_MSG_ID && predicate.matchesUpdate(op.wireHex, op.dialogId, op.msgId)) {
                    completeFailure(op, new IllegalStateException("deleted while pending"));
                    it.remove();
                }
            }
        }
    }

    public interface PendingPredicate {
        boolean matchesPut(String wireHex, SpiderArchiveCodec.Record record);

        boolean matchesUpdate(String wireHex, long dialogId, int msgId);
    }

    /** Cancels pending operations and runs a final cleanup action on the writer thread before DB close. */
    public void closeAndRun(long timeoutMs, Runnable onWorkerBeforeClose) {
        closed = true;
        synchronized (queueLock) {
            flushScheduled = false;
            for (Op op : queue) {
                SyncResult r = op.syncResult;
                if (r != null) {
                    r.complete(false, null, new IllegalStateException("archive closed"));
                }
                ExclusiveHandle h = op.exclusiveHandle;
                if (h != null) {
                    synchronized (h.lock) {
                        if (h.state == ExclusiveHandle.STATE_PENDING) {
                            h.state = ExclusiveHandle.STATE_CANCELLED;
                            h.error = new IllegalStateException("archive closed");
                            h.lock.notifyAll();
                        }
                    }
                }
            }
            queue.clear();
        }
        knownWireIds.clear();
        if (onWorkerBeforeClose == null) {
            return;
        }
        if (scheduler.isWorkerThread()) {
            synchronized (drainLock) {
                onWorkerBeforeClose.run();
            }
            return;
        }
        CountDownLatch latch = new CountDownLatch(1);
        scheduler.post(() -> {
            try {
                synchronized (drainLock) {
                    onWorkerBeforeClose.run();
                }
            } finally {
                latch.countDown();
            }
        });
        try {
            latch.await(Math.max(1L, timeoutMs), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    // ---- Consistent reads (snapshot queue BEFORE reading DB) ------------------------------------

    /**
     * Returns true ONLY if the record is durably committed on disk (cached in knownWireIds or
     * present in the DB). Queued-but-uncommitted or failed records return false so a failed flush
     * can never hide a missing record behind a stale in-memory cache.
     */
    public boolean hasCommitted(byte[] wireId) {
        if (closed || wireId == null || wireId.length != SpiderArchiveCodec.WIRE_ID_BYTES) {
            return false;
        }
        String hex = SpiderControl.toHex(wireId);
        if (knownWireIds.contains(hex)) {
            return true;
        }
        try {
            if (backend.isOpen() && backend.existsInDb(hex)) {
                knownWireIds.add(hex);
                return true;
            }
        } catch (Throwable ignore) {
        }
        return false;
    }

    /** Linearisable read: reflects committed DB rows overlaid with any queued-but-unflushed ops. */
    public SpiderArchiveCodec.Record get(byte[] wireId) {
        if (closed || wireId == null || wireId.length != SpiderArchiveCodec.WIRE_ID_BYTES) {
            return null;
        }
        String targetHex = SpiderControl.toHex(wireId);
        List<Op> snapshot = snapshotPending();
        SpiderArchiveCodec.Record current = null;
        try {
            if (backend.isOpen()) {
                current = backend.getFromDb(wireId);
            }
        } catch (Throwable e) {
            reportError(e);
        }
        for (Op op : snapshot) {
            if (op.kind == OpKind.PUT) {
                if (targetHex.equals(op.replacesWireHex)) {
                    current = null;
                } else if (targetHex.equals(op.wireHex)) {
                    current = op.record.copy();
                } else if (current != null && op.msgId > 0
                        && current.dialogId == op.dialogId && current.msgId == op.msgId) {
                    current = null;
                }
            } else if (op.kind == OpKind.UPDATE_MSG_ID && current != null && targetHex.equals(op.wireHex)) {
                applyMsgIdUpdate(current, op.dialogId, op.msgId);
            }
        }
        return current;
    }

    /** Linearisable lookup by {@code (dialogId, msgId)} across DB and pending queue. */
    public SpiderArchiveCodec.Record getByDialogMsg(long dialogId, int msgId) {
        if (closed || dialogId == 0 || msgId <= 0) {
            return null;
        }
        List<Op> snapshot = snapshotPending();
        SpiderArchiveCodec.Record current = null;
        String currentHex = null;
        try {
            if (backend.isOpen()) {
                current = backend.getByDialogMsgFromDb(dialogId, msgId);
                if (current != null) {
                    currentHex = current.wireIdHex();
                }
            }
        } catch (Throwable e) {
            reportError(e);
        }
        for (Op op : snapshot) {
            if (op.kind == OpKind.PUT) {
                if (op.dialogId == dialogId && op.msgId == msgId) {
                    current = op.record.copy();
                    currentHex = op.wireHex;
                } else if (currentHex != null && currentHex.equals(op.replacesWireHex)) {
                    current = null;
                    currentHex = null;
                }
            } else if (op.kind == OpKind.UPDATE_MSG_ID) {
                if (op.dialogId == dialogId && op.msgId == msgId) {
                    SpiderArchiveCodec.Record byWire = findRecordUpTo(snapshot, op.seq, op.wireId, op.wireHex);
                    if (byWire != null) {
                        applyMsgIdUpdate(byWire, op.dialogId, op.msgId);
                        current = byWire;
                        currentHex = op.wireHex;
                    }
                } else if (currentHex != null && currentHex.equals(op.wireHex) && current != null) {
                    applyMsgIdUpdate(current, op.dialogId, op.msgId);
                    if (current.dialogId != dialogId || current.msgId != msgId) {
                        current = null;
                        currentHex = null;
                    }
                }
            }
        }
        return current;
    }

    private SpiderArchiveCodec.Record findRecordUpTo(List<Op> snapshot, long upToSeq, byte[] wireId, String wireHex) {
        SpiderArchiveCodec.Record cur = null;
        try {
            if (backend.isOpen()) {
                cur = backend.getFromDb(wireId);
            }
        } catch (Throwable ignore) {
        }
        for (Op op : snapshot) {
            if (op.seq >= upToSeq) {
                break;
            }
            if (op.kind == OpKind.PUT) {
                if (wireHex.equals(op.replacesWireHex)) {
                    cur = null;
                } else if (wireHex.equals(op.wireHex)) {
                    cur = op.record.copy();
                }
            } else if (op.kind == OpKind.UPDATE_MSG_ID && cur != null && wireHex.equals(op.wireHex)) {
                applyMsgIdUpdate(cur, op.dialogId, op.msgId);
            }
        }
        return cur;
    }

    private List<Op> snapshotPending() {
        synchronized (queueLock) {
            if (queue.isEmpty()) {
                return Collections.emptyList();
            }
            return new ArrayList<>(queue);
        }
    }

    // ---- Single-worker drain logic --------------------------------------------------------------

    private void drainQuietly() {
        drainOnce();
    }

    private boolean drainOnce() {
        synchronized (drainLock) {
            boolean allOk = true;
            Set<Long> failedSeqs = new HashSet<>();
            Set<String> failedWireHexes = new HashSet<>();

            while (!closed) {
                Op nextExclusive = null;
                List<Op> batch = null;
                synchronized (queueLock) {
                    flushScheduled = false;
                    if (queue.isEmpty()) {
                        break;
                    }
                    for (Op op : queue) {
                        if (failedSeqs.contains(op.seq)) {
                            continue;
                        }
                        if (op.kind == OpKind.EXCLUSIVE) {
                            if (batch == null) {
                                nextExclusive = op;
                            }
                            break;
                        }
                        if (op.wireHex != null && failedWireHexes.contains(op.wireHex)) {
                            failedSeqs.add(op.seq);
                            completeFailure(op, new IllegalStateException("preceding write for same record failed"));
                            allOk = false;
                            continue;
                        }
                        if (batch == null) {
                            batch = new ArrayList<>();
                        }
                        batch.add(op);
                        if (batch.size() >= batchThreshold) {
                            break;
                        }
                    }
                }

                if (nextExclusive != null) {
                    boolean exOk = runExclusiveOp(nextExclusive);
                    if (!exOk) {
                        allOk = false;
                    }
                    continue;
                }
                if (batch == null || batch.isEmpty()) {
                    break;
                }
                boolean batchOk = executeBatchOrFallback(batch, failedSeqs, failedWireHexes);
                if (!batchOk) {
                    allOk = false;
                }
            }

            boolean empty;
            synchronized (queueLock) {
                empty = queue.isEmpty();
            }
            if (allOk && empty) {
                lastWriteError = null;
            }
            return allOk && empty && !closed;
        }
    }

    private boolean runExclusiveOp(Op op) {
        ExclusiveHandle h = op.exclusiveHandle;
        if (h != null) {
            boolean isPending;
            synchronized (h.lock) {
                isPending = h.state == ExclusiveHandle.STATE_PENDING;
                if (isPending) {
                    h.state = ExclusiveHandle.STATE_RUNNING;
                }
            }
            if (!isPending) {
                removeSeqs(Collections.singleton(op.seq));
                return true;
            }
        }
        if (closed || !backend.isOpen()) {
            removeSeqs(Collections.singleton(op.seq));
            IllegalStateException err = new IllegalStateException("archive database closed");
            completeExclusive(op, false, null, err);
            return false;
        }
        try {
            Object val = op.exclusiveTask.call();
            removeSeqs(Collections.singleton(op.seq));
            completeExclusive(op, true, val, null);
            return true;
        } catch (Throwable e) {
            reportError(e);
            removeSeqs(Collections.singleton(op.seq));
            completeExclusive(op, false, null, e);
            return false;
        }
    }

    private void completeExclusive(Op op, boolean ok, Object val, Throwable err) {
        ExclusiveHandle h = op.exclusiveHandle;
        if (h != null) {
            synchronized (h.lock) {
                h.ok = ok;
                h.value = val;
                h.error = err;
                h.state = ExclusiveHandle.STATE_DONE;
                h.lock.notifyAll();
            }
        } else {
            SyncResult r = op.syncResult;
            if (r != null) {
                op.syncResult = null;
                r.complete(ok, val, err);
            }
        }
    }

    private boolean executeBatchOrFallback(List<Op> batch, Set<Long> failedSeqs, Set<String> failedWireHexes) {
        if (closed || !backend.isOpen()) {
            for (Op op : batch) {
                failedSeqs.add(op.seq);
                if (op.wireHex != null) {
                    failedWireHexes.add(op.wireHex);
                }
                completeFailure(op, new IllegalStateException("archive database closed"));
            }
            return false;
        }

        // Fast path: execute the whole batch in one transaction.
        List<String> txAdded = new ArrayList<>();
        List<String> txRemoved = new ArrayList<>();
        Throwable batchErr = tryCommitOps(batch, txAdded, txRemoved);
        if (batchErr == null) {
            Set<Long> committedSeqs = new HashSet<>(batch.size() * 2);
            for (Op op : batch) {
                committedSeqs.add(op.seq);
            }
            removeSeqs(committedSeqs);
            applyKnownDelta(txRemoved, txAdded);
            for (Op op : batch) {
                SyncResult r = op.syncResult;
                if (r != null) {
                    op.syncResult = null;
                    r.complete(true, Boolean.TRUE, null);
                }
            }
            return true;
        }

        // Batch failed & rolled back: NOTHING has been removed from queue or added to knownWireIds.
        reportError(batchErr);

        // If batch had only 1 op, classify it directly without duplicating the same failure.
        if (batch.size() == 1) {
            handleSingleOpFailure(batch.get(0), batchErr, failedSeqs, failedWireHexes);
            return false;
        }

        // Slow fallback: retry each op individually in FIFO order so one poison/failing op never loses good ops.
        for (Op op : batch) {
            if (closed || !backend.isOpen()) {
                failedSeqs.add(op.seq);
                if (op.wireHex != null) {
                    failedWireHexes.add(op.wireHex);
                }
                completeFailure(op, new IllegalStateException("archive database closed"));
                continue;
            }
            if (op.wireHex != null && failedWireHexes.contains(op.wireHex)) {
                // Keep dependent ops (e.g. UPDATE_MSG_ID) queued behind the failed PUT for the same record.
                failedSeqs.add(op.seq);
                completeFailure(op, new IllegalStateException("preceding write for same record failed"));
                continue;
            }
            List<String> oneAdded = new ArrayList<>();
            List<String> oneRemoved = new ArrayList<>();
            Throwable oneErr = tryCommitOps(Collections.singletonList(op), oneAdded, oneRemoved);
            if (oneErr == null) {
                removeSeqs(Collections.singleton(op.seq));
                applyKnownDelta(oneRemoved, oneAdded);
                SyncResult r = op.syncResult;
                if (r != null) {
                    op.syncResult = null;
                    r.complete(true, Boolean.TRUE, null);
                }
            } else {
                reportError(oneErr);
                handleSingleOpFailure(op, oneErr, failedSeqs, failedWireHexes);
            }
        }
        return false;
    }

    private void handleSingleOpFailure(Op op, Throwable err, Set<Long> failedSeqs, Set<String> failedWireHexes) {
        if (isPoisonRecordError(err) && backend.isOpen()) {
            // Drop permanently malformed record so it never wedged the queue, while still reporting failure.
            removeSeqs(Collections.singleton(op.seq));
            completeFailure(op, err);
            return;
        }
        // Storage / transient failure: keep op in queue for future retry and keep it out of knownWireIds.
        failedSeqs.add(op.seq);
        if (op.wireHex != null) {
            failedWireHexes.add(op.wireHex);
        }
        completeFailure(op, err);
    }

    private Throwable tryCommitOps(List<Op> ops, List<String> txAdded, List<String> txRemoved) {
        boolean txBegun = false;
        try {
            backend.beginTx();
            txBegun = true;
            for (Op op : ops) {
                executeOpInActiveTx(op, txAdded, txRemoved);
            }
            backend.setTxSuccessful();
            txBegun = false;
            backend.endTx();
            return null;
        } catch (Throwable e) {
            if (txBegun) {
                try {
                    backend.endTx();
                } catch (Throwable ignore) {
                }
            }
            txAdded.clear();
            txRemoved.clear();
            return e;
        }
    }

    private void executeOpInActiveTx(Op op, List<String> txAdded, List<String> txRemoved) throws Exception {
        if (op.kind == OpKind.PUT) {
            validateRecordForPut(op.record);
            if (op.replacesWireHex != null) {
                backend.deleteByWireHexInTx(op.replacesWireHex);
                txRemoved.add(op.replacesWireHex);
            }
            List<String> replaced = backend.putInTx(op.record);
            if (replaced != null) {
                txRemoved.addAll(replaced);
            }
            txAdded.add(op.wireHex);
        } else if (op.kind == OpKind.UPDATE_MSG_ID) {
            SpiderArchiveCodec.Record existing = backend.getFromDb(op.wireId);
            if (existing == null) {
                return;
            }
            if (existing.msgId == op.msgId && !existing.relayOnly() && existing.dialogId == op.dialogId) {
                return;
            }
            applyMsgIdUpdate(existing, op.dialogId, op.msgId);
            List<String> replaced = backend.putInTx(existing);
            if (replaced != null) {
                txRemoved.addAll(replaced);
            }
            txAdded.add(op.wireHex);
        }
    }

    private static void validateRecordForPut(SpiderArchiveCodec.Record r) {
        if (r == null || r.wireId == null || r.wireId.length != SpiderArchiveCodec.WIRE_ID_BYTES) {
            throw new PoisonRecordException("invalid wireId");
        }
        if (r.body == null) {
            throw new PoisonRecordException("null record body");
        }
        if (r.body.length > SpiderArchiveCodec.MAX_BODY_BYTES) {
            throw new PoisonRecordException("record body exceeds limit: " + r.body.length);
        }
        if (r.v2Auth != null && r.v2Auth.length > SpiderArchiveCodec.MAX_V2_AUTH_BYTES) {
            throw new PoisonRecordException("record v2Auth exceeds limit: " + r.v2Auth.length);
        }
    }

    private static boolean isPoisonRecordError(Throwable e) {
        return e instanceof PoisonRecordException
                || e instanceof IllegalArgumentException
                || e instanceof NullPointerException
                || e instanceof IndexOutOfBoundsException;
    }

    private static void applyMsgIdUpdate(SpiderArchiveCodec.Record rec, long dialogId, int msgId) {
        rec.dialogId = dialogId;
        rec.msgId = msgId;
        rec.flags &= ~SpiderArchiveCodec.FLAG_RELAY_ONLY;
        if (rec.lockKind == SpiderArchiveCodec.LOCK_RELAY_ONLY) {
            rec.lockKind = SpiderArchiveCodec.LOCK_TELEGRAM;
        }
    }

    private void removeSeqs(Set<Long> seqs) {
        synchronized (queueLock) {
            for (Iterator<Op> it = queue.iterator(); it.hasNext(); ) {
                if (seqs.contains(it.next().seq)) {
                    it.remove();
                }
            }
        }
    }

    private void applyKnownDelta(List<String> removed, List<String> added) {
        for (String h : removed) {
            if (h != null) {
                knownWireIds.remove(h);
            }
        }
        for (String h : added) {
            if (h != null) {
                knownWireIds.add(h);
            }
        }
    }

    private boolean replaceTailIfPresentLocked(String wireHex, SpiderArchiveCodec.Record replacement) {
        // Avoid unbounded memory growth if disk stays full for hours while same record is re-queued.
        Op lastMatch = null;
        for (Op op : queue) {
            if (wireHex.equals(op.wireHex)) {
                lastMatch = op;
            }
        }
        if (lastMatch != null && lastMatch.kind == OpKind.PUT && lastMatch.syncResult == null) {
            // Re-insert updated copy at tail only if no later op for same wireHex depends on it.
            queue.remove(lastMatch);
            queue.addLast(Op.put(nextSeq++, replacement, wireHex, lastMatch.replacesWireHex, null));
            return true;
        }
        return false;
    }

    private void completeFailure(Op op, Throwable err) {
        SyncResult r = op.syncResult;
        if (r != null) {
            op.syncResult = null;
            r.complete(false, null, err);
        }
    }

    private void reportError(Throwable e) {
        lastWriteError = e != null && e.getMessage() != null ? e.getMessage() : "archive write error";
        if (errorListener != null && e != null) {
            errorListener.onError(e);
        }
    }

    private static boolean isValidWireId(SpiderArchiveCodec.Record r) {
        return r != null && r.wireId != null && r.wireId.length == SpiderArchiveCodec.WIRE_ID_BYTES;
    }

    private static boolean awaitBoolean(SyncResult res, long timeoutMs) {
        try {
            boolean done = res.latch.await(Math.max(1L, timeoutMs), TimeUnit.MILLISECONDS);
            return done && res.ok.get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }
}
