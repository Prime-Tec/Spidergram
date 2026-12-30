/*
 * Spidergram: what cannot be encrypted. Asks whether it may go readable and lets through exactly that.
 */

package org.telegram.messenger.spidergram;

import android.app.Activity;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.FileLog;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.TLObject;
import org.telegram.tgnet.TLRPC;
import org.telegram.tgnet.tl.TL_ephemeral;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.LaunchActivity;
import org.telegram.ui.PhotoViewer;
import org.telegram.ui.Stories.DarkThemeResourceProvider;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Some kinds of messages have no encrypted form here: what bots offer, live locations, games, texts with
 * pictures inside. In an encrypted chat they are not sent by themselves. Each time the question is asked
 * again, and a yes is good for the messages it was asked about, in that chat, once. It is kept in memory
 * only; the chat's lock and its settings stay as they are. Spidergram.seal is the one that looks at it.
 */
public final class SpiderOpenly {

    /** Only what has no encrypted form. No key yet, a file on its way, no network: those wait or are refused as before. */
    private static final Set<String> KINDS = new HashSet<>(Arrays.asList(
            "inline", "poll", "board_long", "todo", "live_location", "media", "rich", "quick_reply", "ephemeral"));

    private static final String PREF_LIVE = "openly_live";
    private static final int MAX_LIVE = 50;

    private SpiderOpenly() {
    }

    // ---- what has been agreed to ----------------------------------------------------------------------

    /** random_id -> the chat. */
    private static final ConcurrentHashMap<Long, Long> agreed = new ConcurrentHashMap<>();
    /** The same for requests that have no random_id (a new answer in a poll...): this very request. */
    private static final Map<TLObject, Long> agreedRequests = Collections.synchronizedMap(new IdentityHashMap<>());
    /** Live locations on their way out, by random_id. */
    private static final Set<Long> live = Collections.synchronizedSet(new HashSet<>());

    static boolean isOffered(String reason) {
        return KINDS.contains(reason);
    }

    static void agree(long dialogId, long randomId) {
        if (dialogId != 0 && randomId != 0) {
            agreed.put(randomId, dialogId);
        }
    }

    static void agree(long dialogId, TLObject request) {
        List<Long> ids = randomIds(request);
        if (ids.isEmpty()) {
            agreedRequests.put(request, dialogId);
        }
        for (long id : ids) {
            agree(dialogId, id);
        }
    }

    /** Spidergram.seal: true if all of this request may go readable into this chat. The consent is gone after that. */
    static boolean spend(TLObject request) {
        if (agreed.isEmpty() && agreedRequests.isEmpty()) {
            return false;
        }
        long dialogId = dialogOf(request);
        if (dialogId == 0) {
            return false;
        }
        List<Long> ids = randomIds(request);
        if (ids.isEmpty()) {
            Long chat = agreedRequests.remove(request);
            return chat != null && chat == dialogId;
        }
        boolean all = true;
        for (Long id : ids) {
            Long chat = agreed.get(id);
            all &= chat != null && chat == dialogId;
        }
        if (all) {
            for (Long id : ids) {
                agreed.remove(id);
            }
            if (request instanceof TLRPC.TL_messages_sendMedia && ((TLRPC.TL_messages_sendMedia) request).media instanceof TLRPC.TL_inputMediaGeoLive) {
                live.addAll(ids);
            }
        }
        return all;
    }

    private static List<Long> randomIds(TLObject request) {
        ArrayList<Long> out = new ArrayList<>();
        if (request instanceof TLRPC.TL_messages_sendMessage) {
            out.add(((TLRPC.TL_messages_sendMessage) request).random_id);
        } else if (request instanceof TLRPC.TL_messages_sendMedia) {
            out.add(((TLRPC.TL_messages_sendMedia) request).random_id);
        } else if (request instanceof TLRPC.TL_messages_sendInlineBotResult) {
            out.add(((TLRPC.TL_messages_sendInlineBotResult) request).random_id);
        } else if (request instanceof TL_ephemeral.TL_sendMessage) {
            out.add(((TL_ephemeral.TL_sendMessage) request).random_id);
        } else if (request instanceof TLRPC.TL_messages_forwardMessages) {
            out.addAll(((TLRPC.TL_messages_forwardMessages) request).random_id);
        }
        return out;
    }

    private static long dialogOf(TLObject request) {
        if (request instanceof TLRPC.TL_messages_sendMessage) {
            return Spidergram.DialogIdOf.input(((TLRPC.TL_messages_sendMessage) request).peer);
        } else if (request instanceof TLRPC.TL_messages_sendMedia) {
            return Spidergram.DialogIdOf.input(((TLRPC.TL_messages_sendMedia) request).peer);
        } else if (request instanceof TLRPC.TL_messages_sendInlineBotResult) {
            return Spidergram.DialogIdOf.input(((TLRPC.TL_messages_sendInlineBotResult) request).peer);
        } else if (request instanceof TL_ephemeral.TL_sendMessage) {
            return Spidergram.DialogIdOf.input(((TL_ephemeral.TL_sendMessage) request).peer);
        } else if (request instanceof TLRPC.TL_messages_forwardMessages) {
            return Spidergram.DialogIdOf.input(((TLRPC.TL_messages_forwardMessages) request).to_peer);
        } else if (request instanceof TLRPC.TL_messages_addPollAnswer) {
            return Spidergram.DialogIdOf.input(((TLRPC.TL_messages_addPollAnswer) request).peer);
        } else if (request instanceof TLRPC.TL_messages_appendTodoList) {
            return Spidergram.DialogIdOf.input(((TLRPC.TL_messages_appendTodoList) request).peer);
        } else if (request instanceof TLRPC.TL_messages_sendQuickReplyMessages) {
            return Spidergram.DialogIdOf.input(((TLRPC.TL_messages_sendQuickReplyMessages) request).peer);
        } else if (request instanceof TLRPC.TL_messages_editMessage) {
            return Spidergram.DialogIdOf.input(((TLRPC.TL_messages_editMessage) request).peer);
        }
        return 0;
    }

    /** False for a request that is only a part of something, and for changes of a message that is encrypted: it stays so. */
    private static boolean mayAsk(int account, TLObject request) {
        long dialogId = dialogOf(request);
        if (dialogId == 0 || request instanceof TLRPC.TL_messages_forwardMessages) {
            return false;
        }
        if (request instanceof TLRPC.TL_messages_editMessage) {
            TLRPC.TL_messages_editMessage r = (TLRPC.TL_messages_editMessage) request;
            return r.schedule_date == 0 && !(r.media instanceof TLRPC.TL_inputMediaGeoLive) && !SpiderMarks.isEncrypted(account, dialogId, r.id);
        }
        return true;
    }

    /** Spidergram.seal: this refusal is followed by a question, so it needs no words of its own. */
    static boolean asks(int account, TLObject request, String reason) {
        return isOffered(reason) && mayAsk(account, request);
    }

    // ---- messages that are being made after a yes -------------------------------------------------------

    /** UI thread: the chat for which a message is being made after a yes, 0 = none. */
    private static long building;

    static boolean isBuilding(long dialogId) {
        return building != 0 && building == dialogId;
    }

    /** Every message for this chat that {@code send} makes may go readable. */
    static void build(long dialogId, Runnable send) {
        long before = building;
        building = dialogId;
        try {
            send.run();
        } finally {
            building = before;
        }
    }

    /** SendMessagesHelper: a message is made and has its random_id. */
    static void onNewMessage(TLRPC.Message message) {
        if (building != 0 && message != null) {
            agree(building, message.random_id);
        }
    }

    // ---- live locations: each move changes the message ------------------------------------------------------

    /** This live location was sent readable after a yes, so its moves and its end follow it. */
    static boolean isLive(long ownerUid, long dialogId, int messageId) {
        return Arrays.asList(liveList()).contains(ownerUid + ":" + dialogId + ":" + messageId);
    }

    static void onSent(long ownerUid, long dialogId, TLRPC.Message message) {
        if (message == null || !live.remove(message.random_id) || message.id <= 0) {
            return;
        }
        ArrayList<String> list = new ArrayList<>(Arrays.asList(liveList()));
        list.add(ownerUid + ":" + dialogId + ":" + message.id);
        while (list.size() > MAX_LIVE) {
            list.remove(0);
        }
        SpiderKeys.prefs().edit().putString(PREF_LIVE, String.join(",", list)).apply();
    }

    private static String[] liveList() {
        return SpiderKeys.prefs().getString(PREF_LIVE, "").split(",");
    }

    // ---- the question -----------------------------------------------------------------------------------------

    private static final class Question {
        String text;
        Runnable yes;
        Runnable no;
    }

    private static final ArrayDeque<Question> questions = new ArrayDeque<>();
    private static boolean shown;

    /**
     * ConnectionsManager: a request was refused. If it is about something without an encrypted form, asks; then
     * {@code again} sends the same request, {@code refused} ends it as before. False if there is nothing to ask.
     */
    public static boolean offer(int account, TLObject request, String reason, Runnable again, Runnable refused) {
        if (!asks(account, request, reason)) {
            return false;
        }
        final long dialogId = dialogOf(request);
        ask(account, reason, SpiderStrings.openly(reason), () -> {
            agree(dialogId, request);
            again.run();
        }, refused);
        return true;
    }

    /** Something that has not become a message yet. */
    static void offer(int account, long dialogId, String reason, Runnable send) {
        ask(account, reason, SpiderStrings.openly(reason), () -> build(dialogId, send), null);
    }

    /** Asks (one question at a time). Without a screen or a network nothing is asked and the answer is no. Runs one of the two on the UI thread. */
    static void ask(int account, String reason, String text, Runnable yes, Runnable no) {
        AndroidUtilities.runOnUIThread(() -> {
            if (SpiderRelay.telegramDown(account) || ConnectionsManager.getInstance(account).getConnectionState() == ConnectionsManager.ConnectionStateWaitingForNetwork
                    || AndroidUtilities.getActivity() == null || AndroidUtilities.getActivity().isFinishing()) {
                Spidergram.notifyBlocked(reason);
                run(no);
                return;
            }
            Question q = new Question();
            q.text = text;
            q.yes = yes;
            q.no = no;
            questions.add(q);
            showNext();
        });
    }

    private static void showNext() {
        if (shown || questions.isEmpty()) {
            return;
        }
        final Question q = questions.poll();
        final boolean[] agreed = new boolean[1];
        try {
            Activity activity = AndroidUtilities.getActivity();
            BaseFragment last = LaunchActivity.getSafeLastFragment();
            Theme.ResourcesProvider colors = PhotoViewer.getInstance().isVisible() ? new DarkThemeResourceProvider() : last != null ? last.getResourceProvider() : null;
            AlertDialog.Builder builder = new AlertDialog.Builder(activity, colors);
            builder.setTitle(SpiderStrings.OPENLY_TITLE);
            builder.setMessage(q.text);
            builder.setPositiveButton(SpiderStrings.OPENLY_SEND, (dialog, which) -> agreed[0] = true);
            builder.setNegativeButton(SpiderStrings.CANCEL, null);
            AlertDialog dialog = builder.create();
            // "Back" and a tap beside it end here as well: only the button means yes.
            dialog.setOnDismissListener(d -> {
                shown = false;
                run(agreed[0] ? q.yes : q.no);
                showNext();
            });
            shown = true;
            dialog.show();
        } catch (Exception e) {
            FileLog.e(e);
            shown = false;
            run(q.no);
            showNext();
        }
    }

    private static void run(Runnable what) {
        if (what == null) {
            return;
        }
        try {
            what.run();
        } catch (Throwable e) {
            FileLog.e(e);
            Spidergram.toast(SpiderStrings.blocked("error"));
        }
    }
}
