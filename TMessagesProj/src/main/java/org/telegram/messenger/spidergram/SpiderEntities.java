/*
 * Spidergram: end-to-end encryption for chosen Telegram group chats.
 * Licensed under GNU GPL v. 2 or later, like the rest of this source tree.
 */

package org.telegram.messenger.spidergram;

import org.telegram.tgnet.TLRPC;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

/**
 * Links, @mentions and #hashtags of decrypted messages. In an ordinary message Telegram's servers
 * find them and mark them in the formatting; they cannot read an encrypted one, so the phone that
 * decrypts it does the same.
 *
 * Runs on the threads that read messages, on text somebody else wrote, so it is one pass over the
 * text without regular expressions (which can be made to run for minutes).
 */
final class SpiderEntities {

    private static final int MAX_TEXT = 16_384;
    private static final int MAX_FOUND = 100;
    private static final int MAX_URL = 2048;

    private static final String[] SCHEMES = {"https://", "http://", "tg://", "ftp://", "ton://", "tonsite://"};

    /** Top-level domains that make a word with a dot a link even without http://. */
    private static final Set<String> TLDS = new HashSet<>(Arrays.asList((
            "com org net info biz ru su by ua kz uz kg tj tm am az ge md lv lt ee io me dev app ai gg tv cc co uk de fr it es pt pl eu us ca cn jp kr "
                    + "br tr fi se no dk nl be ch at cz sk hu ro bg gr rs hr si il ir ae vn th my sg hk tw au nz za mx ar cl pe pro xyz online site store shop "
                    + "club top tech cloud space website live news blog wiki link page art games game media studio team world zone today network digital "
                    + "systems ly sh so to la fm st im is ws li nu gl tk ml ga cf gq edu gov mil int name mobi travel asia moscow email chat fun best life "
                    + "academy agency center company design education events finance group guru house international solutions support tools training video "
                    + "works codes software photos gallery health school science social market money one ink icu vip work bar cafe band party quest sale "
                    + "рф рус онлайн сайт москва орг com.ru бел укр қаз").split(" ")));

    private SpiderEntities() {
    }

    /** Adds what the servers would have found to the formatting the sender made (sorted by place, as Telegram sends it). */
    static void complete(String text, ArrayList<TLRPC.MessageEntity> entities) {
        if (text == null || entities == null || text.length() < 3 || text.length() > MAX_TEXT) {
            return;
        }
        int n = text.length();
        boolean candidates = false;
        for (int i = 0; i < n && !candidates; i++) {
            char c = text.charAt(i);
            candidates = c == '@' || c == '#' || c == '.' || c == ':';
        }
        if (!candidates) {
            return;
        }
        boolean[] taken = null;
        for (TLRPC.MessageEntity e : entities) {
            if (isOwn(e)) {
                if (taken == null) {
                    taken = new boolean[n];
                }
                Arrays.fill(taken, Math.max(0, e.offset), Math.min(n, Math.max(0, e.offset) + Math.max(0, e.length)), true);
            }
        }
        int found = 0;
        int at = 0;
        while (at < n && found < MAX_FOUND) {
            while (at < n && isGap(text.charAt(at))) {
                at++;
            }
            int end = at;
            while (end < n && !isGap(text.charAt(end))) {
                end++;
            }
            if (end > at) {
                found += word(text, at, end, taken, entities);
            }
            at = end;
        }
        if (found > 0) {
            Collections.sort(entities, (a, b) -> a.offset != b.offset ? Integer.compare(a.offset, b.offset) : Integer.compare(b.length, a.length));
        }
    }

    /** Formatting that already says what this piece of text is. */
    private static boolean isOwn(TLRPC.MessageEntity e) {
        return e instanceof TLRPC.TL_messageEntityUrl || e instanceof TLRPC.TL_messageEntityTextUrl || e instanceof TLRPC.TL_messageEntityEmail
                || e instanceof TLRPC.TL_messageEntityMention || e instanceof TLRPC.TL_messageEntityMentionName || e instanceof TLRPC.TL_messageEntityHashtag
                || e instanceof TLRPC.TL_messageEntityCashtag || e instanceof TLRPC.TL_messageEntityBotCommand || e instanceof TLRPC.TL_messageEntityPhone
                || e instanceof TLRPC.TL_messageEntityCode || e instanceof TLRPC.TL_messageEntityPre || e instanceof TLRPC.TL_messageEntityCustomEmoji;
    }

    private static boolean isGap(char c) {
        return c <= ' ' || Character.isWhitespace(c) || c == ' ' || c == '<' || c == '>' || c == '"' || c == '«' || c == '»' || c == '“' || c == '”' || c == '„' || c == '|' || c == '─';
    }

    private static boolean isWordChar(char c) {
        return c == '_' || Character.isLetterOrDigit(c);
    }

    private static boolean isLatin(char c) {
        return c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z';
    }

    private static boolean isDigit(char c) {
        return c >= '0' && c <= '9';
    }

    /** One piece of text without spaces. */
    private static int word(String text, int from, int to, boolean[] taken, ArrayList<TLRPC.MessageEntity> out) {
        int start = from;
        while (start < to && "([{'`*~,;!?-–—…:\\".indexOf(text.charAt(start)) >= 0) {
            start++;
        }
        int end = to;
        while (end > start) {
            char c = text.charAt(end - 1);
            if (".,;:!?'`*~…\\".indexOf(c) >= 0) {
                end--;
            } else if (c == ')' && count(text, start, end, '(') < count(text, start, end, ')') || c == ']' && count(text, start, end, '[') < count(text, start, end, ']')
                    || c == '}' && count(text, start, end, '{') < count(text, start, end, '}')) {
                end--;
            } else {
                break;
            }
        }
        if (end - start < 3) {
            return tags(text, from, to, taken, out);
        }
        if (end - start <= MAX_URL && free(taken, start, end)) {
            // A scheme may follow other characters ("ссылка:https://...").
            for (String scheme : SCHEMES) {
                int p = indexOfIgnoreCase(text, scheme, start, end);
                if (p >= 0 && end - p > scheme.length() + 2) {
                    add(out, new TLRPC.TL_messageEntityUrl(), p, end);
                    return 1;
                }
            }
            int sign = text.indexOf('@', start);
            if (sign > start && sign < end) {
                if (isEmail(text, start, sign, end)) {
                    add(out, new TLRPC.TL_messageEntityEmail(), start, end);
                    return 1;
                }
            } else if (text.charAt(start) != '@' && text.charAt(start) != '#' && text.charAt(start) != '/' && isDomain(text, start, hostEnd(text, start, end))) {
                add(out, new TLRPC.TL_messageEntityUrl(), start, end);
                return 1;
            }
        }
        return tags(text, from, to, taken, out);
    }

    /** @names and #tags anywhere in the piece, unless they stick to a word. */
    private static int tags(String text, int from, int to, boolean[] taken, ArrayList<TLRPC.MessageEntity> out) {
        int found = 0;
        for (int i = from; i < to; i++) {
            char c = text.charAt(i);
            if (c != '@' && c != '#' || i > 0 && (isWordChar(text.charAt(i - 1)) || text.charAt(i - 1) == c || text.charAt(i - 1) == '/')) {
                continue;
            }
            int end = i + 1;
            if (c == '@') {
                while (end < to && (isLatin(text.charAt(end)) || isDigit(text.charAt(end)) || text.charAt(end) == '_')) {
                    end++;
                }
                int length = end - i - 1;
                if (length < 4 || length > 32 || !isLatin(text.charAt(i + 1)) || end < to && isWordChar(text.charAt(end)) || !free(taken, i, end)) {
                    continue;
                }
                add(out, new TLRPC.TL_messageEntityMention(), i, end);
            } else {
                boolean letter = false;
                while (end < to && (isWordChar(text.charAt(end)) || text.charAt(end) == '·')) {
                    letter |= !isDigit(text.charAt(end));
                    end++;
                }
                int length = end - i - 1;
                if (!letter || length < 1 || length > 256 || !free(taken, i, end)) {
                    continue;
                }
                add(out, new TLRPC.TL_messageEntityHashtag(), i, end);
            }
            found++;
            i = end - 1;
        }
        return found;
    }

    private static int count(String text, int from, int to, char c) {
        int n = 0;
        for (int i = from; i < to; i++) {
            if (text.charAt(i) == c) {
                n++;
            }
        }
        return n;
    }

    private static boolean free(boolean[] taken, int from, int to) {
        for (int i = from; taken != null && i < to; i++) {
            if (taken[i]) {
                return false;
            }
        }
        return true;
    }

    private static void add(ArrayList<TLRPC.MessageEntity> out, TLRPC.MessageEntity e, int from, int to) {
        e.offset = from;
        e.length = to - from;
        out.add(e);
    }

    private static int indexOfIgnoreCase(String text, String what, int from, int to) {
        for (int i = from; i + what.length() <= to; i++) {
            if (text.regionMatches(true, i, what, 0, what.length())) {
                return i;
            }
        }
        return -1;
    }

    private static int hostEnd(String text, int from, int to) {
        for (int i = from; i < to; i++) {
            char c = text.charAt(i);
            if (c == '/' || c == '?' || c == '#' || c == ':') {
                return i;
            }
        }
        return to;
    }

    /** letters.digits-and-hyphens.tld */
    private static boolean isDomain(String text, int from, int to) {
        int dot = text.lastIndexOf('.', to - 1);
        if (dot <= from || dot >= to - 1 || to - from > 253 || !TLDS.contains(text.substring(dot + 1, to).toLowerCase(Locale.ROOT))) {
            return false;
        }
        int label = 0;
        boolean letter = false;
        for (int i = from; i < dot; i++) {
            char c = text.charAt(i);
            if (c == '.') {
                if (label == 0) {
                    return false;
                }
                label = 0;
                continue;
            }
            if (c != '-' && !Character.isLetterOrDigit(c) && c != '_') {
                return false;
            }
            letter |= Character.isLetter(c);
            if (++label > 63) {
                return false;
            }
        }
        return label > 0 && (letter || dot - from >= 2);
    }

    private static boolean isEmail(String text, int from, int sign, int to) {
        if (sign - from > 64 || text.indexOf('@', sign + 1) >= 0 && text.indexOf('@', sign + 1) < to) {
            return false;
        }
        for (int i = from; i < sign; i++) {
            char c = text.charAt(i);
            if (!isLatin(c) && !isDigit(c) && "._-+".indexOf(c) < 0) {
                return false;
            }
        }
        return isDomain(text, sign + 1, to);
    }
}
