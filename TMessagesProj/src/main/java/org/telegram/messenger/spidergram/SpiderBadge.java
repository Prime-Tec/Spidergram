/*
 * Spidergram: end-to-end encryption for chosen Telegram group chats.
 * Licensed under GNU GPL v. 2 or later, like the rest of this source tree.
 */

package org.telegram.messenger.spidergram;

import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.drawable.Drawable;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.style.ReplacementSpan;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.Emoji;

/**
 * The little grey lock after the name of a chat with encryption, in the chat list and in the header
 * of the chat. It has the colour and about the size of the crossed-out bell of a muted chat.
 */
public final class SpiderBadge {

    private static final float WIDTH = 8.4f;
    private static final float HEIGHT = 11.2f;
    private static final float GAP = 5f;

    private SpiderBadge() {
    }

    /** Chat list: the messages of this chat are encrypted (in a forum, at least in some topics). */
    public static boolean shows(int account, long dialogId) {
        return Spidergram.isSupportedDialog(account, dialogId) && SpiderKeys.hasKeys(account, dialogId);
    }

    /** Header: what is written here, in this topic, is encrypted. */
    public static boolean shows(int account, long dialogId, long topicId) {
        return Spidergram.isSupportedDialog(account, dialogId) && Spidergram.isEncrypted(account, dialogId, topicId);
    }

    /** A reaction from the app's own emoji: without Telegram its picture may not be on the phone. */
    public static Drawable emoji(String code) {
        if (code == null) {
            return null;
        }
        Drawable d = Emoji.getEmojiDrawable(Emoji.fixEmoji(code));
        return d != null ? d : Emoji.getEmojiDrawable(code);
    }

    private static float dp(float v) {
        return AndroidUtilities.dpf2(v);
    }

    /** Draws the lock with its left bottom corner at (left, bottom). */
    private static void drawLock(Canvas canvas, Paint paint, Path path, RectF rect, float left, float bottom) {
        float bodyWidth = dp(WIDTH);
        float bodyHeight = dp(6.6f);
        paint.setStyle(Paint.Style.FILL);
        rect.set(left, bottom - bodyHeight, left + bodyWidth, bottom);
        canvas.drawRoundRect(rect, dp(1.5f), dp(1.5f), paint);

        float r = dp(2.5f);
        float cx = left + bodyWidth / 2f;
        float stroke = dp(1.25f);
        float arcCenterY = bottom - dp(HEIGHT) + r + stroke / 2f;
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(stroke);
        path.reset();
        path.moveTo(cx - r, bottom - bodyHeight + dp(0.3f));
        path.lineTo(cx - r, arcCenterY);
        rect.set(cx - r, arcCenterY - r, cx + r, arcCenterY + r);
        path.arcTo(rect, 180, 180, false);
        path.lineTo(cx + r, bottom - bodyHeight + dp(0.3f));
        canvas.drawPath(path, paint);
        paint.setStyle(Paint.Style.FILL);
    }

    // ---- chat list ------------------------------------------------------------------------------------

    /** The room the lock needs after a name. */
    public static int width() {
        return (int) Math.ceil(dp(GAP + WIDTH));
    }

    /** The name with the lock behind it. */
    public static CharSequence after(CharSequence name, int color) {
        SpannableStringBuilder sb = new SpannableStringBuilder(name);
        int at = sb.length();
        sb.append("⁠"); // a word joiner: the lock stays on the line of the name
        sb.setSpan(new Span(color), at, at + 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        return sb;
    }

    private static int visibleColor(int color) {
        return (color >>> 24) < 0x80 ? (color | 0xFF000000) : color;
    }

    private static final class Span extends ReplacementSpan {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path path = new Path();
        private final RectF rect = new RectF();

        Span(int color) {
            paint.setColor(visibleColor(color));
        }

        @Override
        public int getSize(Paint p, CharSequence text, int start, int end, Paint.FontMetricsInt fm) {
            return width();
        }

        @Override
        public void draw(Canvas canvas, CharSequence text, int start, int end, float x, int top, int y, int bottom, Paint p) {
            drawLock(canvas, paint, path, rect, x + dp(GAP), y - dp(0.2f));
        }
    }

    // ---- header -------------------------------------------------------------------------------------------

    /** The lock, followed by the icon that was there before (the bell of a muted chat), if any. */
    public static final class Icon extends Drawable {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path path = new Path();
        private final RectF rect = new RectF();
        private final Drawable next;

        public Icon(Drawable next, int color) {
            this.next = next;
            paint.setColor(visibleColor(color));
        }

        /** For screen readers: the chat is muted too. */
        public boolean hasNext() {
            return next != null;
        }

        public static String description() {
            return SpiderStrings.LOCK_DESC_ON;
        }

        @Override
        public void draw(Canvas canvas) {
            Rect b = getBounds();
            float scale = getIntrinsicHeight() == 0 ? 1f : b.height() / (float) getIntrinsicHeight();
            canvas.save();
            canvas.translate(b.left, b.top);
            canvas.scale(scale, scale);
            drawLock(canvas, paint, path, rect, dp(1), getIntrinsicHeight() / 2f + dp(HEIGHT / 2f - 0.4f));
            if (next != null) {
                int x = (int) dp(WIDTH + 1 + 3);
                int y = (getIntrinsicHeight() - next.getIntrinsicHeight()) / 2;
                next.setBounds(x, y, x + next.getIntrinsicWidth(), y + next.getIntrinsicHeight());
                next.draw(canvas);
            }
            canvas.restore();
        }

        @Override
        public void setAlpha(int alpha) {
            paint.setAlpha(alpha);
            if (next != null) {
                next.setAlpha(alpha);
            }
        }

        @Override
        public void setColorFilter(ColorFilter colorFilter) {
            paint.setColorFilter(colorFilter);
        }

        @Override
        public int getOpacity() {
            return PixelFormat.TRANSLUCENT;
        }

        @Override
        public int getIntrinsicWidth() {
            return (int) Math.ceil(dp(WIDTH + 2)) + (next == null ? 0 : (int) dp(2) + next.getIntrinsicWidth());
        }

        @Override
        public int getIntrinsicHeight() {
            return Math.max((int) dp(14), next == null ? 0 : next.getIntrinsicHeight());
        }
    }
}
