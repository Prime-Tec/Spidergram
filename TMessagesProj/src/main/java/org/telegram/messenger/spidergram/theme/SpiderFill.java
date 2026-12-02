/*
 * Spidergram: custom chat themes (.spidertheme).
 * Licensed under GNU GPL v. 2 or later, like the rest of this source tree.
 */

package org.telegram.messenger.spidergram.theme;

import android.graphics.Bitmap;
import android.graphics.BitmapShader;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffXfermode;
import android.graphics.RadialGradient;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.RuntimeShader;
import android.graphics.Shader;
import android.os.Build;

import androidx.annotation.RequiresApi;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.FileLog;

/** One layer of a bubble, ready to paint: a color, a gradient, a picture or (Android 13+) a shader. */
final class SpiderFill {

    private final SpiderThemeFormat.Fill spec;
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.DITHER_FLAG);
    private final Matrix matrix = new Matrix();
    private final Rect src = new Rect();
    private final RectF dst = new RectF();
    private Shader shader;
    private Bitmap bitmap;
    private Agsl agsl;

    SpiderFill(SpiderTheme theme, SpiderThemeFormat.Fill spec) {
        this.spec = spec;
        paint.setAlpha(Math.round(255 * spec.opacity));
        PorterDuff.Mode mode = blend(spec.blend);
        if (mode != null) {
            paint.setXfermode(new PorterDuffXfermode(mode));
        }
        switch (spec.type) {
            case "linear":
                shader = new LinearGradient(0, 0, 1, 0, spec.colors, spec.stops, Shader.TileMode.CLAMP);
                break;
            case "radial":
                shader = new RadialGradient(0, 0, 1, spec.colors, spec.stops, Shader.TileMode.CLAMP);
                break;
            case "image":
                bitmap = theme.picture(spec.file);
                if (bitmap == null) {
                    break;
                }
                paint.setFilterBitmap(spec.smooth);
                if (!"nineslice".equals(spec.mode)) {
                    Shader.TileMode tile = "tile".equals(spec.mode) ? Shader.TileMode.REPEAT : Shader.TileMode.CLAMP;
                    shader = new BitmapShader(bitmap, tile, tile);
                }
                break;
            case "shader":
                if (Build.VERSION.SDK_INT >= 33) {
                    try {
                        agsl = new Agsl(theme.text(spec.file), spec.texture == null ? null : theme.picture(spec.texture));
                    } catch (Throwable e) {
                        FileLog.e(e); // checked at import; here the plain color stays
                    }
                }
                setColor(spec.fallback);
                break;
            default:
                setColor(spec.color);
        }
        paint.setShader(shader);
    }

    private void setColor(int color) {
        paint.setColor(color);
        paint.setAlpha(Math.round(Color.alpha(color) * spec.opacity));
    }

    private static PorterDuff.Mode blend(String name) {
        switch (name) {
            case "multiply":
                return PorterDuff.Mode.MULTIPLY;
            case "screen":
                return PorterDuff.Mode.SCREEN;
            case "overlay":
                return PorterDuff.Mode.OVERLAY;
            case "add":
                return PorterDuff.Mode.ADD;
            case "darken":
                return PorterDuff.Mode.DARKEN;
            case "lighten":
                return PorterDuff.Mode.LIGHTEN;
            default:
                return null;
        }
    }

    /** The color the fill comes closest to: under the shadow and in the preview of old phones. */
    int plainColor() {
        return spec.colors.length > 0 ? spec.colors[0] : "shader".equals(spec.type) ? spec.fallback : spec.color != 0 ? spec.color : 0xff808080;
    }

    boolean followsScreen() {
        return spec.screen;
    }

    /** The paint for a shape in these bounds; topY is where the cell stands on the screen. */
    Paint paintFor(RectF box, float topY, float screenWidth, float screenHeight) {
        if (shader != null) {
            if (spec.screen) {
                dst.set(0, -topY, screenWidth, screenHeight - topY);
            } else {
                dst.set(box);
            }
            place(dst);
            shader.setLocalMatrix(matrix);
        }
        return paint;
    }

    private void place(RectF r) {
        final float w = r.width(), h = r.height();
        switch (spec.type) {
            case "linear": {
                // As in CSS: 0 goes up, 90 to the right, 180 down.
                double a = Math.toRadians(spec.angle);
                float dx = (float) Math.sin(a), dy = (float) -Math.cos(a);
                float length = Math.max(1, Math.abs(w * dx) + Math.abs(h * dy));
                matrix.setScale(length, length);
                matrix.postRotate((float) Math.toDegrees(Math.atan2(dy, dx)));
                matrix.postTranslate(r.centerX() - dx * length / 2, r.centerY() - dy * length / 2);
                break;
            }
            case "radial": {
                float radius = Math.max(1, spec.radius * Math.max(w, h) / 2);
                matrix.setScale(radius, radius);
                matrix.postTranslate(r.left + spec.centerX * w, r.top + spec.centerY * h);
                break;
            }
            default: {
                float sx, sy;
                if ("stretch".equals(spec.mode)) {
                    sx = w / bitmap.getWidth();
                    sy = h / bitmap.getHeight();
                } else if ("cover".equals(spec.mode)) {
                    sx = sy = Math.max(w / bitmap.getWidth(), h / bitmap.getHeight());
                } else {
                    sx = sy = AndroidUtilities.density * spec.scale;
                }
                matrix.setScale(sx, sy);
                if ("cover".equals(spec.mode)) {
                    matrix.postTranslate(r.centerX() - bitmap.getWidth() * sx / 2, r.centerY() - bitmap.getHeight() * sy / 2);
                } else {
                    matrix.postTranslate(r.left, r.top);
                }
            }
        }
    }

    void draw(Canvas canvas, Path outline, RectF box, float topY, float screenWidth, float screenHeight, boolean out, float time) {
        if ("image".equals(spec.type) && bitmap == null) {
            return;
        }
        if (spec.slice != null) {
            drawSlices(canvas, box);
            return;
        }
        if (agsl != null && Build.VERSION.SDK_INT >= 33 && canvas.isHardwareAccelerated()) {
            final int color = paint.getColor();
            paint.setColor(0xff000000);
            paint.setAlpha(Math.round(255 * spec.opacity));
            paint.setShader(agsl.place(box, out, time));
            canvas.drawPath(outline, paint);
            paint.setShader(null);
            paint.setColor(color);
            return;
        }
        canvas.drawPath(outline, paintFor(box, topY, screenWidth, screenHeight));
    }

    /** The corners of the picture keep their size, the middle stretches: the picture itself is the bubble. */
    private void drawSlices(Canvas canvas, RectF box) {
        final int[] s = spec.slice;
        final int bw = bitmap.getWidth(), bh = bitmap.getHeight();
        final int left = Math.min(s[0], bw), right = Math.min(s[2], bw - left), top = Math.min(s[1], bh), bottom = Math.min(s[3], bh - top);
        float k = AndroidUtilities.density * spec.scale;
        // A bubble of one short line can be smaller than the corners.
        if (left + right > 0) {
            k = Math.min(k, box.width() / (left + right));
        }
        if (top + bottom > 0) {
            k = Math.min(k, box.height() / (top + bottom));
        }
        for (int row = 0; row < 3; row++) {
            int sy0 = row == 0 ? 0 : row == 1 ? top : bh - bottom;
            int sy1 = row == 0 ? top : row == 1 ? bh - bottom : bh;
            float y0 = row == 0 ? box.top : row == 1 ? box.top + top * k : box.bottom - bottom * k;
            float y1 = row == 0 ? box.top + top * k : row == 1 ? box.bottom - bottom * k : box.bottom;
            if (sy1 <= sy0 || y1 <= y0) {
                continue;
            }
            for (int column = 0; column < 3; column++) {
                int sx0 = column == 0 ? 0 : column == 1 ? left : bw - right;
                int sx1 = column == 0 ? left : column == 1 ? bw - right : bw;
                float x0 = column == 0 ? box.left : column == 1 ? box.left + left * k : box.right - right * k;
                float x1 = column == 0 ? box.left + left * k : column == 1 ? box.right - right * k : box.right;
                if (sx1 <= sx0 || x1 <= x0) {
                    continue;
                }
                src.set(sx0, sy0, sx1, sy1);
                dst.set(x0, y0, x1, y1);
                canvas.drawBitmap(bitmap, src, dst, paint);
            }
        }
    }

    /** A shader in Android's own language for drawing. It only answers "what color is this point". */
    @RequiresApi(33)
    static final class Agsl {
        static final String HEAD = "uniform float2 iResolution;\n"
                + "uniform float iTime;\n"
                + "uniform float iDensity;\n"
                + "uniform float iOut;\n";
        static final String TEXTURE = "uniform shader iTexture;\nuniform float2 iTextureSize;\n";

        private final RuntimeShader shader;
        private final Matrix matrix = new Matrix();

        Agsl(String code, Bitmap texture) {
            shader = new RuntimeShader(HEAD + (texture == null ? "" : TEXTURE) + code);
            if (texture != null) {
                shader.setInputShader("iTexture", new BitmapShader(texture, Shader.TileMode.REPEAT, Shader.TileMode.REPEAT));
                shader.setFloatUniform("iTextureSize", texture.getWidth(), texture.getHeight());
            }
        }

        Shader place(RectF box, boolean out, float time) {
            shader.setFloatUniform("iResolution", box.width(), box.height());
            shader.setFloatUniform("iTime", time);
            shader.setFloatUniform("iDensity", AndroidUtilities.density);
            shader.setFloatUniform("iOut", out ? 1f : 0f);
            matrix.setTranslate(box.left, box.top);
            shader.setLocalMatrix(matrix);
            return shader;
        }
    }
}
