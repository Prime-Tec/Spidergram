/*
 * Spidergram: end-to-end encryption for chosen Telegram group chats.
 * Licensed under GNU GPL v. 2 or later, like the rest of this source tree.
 */

package org.telegram.messenger.spidergram;

import android.text.TextUtils;

import org.telegram.messenger.FileLog;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.UserConfig;
import org.telegram.tgnet.SerializedData;
import org.telegram.tgnet.TLObject;
import org.telegram.tgnet.TLRPC;
import org.telegram.tgnet.tl.TL_iv;
import org.telegram.tgnet.tl.TL_keyboard;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ChatActivity;

import java.util.ArrayList;

/**
 * Formatted messages in encrypted chats: headings, lists, tables, quotes, code and formulas. Telegram's servers
 * see an encrypted text as always, so what they sell to Premium users costs nothing here. Inside the ciphertext
 * are the same words with the formatting that every build knows, and next to them the blocks themselves
 * ({@link SpiderExtras#rich}); a build that does not know them shows the words.
 * <p>
 * Files, maps and buttons of bots cannot be a part of such a message: they live on Telegram's servers, and one
 * message carries one encrypted file. A message with them is not sent, and one that comes with them (nobody's
 * build makes such) is shown as its words: nothing in it can make this phone ask a server for something.
 */
public final class SpiderRich {

    private static final int MAX_BLOCKS = 1000;
    private static final int MAX_DEPTH = 40;
    private static final int MAX_COLUMNS = 40;

    private SpiderRich() {
    }

    // ---- what can be encrypted ------------------------------------------------------------------------

    public static boolean fits(TL_iv.RichMessage message) {
        return message != null && fits(message.blocks);
    }

    /** True if the blocks are nothing but text. */
    public static boolean fits(ArrayList<TL_iv.PageBlock> blocks) {
        try {
            return blocks != null && !blocks.isEmpty() && new Check().blocks(blocks, 0);
        } catch (Throwable e) {
            FileLog.e(e);
            return false;
        }
    }

    private static final class Check {
        private int count;

        boolean blocks(ArrayList<TL_iv.PageBlock> list, int depth) {
            if (list == null || depth > MAX_DEPTH) {
                return false;
            }
            for (TL_iv.PageBlock b : list) {
                if (b == null || ++count > MAX_BLOCKS || !block(b, depth + 1)) {
                    return false;
                }
            }
            return true;
        }

        private boolean block(TL_iv.PageBlock b, int depth) {
            if (b instanceof TL_iv.pageBlockDivider || b instanceof TL_iv.pageBlockAnchor || b instanceof TL_iv.pageBlockMath) {
                return true;
            } else if (hasText(b)) {
                return text(b.text, depth);
            } else if (b instanceof TL_iv.pageBlockBlockquote) {
                return text(b.text, depth) && text(((TL_iv.pageBlockBlockquote) b).caption, depth);
            } else if (b instanceof TL_iv.pageBlockPullquote) {
                return text(b.text, depth) && text(((TL_iv.pageBlockPullquote) b).caption, depth);
            } else if (b instanceof TL_iv.pageBlockBlockquoteBlocks) {
                return blocks(((TL_iv.pageBlockBlockquoteBlocks) b).blocks, depth) && text(((TL_iv.pageBlockBlockquoteBlocks) b).caption, depth);
            } else if (b instanceof TL_iv.pageBlockDetails) {
                return text(((TL_iv.pageBlockDetails) b).title, depth) && blocks(((TL_iv.pageBlockDetails) b).blocks, depth);
            } else if (b instanceof TL_iv.pageBlockGroup) {
                return blocks(((TL_iv.pageBlockGroup) b).blocks, depth);
            } else if (b instanceof TL_iv.pageBlockList) {
                for (TL_iv.PageListItem i : ((TL_iv.pageBlockList) b).items) {
                    if (++count > MAX_BLOCKS || !(i instanceof TL_iv.TL_pageListItemText ? text(((TL_iv.TL_pageListItemText) i).text, depth)
                            : i instanceof TL_iv.TL_pageListItemBlocks && blocks(((TL_iv.TL_pageListItemBlocks) i).blocks, depth))) {
                        return false;
                    }
                }
                return true;
            } else if (b instanceof TL_iv.pageBlockOrderedList) {
                for (TL_iv.PageListOrderedItem i : ((TL_iv.pageBlockOrderedList) b).items) {
                    if (++count > MAX_BLOCKS || !(i instanceof TL_iv.TL_pageListOrderedItemText ? text(((TL_iv.TL_pageListOrderedItemText) i).text, depth)
                            : i instanceof TL_iv.TL_pageListOrderedItemBlocks && blocks(((TL_iv.TL_pageListOrderedItemBlocks) i).blocks, depth))) {
                        return false;
                    }
                }
                return true;
            } else if (b instanceof TL_iv.pageBlockTable) {
                TL_iv.pageBlockTable t = (TL_iv.pageBlockTable) b;
                for (TL_iv.pageTableRow row : t.rows) {
                    int columns = 0;
                    if (row == null || ++count > MAX_BLOCKS) {
                        return false;
                    }
                    for (TL_iv.pageTableCell cell : row.cells) {
                        if (cell == null || cell.colspan < 0 || cell.colspan > MAX_COLUMNS || cell.rowspan < 0 || cell.rowspan > MAX_BLOCKS
                                || (columns += Math.max(1, cell.colspan)) > MAX_COLUMNS || !text(cell.text, depth)) {
                            return false;
                        }
                    }
                }
                return text(t.title, depth);
            } else if (b instanceof TL_iv.pageBlockButtonRow) {
                for (TL_keyboard.PageButton button : ((TL_iv.pageBlockButtonRow) b).buttons) {
                    if (button == null || !works(button.type) || !text(button.text, depth)) {
                        return false;
                    }
                }
                return true;
            }
            return false;
        }

        private boolean text(TL_iv.RichText t, int depth) {
            if (t == null) {
                return true; // an empty cell of a table
            }
            if (depth > MAX_DEPTH || t instanceof TL_iv.textImage || t instanceof TL_iv.textButton && !works(((TL_iv.textButton) t).type)) {
                return false;
            }
            for (TL_iv.RichText child : t.texts) {
                if (!text(child, depth + 1)) {
                    return false;
                }
            }
            return text(t.text, depth + 1) && (!(t instanceof TL_iv.textDiff) || text(((TL_iv.textDiff) t).text, depth + 1) && text(((TL_iv.textDiff) t).old_text, depth + 1));
        }

        /** Buttons that do their work on the phone; the others are answered by a bot. */
        private static boolean works(TL_keyboard.InlineButtonType type) {
            return type instanceof TL_keyboard.TL_inlineButtonTypeUrl || type instanceof TL_keyboard.TL_inlineButtonTypeCopy || type instanceof TL_keyboard.TL_inlineButtonTypeUserProfile;
        }
    }

    /** Blocks that are just a text with a look of its own. */
    private static boolean hasText(TL_iv.PageBlock b) {
        return b instanceof TL_iv.pageBlockParagraph || b instanceof TL_iv.pageBlockPreformatted || b instanceof TL_iv.pageBlockFooter || b instanceof TL_iv.pageBlockKicker
                || b instanceof TL_iv.pageBlockThinking || isHeading(b);
    }

    private static boolean isHeading(TL_iv.PageBlock b) {
        return b instanceof TL_iv.pageBlockHeading1 || b instanceof TL_iv.pageBlockHeading2 || b instanceof TL_iv.pageBlockHeading3
                || b instanceof TL_iv.pageBlockHeading4 || b instanceof TL_iv.pageBlockHeading5 || b instanceof TL_iv.pageBlockHeading6
                || b instanceof TL_iv.pageBlockTitle || b instanceof TL_iv.pageBlockSubtitle || b instanceof TL_iv.pageBlockHeader || b instanceof TL_iv.pageBlockSubheader;
    }

    // ---- sending --------------------------------------------------------------------------------------

    /**
     * SendMessagesHelper: a formatted message is about to be sent. True if it goes to an encrypted chat and cannot: the
     * person is told why.
     */
    public static boolean refuses(int account, long dialogId, long topicId, TL_iv.RichMessage message) {
        return message != null && Spidergram.isEncrypted(account, dialogId, topicId) && !SpiderOpenly.isBuilding(dialogId) && !prepare(message);
    }

    /** SendMessagesHelper: the same, and asks whether a message without an encrypted form may go readable. */
    public static boolean refuses(int account, long dialogId, long topicId, TL_iv.RichMessage message, Runnable send) {
        if (message != null && !fits(message) && Spidergram.isEncrypted(account, dialogId, topicId) && !SpiderOpenly.isBuilding(dialogId)) {
            SpiderOpenly.offer(account, dialogId, "rich", send);
            return true;
        }
        return refuses(account, dialogId, topicId, message);
    }

    /** The same for what a message is about to become. */
    public static boolean refuses(MessageObject edited, TL_iv.RichMessage message) {
        return message != null && (SpiderPremium.isSealed(edited) || Spidergram.isEncrypted(edited.currentAccount, edited.getDialogId(), edited.getTopicId())) && !prepare(message);
    }

    /** What Telegram's servers do with a formatted message that comes to them: here it is done before it is encrypted. */
    private static boolean prepare(TL_iv.RichMessage message) {
        if (!fits(message)) {
            Spidergram.notifyBlocked("rich");
            return false;
        }
        number(message.blocks);
        link(message.blocks);
        return true;
    }

    /** Numbers of list items as Telegram's server writes them: the editor puts a dot after each, the texts about a message put a second one. */
    private static void number(ArrayList<TL_iv.PageBlock> blocks) {
        for (TL_iv.PageBlock b : blocks) {
            if (b instanceof TL_iv.pageBlockOrderedList) {
                int n = 0;
                for (TL_iv.PageListOrderedItem i : ((TL_iv.pageBlockOrderedList) b).items) {
                    n++;
                    if (TextUtils.isEmpty(i.num)) {
                        i.num = String.valueOf(n);
                    } else if (i.num.length() > 1 && i.num.endsWith(".")) {
                        i.num = i.num.substring(0, i.num.length() - 1);
                    }
                    if (i instanceof TL_iv.TL_pageListOrderedItemBlocks) {
                        number(((TL_iv.TL_pageListOrderedItemBlocks) i).blocks);
                    }
                }
            } else if (b instanceof TL_iv.pageBlockList) {
                for (TL_iv.PageListItem i : ((TL_iv.pageBlockList) b).items) {
                    if (i instanceof TL_iv.TL_pageListItemBlocks) {
                        number(((TL_iv.TL_pageListItemBlocks) i).blocks);
                    }
                }
            } else if (b instanceof TL_iv.pageBlockBlockquoteBlocks) {
                number(((TL_iv.pageBlockBlockquoteBlocks) b).blocks);
            } else if (b instanceof TL_iv.pageBlockDetails) {
                number(((TL_iv.pageBlockDetails) b).blocks);
            } else if (b instanceof TL_iv.pageBlockGroup) {
                number(((TL_iv.pageBlockGroup) b).blocks);
            }
        }
    }

    /** Links, @names and #tags in the text become ones that can be pressed. Code stays as it is. */
    private static void link(ArrayList<TL_iv.PageBlock> blocks) {
        for (TL_iv.PageBlock b : blocks) {
            if (hasText(b) && !(b instanceof TL_iv.pageBlockPreformatted)) {
                b.text = linked(b.text);
            } else if (b instanceof TL_iv.pageBlockBlockquote) {
                b.text = linked(b.text);
                ((TL_iv.pageBlockBlockquote) b).caption = linked(((TL_iv.pageBlockBlockquote) b).caption);
            } else if (b instanceof TL_iv.pageBlockPullquote) {
                b.text = linked(b.text);
                ((TL_iv.pageBlockPullquote) b).caption = linked(((TL_iv.pageBlockPullquote) b).caption);
            } else if (b instanceof TL_iv.pageBlockBlockquoteBlocks) {
                link(((TL_iv.pageBlockBlockquoteBlocks) b).blocks);
                ((TL_iv.pageBlockBlockquoteBlocks) b).caption = linked(((TL_iv.pageBlockBlockquoteBlocks) b).caption);
            } else if (b instanceof TL_iv.pageBlockDetails) {
                ((TL_iv.pageBlockDetails) b).title = linked(((TL_iv.pageBlockDetails) b).title);
                link(((TL_iv.pageBlockDetails) b).blocks);
            } else if (b instanceof TL_iv.pageBlockGroup) {
                link(((TL_iv.pageBlockGroup) b).blocks);
            } else if (b instanceof TL_iv.pageBlockList) {
                for (TL_iv.PageListItem i : ((TL_iv.pageBlockList) b).items) {
                    if (i instanceof TL_iv.TL_pageListItemText) {
                        ((TL_iv.TL_pageListItemText) i).text = linked(((TL_iv.TL_pageListItemText) i).text);
                    } else if (i instanceof TL_iv.TL_pageListItemBlocks) {
                        link(((TL_iv.TL_pageListItemBlocks) i).blocks);
                    }
                }
            } else if (b instanceof TL_iv.pageBlockOrderedList) {
                for (TL_iv.PageListOrderedItem i : ((TL_iv.pageBlockOrderedList) b).items) {
                    if (i instanceof TL_iv.TL_pageListOrderedItemText) {
                        ((TL_iv.TL_pageListOrderedItemText) i).text = linked(((TL_iv.TL_pageListOrderedItemText) i).text);
                    } else if (i instanceof TL_iv.TL_pageListOrderedItemBlocks) {
                        link(((TL_iv.TL_pageListOrderedItemBlocks) i).blocks);
                    }
                }
            } else if (b instanceof TL_iv.pageBlockTable) {
                TL_iv.pageBlockTable t = (TL_iv.pageBlockTable) b;
                t.title = linked(t.title);
                for (TL_iv.pageTableRow row : t.rows) {
                    for (TL_iv.pageTableCell cell : row.cells) {
                        cell.text = linked(cell.text);
                    }
                }
            }
        }
    }

    private static TL_iv.RichText linked(TL_iv.RichText t) {
        if (t instanceof TL_iv.textPlain) {
            String s = ((TL_iv.textPlain) t).text;
            ArrayList<TLRPC.MessageEntity> found = new ArrayList<>();
            SpiderEntities.complete(s, found);
            if (found.isEmpty()) {
                return t;
            }
            TL_iv.textConcat all = new TL_iv.textConcat();
            int at = 0;
            for (TLRPC.MessageEntity e : found) {
                TL_iv.RichText link = e instanceof TLRPC.TL_messageEntityUrl ? new TL_iv.textAutoUrl() : e instanceof TLRPC.TL_messageEntityEmail ? new TL_iv.textAutoEmail()
                        : e instanceof TLRPC.TL_messageEntityMention ? new TL_iv.textMention() : e instanceof TLRPC.TL_messageEntityHashtag ? new TL_iv.textHashtag() : null;
                if (link == null || e.offset < at) {
                    continue;
                }
                if (e.offset > at) {
                    all.texts.add(plain(s.substring(at, e.offset)));
                }
                at = e.offset + e.length;
                link.text = plain(s.substring(e.offset, at));
                all.texts.add(link);
            }
            if (at < s.length()) {
                all.texts.add(plain(s.substring(at)));
            }
            return all;
        }
        if (t instanceof TL_iv.textConcat) {
            for (int i = 0; i < t.texts.size(); i++) {
                t.texts.set(i, linked(t.texts.get(i)));
            }
        } else if (t instanceof TL_iv.textBold || t instanceof TL_iv.textItalic || t instanceof TL_iv.textUnderline || t instanceof TL_iv.textStrike
                || t instanceof TL_iv.textMarked || t instanceof TL_iv.textSpoiler || t instanceof TL_iv.textSubscript || t instanceof TL_iv.textSuperscript) {
            t.text = linked(t.text);
        }
        return t; // the others are links already, or code
    }

    private static TL_iv.RichText plain(String text) {
        TL_iv.textPlain t = new TL_iv.textPlain();
        t.text = text;
        return t;
    }

    /** What travels of a message that is being sent, null if it cannot be encrypted. */
    static TL_iv.RichMessage of(TL_iv.TL_inputRichMessage request) {
        if (request == null || !fits(request.blocks)) {
            return null;
        }
        TL_iv.RichMessage m = new TL_iv.RichMessage();
        m.rtl = request.rtl;
        m.blocks.addAll(request.blocks);
        return m;
    }

    /** Whether so much fits into one encrypted message of this chat, together with what it quotes (or null). */
    static boolean isShort(int account, long dialogId, ArrayList<TL_iv.PageBlock> blocks, SpiderExtras.Quote quote) {
        try {
            TL_iv.RichMessage m = new TL_iv.RichMessage();
            m.blocks = blocks;
            return !fits(m) || Spidergram.fitsMessage(account, dialogId, m, quote);
        } catch (Throwable e) {
            FileLog.e(e);
            return true; // sending it will tell
        }
    }

    /** Another message with the same blocks: ticks of its lists are its own. Null if it is not one of those. */
    static TL_iv.RichMessage copy(TL_iv.RichMessage m) {
        return fits(m) ? unpack(pack(m)) : null;
    }

    // ---- bytes ----------------------------------------------------------------------------------------

    static byte[] pack(TL_iv.RichMessage m) {
        SerializedData out = new SerializedData();
        try {
            m.serializeToStream(out);
            return out.toByteArray();
        } finally {
            out.cleanup();
        }
    }

    /** Null if there is something in it that this build does not know, or that does not belong there: the words are shown then. */
    static TL_iv.RichMessage unpack(byte[] bytes) {
        SerializedData in = new SerializedData(bytes);
        try {
            TL_iv.RichMessage m = TL_iv.RichMessage.TLdeserialize(in, in.readInt32(true), true);
            if (!fits(m)) {
                return null;
            }
            m.part = false; // there is no rest to load
            m.photos.clear();
            m.documents.clear();
            number(m.blocks);
            return m;
        } catch (Throwable e) {
            FileLog.e(e);
            return null;
        } finally {
            in.cleanup();
        }
    }

    // ---- showing --------------------------------------------------------------------------------------

    /** Makes a formatted message of a decrypted one (rich = null: an ordinary one), the way Telegram's own look: they have no other text. */
    static void show(TLRPC.Message message, TL_iv.RichMessage rich) {
        message.rich_message = rich;
        message.flags2 = TLObject.setFlag(message.flags2, TLObject.FLAG_13, rich != null);
        if (rich != null) {
            message.message = "";
            message.entities = new ArrayList<>();
            message.flags &= ~TLRPC.MESSAGE_FLAG_HAS_ENTITIES;
        }
    }

    /** A formatted message becomes an ordinary one: its words. */
    static void toWords(TLRPC.Message message) {
        if (message.rich_message == null) {
            return;
        }
        TLRPC.Message words = asText(message);
        show(message, null);
        message.message = words.message;
        message.entities = words.entities;
        if (!message.entities.isEmpty()) {
            message.flags |= TLRPC.MESSAGE_FLAG_HAS_ENTITIES;
        }
    }

    /** The words of a formatted message, null for any other. */
    static String textOf(TLRPC.Message message) {
        return message == null || message.rich_message == null ? null : words(message.rich_message.blocks, null);
    }

    /** The same message as an ordinary text: who is named in it, what links are there. */
    static TLRPC.Message asText(TLRPC.Message message) {
        if (message.rich_message == null) {
            return message;
        }
        TLRPC.TL_message m = new TLRPC.TL_message();
        m.id = message.id;
        m.message = words(message.rich_message.blocks, m.entities);
        SpiderEntities.complete(m.message, m.entities);
        return m;
    }

    /** Where a formatted message leads, wherever in it that is. */
    public static ArrayList<String> linksOf(TLRPC.Message message) {
        ArrayList<String> links = new ArrayList<>();
        if (message == null || message.rich_message == null) {
            return links;
        }
        TLRPC.Message m = asText(message);
        for (TLRPC.MessageEntity e : m.entities) {
            if (e instanceof TLRPC.TL_messageEntityTextUrl) {
                links.add(e.url);
            } else if (e instanceof TLRPC.TL_messageEntityUrl) {
                links.add(m.message.substring(e.offset, e.offset + e.length));
            } else if (e instanceof TLRPC.TL_messageEntityEmail) {
                links.add("mailto:" + m.message.substring(e.offset, e.offset + e.length));
            }
        }
        return links;
    }

    // ---- the editor -----------------------------------------------------------------------------------

    /**
     * What is written in this chat's editor is encrypted (or will be, once the key comes). The editor is open to
     * everybody there, whatever Telegram offers in this country and to this account: the server does not learn that a
     * message is formatted. And it is for text alone.
     */
    public static boolean isOurs(BaseFragment fragment) {
        return SpiderGuard.on(fragment);
    }

    /** The same for a message that is being edited (or null): the edit is encrypted if the message was, whatever the lock says now. */
    public static boolean isOurs(BaseFragment fragment, MessageObject edited) {
        return isOurs(fragment) || edited != null && SpiderPremium.isSealed(edited);
    }

    /** Whether this chat has the editor. */
    public static boolean available(int account, BaseFragment fragment) {
        return isOurs(fragment) || MessagesController.getInstance(account).richEditorAvailable();
    }

    /** Whether what is made in it can be sent as it is. */
    public static boolean premium(int account, BaseFragment fragment) {
        return isOurs(fragment) || UserConfig.getInstance(account).isPremium();
    }

    /** Send is pressed in the editor. True if this does not go: the person is told why, and what is written stays where it is. */
    public static boolean stops(BaseFragment fragment, MessageObject edited, ArrayList<TL_iv.PageBlock> blocks) {
        if (blocks == null || blocks.isEmpty() || !(fragment instanceof ChatActivity) || !isOurs(fragment, edited)) {
            return false;
        }
        boolean fits = fits(blocks);
        if (fits && isShort(fragment.getCurrentAccount(), ((ChatActivity) fragment).getDialogId(), blocks, quoteOf((ChatActivity) fragment, edited))) {
            return false;
        }
        Spidergram.notifyBlocked(fits ? "too_long" : "rich");
        return true;
    }

    /** What the message answers with a quote: it goes inside the same letter. */
    private static SpiderExtras.Quote quoteOf(ChatActivity chat, MessageObject edited) {
        if (edited != null) {
            return edited.messageOwner == null ? null : SpiderExtras.quoteOf(edited.messageOwner.reply_to);
        }
        ChatActivity.ReplyQuote quote = chat.getReplyQuote();
        return quote == null ? null : SpiderExtras.quoteOf(chat.getSendMessagesHelper().createReplyInput(null, 0, 0, quote));
    }

    // ---- words ----------------------------------------------------------------------------------------

    /** The blocks as an ordinary text; its formatting is added to entities (null: not wanted). */
    static String words(ArrayList<TL_iv.PageBlock> blocks, ArrayList<TLRPC.MessageEntity> entities) {
        Words w = new Words(entities);
        w.blocks(blocks, "");
        return w.out.toString();
    }

    private static final class Words {
        private static final String STEP = "    ";

        final StringBuilder out = new StringBuilder();
        private final ArrayList<TLRPC.MessageEntity> entities;
        /** The mark of a list item whose first line has not been begun yet. */
        private String mark = "";
        private boolean quoted;

        Words(ArrayList<TLRPC.MessageEntity> entities) {
            this.entities = entities;
        }

        /** Begins a line; returns where its text starts. */
        private int line(String indent) {
            if (out.length() > 0) {
                out.append('\n');
            }
            out.append(indent).append(mark);
            mark = "";
            return out.length();
        }

        void blocks(ArrayList<TL_iv.PageBlock> list, String indent) {
            for (TL_iv.PageBlock b : list) {
                block(b, indent);
            }
        }

        private void block(TL_iv.PageBlock b, String indent) {
            if (b instanceof TL_iv.pageBlockGroup) {
                blocks(((TL_iv.pageBlockGroup) b).blocks, indent);
            } else if (b instanceof TL_iv.pageBlockAnchor) {
                return;
            } else if (b instanceof TL_iv.pageBlockDivider) {
                line(indent);
                out.append("———");
            } else if (b instanceof TL_iv.pageBlockMath) {
                int from = line(indent);
                out.append(((TL_iv.pageBlockMath) b).source);
                add(new TLRPC.TL_messageEntityCode(), from);
            } else if (b instanceof TL_iv.pageBlockPreformatted) {
                int from = line(indent);
                text(b.text);
                if (quoted) {
                    add(new TLRPC.TL_messageEntityCode(), from);
                } else {
                    TLRPC.TL_messageEntityPre pre = new TLRPC.TL_messageEntityPre();
                    pre.language = ((TL_iv.pageBlockPreformatted) b).language == null ? "" : ((TL_iv.pageBlockPreformatted) b).language;
                    add(pre, from);
                }
            } else if (hasText(b)) {
                int from = line(indent);
                text(b.text);
                if (isHeading(b)) {
                    add(new TLRPC.TL_messageEntityBold(), from);
                }
            } else if (b instanceof TL_iv.pageBlockBlockquote || b instanceof TL_iv.pageBlockPullquote || b instanceof TL_iv.pageBlockBlockquoteBlocks) {
                quote(b, indent);
            } else if (b instanceof TL_iv.pageBlockDetails) {
                TL_iv.pageBlockDetails d = (TL_iv.pageBlockDetails) b;
                int from = line(indent);
                text(d.title);
                add(new TLRPC.TL_messageEntityBold(), from);
                blocks(d.blocks, indent);
            } else if (b instanceof TL_iv.pageBlockList) {
                for (TL_iv.PageListItem i : ((TL_iv.pageBlockList) b).items) {
                    item(indent, i.checkbox ? i.checked ? "☑ " : "☐ " : "• ",
                            i instanceof TL_iv.TL_pageListItemText ? ((TL_iv.TL_pageListItemText) i).text : null,
                            i instanceof TL_iv.TL_pageListItemBlocks ? ((TL_iv.TL_pageListItemBlocks) i).blocks : null);
                }
            } else if (b instanceof TL_iv.pageBlockOrderedList) {
                int n = 0;
                for (TL_iv.PageListOrderedItem i : ((TL_iv.pageBlockOrderedList) b).items) {
                    n++;
                    String num = TextUtils.isEmpty(i.num) ? String.valueOf(n) : i.num;
                    item(indent, num + (num.endsWith(".") ? " " : ". ") + (i.checkbox ? i.checked ? "☑ " : "☐ " : ""),
                            i instanceof TL_iv.TL_pageListOrderedItemText ? ((TL_iv.TL_pageListOrderedItemText) i).text : null,
                            i instanceof TL_iv.TL_pageListOrderedItemBlocks ? ((TL_iv.TL_pageListOrderedItemBlocks) i).blocks : null);
                }
            } else if (b instanceof TL_iv.pageBlockTable) {
                TL_iv.pageBlockTable t = (TL_iv.pageBlockTable) b;
                if (length(t.title) > 0) {
                    int from = line(indent);
                    text(t.title);
                    add(new TLRPC.TL_messageEntityBold(), from);
                }
                for (TL_iv.pageTableRow row : t.rows) {
                    line(indent);
                    for (int i = 0; i < row.cells.size(); i++) {
                        if (i > 0) {
                            out.append(" | ");
                        }
                        int from = out.length();
                        text(row.cells.get(i).text);
                        if (row.cells.get(i).header) {
                            add(new TLRPC.TL_messageEntityBold(), from);
                        }
                    }
                }
            } else if (b instanceof TL_iv.pageBlockButtonRow) {
                for (TL_keyboard.PageButton button : ((TL_iv.pageBlockButtonRow) b).buttons) {
                    button(line(indent), button.text, button.type);
                }
            }
        }

        private void item(String indent, String sign, TL_iv.RichText text, ArrayList<TL_iv.PageBlock> blocks) {
            mark += sign; // of a list that begins another list's item: both on one line
            if (blocks == null) {
                line(indent);
                text(text);
                return;
            }
            boolean first = true;
            for (TL_iv.PageBlock b : blocks) {
                block(b, first ? indent : indent + STEP);
                first = false;
            }
            if (!mark.isEmpty()) {
                line(indent); // nothing in it
            }
        }

        private void quote(TL_iv.PageBlock b, String indent) {
            boolean outer = !quoted;
            quoted = true;
            int from = out.length() + (out.length() > 0 ? 1 : 0);
            TL_iv.RichText caption;
            boolean collapsed = false;
            if (b instanceof TL_iv.pageBlockBlockquoteBlocks) {
                blocks(((TL_iv.pageBlockBlockquoteBlocks) b).blocks, indent);
                caption = ((TL_iv.pageBlockBlockquoteBlocks) b).caption;
                collapsed = ((TL_iv.pageBlockBlockquoteBlocks) b).collapsed;
            } else {
                line(indent);
                text(b.text);
                caption = b instanceof TL_iv.pageBlockBlockquote ? ((TL_iv.pageBlockBlockquote) b).caption : ((TL_iv.pageBlockPullquote) b).caption;
                collapsed = b instanceof TL_iv.pageBlockBlockquote && ((TL_iv.pageBlockBlockquote) b).collapsed;
            }
            if (length(caption) > 0) {
                line(indent);
                out.append("— ");
                text(caption);
            }
            if (outer) { // quotes in quotes are not marked: the formatting of ordinary messages does not know them
                quoted = false;
                TLRPC.TL_messageEntityBlockquote q = new TLRPC.TL_messageEntityBlockquote();
                q.collapsed = collapsed;
                add(q, from);
            }
        }

        private static int length(TL_iv.RichText t) {
            Words w = new Words(null);
            w.text(t);
            return w.out.length();
        }

        private void button(int from, TL_iv.RichText text, TL_keyboard.InlineButtonType type) {
            text(text);
            if (type instanceof TL_keyboard.TL_inlineButtonTypeUrl) {
                link(((TL_keyboard.TL_inlineButtonTypeUrl) type).url, from);
            } else if (type instanceof TL_keyboard.TL_inlineButtonTypeCopy) {
                out.append(": ");
                int copied = out.length();
                out.append(((TL_keyboard.TL_inlineButtonTypeCopy) type).copy_text);
                add(new TLRPC.TL_messageEntityCode(), copied);
            } else if (type instanceof TL_keyboard.TL_inlineButtonTypeUserProfile) {
                person(((TL_keyboard.TL_inlineButtonTypeUserProfile) type).user_id, from);
            }
        }

        private void link(String url, int from) {
            if (!TextUtils.isEmpty(url)) {
                TLRPC.TL_messageEntityTextUrl e = new TLRPC.TL_messageEntityTextUrl();
                e.url = url;
                add(e, from);
            }
        }

        private void person(long userId, int from) {
            TLRPC.TL_messageEntityMentionName e = new TLRPC.TL_messageEntityMentionName();
            e.user_id = userId;
            add(e, from);
        }

        private void text(TL_iv.RichText t) {
            if (t == null) {
                return;
            }
            int from = out.length();
            if (t instanceof TL_iv.textPlain) {
                if (((TL_iv.textPlain) t).text != null) {
                    out.append(((TL_iv.textPlain) t).text);
                }
                return;
            } else if (t instanceof TL_iv.textMath) {
                if (((TL_iv.textMath) t).source != null) {
                    out.append(((TL_iv.textMath) t).source);
                    add(new TLRPC.TL_messageEntityCode(), from);
                }
                return;
            } else if (t instanceof TL_iv.textCustomEmoji) {
                TL_iv.textCustomEmoji emoji = (TL_iv.textCustomEmoji) t;
                out.append(TextUtils.isEmpty(emoji.alt) ? "\uD83D\uDE00" : emoji.alt);
                TLRPC.TL_messageEntityCustomEmoji e = new TLRPC.TL_messageEntityCustomEmoji();
                e.document_id = emoji.document_id;
                add(e, from);
                return;
            } else if (t instanceof TL_iv.textButton) {
                button(from, t.text, ((TL_iv.textButton) t).type);
                return;
            } else if (t instanceof TL_iv.textDiff) {
                text(length(((TL_iv.textDiff) t).text) == 0 ? ((TL_iv.textDiff) t).old_text : ((TL_iv.textDiff) t).text);
                return;
            }
            for (TL_iv.RichText child : t.texts) {
                text(child);
            }
            text(t.text);
            if (t instanceof TL_iv.textBold) {
                add(new TLRPC.TL_messageEntityBold(), from);
            } else if (t instanceof TL_iv.textItalic) {
                add(new TLRPC.TL_messageEntityItalic(), from);
            } else if (t instanceof TL_iv.textUnderline) {
                add(new TLRPC.TL_messageEntityUnderline(), from);
            } else if (t instanceof TL_iv.textStrike) {
                add(new TLRPC.TL_messageEntityStrike(), from);
            } else if (t instanceof TL_iv.textFixed) {
                add(new TLRPC.TL_messageEntityCode(), from);
            } else if (t instanceof TL_iv.textSpoiler) {
                add(new TLRPC.TL_messageEntitySpoiler(), from);
            } else if (t instanceof TL_iv.textUrl) {
                link(t.url, from);
            } else if (t instanceof TL_iv.textMentionName) {
                person(((TL_iv.textMentionName) t).user_id, from);
            }
        }

        private void add(TLRPC.MessageEntity e, int from) {
            if (entities == null || out.length() <= from) {
                return;
            }
            e.offset = from;
            e.length = out.length() - from;
            entities.add(e);
        }
    }
}
