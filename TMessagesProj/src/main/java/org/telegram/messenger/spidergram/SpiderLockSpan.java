/*
 * Spidergram: end-to-end encryption for chosen Telegram group chats.
 * Licensed under GNU GPL v. 2 or later, like the rest of this source tree.
 */

package org.telegram.messenger.spidergram;

import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.text.style.ReplacementSpan;

/**
 * The small lock in front of the time of an encrypted message, drawn in the time's own colour
 * (grey in bubbles, white on photos). It replaces {@link #PLACEHOLDER}, and takes exactly the width
 * the placeholder has in the same paint, because the chat measures the time text without spans.
 */
public final class SpiderLockSpan extends ReplacementSpan {

    /** An en space and a thin space: room for the lock and a gap before the time. */
    public static final String PLACEHOLDER = "  ";

    private final Path path = new Path();
    private final RectF rect = new RectF();
    private final org.telegram.messenger.MessageObject message;

    public SpiderLockSpan() {
        this(null);
    }

    /**
     * With the message, the lock is drawn hollow for a message known only through the backup
     * channel (a copy shown from the mailbox, or our own message that went only there).
     * It is checked on every draw, so a redraw is enough when that changes.
     */
    public SpiderLockSpan(org.telegram.messenger.MessageObject message) {
        this.message = message;
    }

    private boolean viaRelay() {
        return SpiderRelay.viaRelay(message);
    }

    @Override
    public int getSize(Paint paint, CharSequence text, int start, int end, Paint.FontMetricsInt fm) {
        return (int) Math.ceil(paint.measureText(PLACEHOLDER));
    }

    @Override
    public void draw(Canvas canvas, CharSequence text, int start, int end, float x, int top, int y, int bottom, Paint paint) {
        float width = paint.measureText(PLACEHOLDER);
        float size = paint.getTextSize();
        float h = size * 0.74f;               // about the height of the digits
        float bw = h * 0.78f;
        float bh = h * 0.56f;
        float gap = paint.measureText(" ");
        float left = x + Math.max(0, (width - gap - bw) / 2f);
        float base = y - size * 0.02f;

        Paint.Style style = paint.getStyle();
        float strokeWidth = paint.getStrokeWidth();
        Paint.Cap cap = paint.getStrokeCap();
        boolean aa = paint.isAntiAlias();
        int prevAlpha = paint.getAlpha();
        if (prevAlpha < 0x80) {
            paint.setAlpha(0xFF); // a custom theme must not hide the encryption lock via transparency
        }
        paint.setAntiAlias(true);

        float stroke = Math.max(1f, size * 0.105f);
        if (viaRelay()) {
            // Hollow body: delivered only by the backup channel so far.
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(Math.max(1f, stroke * 0.8f));
            float inset = paint.getStrokeWidth() / 2f;
            rect.set(left + inset, base - bh + inset, left + bw - inset, base - inset);
        } else {
            paint.setStyle(Paint.Style.FILL);
            rect.set(left, base - bh, left + bw, base);
        }
        canvas.drawRoundRect(rect, bw * 0.16f, bw * 0.16f, paint);

        float r = bw * 0.30f;
        float cx = left + bw / 2f;
        float legBottom = base - bh + size * 0.02f;
        float arcCenterY = base - bh - (h - bh - r);
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(stroke);
        paint.setStrokeCap(Paint.Cap.BUTT);
        path.reset();
        path.moveTo(cx - r, legBottom);
        path.lineTo(cx - r, arcCenterY);
        rect.set(cx - r, arcCenterY - r, cx + r, arcCenterY + r);
        path.arcTo(rect, 180, 180, false);
        path.lineTo(cx + r, legBottom);
        canvas.drawPath(path, paint);

        paint.setStyle(style);
        paint.setStrokeWidth(strokeWidth);
        paint.setStrokeCap(cap);
        paint.setAntiAlias(aa);
        paint.setAlpha(prevAlpha);
    }
}
