/*
 * Spidergram: custom chat themes (.spidertheme).
 * Licensed under GNU GPL v. 2 or later, like the rest of this source tree.
 */

package org.telegram.messenger.spidergram.theme;

import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Path;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.Drawable;
import android.text.Layout;
import android.text.StaticLayout;
import android.text.TextPaint;
import android.view.View;

import androidx.annotation.NonNull;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.SharedConfig;
import org.telegram.ui.ActionBar.MessageDrawable;
import org.telegram.ui.ActionBar.Theme;

import java.util.HashMap;

/** A small chat in the look of a theme: its wallpaper, bubbles and font. */
@SuppressLint("ViewConstructor")
final class SpiderThemePreview extends View {

    private static final String[] TEXTS = {"Привет! Как тебе новая тема?", "Выглядит отлично", "Беру себе"};
    private static final boolean[] OUT = {false, true, true};

    private final SpiderTheme theme;
    private final HashMap<String, Drawable> drawables = new HashMap<>();
    private final StaticLayout[] layouts = new StaticLayout[TEXTS.length];
    private final TextPaint paint = new TextPaint(TextPaint.ANTI_ALIAS_FLAG);
    private final Path clip = new Path();

    SpiderThemePreview(Context context, SpiderTheme theme) {
        super(context);
        this.theme = theme;
        final Theme.ResourcesProvider colors = new Theme.ResourcesProvider() {
            @Override
            public int getColor(int key) {
                return color(key);
            }

            @Override
            public boolean isCompactMode() {
                return false;
            }
        };
        drawables.put(Theme.key_drawable_msgIn, new MessageDrawable(MessageDrawable.TYPE_TEXT, false, false, colors));
        drawables.put(Theme.key_drawable_msgOut, new MessageDrawable(MessageDrawable.TYPE_TEXT, true, false, colors));
        drawables.put(Theme.key_drawable_msgOutMedia, new MessageDrawable(MessageDrawable.TYPE_MEDIA, true, false, colors));
        theme.dress(drawables);
        paint.setTextSize(AndroidUtilities.dp(SharedConfig.fontSize) * theme.manifest.fontScale);
        paint.setLetterSpacing(theme.manifest.letterSpacing);
        if (theme.textFont() != null) {
            paint.setTypeface(theme.textFont());
        }
    }

    private int color(int key) {
        return theme.hasColor(key) ? theme.color(key) : Theme.getColor(key);
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        clip.rewind();
        clip.addRoundRect(0, 0, w, h, AndroidUtilities.dp(16), AndroidUtilities.dp(16), Path.Direction.CW);
        for (int i = 0; i < TEXTS.length; i++) {
            layouts[i] = new StaticLayout(TEXTS[i], paint, Math.max(1, w * 2 / 3), Layout.Alignment.ALIGN_NORMAL, 1, 0, false);
        }
    }

    @Override
    protected void onDraw(@NonNull Canvas canvas) {
        final int w = getWidth(), h = getHeight();
        if (w == 0 || h == 0) {
            return;
        }
        canvas.save();
        try {
            canvas.clipPath(clip);
            Drawable wallpaper = theme.wallpaper() != null ? theme.wallpaper() : Theme.getCachedWallpaperNonBlocking();
            if (wallpaper != null) {
                if (wallpaper instanceof BitmapDrawable) {
                    float k = Math.max(w / (float) wallpaper.getIntrinsicWidth(), h / (float) wallpaper.getIntrinsicHeight());
                    int width = Math.round(wallpaper.getIntrinsicWidth() * k), height = Math.round(wallpaper.getIntrinsicHeight() * k);
                    wallpaper.setBounds((w - width) / 2, (h - height) / 2, (w - width) / 2 + width, (h - height) / 2 + height);
                } else {
                    wallpaper.setBounds(0, 0, w, h);
                }
                wallpaper.draw(canvas);
            }
            int y = AndroidUtilities.dp(14);
            for (int i = 0; i < TEXTS.length; i++) {
                final boolean near = i + 1 < TEXTS.length && OUT[i + 1] == OUT[i], previousNear = i > 0 && OUT[i - 1] == OUT[i];
                final MessageDrawable bubble = (MessageDrawable) drawables.get(OUT[i] ? near ? Theme.key_drawable_msgOutMedia : Theme.key_drawable_msgOut : Theme.key_drawable_msgIn);
                final StaticLayout text = layouts[i];
                float width = 0;
                for (int line = 0; line < text.getLineCount(); line++) {
                    width = Math.max(width, text.getLineWidth(line));
                }
                final int height = text.getHeight() + AndroidUtilities.dp(17), boxWidth = (int) Math.ceil(width) + AndroidUtilities.dp(near ? 24 : 30);
                final int left = OUT[i] ? w - AndroidUtilities.dp(near ? 12 : 6) - boxWidth : AndroidUtilities.dp(6);
                bubble.setTop(y, w, h, previousNear, near);
                bubble.setBounds(left, y, left + boxWidth, y + height);
                bubble.draw(canvas);
                paint.setColor(color(OUT[i] ? Theme.key_chat_messageTextOut : Theme.key_chat_messageTextIn));
                canvas.save();
                canvas.translate(left + AndroidUtilities.dp(OUT[i] ? 11 : 17), y + AndroidUtilities.dp(8));
                text.draw(canvas);
                canvas.restore();
                y += height + AndroidUtilities.dp(near ? 1 + theme.manifest.gapNear : 4 + theme.manifest.gap);
            }
        } catch (Throwable e) {
            org.telegram.messenger.FileLog.e(e);
        } finally {
            canvas.restore();
        }
    }
}
