package org.telegram.messenger.spidergram;

import org.telegram.tgnet.tl.TL_iv;
import org.telegram.tgnet.tl.TL_keyboard;

import java.util.ArrayList;
import java.util.Arrays;

/** Test build only: makes a formatted message with everything that an encrypted chat can carry. */
final class SpiderE2ERich {

    static TL_iv.RichText t(String s) {
        TL_iv.textPlain t = new TL_iv.textPlain();
        t.text = s;
        return t;
    }

    static TL_iv.RichText all(TL_iv.RichText... parts) {
        TL_iv.textConcat t = new TL_iv.textConcat();
        t.texts.addAll(Arrays.asList(parts));
        return t;
    }

    static <T extends TL_iv.RichText> T in(T wrapper, TL_iv.RichText child) {
        wrapper.text = child;
        return wrapper;
    }

    static TL_iv.RichText url(String text, String url) {
        TL_iv.textUrl t = in(new TL_iv.textUrl(), t(text));
        t.url = url;
        return t;
    }

    static <T extends TL_iv.PageBlock> T b(T block, TL_iv.RichText text) {
        block.text = text;
        return block;
    }

    static TL_iv.PageBlock p(String s) {
        return b(new TL_iv.pageBlockParagraph(), t(s));
    }

    static ArrayList<TL_iv.PageBlock> blocks(TL_iv.PageBlock... list) {
        return new ArrayList<>(Arrays.asList(list));
    }

    static TL_iv.PageListItem item(TL_iv.RichText text) {
        TL_iv.TL_pageListItemText i = new TL_iv.TL_pageListItemText();
        i.text = text;
        return i;
    }

    static TL_iv.PageListItem box(String s, boolean checked) {
        TL_iv.PageListItem i = item(t(s));
        i.checkbox = true;
        i.checked = checked;
        return i;
    }

    static TL_iv.PageListItem item(TL_iv.PageBlock... list) {
        TL_iv.TL_pageListItemBlocks i = new TL_iv.TL_pageListItemBlocks();
        i.blocks.addAll(Arrays.asList(list));
        return i;
    }

    static TL_iv.pageBlockList list(TL_iv.PageListItem... items) {
        TL_iv.pageBlockList l = new TL_iv.pageBlockList();
        l.items.addAll(Arrays.asList(items));
        return l;
    }

    static TL_iv.PageListOrderedItem numbered(String num, String s) {
        TL_iv.TL_pageListOrderedItemText i = new TL_iv.TL_pageListOrderedItemText();
        i.num = num;
        i.text = t(s);
        return i;
    }

    static TL_iv.PageListOrderedItem numbered(String num, TL_iv.PageBlock... list) {
        TL_iv.TL_pageListOrderedItemBlocks i = new TL_iv.TL_pageListOrderedItemBlocks();
        i.num = num;
        i.blocks.addAll(Arrays.asList(list));
        return i;
    }

    static TL_iv.pageBlockOrderedList numbers(TL_iv.PageListOrderedItem... items) {
        TL_iv.pageBlockOrderedList l = new TL_iv.pageBlockOrderedList();
        l.items.addAll(Arrays.asList(items));
        return l;
    }

    static TL_iv.pageBlockTable table(String title, String[]... rows) {
        TL_iv.pageBlockTable table = new TL_iv.pageBlockTable();
        table.bordered = true;
        table.title = title == null ? new TL_iv.textEmpty() : t(title);
        for (int i = 0; i < rows.length; i++) {
            TL_iv.pageTableRow row = new TL_iv.pageTableRow();
            for (String s : rows[i]) {
                TL_iv.pageTableCell c = new TL_iv.pageTableCell();
                c.header = i == 0;
                if (s != null) {
                    c.text = t(s);
                    c.flags |= 128;
                }
                row.cells.add(c);
            }
            table.rows.add(row);
        }
        return table;
    }

    static TL_iv.pageBlockBlockquoteBlocks quote(String caption, TL_iv.PageBlock... list) {
        TL_iv.pageBlockBlockquoteBlocks q = new TL_iv.pageBlockBlockquoteBlocks();
        q.blocks.addAll(Arrays.asList(list));
        q.caption = caption == null ? new TL_iv.textEmpty() : t(caption);
        return q;
    }

    static TL_iv.pageBlockDetails toggle(String title, TL_iv.PageBlock... list) {
        TL_iv.pageBlockDetails d = new TL_iv.pageBlockDetails();
        d.title = t(title);
        d.blocks.addAll(Arrays.asList(list));
        return d;
    }

    static TL_iv.pageBlockPreformatted code(String language, String s) {
        TL_iv.pageBlockPreformatted c = b(new TL_iv.pageBlockPreformatted(), t(s));
        c.language = language;
        return c;
    }

    static TL_iv.pageBlockMath math(String s) {
        TL_iv.pageBlockMath m = new TL_iv.pageBlockMath();
        m.source = s;
        return m;
    }

    static TL_keyboard.PageButton button(String s, TL_keyboard.InlineButtonType type) {
        TL_keyboard.PageButton x = new TL_keyboard.PageButton();
        x.text = t(s);
        x.type = type;
        return x;
    }

    static TL_iv.pageBlockButtonRow buttons(TL_keyboard.PageButton... list) {
        TL_iv.pageBlockButtonRow row = new TL_iv.pageBlockButtonRow();
        row.buttons.addAll(Arrays.asList(list));
        return row;
    }

    static TL_keyboard.InlineButtonType opens(String url) {
        TL_keyboard.TL_inlineButtonTypeUrl x = new TL_keyboard.TL_inlineButtonTypeUrl();
        x.url = url;
        return x;
    }

    static TL_keyboard.InlineButtonType copies(String s) {
        TL_keyboard.TL_inlineButtonTypeCopy x = new TL_keyboard.TL_inlineButtonTypeCopy();
        x.copy_text = s;
        return x;
    }

    static TL_keyboard.InlineButtonType shows(long user) {
        TL_keyboard.TL_inlineButtonTypeUserProfile x = new TL_keyboard.TL_inlineButtonTypeUserProfile();
        x.user_id = user;
        return x;
    }

    /** Everything a person can put into a message without files. */
    static ArrayList<TL_iv.PageBlock> everything() {
        TL_iv.textMath formula = new TL_iv.textMath();
        formula.source = "E=mc^2";
        TL_iv.textCustomEmoji emoji = new TL_iv.textCustomEmoji();
        emoji.document_id = 5555;
        emoji.alt = "🔥";
        TL_iv.textMentionName person = in(new TL_iv.textMentionName(), t("Тимофей"));
        person.user_id = SpiderE2E.PEER;
        TL_iv.textDiff diff = new TL_iv.textDiff();
        diff.text = t("стало");
        diff.old_text = t("было");
        TL_iv.pageBlockBlockquoteBlocks folded = quote(null, p("в три строки"), p("две"), quote("внутри", p("цитата в цитате")));
        folded.collapsed = true;
        TL_iv.pageBlockPullquote pull = b(new TL_iv.pageBlockPullquote(), t("Главное"));
        pull.caption = t("автор");
        TL_iv.PageListOrderedItem tick = numbered("3.", "сдать");
        tick.checkbox = true;
        tick.checked = true;
        return blocks(
                b(new TL_iv.pageBlockHeading1(), t("План на неделю")),
                b(new TL_iv.pageBlockParagraph(), all(t("Это "), in(new TL_iv.textBold(), all(t("жирно и "), in(new TL_iv.textItalic(), t("косо")))), t(", "), in(new TL_iv.textUnderline(), t("черта")), t(", "),
                        in(new TL_iv.textStrike(), t("нет")), t(", "), in(new TL_iv.textFixed(), t("код")), t(", "), in(new TL_iv.textSpoiler(), t("тайна")), t(", "), url("сайт", "https://example.org/a"), t(", "),
                        in(new TL_iv.textMarked(), t("цвет")), t(", H"), in(new TL_iv.textSubscript(), t("2")), t("O, "), formula, t(", "), emoji, t(", "), person, t(", "), diff)),
                b(new TL_iv.pageBlockHeading3(), t("Списки")),
                list(item(t("просто")), box("не сделано", false), box("сделано", true), item(p("с блоками"), p("второй абзац"), list(item(t("вложенный"))))),
                numbers(numbered("1.", "первый"), numbered("2.", p("второй"), numbers(numbered("a.", "внутри"))), tick),
                table("Расписание", new String[]{"День", "Пара"}, new String[]{"Пн", "физика"}, new String[]{"Вт", null}),
                folded,
                pull,
                code("java", "int x = 1;\nx++;"),
                math("\\frac{a}{b}"),
                toggle("Ещё", p("спрятано"), new TL_iv.pageBlockDivider(), list(item(t("пункт")))),
                buttons(button("Открыть", opens("https://example.org/b")), button("Код", copies("1234")), button("Он", shows(SpiderE2E.PEER))),
                b(new TL_iv.pageBlockFooter(), t("мелко")));
    }

    static TL_iv.RichMessage message(ArrayList<TL_iv.PageBlock> blocks) {
        TL_iv.RichMessage m = new TL_iv.RichMessage();
        m.blocks = blocks;
        return SpiderRich.unpack(SpiderRich.pack(m));
    }
}
