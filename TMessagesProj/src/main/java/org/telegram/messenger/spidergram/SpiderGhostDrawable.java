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
import android.os.SystemClock;

import org.telegram.messenger.AndroidUtilities;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Iterator;

/**
 * The ghost in the bar above the chat list: an outline while the ghost mode is off, filled while it is on.
 * Drawn in white like the other icons there; the button tints it.
 */
public final class SpiderGhostDrawable extends Drawable {

    private static final int FADE_MS = 200;
    /** Every icon on the screens: all of them show the same switch. */
    private static final ArrayList<WeakReference<SpiderGhostDrawable>> shown = new ArrayList<>();

    private final Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint cut = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path body = new Path();
    private final RectF rect = new RectF();
    private boolean on = SpiderGhost.isOn();
    /** 0 = outline, 1 = filled. */
    private float filled = on ? 1f : 0f;
    private long drawnAt;
    private int alpha = 255;

    public SpiderGhostDrawable() {
        stroke.setStyle(Paint.Style.STROKE);
        stroke.setColor(0xFFFFFFFF);
        stroke.setStrokeCap(Paint.Cap.ROUND);
        stroke.setStrokeJoin(Paint.Join.ROUND);
        stroke.setStrokeWidth(dp(1.85f));
        fill.setStyle(Paint.Style.FILL);
        fill.setColor(0xFFFFFFFF);
        cut.setXfermode(new PorterDuffXfermode(PorterDuff.Mode.DST_OUT));

        body.moveTo(dp(4.5f), dp(18.9f));
        body.cubicTo(dp(5.5f), dp(17.2f), dp(5.8f), dp(15.2f), dp(5.8f), dp(12.6f));
        body.lineTo(dp(5.8f), dp(9.7f));
        rect.set(dp(5.8f), dp(3.5f), dp(18.2f), dp(15.9f));
        body.arcTo(rect, 180, 180, false);
        body.lineTo(dp(18.2f), dp(12.6f));
        body.cubicTo(dp(18.2f), dp(15.2f), dp(18.5f), dp(17.2f), dp(19.5f), dp(18.9f));
        body.cubicTo(dp(18.5f), dp(20.4f), dp(16.7f), dp(20.6f), dp(15.3f), dp(19.4f));
        body.cubicTo(dp(13.4f), dp(20.9f), dp(10.6f), dp(20.9f), dp(8.7f), dp(19.4f));
        body.cubicTo(dp(7.3f), dp(20.6f), dp(5.5f), dp(20.4f), dp(4.5f), dp(18.9f));
        body.close();

        synchronized (shown) {
            shown.add(new WeakReference<>(this));
        }
    }

    /** SpiderGhost: switched on or off. */
    static void changed() {
        AndroidUtilities.runOnUIThread(() -> {
            synchronized (shown) {
                for (Iterator<WeakReference<SpiderGhostDrawable>> it = shown.iterator(); it.hasNext(); ) {
                    SpiderGhostDrawable d = it.next().get();
                    if (d == null) {
                        it.remove();
                    } else {
                        d.on = SpiderGhost.isOn();
                        d.drawnAt = 0;
                        d.invalidateSelf();
                    }
                }
            }
        });
    }

    private static float dp(float v) {
        return AndroidUtilities.dpf2(v);
    }

    @Override
    public void draw(Canvas canvas) {
        float target = on ? 1f : 0f;
        if (filled != target) {
            long now = SystemClock.elapsedRealtime();
            float step = drawnAt == 0 ? 0 : (now - drawnAt) / (float) FADE_MS;
            drawnAt = now;
            filled = on ? Math.min(1f, filled + step) : Math.max(0f, filled - step);
            invalidateSelf();
        }
        Rect b = getBounds();
        float size = dp(24);
        int saved = canvas.saveLayerAlpha(b.left, b.top, b.right, b.bottom, alpha);
        canvas.translate(b.centerX() - size / 2f, b.centerY() - size / 2f);
        canvas.drawPath(body, stroke);
        if (filled > 0) {
            fill.setAlpha((int) (255 * filled));
            canvas.drawPath(body, fill);
            cut.setAlpha((int) (255 * filled));
            eyes(canvas, 1.35f, cut);
        }
        if (filled < 1) {
            fill.setAlpha((int) (255 * (1f - filled)));
            eyes(canvas, 1.15f, fill);
        }
        canvas.restoreToCount(saved);
    }

    private void eyes(Canvas canvas, float r, Paint paint) {
        for (float x = 9.7f; x < 15; x += 4.6f) {
            rect.set(dp(x - r), dp(10f - r * 1.25f), dp(x + r), dp(10f + r * 1.25f));
            canvas.drawOval(rect, paint);
        }
    }

    @Override
    public void setAlpha(int alpha) {
        if (this.alpha != alpha) {
            this.alpha = alpha;
            invalidateSelf();
        }
    }

    @Override
    public int getAlpha() {
        return alpha;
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
