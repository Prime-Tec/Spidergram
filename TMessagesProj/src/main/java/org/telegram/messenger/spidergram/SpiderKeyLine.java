/*
 * Spidergram: end-to-end encryption for chosen Telegram group chats.
 * Licensed under GNU GPL v. 2 or later, like the rest of this source tree.
 */

package org.telegram.messenger.spidergram;

import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.TextUtils;

import org.telegram.messenger.DialogObject;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.R;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.Components.ColoredImageSpan;

import java.util.Date;
import java.util.List;

/**
 * Key-exchange messages on the chat's screen. However many of them come one after another, they take one
 * service line; a tap opens the list and another one closes it. Warnings and questions (a new device in
 * your account, a device that waits for approval, a forged message...) are never put away here.
 * The message about the switch against copying ({@link SpiderNoCopy}) is a line of its own, as Telegram draws it.
 *
 * The list of a chat is newest first. The line belongs to the oldest message of its row, so what comes
 * later only changes the number on it and nothing on the screen moves.
 */
public final class SpiderKeyLine {

    /** Drawn as any other message. */
    public static final int BUBBLE = 0;
    /** Its line is shown by an older message, this one takes no place. */
    public static final int FOLDED = 1;
    // Any other number: the message shows the line. The number changes together with what the line says.

    private static final int NEVER_SHOWN = 0;
    private static final int SHOWN_AS_BUBBLE = -1;
    private static final int MAX_LINES = 40;

    private static final String KEY = "🔑 Spidergram: ";
    private static final String DONE = "✅ Spidergram: ";

    /** What the screen knows of one key message; kept in its message object. */
    public static final class State {
        private String text;
        private boolean quiet;
        private boolean open;
        private int shown;
    }

    /** Texts without parameters. */
    private static final String[] WHOLE = {
            SpiderStrings.CONTROL_ANNOUNCE_SELF,
            SpiderStrings.CONTROL_KEYS_MINE,
            SpiderStrings.CONTROL_KEYS_MINE_DM,
            SpiderStrings.CONTROL_KEYS_HISTORY,
            SpiderStrings.CONTROL_KEYS_HISTORY_DM,
            SpiderStrings.CONTROL_KEYS_HELD_EXTRA,
            SpiderStrings.CONTROL_VOUCH_ME,
            SpiderStrings.OLD_KEYS_MINE,
    };

    /** Texts with a number or a code in them. */
    private static final String[][] WITH_DIGITS = split(
            SpiderStrings.CONTROL_ANNOUNCE,
            SpiderStrings.CONTROL_ANNOUNCE_DM,
            SpiderStrings.OLD_ANNOUNCE,
            SpiderStrings.CONTROL_ANNOUNCE_OLD_MY_ACCOUNT,
            SpiderStrings.CONTROL_KEYS,
            SpiderStrings.CONTROL_KEYS_DM,
            SpiderStrings.OLD_KEYS);

    /** «Device approved: name, code»: a name can be anything, but nothing alarming begins this way. */
    private static final String VOUCHED = SpiderStrings.CONTROL_VOUCH_NO_CODE.substring(0, SpiderStrings.CONTROL_VOUCH_NO_CODE.indexOf('%'));

    private SpiderKeyLine() {
    }

    private static String[][] split(String... templates) {
        String[][] out = new String[templates.length][];
        for (int i = 0; i < templates.length; i++) {
            int at = templates[i].indexOf('%');
            out[i] = new String[]{templates[i].substring(0, at), templates[i].substring(at + 2)};
        }
        return out;
    }

    /** Whether this text only tells that the keys went round. */
    static boolean isQuiet(String text) {
        if (text == null || text.length() < 3) {
            return false;
        }
        if (SpiderCodec.kind(text) == SpiderCodec.CONTROL) {
            return true;
        }
        if (text.startsWith(DONE)) {
            return text.equals(SpiderStrings.CONTROL_VOUCH_ME) || text.startsWith(VOUCHED);
        }
        if (!text.startsWith(KEY)) {
            return false;
        }
        for (String s : WHOLE) {
            if (text.equals(s)) {
                return true;
            }
        }
        for (String[] s : WITH_DIGITS) {
            if (text.length() > s[0].length() + s[1].length() && text.startsWith(s[0]) && text.endsWith(s[1])
                    && digits(text, s[0].length(), text.length() - s[1].length())) {
                return true;
            }
        }
        return false;
    }

    /** Only digits in groups: a code has no-break spaces between them ({@link SpiderControl.Bundle#code}), some languages write their own digits. */
    private static boolean digits(String text, int from, int to) {
        for (int i = from; i < to; i++) {
            char c = text.charAt(i);
            if (!Character.isDigit(c) && !Character.isSpaceChar(c)) {
                return false;
            }
        }
        return true;
    }

    /** Whether this message belongs to a line of keys. Asked for every row of the chat, so the answer is kept. */
    public static boolean isQuiet(MessageObject message) {
        if (message == null || message.messageOwner == null || message.contentType != 0) {
            return false;
        }
        String text = message.messageOwner.message;
        State state = message.spiderKeys;
        if (state == null) {
            if (text == null || text.length() < 3) {
                return false;
            }
            char c = text.charAt(0);
            if (c != KEY.charAt(0) && c != DONE.charAt(0)) { // the lock and the key begin with the same char
                return false;
            }
            if (!isQuiet(text)) {
                return false;
            }
            state = message.spiderKeys = new State();
            state.text = text;
            state.quiet = true;
        } else if (state.text != text) {
            state.text = text;
            state.quiet = isQuiet(text);
        }
        return state.quiet && plain(message);
    }

    /** Whether this message is shown as a line and not as a bubble. */
    public static boolean isLine(MessageObject message) {
        return isQuiet(message) || isNotice(message);
    }

    private static boolean isNotice(MessageObject message) {
        if (message == null || message.messageOwner == null || message.contentType != 0 || !SpiderNoCopy.isNotice(message.messageOwner.message)
                || message.getDialogId() <= 0 || !plain(message)) {
            return false;
        }
        if (message.spiderKeys == null) {
            message.spiderKeys = new State(); // remembers how it was shown last
            message.spiderKeys.text = message.messageOwner.message;
        }
        return true;
    }

    private static boolean plain(MessageObject message) {
        return message.type == MessageObject.TYPE_TEXT && !message.isDateObject && !message.isSponsored()
                && message.messageOwner.fwd_from == null && message.messageOwner.reply_markup == null
                && !message.hasReactions() && !message.isSendError();
    }

    private static boolean together(MessageObject a, MessageObject b) {
        return isQuiet(b) && a.getDialogId() == b.getDialogId() && a.getTopicId() == b.getTopicId();
    }

    /** The oldest message of the row this one is in: the one that shows the line. */
    private static int oldest(List<MessageObject> list, int index) {
        while (index + 1 < list.size() && together(list.get(index), list.get(index + 1))) {
            index++;
        }
        return index;
    }

    private static int newest(List<MessageObject> list, int index) {
        while (index > 0 && together(list.get(index), list.get(index - 1))) {
            index--;
        }
        return index;
    }

    private static boolean isOpen(List<MessageObject> list, int newest, int oldest) {
        for (int i = newest; i <= oldest; i++) {
            if (list.get(i).spiderKeys.open) {
                return true;
            }
        }
        return false;
    }

    /** How this message is shown: {@link #BUBBLE}, {@link #FOLDED}, or a number that stands for the line's text. */
    public static int at(List<MessageObject> list, int index) {
        MessageObject message = list.get(index);
        if (!isQuiet(message)) {
            return isNotice(message) ? 2 + (message.messageOwner.message.hashCode() & 0x3fffffff) : BUBBLE;
        }
        if (index + 1 < list.size() && together(message, list.get(index + 1))) {
            return FOLDED;
        }
        int newest = newest(list, index);
        int hash = index - newest + 1;
        if (isOpen(list, newest, index)) {
            for (int i = index; i >= newest && index - i < MAX_LINES; i--) {
                hash = hash * 31 + list.get(i).messageOwner.message.hashCode();
            }
            hash = hash * 31 + 1;
        }
        return 2 + (hash & 0x3fffffff);
    }

    /** The text of the line that this message shows. */
    public static CharSequence text(int account, List<MessageObject> list, int index) {
        if (isNotice(list.get(index))) {
            return SpiderNoCopy.line(account, list.get(index));
        }
        int newest = newest(list, index);
        int count = index - newest + 1;
        boolean open = isOpen(list, newest, index);
        SpannableStringBuilder sb = new SpannableStringBuilder(SpiderStrings.KEY_LINE);
        if (count > 1) {
            sb.append(" · ").append(Integer.toString(count));
        }
        sb.append("  ");
        ColoredImageSpan arrows = new ColoredImageSpan(R.drawable.arrows_select);
        arrows.setScale(0.8f, 0.8f);
        sb.setSpan(arrows, sb.length() - 1, sb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        if (!open) {
            return sb;
        }
        int from = Math.max(newest, index - MAX_LINES + 1);
        for (int i = index; i >= from; i--) {
            MessageObject m = list.get(i);
            String who = m.isOutOwner() ? SpiderStrings.KEY_LINE_ME : DialogObject.getShortName(account, m.getFromChatId());
            sb.append('\n').append(LocaleController.getInstance().getFormatterDay().format(new Date(m.messageOwner.date * 1000L))).append(' ');
            if (!TextUtils.isEmpty(who)) {
                sb.append(who).append(": ");
            }
            sb.append(plain(m.messageOwner.message));
        }
        if (from > newest) {
            sb.append('\n').append(String.format(SpiderStrings.KEY_LINE_MORE, from - newest));
        }
        return sb;
    }

    /**
     * MessageObject: my own key message is kept as it has to go out until it has left. It is shown like this
     * meanwhile, in the list of chats too; other messages keep their text.
     */
    public static CharSequence onItsWay(TLRPC.Message message, CharSequence text) {
        return message != null && Spidergram.isOwnKeyOnItsWay(message) ? KEY + SpiderStrings.KEY_LINE_RAW : text;
    }

    /** The message without what every line would repeat. */
    static String plain(String text) {
        if (text.startsWith(KEY)) {
            return text.substring(KEY.length());
        } else if (text.startsWith(DONE)) {
            return text.substring(DONE.length());
        }
        return SpiderStrings.KEY_LINE_RAW;
    }

    /** Opens or closes the line this message belongs to. Returns the index of the message that shows it, -1 if none. */
    public static int toggle(List<MessageObject> list, int index) {
        if (index < 0 || index >= list.size() || !isQuiet(list.get(index))) {
            return -1;
        }
        int newest = newest(list, index), oldest = oldest(list, index);
        set(list, newest, oldest, !isOpen(list, newest, oldest));
        return oldest;
    }

    /** Somebody goes to this very message (a search result, a reply): its line opens. */
    public static int open(List<MessageObject> list, int index) {
        if (index < 0 || index >= list.size() || !isQuiet(list.get(index))) {
            return -1;
        }
        int newest = newest(list, index), oldest = oldest(list, index);
        if (isOpen(list, newest, oldest)) {
            return -1;
        }
        set(list, newest, oldest, true);
        return oldest;
    }

    /** The chat was opened at this very message, or loaded around it: true if its line has to open for that. */
    public static boolean openFor(List<MessageObject> list, int index, int messageId) {
        for (int i = index, newest = newest(list, index); i >= newest; i--) {
            if (list.get(i).getId() == messageId) {
                return open(list, i) >= 0;
            }
        }
        return false;
    }

    public static boolean isOpen(MessageObject message) {
        return message != null && message.spiderKeys != null && message.spiderKeys.open;
    }

    private static void set(List<MessageObject> list, int newest, int oldest, boolean open) {
        for (int i = newest; i <= oldest; i++) {
            list.get(i).spiderKeys.open = open;
        }
    }

    // ---- what is on the screen now

    /** A row of the chat was filled in with this message, see {@link #at}. */
    public static void shown(MessageObject message, int how) {
        if (message != null && message.spiderKeys != null) {
            message.spiderKeys.shown = how == BUBBLE ? SHOWN_AS_BUBBLE : how;
        }
    }

    /** Whether the row of this message shows something else than it should by now. True once: the row is filled in again then. */
    public static boolean outdated(List<MessageObject> list, int index) {
        MessageObject message = list.get(index);
        if (message == null || message.spiderKeys == null || message.spiderKeys.shown == NEVER_SHOWN) {
            return false;
        }
        int now = at(list, index);
        if (message.spiderKeys.shown == (now == BUBBLE ? SHOWN_AS_BUBBLE : now)) {
            return false;
        }
        message.spiderKeys.shown = NEVER_SHOWN;
        return true;
    }

    /** The same message was read again: an open line stays open. */
    public static State carry(State old) {
        if (old == null || !old.open) {
            return null;
        }
        State state = new State();
        state.text = old.text;
        state.quiet = old.quiet;
        state.open = true;
        return state;
    }
}
