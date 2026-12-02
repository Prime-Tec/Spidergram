/*
 * Spidergram: custom chat themes (.spidertheme).
 * Licensed under GNU GPL v. 2 or later, like the rest of this source tree.
 */

package org.telegram.messenger.spidergram.theme;

import android.graphics.Canvas;
import android.graphics.DashPathEffect;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PathMeasure;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Region;
import android.os.Build;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.SharedConfig;
import org.telegram.ui.ActionBar.MessageDrawable;

import java.util.Random;

/**
 * Paints the message bubbles of one side (incoming or outgoing) of a custom theme. The geometry of each
 * message is kept in its {@link Cache} and is only computed again when the size or the place of the
 * message in its group changes.
 */
public final class SpiderBubble {

    /** The outline of one message, kept with the cell. */
    public static final class Cache {
        final Path path = new Path();
        final RectF box = new RectF();
        private SpiderBubble owner;
        private int look = -1;
        private int left, top, right, bottom, flags;
    }

    private static final class Style {
        SpiderThemeFormat.Bubble spec;
        SpiderFill[] fills;
        SpiderFill strokeFill;
        Paint stroke;
        Paint shadow;
        Paint selected;
        boolean followsScreen;
    }

    private final SpiderTheme theme;
    private final boolean out;
    private final Style[] styles;

    // Bubbles are only painted on the UI thread.
    private final Path scratch = new Path();
    private final Path tail = new Path();
    private final PathMeasure measure = new PathMeasure();
    private final Matrix mirror = new Matrix();
    private final float[] position = new float[2];
    private final float[] radii = new float[4];
    private final RectF layer = new RectF();

    SpiderBubble(SpiderTheme theme, boolean out) {
        this.theme = theme;
        this.out = out;
        styles = new Style[theme.manifest.looks.size()];
        for (int i = 0; i < styles.length; i++) {
            SpiderThemeFormat.Look look = theme.manifest.looks.get(i);
            SpiderThemeFormat.Bubble spec = out ? look.out : look.in;
            if (spec != null) {
                styles[i] = style(theme, spec);
            }
        }
    }

    private static Style style(SpiderTheme theme, SpiderThemeFormat.Bubble spec) {
        final float density = AndroidUtilities.density;
        // Blurred edges are the dearest part of a bubble; a weak phone does without them.
        final boolean blurs = SharedConfig.getDevicePerformanceClass() != SharedConfig.PERFORMANCE_CLASS_LOW;
        Style s = new Style();
        s.spec = spec;
        s.fills = new SpiderFill[spec.fills.size()];
        for (int i = 0; i < s.fills.length; i++) {
            s.fills[i] = new SpiderFill(theme, spec.fills.get(i));
            s.followsScreen |= s.fills[i].followsScreen();
        }
        s.selected = new Paint(Paint.ANTI_ALIAS_FLAG);
        s.selected.setColor(spec.selected);
        if (spec.stroke != null) {
            s.strokeFill = new SpiderFill(theme, spec.stroke.fill);
            s.followsScreen |= s.strokeFill.followsScreen();
            s.stroke = s.strokeFill.paintFor(new RectF(0, 0, 1, 1), 0, 1, 1);
            s.stroke.setStyle(Paint.Style.STROKE);
            s.stroke.setStrokeWidth(spec.stroke.width * density);
            s.stroke.setStrokeJoin("pixel".equals(spec.shape) || "cut".equals(spec.shape) ? Paint.Join.MITER : Paint.Join.ROUND);
            if (spec.stroke.dash != null) {
                s.stroke.setPathEffect(new DashPathEffect(new float[]{spec.stroke.dash[0] * density, spec.stroke.dash[1] * density}, 0));
            }
            if (spec.stroke.glow > 0 && blurs) {
                s.stroke.setShadowLayer(spec.stroke.glow * density, 0, 0, spec.stroke.glowColor);
            }
        }
        if (spec.shadow != null && blurs) {
            s.shadow = new Paint(Paint.ANTI_ALIAS_FLAG);
            s.shadow.setColor(s.fills[0].plainColor() | 0xff000000);
            s.shadow.setShadowLayer(spec.shadow.blur * density, spec.shadow.dx * density, spec.shadow.dy * density, spec.shadow.color);
        }
        return s;
    }

    private Style current() {
        return styles.length == 0 ? null : styles[Math.min(theme.look, styles.length - 1)];
    }

    /** Whether a gradient or a picture stands still on the screen while the messages scroll over it. */
    public boolean followsScreen() {
        Style style = current();
        return style != null && style.followsScreen;
    }

    /** Null: this side keeps Telegram's bubbles. */
    public Path outline(MessageDrawable d, Cache cache) {
        Style style = current();
        if (style == null) {
            return null;
        }
        update(d, cache, style);
        return cache.path;
    }

    /**
     * @param overlay instead of the bubble itself: the highlight over its whole shape
     * @return false when this side keeps Telegram's bubbles
     */
    public boolean draw(Canvas canvas, MessageDrawable d, Cache cache, Paint overlay, int alpha) {
        final Style style = current();
        if (style == null) {
            return false;
        }
        update(d, cache, style);
        if (overlay != null) {
            canvas.drawPath(cache.path, overlay);
            return true;
        }
        if (alpha <= 0) {
            return true;
        }
        int saved = -1;
        if (alpha < 255) {
            float margin = AndroidUtilities.dpf2(30);
            layer.set(cache.box);
            layer.inset(-margin, -margin);
            saved = canvas.saveLayerAlpha(layer, alpha, Canvas.ALL_SAVE_FLAG);
        }
        if (style.shadow != null && canvas.isHardwareAccelerated() && Build.VERSION.SDK_INT >= 28) {
            // Only around the shape: a see-through bubble must not be darkened by its own shadow.
            canvas.save();
            canvas.clipOutPath(cache.path);
            canvas.drawPath(cache.path, style.shadow);
            canvas.restore();
        }
        final float topY = d.getTopY();
        final float screenWidth = AndroidUtilities.displaySize.x, screenHeight = Math.max(1, d.getBackgroundHeight());
        final float time = theme.time();
        for (SpiderFill fill : style.fills) {
            fill.draw(canvas, cache.path, cache.box, topY, screenWidth, screenHeight, out, time);
        }
        if (style.stroke != null) {
            canvas.drawPath(cache.path, style.strokeFill.paintFor(cache.box, topY, screenWidth, screenHeight));
        }
        if (d.isSelected) {
            canvas.drawPath(cache.path, style.selected);
        }
        if (saved >= 0) {
            canvas.restoreToCount(saved);
        }
        return true;
    }

    // ---- outline ----------------------------------------------------------------------------------

    private void update(MessageDrawable d, Cache c, Style style) {
        final Rect b = d.getBounds();
        final int flags = (d.hasTail() ? 1 : 0) | (d.isTopNear() ? 2 : 0) | (d.isBottomNear() ? 4 : 0) | (d.hasButtonsBelow() ? 8 : 0);
        if (c.owner == this && c.look == theme.look && c.flags == flags && c.left == b.left && c.top == b.top && c.right == b.right && c.bottom == b.bottom) {
            return;
        }
        c.owner = this;
        c.look = theme.look;
        c.flags = flags;
        c.left = b.left;
        c.top = b.top;
        c.right = b.right;
        c.bottom = b.bottom;

        // The same places Telegram's own bubble takes: 8 dp are left for the tail.
        final float pad = AndroidUtilities.dp(2), side = AndroidUtilities.dp(8);
        c.box.set(b.left + (d.hasTail() && !out ? side : pad), b.top + pad, b.right - (d.hasTail() && out ? side : pad), b.bottom - pad);
        if (c.box.right <= c.box.left || c.box.bottom <= c.box.top) {
            c.path.rewind();
            return;
        }

        final SpiderThemeFormat.Bubble s = style.spec;
        scratch.rewind();
        tail.rewind();
        if ("path".equals(s.shape)) {
            svg(scratch, s.path, c.box);
        } else if ("telegram".equals(s.tail)) {
            d.buildPath(scratch, AndroidUtilities.dp(s.radius[0]), AndroidUtilities.dp(s.near));
        } else {
            corners(scratch, d, s, c.box);
        }
        if (s.wobble != null && s.wobble.amplitude > 0) {
            wobble(scratch, c.path, s.wobble, c.box);
        } else {
            c.path.set(scratch);
        }
        if (!tail.isEmpty()) {
            c.path.addPath(tail);
        }
    }

    /** The outline is built for an incoming message, with the tail at the left, and mirrored for an outgoing one. */
    private void corners(Path p, MessageDrawable d, SpiderThemeFormat.Bubble s, RectF r) {
        final float density = AndroidUtilities.density, limit = Math.min(r.width(), r.height()) / 2;
        final boolean tailed = d.hasTail() && !"none".equals(s.tail);
        for (int i = 0; i < 4; i++) {
            radii[i] = s.radius[i];
        }
        if (d.isTopNear()) {
            radii[0] = Math.min(radii[0], s.near);
        }
        if (d.isBottomNear() || d.hasButtonsBelow()) {
            radii[3] = Math.min(radii[3], s.near);
        }
        if (d.hasButtonsBelow()) {
            radii[2] = Math.min(radii[2], s.near);
        }
        for (int i = 0; i < 4; i++) {
            radii[i] = Math.min(radii[i] * density, limit);
        }
        final float l = r.left, t = r.top, R = r.right, B = r.bottom;
        p.moveTo(l, t + radii[0]);
        corner(p, s, l, t, 0, 1, 1, 0, radii[0]);
        p.lineTo(R - radii[1], t);
        corner(p, s, R, t, -1, 0, 0, 1, radii[1]);
        p.lineTo(R, B - radii[2]);
        corner(p, s, R, B, 0, -1, -1, 0, radii[2]);
        if (tailed && "triangle".equals(s.tail)) {
            float width = Math.min(AndroidUtilities.dpf2(8), limit), height = Math.min(AndroidUtilities.dpf2(10), r.height() * .6f);
            p.lineTo(l + width, B);
            p.lineTo(l - AndroidUtilities.dpf2(6), B);
            p.lineTo(l, B - height);
        } else {
            p.lineTo(l + radii[3], B);
            corner(p, s, l, B, 1, 0, 0, -1, radii[3]);
        }
        p.close();
        if (tailed && "dots".equals(s.tail)) {
            tail.addCircle(l - AndroidUtilities.dpf2(1), B - AndroidUtilities.dpf2(1.5f), AndroidUtilities.dpf2(3), Path.Direction.CW);
            tail.addCircle(l - AndroidUtilities.dpf2(5), B + AndroidUtilities.dpf2(.5f), AndroidUtilities.dpf2(1.5f), Path.Direction.CW);
        }
        if (out) {
            mirror.setScale(-1, 1, r.centerX(), 0);
            p.transform(mirror);
            tail.transform(mirror);
        }
    }

    /**
     * From the point radius away from the corner (x, y) along (ax, ay) to the one along (bx, by).
     */
    private static void corner(Path p, SpiderThemeFormat.Bubble s, float x, float y, float ax, float ay, float bx, float by, float radius) {
        if (radius <= 0) {
            p.lineTo(x, y);
            return;
        }
        switch (s.shape) {
            case "cut":
                p.lineTo(x + bx * radius, y + by * radius);
                break;
            case "notch": {
                float k = .5523f * radius;
                p.cubicTo(x + ax * radius + bx * k, y + ay * radius + by * k, x + bx * radius + ax * k, y + by * radius + ay * k, x + bx * radius, y + by * radius);
                break;
            }
            case "pixel": {
                int steps = Math.max(1, Math.round(radius / (s.pixel * AndroidUtilities.density)));
                float last = steps;
                for (int i = steps - 1; i >= 0; i--) {
                    // a quarter of a circle, rounded to the grid
                    float u = i / (float) steps;
                    float v = Math.round((1 - (float) Math.sqrt(Math.max(0, 1 - (1 - u) * (1 - u)))) * steps) / (float) steps;
                    float before = last / steps * radius;
                    p.lineTo(x + ax * before + bx * v * radius, y + ay * before + by * v * radius);
                    p.lineTo(x + ax * u * radius + bx * v * radius, y + ay * u * radius + by * v * radius);
                    last = i;
                }
                p.lineTo(x + bx * radius, y + by * radius);
                break;
            }
            default: {
                // squircle: the curve stays closer to the corner than a circle does
                float k = ("squircle".equals(s.shape) ? .12f : 1 - .5523f) * radius;
                p.cubicTo(x + ax * k, y + ay * k, x + bx * k, y + by * k, x + bx * radius, y + by * radius);
            }
        }
    }

    private void svg(Path p, SpiderThemeFormat.SvgShape s, RectF r) {
        final float density = AndroidUtilities.density;
        final float kx = Math.min(1, r.width() / (s.width * density)) * density, ky = Math.min(1, r.height() / (s.height * density)) * density;
        for (int i = 0; i < s.steps.size(); i++) {
            float[] v = s.steps.get(i);
            switch (s.letters.charAt(i)) {
                case 'M':
                    p.moveTo(x(s, r, v[0], kx), y(s, r, v[1], ky));
                    break;
                case 'L':
                    p.lineTo(x(s, r, v[0], kx), y(s, r, v[1], ky));
                    break;
                case 'Q':
                    p.quadTo(x(s, r, v[0], kx), y(s, r, v[1], ky), x(s, r, v[2], kx), y(s, r, v[3], ky));
                    break;
                case 'C':
                    p.cubicTo(x(s, r, v[0], kx), y(s, r, v[1], ky), x(s, r, v[2], kx), y(s, r, v[3], ky), x(s, r, v[4], kx), y(s, r, v[5], ky));
                    break;
                default:
                    p.close();
            }
        }
        if (out) {
            mirror.setScale(-1, 1, r.centerX(), 0);
            p.transform(mirror);
        }
    }

    private static float x(SpiderThemeFormat.SvgShape s, RectF r, float x, float k) {
        return x <= s.splitX ? r.left + x * k : r.right - (s.width - x) * k;
    }

    private static float y(SpiderThemeFormat.SvgShape s, RectF r, float y, float k) {
        return y <= s.splitY ? r.top + y * k : r.bottom - (s.height - y) * k;
    }

    /** Bends the first contour of the path by a wave that closes on itself; small parts stay as they are. */
    private void wobble(Path from, Path to, SpiderThemeFormat.Wobble w, RectF box) {
        to.rewind();
        measure.setPath(from, true);
        final float length = measure.getLength(), density = AndroidUtilities.density;
        if (length <= 0) {
            to.set(from);
            return;
        }
        final boolean zigzag = "zigzag".equals(w.form), sketch = "sketch".equals(w.form);
        final int cycles = Math.max(3, Math.round(length / (w.length * density)));
        // A zigzag needs points exactly at its tips.
        final int count = zigzag ? cycles * 2 : Math.max(32, Math.min(700, Math.round(length / (2.5f * density))));
        final float amplitude = Math.min(w.amplitude * density, box.height() * .12f);
        final Random random = new Random(w.seed * 31L + (sketch ? Math.round(box.width()) * 7L + Math.round(box.height()) : 0));
        final double p1 = random.nextFloat() * 2 * Math.PI, p2 = random.nextFloat() * 2 * Math.PI, p3 = random.nextFloat() * 2 * Math.PI;
        // The direction comes from the neighbours and not from the path itself: where two of its corners meet,
        // the path can step back by a pixel, and the wave would jump to the other side there.
        final float[] points = new float[count * 2];
        for (int i = 0; i < count; i++) {
            measure.getPosTan(length * i / count, position, null);
            points[i * 2] = position[0];
            points[i * 2 + 1] = position[1];
        }
        float firstX = 0, firstY = 0, lastX = 0, lastY = 0;
        for (int i = 0; i <= count; i++) {
            final float x, y;
            if (i == count) {
                x = firstX;
                y = firstY;
            } else {
                final float at = i / (float) count;
                final double a = at * 2 * Math.PI;
                final double wave;
                if (zigzag) {
                    wave = i % 2 == 0 ? 1 : -1;
                } else if (sketch) {
                    wave = .5 * Math.sin(cycles * a + p1) + .3 * Math.sin((cycles * 2 + 1) * a + p2) + .3 * Math.sin(Math.max(1, cycles / 2) * a + p3);
                } else {
                    wave = Math.sin(cycles * a + p1);
                }
                final int before = (i + count - 1) % count * 2, after = (i + 1) % count * 2;
                float dx = points[after] - points[before], dy = points[after + 1] - points[before + 1];
                final float d = Math.max(.001f, (float) Math.hypot(dx, dy));
                x = points[i * 2] - dy / d * amplitude * (float) wave;
                y = points[i * 2 + 1] + dx / d * amplitude * (float) wave;
            }
            if (i == 0) {
                firstX = x;
                firstY = y;
                if (zigzag) {
                    to.moveTo(x, y);
                }
            } else if (zigzag) {
                to.lineTo(x, y);
            } else if (i == 1) {
                to.moveTo((lastX + x) / 2, (lastY + y) / 2);
            } else {
                to.quadTo(lastX, lastY, (lastX + x) / 2, (lastY + y) / 2);
            }
            lastX = x;
            lastY = y;
        }
        to.close();
    }
}
