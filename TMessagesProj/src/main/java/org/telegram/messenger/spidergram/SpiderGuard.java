/*
 * Spidergram: end-to-end encryption for chosen Telegram group chats.
 * Licensed under GNU GPL v. 2 or later, like the rest of this source tree.
 */

package org.telegram.messenger.spidergram;

import android.app.Activity;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.DialogObject;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.MessageObject;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.ChatActivity;
import org.telegram.ui.LaunchActivity;
import org.telegram.ui.PhotoViewer;
import org.telegram.ui.Stories.DarkThemeResourceProvider;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Text that is going to be encrypted must not be shown to Telegram's servers on the way. Some helpers
 * of the app work exactly there: the AI editor and its styles, the article editor with its uploads,
 * link previews, sticker suggestions. In a chat that sends encrypted they stay off, as in Telegram's
 * own secret chats. In a chat that still waits for its key the first message asks whether it may go
 * out readable. With the lock open, and in chats without encryption, nothing changes.
 *
 * The checks are a few lookups in memory without locks: they may be called while typing.
 */
public final class SpiderGuard {

    private SpiderGuard() {
    }

    // ---- may the servers see what is written here? ------------------------------------------------

    /**
     * True if what is written in this chat now is sent encrypted, or waits for the key to be. The
     * topic is known if {@code fragment} is that chat; a forum without it counts as encrypted as soon
     * as some of its topics are.
     */
    public static boolean on(int account, long dialogId, BaseFragment fragment) {
        if (dialogId == 0 || !needed()) {
            return false;
        }
        long topic = 0;
        if (fragment instanceof ChatActivity && ((ChatActivity) fragment).getDialogId() == dialogId) {
            if (editsSealed((ChatActivity) fragment)) {
                return true; // it goes encrypted again, whatever the lock says
            }
            topic = ((ChatActivity) fragment).getTopicId();
        } else if (Spidergram.isForum(account, dialogId)) {
            return Spidergram.isEncrypted(account, dialogId) || waits(account, dialogId);
        }
        return Spidergram.isEncrypted(account, dialogId, topic) || waits(account, dialogId, topic);
    }

    public static boolean on(BaseFragment fragment) {
        return fragment instanceof ChatActivity && on(fragment.getCurrentAccount(), ((ChatActivity) fragment).getDialogId(), fragment);
    }

    /**
     * True if a poll or checklist made in this chat goes encrypted from phone to phone. What Telegram asks for does not
     * count there then: no polls with one person, checklists for Premium only.
     */
    public static boolean ownBoards(BaseFragment fragment) {
        if (!(fragment instanceof ChatActivity) || !SpiderKeys.hasAny()) {
            return false;
        }
        ChatActivity chat = (ChatActivity) fragment;
        return chat.getCurrentEncryptedChat() == null && Spidergram.isEncrypted(chat.getCurrentAccount(), chat.getDialogId(), chat.getTopicId());
    }

    /** True if the chat on screen is one of those: a text sent to the AI at this moment comes from there. */
    public static boolean onScreen(int account) {
        ChatActivity chat = SpidergramUi.chatOnScreen();
        return chat != null && chat.getCurrentAccount() == account && on(chat);
    }

    /** True if the chat on screen has encrypted messages (whatever its lock says now): what is opened from it may come out of one. */
    public static boolean readsOnScreen(int account) {
        ChatActivity chat = SpidergramUi.chatOnScreen();
        return chat != null && chat.getCurrentAccount() == account && SpiderKeys.hasKeys(account, chat.getDialogId());
    }

    private static boolean editsSealed(ChatActivity chat) {
        MessageObject edited = chat.editingMessageObject;
        if (edited == null && chat.getChatActivityEnterView() != null) {
            edited = chat.getChatActivityEnterView().getEditingMessageObject();
        }
        return edited != null && SpiderPremium.isSealed(edited);
    }

    // The screens do not offer what follows; Spidergram.seal asks here once more before such a request is written.

    /** True if this text is being written in a chat that is encrypted or waits to be. */
    static boolean isTyped(int account, String text) {
        try {
            ChatActivity chat = SpidergramUi.chatOnScreen();
            if (chat == null || chat.getCurrentAccount() != account || text == null || text.trim().isEmpty() || !on(chat) || chat.getChatActivityEnterView() == null) {
                return false;
            }
            CharSequence field = chat.getChatActivityEnterView().getFieldText();
            return field != null && field.toString().contains(text.trim());
        } catch (Exception e) {
            return true; // the screen changes at this moment
        }
    }

    /** True if this text stands in a message of the chat on screen that came encrypted. */
    static boolean isFromSealed(int account, String text) {
        try {
            ChatActivity chat = SpidergramUi.chatOnScreen();
            if (chat == null || chat.getCurrentAccount() != account || text == null || text.trim().isEmpty() || !needed()) {
                return false;
            }
            String wanted = text.trim();
            for (MessageObject m : new ArrayList<>(chat.messages)) {
                if (m == null || m.messageOwner == null || !SpiderPremium.isSealed(m)) {
                    continue;
                }
                if (contains(m.messageOwner.message, wanted) || contains(m.messageText, wanted) || contains(m.caption, wanted) || contains(m.messageOwner.voiceTranscription, wanted)) {
                    return true;
                }
                if (m.isPoll() && m.messageOwner.media instanceof TLRPC.TL_messageMediaPoll) {
                    TLRPC.Poll poll = ((TLRPC.TL_messageMediaPoll) m.messageOwner.media).poll;
                    if (poll.question != null && contains(poll.question.text, wanted)) {
                        return true;
                    }
                    for (TLRPC.PollAnswer a : poll.answers) {
                        if (a.text != null && contains(a.text.text, wanted)) {
                            return true;
                        }
                    }
                }
            }
            return false;
        } catch (Exception e) {
            return true;
        }
    }

    private static boolean contains(CharSequence all, String part) {
        return all != null && all.toString().contains(part);
    }

    /** True if some chat of this phone is encrypted, or waits to be: only then is there anything to guard. */
    public static boolean needed() {
        return SpiderKeys.hasAny() || SpiderAuto.hasAny();
    }

    /** True if one of these chats sends encrypted, or waits for the key to. */
    public static boolean onAny(int account, List<Long> dialogIds) {
        if (dialogIds == null || !needed()) {
            return false;
        }
        for (Long dialogId : dialogIds) {
            if (dialogId != null && on(account, dialogId, null)) {
                return true;
            }
        }
        return false;
    }

    /** A video being recorded for this chat must not go up while it is recorded: it is encrypted (or asked about) when it is ready. */
    public static boolean holdsUpload(int account, long dialogId) {
        return Spidergram.isEncrypted(account, dialogId) || waits(account, dialogId);
    }

    /** Says why something is not there in an encrypted chat (see {@link SpiderStrings#blocked}). */
    public static void explain(String reason) {
        Spidergram.notifyBlocked(reason);
    }

    // ---- no key yet ---------------------------------------------------------------------------------

    /** Encryption is on here, its key has not come yet, and nobody agreed to write without it. */
    public static boolean waits(int account, long dialogId) {
        if (!SpiderAuto.hasAny()) {
            return false;
        }
        return waits(account, dialogId, SpidergramUi.topicOnScreen(account, dialogId));
    }

    static boolean waits(int account, long dialogId, long topicId) {
        long uid = SpiderKeys.uidOf(account);
        if (!Spidergram.isSupportedDialog(uid, dialogId)) {
            return false;
        }
        long normTopic = Spidergram.normalizeTopic(account, dialogId, topicId);
        boolean alwaysEnc = SpiderSecurityPrefs.isAlwaysEncrypt(account, dialogId)
                && (SpiderAuto.isAuto(uid, dialogId) || SpiderKeys.hasKeysForUid(uid, dialogId));
        if (alwaysEnc && !SpiderKeys.canSendEncrypted(uid, dialogId, normTopic)) {
            return true;
        }
        return SpiderAuto.waitsForKey(uid, dialogId)
                && !SpiderKeys.isTopicPlain(uid, dialogId, normTopic);
    }

    private static WeakReference<AlertDialog> question = new WeakReference<>(null);

    /**
     * Before something is sent: if the chat waits for its key, asks whether it may go out readable.
     * Returns true if it did; {@code send} then runs on a yes, and this chat is not asked about again
     * until its key comes. On a no everything stays where it was typed.
     */
    public static boolean ask(int account, long dialogId, Runnable send) {
        return waits(account, dialogId) && ask(account, Collections.singletonList(dialogId), send);
    }

    /** The same for something that goes to several chats at once. */
    public static boolean ask(final int account, List<Long> dialogIds, final Runnable send) {
        if (dialogIds == null || !SpiderAuto.hasAny()) {
            return false;
        }
        final ArrayList<Long> waiting = new ArrayList<>();
        final long ownerUid = SpiderKeys.uidOf(account);
        for (Long dialogId : dialogIds) {
            if (dialogId != null && !waiting.contains(dialogId) && waits(account, dialogId)) {
                if (SpiderV2Manager.isV2Chat(ownerUid, dialogId)) {
                    SpiderV2Manager.EpochSendReady ready = SpiderV2Manager.ensureEpochForSend(account, ownerUid, dialogId);
                    if (ready == SpiderV2Manager.EpochSendReady.SENDABLE
                            || ready == SpiderV2Manager.EpochSendReady.KEYS_PENDING) {
                        continue;
                    }
                }
                waiting.add(dialogId);
            }
        }
        if (waiting.isEmpty()) {
            return false;
        }
        final Activity activity = AndroidUtilities.getActivity();
        if (activity == null || activity.isFinishing()) {
            return false; // nobody to ask: Spidergram.beforeWire stops the message
        }
        AlertDialog shown = question.get();
        if (shown != null && shown.isShowing()) {
            return true; // a second tap on "send"
        }
        try {
            BaseFragment last = LaunchActivity.getSafeLastFragment();
            Theme.ResourcesProvider colors = PhotoViewer.getInstance().isVisible() ? new DarkThemeResourceProvider() : last != null ? last.getResourceProvider() : null;
            AlertDialog.Builder builder = new AlertDialog.Builder(activity, colors);
            boolean anyAlwaysEnc = false;
            for (long did : waiting) {
                if (SpiderSecurityPrefs.isAlwaysEncrypt(account, did)) {
                    anyAlwaysEnc = true;
                    break;
                }
            }
            if (anyAlwaysEnc) {
                builder.setTitle(SpiderStrings.SECURITY_ALWAYS_ENCRYPT_BANNER);
                builder.setMessage(SpiderStrings.SECURITY_ALWAYS_ENCRYPT_WAIT);
                builder.setPositiveButton(SpiderStrings.OK, null);
            } else {
                builder.setTitle(SpiderStrings.ASK_PLAIN_TITLE);
                builder.setMessage(question(account, dialogIds.size(), waiting));
                builder.setPositiveButton(SpiderStrings.ASK_PLAIN_SEND, (dialog, which) -> {
                    long uid = SpiderKeys.uidOf(account);
                    for (long dialogId : waiting) {
                        SpiderAuto.agreePlain(uid, dialogId);
                    }
                    SpidergramUi.refresh(null);
                    send.run();
                });
                builder.setNegativeButton(SpiderStrings.CANCEL, null);
            }
            AlertDialog dialog = builder.create();
            question = new WeakReference<>(dialog);
            dialog.show();
            return true;
        } catch (Exception e) {
            FileLog.e(e);
            return false;
        }
    }

    private static String question(int account, int chats, List<Long> waiting) {
        if (chats == 1) {
            return waiting.get(0) > 0 ? SpiderStrings.ASK_PLAIN_DM : SpiderStrings.ASK_PLAIN_GROUP;
        }
        StringBuilder names = new StringBuilder();
        for (long dialogId : waiting) {
            if (names.length() > 0) {
                names.append(", ");
            }
            names.append(DialogObject.getShortName(account, dialogId));
        }
        return String.format(SpiderStrings.ASK_PLAIN_MANY, names);
    }
}
