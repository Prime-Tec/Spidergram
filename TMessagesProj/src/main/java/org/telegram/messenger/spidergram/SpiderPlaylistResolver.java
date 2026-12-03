package org.telegram.messenger.spidergram;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ChatObject;
import org.telegram.messenger.DialogObject;
import org.telegram.messenger.FileLoader;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.MessagesStorage;
import org.telegram.messenger.UserConfig;
import org.telegram.messenger.Utilities;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.TLObject;
import org.telegram.tgnet.TLRPC;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;

/** Resolve one page without touching chat history, counters, read state, or downloading audio. */
public final class SpiderPlaylistResolver {
    public static final int PAGE_SIZE = 32;

    public enum State { READY, UNAVAILABLE, RETRYABLE }

    public static final class Result {
        public final State state;
        public final MessageObject track;
        Result(State state, MessageObject track) { this.state = state; this.track = track; }
    }

    private static final class Work {
        final TLObject request;
        final ArrayList<Integer> positions = new ArrayList<>();
        final LinkedHashSet<Integer> ids = new LinkedHashSet<>();
        Work(TLObject request) { this.request = request; }
        void add(int position, int messageId) { positions.add(position); ids.add(messageId); }
        void fill() {
            if (request instanceof TLRPC.TL_channels_getMessages) {
                ((TLRPC.TL_channels_getMessages) request).id.addAll(ids);
            } else {
                ((TLRPC.TL_messages_getMessages) request).id.addAll(ids);
            }
        }
    }

    private final int account;
    private final long owner;
    private final int guid = ConnectionsManager.generateClassGuid();
    private final ArrayList<SpiderMusic.Track> refs;
    private final Utilities.Callback<Result[]> done;
    private final State[] states;
    private final ArrayDeque<Work> waiting = new ArrayDeque<>();
    private MessagesStorage.SpiderPlaylistCache cache;
    private int inFlight;
    private volatile boolean closed;
    private boolean finished;
    private final Runnable timeout = this::onTimeout;

    private SpiderPlaylistResolver(int account, List<SpiderMusic.Track> refs, Utilities.Callback<Result[]> done) {
        this.account = account;
        this.owner = UserConfig.getInstance(account).getClientUserId();
        this.refs = new ArrayList<>(refs);
        this.done = done;
        this.states = new State[refs.size()];
    }

    public static SpiderPlaylistResolver start(int account, List<SpiderMusic.Track> refs, Utilities.Callback<Result[]> done) {
        if (refs.size() > PAGE_SIZE) throw new IllegalArgumentException("Only a single playlist page can be resolved");
        SpiderPlaylistResolver r = new SpiderPlaylistResolver(account, refs, done);
        MessagesStorage.getInstance(account).loadSpiderPlaylistCache(r.refs, r::onCache);
        return r;
    }

    private boolean active() {
        return !closed && owner != 0 && owner == UserConfig.getInstance(account).getClientUserId();
    }

    public void cancel() {
        closed = true;
        AndroidUtilities.cancelRunOnUIThread(timeout);
        ConnectionsManager.getInstance(account).cancelRequestsForGuid(guid);
    }

    private void onCache(MessagesStorage.SpiderPlaylistCache cache) {
        if (!active()) return;
        this.cache = cache;
        MessagesController controller = MessagesController.getInstance(account);
        // The player asks MessagesController whether a chat protects its content, so a chat known
        // only from the database has to be there before one of its tracks plays.
        for (TLRPC.Chat known : cache.chats.values()) {
            if (controller.getChat(known.id) == null) controller.putChat(known, true);
        }
        Work general = new Work(new TLRPC.TL_messages_getMessages());
        LinkedHashMap<Long, Work> channels = new LinkedHashMap<>();
        boolean online = ConnectionsManager.getInstance(account).getConnectionState() != ConnectionsManager.ConnectionStateWaitingForNetwork;
        for (int i = 0; i < refs.size(); i++) {
            SpiderMusic.Track ref = refs.get(i);
            int id = cache.ids[i];
            TLRPC.Chat chat = DialogObject.isChatDialog(ref.dialogId) ? controller.getChat(-ref.dialogId) : null;
            if (chat == null) chat = cache.chats.get(-ref.dialogId);
            if (closedPeer(chat) || DialogObject.isEncryptedDialog(ref.dialogId)) {
                cache.messages[i] = null;
                states[i] = State.UNAVAILABLE;
                continue;
            }
            if (cache.messages[i] != null || id <= 0) continue;
            if (!online) {
                states[i] = State.RETRYABLE;
                continue;
            }
            if (ref.peerKind == 2 || ChatObject.isChannel(chat)) {
                long hash = chat != null && chat.access_hash != 0 ? chat.access_hash : ref.accessHash;
                if (hash == 0) {
                    states[i] = State.RETRYABLE;
                    continue;
                }
                Work work = channels.get(ref.dialogId);
                if (work == null) {
                    TLRPC.TL_inputChannel peer = new TLRPC.TL_inputChannel();
                    peer.channel_id = -ref.dialogId;
                    peer.access_hash = hash;
                    TLRPC.TL_channels_getMessages request = new TLRPC.TL_channels_getMessages();
                    request.channel = peer;
                    work = new Work(request);
                    channels.put(ref.dialogId, work);
                }
                work.add(i, id);
            } else if (ref.dialogId != 0 && (ref.dialogId > 0 || chat != null || ref.peerKind == 1)) {
                general.add(i, id);
            } else {
                // Older local entries lack the peer type. Never try a channel ID in the ordinary API.
                states[i] = State.RETRYABLE;
            }
        }
        if (!general.positions.isEmpty()) waiting.add(general);
        waiting.addAll(channels.values());
        if (!waiting.isEmpty()) AndroidUtilities.runOnUIThread(timeout, 12_000);
        launchNext();
    }

    private static boolean closedPeer(TLRPC.Chat chat) {
        return chat instanceof TLRPC.TL_channelForbidden || chat instanceof TLRPC.TL_chatForbidden ||
            chat != null && (chat.kicked || (ChatObject.isChannel(chat) && chat.left &&
                org.telegram.messenger.ChatObject.getPublicUsername(chat) == null));
    }

    private void launchNext() {
        if (!active() || finished) return;
        while (inFlight < 3 && !waiting.isEmpty()) {
            Work work = waiting.removeFirst();
            work.fill();
            inFlight++;
            int requestId = ConnectionsManager.getInstance(account).sendRequest(work.request, (response, error) ->
                AndroidUtilities.runOnUIThread(() -> onResponse(work, response, error)),
                ConnectionsManager.RequestFlagFailOnServerErrors);
            ConnectionsManager.getInstance(account).bindRequestToGuid(requestId, guid);
        }
        if (inFlight == 0 && waiting.isEmpty()) finish();
    }

    private void onResponse(Work work, TLObject response, TLRPC.TL_error error) {
        if (!active() || finished) return;
        inFlight--;
        if (response instanceof TLRPC.messages_Messages) {
            TLRPC.messages_Messages res = (TLRPC.messages_Messages) response;
            MessagesController controller = MessagesController.getInstance(account);
            controller.putUsers(res.users, false);
            controller.putChats(res.chats, false);
            MessagesStorage.getInstance(account).putUsersAndChats(res.users, res.chats, true, true);
            for (int pos : work.positions) {
                for (TLRPC.Message message : res.messages) {
                    if (message.id != cache.ids[pos] || message instanceof TLRPC.TL_messageEmpty ||
                            MessageObject.getDialogId(message) != refs.get(pos).dialogId) continue;
                    cache.messages[pos] = message;
                    break;
                }
                if (cache.messages[pos] == null) states[pos] = State.UNAVAILABLE;
            }
        } else {
            String cause = error == null ? "" : error.text;
            boolean permanent = "CHANNEL_PRIVATE".equals(cause) || "MESSAGE_ID_INVALID".equals(cause) ||
                "USER_BANNED_IN_CHANNEL".equals(cause) || "USER_DEACTIVATED".equals(cause) ||
                "CHANNEL_INVALID".equals(cause);
            for (int pos : work.positions) states[pos] = permanent ? State.UNAVAILABLE : State.RETRYABLE;
        }
        launchNext();
    }

    private void onTimeout() {
        if (!active() || finished) return;
        ConnectionsManager.getInstance(account).cancelRequestsForGuid(guid);
        for (int i = 0; i < refs.size(); i++) {
            if (cache.messages[i] == null && states[i] == null && cache.ids[i] > 0) states[i] = State.RETRYABLE;
        }
        finish();
    }

    private void finish() {
        if (finished || !active()) return;
        finished = true;
        AndroidUtilities.cancelRunOnUIThread(timeout);
        Utilities.searchQueue.postRunnable(() -> {
            if (!active()) return;
            Result[] result = new Result[refs.size()];
            ArrayList<MessageObject> media = new ArrayList<>();
            for (int i = 0; i < result.length; i++) {
                SpiderMusic.Track ref = refs.get(i);
                TLRPC.Message message = cache.messages[i];
                if (message == null && states[i] == null && ref.isRelay() && cache.ids[i] < 0 &&
                        ref.messageIdForAccount(account) == cache.ids[i]) {
                    message = SpiderMusic.restoreRelayDocument(account, ref, cache.ids[i]);
                }
                MessageObject track = message != null && MessageObject.isMusicMessage(message)
                    ? new MessageObject(account, message, false, false) : null;
                if (!SpiderMusic.usableAudio(track)) track = null;
                if (track != null) media.add(track);
                result[i] = new Result(track != null ? State.READY :
                    states[i] == State.RETRYABLE ? State.RETRYABLE : State.UNAVAILABLE, track);
            }
            FileLoader.getInstance(account).checkMediaExistance(media);
            for (int i = 0; i < result.length; i++) {
                MessageObject track = result[i].track;
                if (track != null && SpiderMusic.relayUnavailable(track)) result[i] = new Result(State.UNAVAILABLE, track);
            }
            AndroidUtilities.runOnUIThread(() -> {
                if (active()) done.run(result);
            });
        });
    }
}
