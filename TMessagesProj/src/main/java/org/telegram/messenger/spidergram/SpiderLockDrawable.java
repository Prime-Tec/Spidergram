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
import android.graphics.PorterDuff;
import android.graphics.PorterDuffXfermode;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.drawable.Drawable;

import org.telegram.messenger.AndroidUtilities;

/**
 * The lock button next to the paperclip: closed = what you send here is encrypted, open = it is
 * not, closed with a clock = this device waits for approval and has no key yet. Drawn in white
 * outline like the other input icons; the button tints it with the theme's icon colour.
 */
public final class SpiderLockDrawable extends Drawable {

    public static final int CLOSED = 0;
    public static final int OPEN = 1;
    public static final int WAITING = 2;

    private final Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint clear = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path path = new Path();
    private final RectF rect = new RectF();
    private int state = CLOSED;
    private int alpha = 255;

    public SpiderLockDrawable() {
        stroke.setStyle(Paint.Style.STROKE);
        stroke.setColor(0xFFFFFFFF);
        stroke.setStrokeCap(Paint.Cap.ROUND);
        stroke.setStrokeJoin(Paint.Join.ROUND);
        stroke.setStrokeWidth(AndroidUtilities.dp(1.8f));
        fill.setStyle(Paint.Style.FILL);
        fill.setColor(0xFFFFFFFF);
        clear.setXfermode(new PorterDuffXfermode(PorterDuff.Mode.CLEAR));
    }

    public void setLockState(int state) {
        if (this.state != state) {
            this.state = state;
            invalidateSelf();
        }
    }

    public int getLockState() {
        return state;
    }

    private static float dp(float v) {
        return AndroidUtilities.dpf2(v);
    }

    @Override
    public void draw(Canvas canvas) {
        Rect b = getBounds();
        float size = dp(24);
        float ox = b.centerX() - size / 2f;
        float oy = b.centerY() - size / 2f;
        stroke.setAlpha(alpha);
        fill.setAlpha(alpha);
        int saved = state == WAITING ? canvas.saveLayer(b.left, b.top, b.right, b.bottom, null) : canvas.save();
        canvas.translate(ox, oy);

        // body
        rect.set(dp(5.2f), dp(10.6f), dp(18.8f), dp(20.2f));
        canvas.drawRoundRect(rect, dp(2.6f), dp(2.6f), stroke);
        // keyhole
        canvas.drawCircle(dp(12), dp(14.4f), dp(1.35f), fill);
        canvas.drawRect(dp(11.45f), dp(14.6f), dp(12.55f), dp(17.1f), fill);

        // shackle: a half circle and two legs; open = lifted, left leg free
        float r = dp(4.1f);
        float cx = dp(12);
        float lift = state == OPEN ? dp(2.6f) : 0;
        float arcCenterY = dp(8.0f) - lift;
        path.reset();
        float leftLegEnd = state == OPEN ? arcCenterY + dp(1.2f) : dp(10.6f);
        path.moveTo(cx - r, leftLegEnd);
        path.lineTo(cx - r, arcCenterY);
        rect.set(cx - r, arcCenterY - r, cx + r, arcCenterY + r);
        path.arcTo(rect, 180, 180, false);
        path.lineTo(cx + r, dp(10.6f));
        canvas.drawPath(path, stroke);

        if (state == WAITING) {
            float kx = dp(18.6f);
            float ky = dp(18.6f);
            canvas.drawCircle(kx, ky, dp(5.6f), clear);
            canvas.drawCircle(kx, ky, dp(4.1f), stroke);
            canvas.drawLine(kx, ky, kx, ky - dp(2.2f), stroke);
            canvas.drawLine(kx, ky, kx + dp(1.7f), ky, stroke);
        }
        canvas.restoreToCount(saved);
    }

    @Override
    public void setAlpha(int alpha) {
        this.alpha = alpha;
        invalidateSelf();
    }

    @Override
    public void setColorFilter(ColorFilter colorFilter) {
        stroke.setColorFilter(colorFilter);
        fill.setColorFilter(colorFilter);
        invalidateSelf();
    }

    @Override
    public int getOpacity() {
        return PixelFormat.TRANSLUCENT;
    }

    @Override
    public int getIntrinsicWidth() {
        return AndroidUtilities.dp(24);
    }

    @Override
    public int getIntrinsicHeight() {
        return AndroidUtilities.dp(24);
    }
}
