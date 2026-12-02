/*
 * Spidergram: custom chat themes (.spidertheme).
 * Licensed under GNU GPL v. 2 or later, like the rest of this source tree.
 */

package org.telegram.messenger.spidergram.theme;

import android.graphics.Typeface;
import android.text.TextPaint;
import android.text.style.MetricAffectingSpan;

import org.telegram.messenger.AndroidUtilities;

/**
 * The font of a custom theme on the text of one message. It is put on last, so the paint already says
 * whether this place is bold or code; code keeps its own font.
 */
final class SpiderFontSpan extends MetricAffectingSpan {

    private final Typeface text;
    private final Typeface bold;
    private final float scale;
    private final float spacing;

    SpiderFontSpan(SpiderTheme theme) {
        text = theme.textFont();
        bold = theme.boldFont();
        scale = theme.manifest.fontScale;
        spacing = theme.manifest.letterSpacing;
    }

    @Override
    public void updateMeasureState(TextPaint paint) {
        apply(paint);
    }

    @Override
    public void updateDrawState(TextPaint paint) {
        apply(paint);
    }

    private void apply(TextPaint paint) {
        Typeface now = paint.getTypeface();
        if (now != null && now.equals(Typeface.MONOSPACE)) {
            return;
        }
        final boolean boldItalic = now != null && now.equals(AndroidUtilities.getTypeface(AndroidUtilities.TYPEFACE_ROBOTO_MEDIUM_ITALIC));
        if (boldItalic || now != null && now.equals(AndroidUtilities.getTypeface("fonts/ritalic.ttf"))) {
            if (text != null || boldItalic && bold != null) {
                paint.setTextSkewX(-.2f);
            }
        }
        if (boldItalic || now != null && (now.isBold() || now.equals(AndroidUtilities.bold()))) {
            if (bold != null) {
                paint.setTypeface(bold);
            } else if (text != null) {
                paint.setTypeface(text);
                paint.setFakeBoldText(true);
            }
        } else if (text != null) {
            paint.setTypeface(text);
        }
        if (scale != 1f) {
            paint.setTextSize(paint.getTextSize() * scale);
        }
        if (spacing != 0) {
            paint.setLetterSpacing(spacing);
        }
    }
}
