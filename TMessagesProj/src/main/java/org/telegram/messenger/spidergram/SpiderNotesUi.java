/*
 * Spidergram: end-to-end encryption for chosen Telegram group chats.
 * Licensed under GNU GPL v. 2 or later, like the rest of this source tree.
 */

package org.telegram.messenger.spidergram;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.DialogObject;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.NotificationCenter;
import org.telegram.messenger.UserConfig;
import org.telegram.messenger.Utilities;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.ChatActivity;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;

/** {@link SpiderNotes} on the screen: a note that has just come changes the message it is about. */
public final class SpiderNotesUi {

    /** All chats that are open, also those under the one on the screen. UI thread. */
    private static final Map<ChatActivity, Boolean> chats = new WeakHashMap<>();

    private SpiderNotesUi() {
    }

    /** ChatActivity.onFragmentCreate. */
    public static void onChatCreated(ChatActivity chat) {
        chats.put(chat, true);
    }

    /** ChatActivity.onFragmentDestroy. */
    public static void onChatDestroyed(ChatActivity chat) {
        chats.remove(chat);
    }

    private static final class Shown {
        final int account;
        final TLRPC.Message message;

        Shown(int account, TLRPC.Message message) {
            this.account = account;
            this.message = message;
        }
    }

    /** Something is known now about messages with these names. */
    static void refresh(final Set<Long> names) {
        if (!names.isEmpty()) {
            renew(names);
        }
    }

    /** SpiderCircle: this phone takes part from now on, or not any more. */
    static void onSwitched() {
        renew(null);
    }

    /** null = at all messages. */
    private static void renew(final Set<Long> names) {
        AndroidUtilities.runOnUIThread(() -> {
            final ArrayList<Shown> shown = new ArrayList<>();
            for (ChatActivity chat : new ArrayList<>(chats.keySet())) {
                if (chat != null) {
                    add(shown, chat.getCurrentAccount(), chat.messages);
                }
            }
            for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
                if (UserConfig.getInstance(a).isClientActivated()) {
                    MessagesController controller = MessagesController.getInstance(a);
                    for (int i = 0; i < controller.dialogMessage.size(); i++) {
                        add(shown, a, controller.dialogMessage.valueAt(i));
                    }
                }
            }
            Utilities.globalQueue.postRunnable(() -> {
                final ArrayList<Shown> found = new ArrayList<>();
                for (Shown s : shown) {
                    try {
                        SpiderNotes.About about = names == null ? null : SpiderNotes.of(s.account, s.message);
                        if (names == null || about != null && names.contains(about.name())) {
                            found.add(s);
                        }
                    } catch (Throwable e) {
                        FileLog.e(e);
                    }
                }
                if (!found.isEmpty()) {
                    AndroidUtilities.runOnUIThread(() -> {
                        HashSet<TLRPC.Message> done = new HashSet<>();
                        for (Shown s : found) {
                            if (done.add(s.message)) {
                                show(s.account, s.message);
                            }
                        }
                    });
                }
            });
        });
    }

    private static void add(ArrayList<Shown> to, int account, ArrayList<MessageObject> from) {
        for (int i = 0; from != null && i < from.size(); i++) {
            MessageObject o = from.get(i);
            if (o != null && o.messageOwner != null && o.getId() > 0) {
                to.add(new Shown(account, o.messageOwner));
            }
        }
    }

    private static void show(int account, TLRPC.Message m) {
        try {
            long dialogId = MessageObject.getDialogId(m);
            TLRPC.TL_messageReactions before = m.reactions;
            boolean changed = SpiderNotes.onShow(account, m);
            if (changed) {
                SpiderChanges.replace(account, dialogId, m);
            } else if (m.reactions != before) {
                NotificationCenter.getInstance(account).postNotificationName(NotificationCenter.didUpdateReactions, dialogId, m.id, m.reactions);
            }
        } catch (Throwable e) {
            FileLog.e(e);
        }
    }

    // ---- how often to look for news ------------------------------------------------------------------------------

    private static volatile boolean busy;

    /** SpiderCircle: whether somebody in the chat on the screen has Spidergram too. */
    static boolean isChatWithNotesOpen() {
        AndroidUtilities.runOnUIThread(SpiderNotesUi::look);
        return busy;
    }

    /** UI thread. */
    static void look() {
        boolean now = false;
        try {
            ChatActivity chat = SpidergramUi.chatOnScreen();
            if (chat != null && SpiderCircle.on(chat.getCurrentAccount())) {
                long dialogId = chat.getDialogId();
                if (DialogObject.isUserDialog(dialogId)) {
                    now = SpiderCircle.knows(dialogId);
                } else {
                    long me = SpiderKeys.uidOf(chat.getCurrentAccount());
                    for (int i = 0; !now && i < chat.messages.size() && i < 100; i++) {
                        MessageObject o = chat.messages.get(i);
                        long from = o == null ? 0 : o.getFromChatId();
                        now = from > 0 && from != me && SpiderCircle.knows(from);
                    }
                }
            }
        } catch (Throwable e) {
            FileLog.e(e);
        }
        if (now && !busy) {
            busy = true;
            SpiderCircle.wake(300);
        }
        busy = now;
    }

    // ---- what is said about it -----------------------------------------------------------------------------------

    private static final Set<Long> told = Collections.synchronizedSet(new HashSet<>());

    /** Something Telegram does not know of has been put into this chat: who is going to see it. Once in a while. */
    static void explain(int account, long dialogId) {
        if (dialogId <= 0 || SpiderCircle.knows(dialogId)) {
            first(account);
        } else if (told.add(dialogId)) {
            tell(account, SpiderStrings.NOTES_ALONE);
        }
    }

    /** A wallpaper for both has been chosen. */
    static void explainWall(int account, long dialogId) {
        if (SpiderCircle.knows(dialogId)) {
            first(account);
        } else {
            tell(account, SpiderStrings.WALL_ALONE);
        }
    }

    private static void first(int account) {
        if (!SpiderCircle.isExplained()) {
            tell(account, SpiderStrings.NOTES_FIRST);
        }
    }

    private static void tell(final int account, final String text) {
        AndroidUtilities.runOnUIThread(() -> {
            ChatActivity chat = SpidergramUi.chatOnScreen();
            if (chat != null && chat.getCurrentAccount() == account && !chat.isPaused()) {
                SpidergramUi.bulletin(chat, text);
                if (SpiderStrings.NOTES_FIRST.equals(text)) {
                    SpiderCircle.setExplained();
                }
            }
        }, 700); // after the animation of what has been done
    }
}
