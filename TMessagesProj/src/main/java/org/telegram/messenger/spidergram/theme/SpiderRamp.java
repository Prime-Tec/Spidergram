/*
 * Spidergram: custom chat themes (.spidertheme).
 * Licensed under GNU GPL v. 2 or later, like the rest of this source tree.
 */

package org.telegram.messenger.spidergram.theme;

/**
 * Turns Telegram's own colors into those of a custom theme, for everything outside the chats. A theme has
 * four colors for that: what lies behind the lists, the lists themselves, the text and the accent. Greys of
 * Telegram move to the same place between these, its blue becomes the accent, and colors that mean something
 * (red for deleting, the avatars) stay. Plain Java without Android.
 */
final class SpiderRamp {

    final boolean dark;
    final int background;
    final int surface;
    final int text;
    final int accent;
    /** The accent for buttons and circles: deep enough for the white letters on them, which Telegram often does not ask a color for. */
    final int fill;

    private final float baseBackground;
    private final float baseSurface;
    private final float baseText;
    private final float baseAccent;

    /**
     * @param behind  the color that the wallpaper gives on the whole
     * @param base    Telegram's background, surface, text and accent that are replaced
     */
    SpiderRamp(int behind, int surface, int text, int accent, int[] base) {
        dark = isDark(surface);
        final int against = dark ? 0xffffffff : 0xff16181c;
        surface = opaque(surface);
        // A bright bubble is fine for one message, but not under a whole screen of small grey text: its hue stays, calmer.
        for (int i = 0; i < 20 && contrast(against, surface) < 13.5; i++) {
            surface = mix(surface, dark ? 0xff000000 : 0xffffffff, .12f);
        }
        this.surface = surface;
        text = opaque(text);
        for (int i = 0; i < 20 && contrast(text, surface) < 12; i++) {
            text = mix(text, against, .2f);
        }
        this.text = text;
        background = background(opaque(behind));
        this.accent = accent(opaque(accent));
        int deep = this.accent;
        for (int i = 0; i < 16 && contrast(0xffffffff, deep) < 2.7; i++) {
            deep = mix(deep, 0xff000000, .08f);
        }
        fill = deep;
        baseBackground = light(base[0]);
        baseSurface = light(base[1]);
        baseText = light(base[2]);
        baseAccent = light(base[3]);
    }

    /** Behind the lists it is a little darker than on them, as in Telegram, with a breath of the wallpaper. */
    private int background(int behind) {
        int color = mix(behind, surface, .45f);
        if (dark) {
            return light(color) > light(surface) * .85f ? mix(surface, 0xff000000, .35f) : color;
        }
        while (light(color) < .86f) {
            color = mix(color, 0xffffffff, .25f);
        }
        return light(color) > light(surface) - .02f ? mix(surface, text, .05f) : color;
    }

    private int accent(int color) {
        // It also colors small text, so it has to stand out; the hue stays.
        for (int i = 0; i < 12 && contrast(color, surface) < 3.2; i++) {
            color = mix(color, dark ? 0xffffffff : 0xff000000, .12f);
        }
        return color;
    }

    /** One of Telegram's colors in this theme. */
    int map(int color) {
        final int alpha = color >>> 24;
        if (alpha == 0) {
            return color;
        }
        final int r = color >> 16 & 255, g = color >> 8 & 255, b = color & 255;
        final int max = Math.max(r, Math.max(g, b)), min = Math.min(r, Math.min(g, b));
        final float l = light(color);
        final int result;
        if (isGrey(color)) {
            if (alpha < 255 && (dark ? l < .05f : l < .05f && alpha < 0x50)) {
                return color; // a shadow
            }
            result = grey(l);
        } else if (isBlue(r, g, b, max, min)) {
            result = blue(l);
        } else {
            return color;
        }
        return result & 0xffffff | alpha << 24;
    }

    private int grey(float l) {
        if (dark) {
            if (l <= baseSurface) {
                return baseSurface <= baseBackground ? surface : mix(background, surface, (l - baseBackground) / (baseSurface - baseBackground));
            }
            return mix(surface, text, (l - baseSurface) / (baseText - baseSurface));
        }
        if (l >= baseBackground) {
            return baseSurface <= baseBackground ? surface : mix(background, surface, (l - baseBackground) / (baseSurface - baseBackground));
        }
        return mix(text, background, (l - baseText) / (baseBackground - baseText));
    }

    private int blue(float l) {
        // Paler (or, in the dark, deeper) than the accent: between it and the surface. Beyond it: towards the text.
        if (dark ? l <= baseAccent : l >= baseAccent) {
            final float part = dark ? l / baseAccent : (1 - l) / (1 - baseAccent);
            return mix(surface, accent, part);
        }
        final float part = dark ? (l - baseAccent) / (1 - baseAccent) : (baseAccent - l) / baseAccent;
        return mix(accent, text, part * .6f);
    }

    private static boolean isBlue(int r, int g, int b, int max, int min) {
        if (max != b) {
            return false;
        }
        final float hue = 240 + 60f * (r - g) / (max - min);
        return hue >= 188 && hue <= 234;
    }

    // ---- colors as numbers ------------------------------------------------------------------------

    static boolean isDark(int surface) {
        return light(surface) < .45f;
    }

    static boolean isGrey(int color) {
        final int r = color >> 16 & 255, g = color >> 8 & 255, b = color & 255;
        return Math.max(r, Math.max(g, b)) - Math.min(r, Math.min(g, b)) < 34;
    }

    static int opaque(int color) {
        return color | 0xff000000;
    }

    /** How light a color looks, 0 to 1. */
    static float light(int color) {
        return (.299f * (color >> 16 & 255) + .587f * (color >> 8 & 255) + .114f * (color & 255)) / 255;
    }

    static int mix(int from, int to, float part) {
        part = Math.max(0, Math.min(1, part));
        int result = 0xff;
        for (int shift = 16; shift >= 0; shift -= 8) {
            final int a = from >> shift & 255, b = to >> shift & 255;
            result = result << 8 | Math.round(a + (b - a) * part);
        }
        return result;
    }

    /** The contrast of WCAG, 1 to 21. */
    static double contrast(int a, int b) {
        final double x = luminance(a), y = luminance(b);
        return (Math.max(x, y) + .05) / (Math.min(x, y) + .05);
    }

    private static double luminance(int color) {
        return .2126 * linear(color >> 16 & 255) + .7152 * linear(color >> 8 & 255) + .0722 * linear(color & 255);
    }

    private static double linear(int c) {
        final double v = c / 255.0;
        return v <= .04045 ? v / 12.92 : Math.pow((v + .055) / 1.055, 2.4);
    }
}
