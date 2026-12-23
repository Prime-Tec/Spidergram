/*
 * Spidergram: custom chat themes (.spidertheme).
 * Licensed under GNU GPL v. 2 or later, like the rest of this source tree.
 */

package org.telegram.messenger.spidergram.theme;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorFilter;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.os.SystemClock;
import android.util.SparseIntArray;

import androidx.core.graphics.ColorUtils;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.Utilities;
import org.telegram.ui.ActionBar.MessageDrawable;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.ActionBar.ThemeColors;
import org.telegram.utils.wallpaper.drawable.MotionBackgroundDrawable;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * A custom theme in memory. It only exists while a chat with it is open or about to be: see
 * {@link SpiderThemes}. Everything here comes from the files of the theme.
 */
public final class SpiderTheme {

    /** The picture of an animated background that was made at import, when the theme has none of its own. */
    static final String AUTO_POSTER = "poster.auto.jpg";

    public final String key;
    public final SpiderThemeFormat.Manifest manifest;
    final File dir;

    /** Which of the looks of the bubbles is shown now. */
    volatile int look;

    private final SparseIntArray own = new SparseIntArray();
    /** What the author has set by name; "own" also has what was made from it. */
    private SparseIntArray given;
    private int[] table;
    /** The colors of menus and windows over the chat: not of this theme. */
    private boolean[] foreign;
    private final Map<Drawable, Drawable> tinted = new IdentityHashMap<>();
    private final Map<String, Bitmap> pictures = new HashMap<>();
    private final SpiderBubble in;
    private final SpiderBubble out;
    private final Drawable wallpaper;
    private final Typeface text;
    private final Typeface bold;
    private final long start = SystemClock.elapsedRealtime();

    private SpiderTheme(String key, File dir, SpiderThemeFormat.Manifest manifest) {
        this.key = key;
        this.dir = dir;
        this.manifest = manifest;
        loadColors();
        boolean hasIn = false, hasOut = false;
        for (SpiderThemeFormat.Look look : manifest.looks) {
            hasIn |= look.in != null;
            hasOut |= look.out != null;
        }
        in = hasIn ? new SpiderBubble(this, false) : null;
        out = hasOut ? new SpiderBubble(this, true) : null;
        wallpaper = loadWallpaper();
        text = font(manifest.fontText);
        bold = font(manifest.fontBold);
    }

    static SpiderTheme load(File dir) throws IOException, SpiderThemeFormat.ThemeException {
        return new SpiderTheme(dir.getName(), dir, SpiderThemeFormat.parse(read(new File(dir, SpiderThemeFormat.MANIFEST)), files(dir)));
    }

    /** The names of the files of an unpacked theme, as theme.json writes them. */
    static Set<String> files(File dir) {
        HashSet<String> result = new HashSet<>();
        collect(dir, "", result);
        return result;
    }

    private static void collect(File dir, String prefix, Set<String> result) {
        File[] list = dir.listFiles();
        if (list == null) {
            return;
        }
        for (File f : list) {
            if (f.isDirectory()) {
                collect(f, prefix + f.getName() + "/", result);
            } else {
                result.add(prefix + f.getName());
            }
        }
    }

    static String read(File file) throws IOException {
        try (InputStream stream = new FileInputStream(file)) {
            ByteArrayOutputStream buffer = new ByteArrayOutputStream();
            byte[] chunk = new byte[8192];
            int n;
            while ((n = stream.read(chunk)) > 0) {
                buffer.write(chunk, 0, n);
            }
            String s = buffer.toString("UTF-8");
            return s.startsWith("﻿") ? s.substring(1) : s;
        }
    }

    File file(String name) {
        return new File(dir, name);
    }

    String text(String name) throws IOException {
        return read(file(name));
    }

    // ---- colors -----------------------------------------------------------------------------------

    private void loadColors() {
        if (manifest.attheme != null) {
            SparseIntArray values = Theme.getThemeFileValues(file(manifest.attheme), null, null);
            for (int i = 0; i < values.size(); i++) {
                if (values.keyAt(i) >= 0) {
                    own.put(values.keyAt(i), values.valueAt(i));
                }
            }
        }
        for (Map.Entry<String, Integer> e : manifest.colors.entrySet()) {
            int k = ThemeColors.stringKeyToInt(e.getKey());
            if (k >= 0) {
                own.put(k, e.getValue());
            }
        }
        for (int i = own.size() - 1; i >= 0; i--) {
            String name = ThemeColors.getStringName(own.keyAt(i));
            if (name == null || !SpiderThemeFormat.isChatColor(name)) {
                own.removeAt(i);
            }
        }
        // Keep encryption lock and time/header indicators visible against transparent color overrides.
        for (int k : new int[]{
                Theme.key_chat_messagePanelIcons, Theme.key_chat_inTimeText, Theme.key_chat_outTimeText,
                Theme.key_chat_inTimeSelectedText, Theme.key_chat_outTimeSelectedText,
                Theme.key_actionBarDefaultTitle, Theme.key_actionBarDefaultIcon
        }) {
            if (own.indexOfKey(k) >= 0 && (own.get(k) >>> 24) < 0xA0) {
                own.put(k, own.get(k) | 0xFF000000);
            }
        }
        given = own.clone();
        if (!manifest.looks.isEmpty()) {
            SpiderThemeFormat.Look first = manifest.looks.get(0);
            if (first.in != null) {
                // other parts of the chat take the color of the bubble from here
                putIfMissing(Theme.key_chat_inBubble, plain(first.in));
                putIfMissing(Theme.key_chat_inBubbleSelected, plain(first.in));
            }
            if (first.out != null) {
                putIfMissing(Theme.key_chat_outBubble, plain(first.out));
                putIfMissing(Theme.key_chat_outBubbleSelected, plain(first.out));
                own.put(Theme.key_chat_outBubbleGradient1, 0);
                own.put(Theme.key_chat_outBubbleGradient2, 0);
                own.put(Theme.key_chat_outBubbleGradient3, 0);
                own.put(Theme.key_chat_outBubbleGradientAnimated, 0);
            }
            if (first.in != null) {
                complete("chat_in", own.get(Theme.key_chat_inBubble), Theme.key_chat_messageTextIn, Theme.key_chat_messageLinkIn, Theme.key_chat_inReplyNameText, Theme.key_chat_inTimeText);
            }
            if (first.out != null) {
                complete("chat_out", own.get(Theme.key_chat_outBubble), Theme.key_chat_messageTextOut, Theme.key_chat_messageLinkOut, Theme.key_chat_outReplyNameText, Theme.key_chat_outTimeText);
            }
        }
        if ("app".equals(manifest.base)) {
            return;
        }
        // A light or dark theme does not depend on the colors the phone's owner has now.
        final SparseIntArray base = "dark".equals(manifest.base) ? Theme.getThemeFileValues(null, "night.attheme", null) : new SparseIntArray();
        final SparseIntArray fallback = Theme.getFallbackKeys();
        final int[] defaults = Theme.getDefaultColors();
        final int[] all = new int[defaults.length];
        for (int k = 0; k < all.length; k++) {
            final int other = fallback.get(k, -1);
            if (own.indexOfKey(k) >= 0) {
                all[k] = own.get(k);
            } else if (base.indexOfKey(k) >= 0) {
                all[k] = base.get(k);
            } else if (other >= 0 && own.indexOfKey(other) >= 0) {
                all[k] = own.get(other);
            } else if (other >= 0 && base.indexOfKey(other) >= 0) {
                all[k] = base.get(other);
            } else if (!isChatColor(k)) {
                all[k] = 0; // never asked for, see hasColor
            } else {
                // Colors without a value (the background of service messages) stay empty: the chat works them out itself.
                all[k] = defaults[k] == 0 && other >= 0 ? Theme.getDefaultColor(other) : defaults[k];
            }
        }
        foreign = new boolean[all.length];
        for (int k = 0; k < all.length; k++) {
            foreign[k] = !isChatColor(k);
        }
        table = all;
    }

    /**
     * Telegram's colors inside a bubble are made for its own green, blue or white bubbles: on another one they get lost
     * (a white file icon in a white circle) or look foreign (blue captions on red). Whatever the author has not set is
     * made from the bubble, its text and the one accent the author did choose.
     */
    private void complete(String side, int bubbleColor, int textKey, int linkKey, int nameKey, int timeKey) {
        final int bubble = bubbleColor | 0xff000000;
        if (own.indexOfKey(textKey) < 0) {
            own.put(textKey, ColorUtils.calculateLuminance(bubble) > .4 ? 0xff16181c : 0xffffffff);
        }
        final int text = ColorUtils.compositeColors(own.get(textKey), bubble);
        int accent = own.indexOfKey(nameKey) >= 0 ? own.get(nameKey) : own.indexOfKey(linkKey) >= 0 ? own.get(linkKey) : text;
        accent = ColorUtils.compositeColors(accent, bubble);
        if (ColorUtils.calculateContrast(accent, bubble) < 2.5) {
            accent = text;
        }
        int quiet = own.indexOfKey(timeKey) >= 0 ? ColorUtils.compositeColors(own.get(timeKey), bubble) : ColorUtils.blendARGB(text, bubble, .32f);
        if (ColorUtils.calculateContrast(quiet, bubble) < 2.2) {
            quiet = ColorUtils.blendARGB(text, bubble, .25f);
        }
        putIfMissing(linkKey, accent);
        final int count = Theme.getDefaultColors().length;
        for (int k = 0; k < count; k++) {
            final String name = own.indexOfKey(k) >= 0 ? null : ThemeColors.getStringName(k);
            if (name == null || !name.startsWith(side) || name.length() == side.length() || !Character.isUpperCase(name.charAt(side.length()))) {
                continue;
            }
            // The selected state looks like the usual one: the whole bubble changes its color then.
            switch (name.substring(side.length()).replace("Selected", "")) {
                case "FileNameText":
                case "AudioTitleText":
                case "ContactNameText":
                case "ForwardedNameText":
                case "ViaBotNameText":
                case "PsaNameText":
                case "SiteNameText":
                case "ReplyNameText":
                case "ReplyLine":
                case "PreviewLine":
                case "PreviewInstantText":
                case "Quote":
                case "Instant":
                case "SentCheckRead":
                case "SpokenWord":
                case "Loader":
                case "ContactBackground":
                case "AudioSeekbarFill":
                case "VoiceSeekbarFill":
                case "ReactionButtonBackground":
                case "ReactionButtonText":
                case "TextSelectionCursor":
                    own.put(k, accent);
                    break;
                case "MediaIcon":
                case "ContactIcon":
                case "AudioProgress":
                case "FileProgress":
                    own.put(k, bubble); // these lie on a circle of the accent color
                    break;
                case "TimeText":
                case "FileInfoText":
                case "AudioPerfomerText":
                case "AudioDurationText":
                case "ContactPhoneText":
                case "VenueInfoText":
                case "ReplyMediaMessageText":
                case "AdminText":
                case "Views":
                case "Menu":
                case "SentCheck":
                case "SentClock":
                case "ArticleDetailsArrow":
                    own.put(k, quiet);
                    break;
                case "ReplyMessageText":
                    own.put(k, text);
                    break;
                case "AudioSeekbar":
                case "AudioCacheSeekbar":
                case "VoiceSeekbar":
                case "Divider":
                case "TableBorder":
                case "ArticleDetailsLine":
                case "ArticleCodeScrollbar":
                    own.put(k, ColorUtils.setAlphaComponent(text, 0x48));
                    break;
                case "FileBackground":
                case "TableBackground":
                case "ArticleCodeBackground":
                case "ArticleCodeScrollbarBackground":
                case "BubbleLocationPlaceholder":
                    own.put(k, ColorUtils.setAlphaComponent(text, 0x18));
                    break;
                case "CodeBackground":
                    // an opaque color for incoming messages (Telegram thins it itself), a thin one for outgoing
                    own.put(k, "chat_in".equals(side) ? text : ColorUtils.setAlphaComponent(text, 0x18));
                    break;
                case "TextSelectionHighlight":
                case "LinkSelectBackground":
                    own.put(k, ColorUtils.setAlphaComponent(accent, 0x44));
                    break;
            }
        }
        // "TextSelected" of a chosen reaction lost its "Selected" above: it stands on the accent color
        final int chosen = ThemeColors.stringKeyToInt(side + "ReactionButtonTextSelected");
        if (chosen >= 0 && !manifest.colors.containsKey(side + "ReactionButtonTextSelected")) {
            own.put(chosen, bubble);
        }
    }

    boolean isSet(int k) {
        return given.indexOfKey(k) >= 0;
    }

    /** Whether this theme, chosen for all chats, also colors the rest of the app. */
    boolean paintsApp() {
        return manifest.paintApp && !"app".equals(manifest.base);
    }

    /** Telegram's light or dark colors; 0 where that theme leaves the color to others. */
    static int[] baseColors(boolean dark) {
        final SparseIntArray base = dark ? Theme.getThemeFileValues(null, "night.attheme", null) : new SparseIntArray();
        final int[] defaults = Theme.getDefaultColors();
        final int[] result = new int[defaults.length];
        for (int k = 0; k < result.length; k++) {
            if (base.indexOfKey(k) >= 0) {
                result[k] = base.get(k);
            } else if (!dark || !Theme.hasFallback(k) && !SpiderRamp.isGrey(defaults[k])) {
                result[k] = defaults[k]; // a grey of the light theme says nothing about the dark one
            }
        }
        return result;
    }

    private static boolean isChatColor(int k) {
        final String name = ThemeColors.getStringName(k);
        return name != null && SpiderThemeFormat.isChatColor(name);
    }

    private void putIfMissing(int k, int color) {
        if (own.indexOfKey(k) < 0) {
            own.put(k, color);
        }
    }

    private static int plain(SpiderThemeFormat.Bubble b) {
        SpiderThemeFormat.Fill f = b.fills.get(0);
        int color = f.colors.length > 0 ? f.colors[0] : "shader".equals(f.type) ? f.fallback : f.color;
        return color == 0 ? 0xff808080 : color | 0xff000000;
    }

    public boolean hasColor(int k) {
        return table != null ? k >= 0 && k < table.length && !foreign[k] : own.indexOfKey(k) >= 0;
    }

    public int color(int k) {
        return table != null ? table[k] : own.get(k);
    }

    public boolean isDark() {
        return "app".equals(manifest.base) ? Theme.isCurrentThemeDark() : "dark".equals(manifest.base);
    }

    /** Telegram has one set of icons for the incoming messages of all chats, in the colors of the app: a copy in the theme's. */
    public Drawable tinted(Drawable shared, int colorKey) {
        if (shared == null || !hasColor(colorKey)) {
            return shared;
        }
        Drawable copy = tinted.get(shared);
        if (copy == null) {
            final Drawable.ConstantState state = shared.getConstantState();
            if (state == null) {
                return shared;
            }
            copy = state.newDrawable().mutate();
            Theme.setDrawableColor(copy, color(colorKey));
            tinted.put(shared, copy);
        }
        return copy;
    }

    /** The names in "colors" that Telegram does not know. */
    static List<String> unknownColors(SpiderThemeFormat.Manifest manifest) {
        ArrayList<String> result = new ArrayList<>();
        for (String name : manifest.colors.keySet()) {
            if (ThemeColors.stringKeyToInt(name) < 0) {
                result.add(name);
            }
        }
        return result;
    }

    // ---- pictures and fonts -----------------------------------------------------------------------

    Bitmap picture(String name) {
        if (pictures.containsKey(name)) {
            return pictures.get(name);
        }
        // Textures and icons are small (checked at import) and read whole: "slice" counts their pixels.
        Bitmap bitmap = decode(file(name), Integer.MAX_VALUE, Integer.MAX_VALUE);
        pictures.put(name, bitmap);
        return bitmap;
    }

    /** At most about the given size: a picture of 8000 px does not need 250 MB of memory. */
    static Bitmap decode(File file, int width, int height) {
        try {
            BitmapFactory.Options options = new BitmapFactory.Options();
            options.inJustDecodeBounds = true;
            BitmapFactory.decodeFile(file.getPath(), options);
            if (options.outWidth <= 0 || options.outHeight <= 0) {
                return null;
            }
            options.inSampleSize = 1;
            while (options.outWidth / (options.inSampleSize * 2) >= width && options.outHeight / (options.inSampleSize * 2) >= height
                    || options.outWidth / options.inSampleSize > 4096 || options.outHeight / options.inSampleSize > 4096) {
                options.inSampleSize *= 2;
            }
            options.inJustDecodeBounds = false;
            options.inScaled = false;
            options.inMutable = true; // the wallpaper is darkened in place, without a second copy in memory
            return BitmapFactory.decodeFile(file.getPath(), options);
        } catch (Throwable e) {
            FileLog.e(e);
            return null;
        }
    }

    private Typeface font(String name) {
        if (name == null) {
            return null;
        }
        try {
            return Typeface.createFromFile(file(name));
        } catch (Throwable e) {
            FileLog.e(e);
            return null;
        }
    }

    public boolean hasFont() {
        return text != null || bold != null || manifest.fontScale != 1f || manifest.letterSpacing != 0;
    }

    public Typeface textFont() {
        return text;
    }

    Typeface boldFont() {
        return bold;
    }

    // ---- background -------------------------------------------------------------------------------

    public boolean hasAnimatedBackground() {
        return manifest.background != null && manifest.background.animated();
    }

    /** What stands behind the messages, and for an animated background its picture; null: the user's own wallpaper. */
    public Drawable wallpaper() {
        return wallpaper;
    }

    private Drawable loadWallpaper() {
        final SpiderThemeFormat.Background b = manifest.background;
        if (b == null) {
            return null;
        }
        float dim = b.dim;
        if (!b.clips.isEmpty() && b.clips.get(0).dim >= 0) {
            dim = b.clips.get(0).dim;
        }
        try {
            switch (b.type) {
                case "color":
                    return new ColorDrawable(dimmed(b.colors[0], dim));
                case "gradient":
                    return gradient(b, dim);
                case "mesh": {
                    int last = b.colors.length > 3 ? dimmed(b.colors[3], dim) : 0;
                    return new MotionBackgroundDrawable(dimmed(b.colors[0], dim), dimmed(b.colors[1], dim), dimmed(b.colors[2], dim), last, false);
                }
                default: {
                    String name = "image".equals(b.type) ? b.file : b.poster != null ? b.poster : AUTO_POSTER;
                    Bitmap bitmap = decode(file(name), AndroidUtilities.displaySize.x, AndroidUtilities.displaySize.y);
                    if (bitmap == null) {
                        return new ColorDrawable(0xff000000);
                    }
                    if (b.blur > 0) {
                        // A blurred picture has no details: a small one looks the same and is quick to blur.
                        float k = Math.min(1, 480f / Math.max(bitmap.getWidth(), bitmap.getHeight()));
                        bitmap = Bitmap.createScaledBitmap(bitmap, Math.max(1, Math.round(bitmap.getWidth() * k)), Math.max(1, Math.round(bitmap.getHeight() * k)), true);
                    }
                    Bitmap result = bitmap.isMutable() && bitmap.getConfig() == Bitmap.Config.ARGB_8888 ? bitmap : bitmap.copy(Bitmap.Config.ARGB_8888, true);
                    if (b.blur > 0) {
                        Utilities.stackBlurBitmap(result, Math.max(1, Math.round(b.blur)));
                    }
                    if (dim > 0) {
                        new Canvas(result).drawColor(Color.argb(Math.round(dim * 255), 0, 0, 0));
                    }
                    result.setHasAlpha(false);
                    return new BitmapDrawable(ApplicationLoader.applicationContext.getResources(), result);
                }
            }
        } catch (Throwable e) {
            FileLog.e(e);
            return new ColorDrawable(0xff000000);
        }
    }

    private static int dimmed(int color, float dim) {
        return ColorUtils.blendARGB(color, 0xff000000, dim);
    }

    private static Drawable gradient(SpiderThemeFormat.Background b, float dim) {
        final int w = Math.max(1, AndroidUtilities.displaySize.x / 3), h = Math.max(1, AndroidUtilities.displaySize.y / 3);
        int[] colors = new int[b.colors.length];
        for (int i = 0; i < colors.length; i++) {
            colors[i] = dimmed(b.colors[i], dim);
        }
        double a = Math.toRadians(b.angle);
        float dx = (float) Math.sin(a), dy = (float) -Math.cos(a);
        float length = (Math.abs(w * dx) + Math.abs(h * dy)) / 2;
        Paint paint = new Paint(Paint.DITHER_FLAG);
        paint.setShader(new LinearGradient(w / 2f - dx * length, h / 2f - dy * length, w / 2f + dx * length, h / 2f + dy * length, colors, null, Shader.TileMode.CLAMP));
        Bitmap bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        new Canvas(bitmap).drawRect(0, 0, w, h, paint);
        bitmap.setHasAlpha(false);
        return new BitmapDrawable(ApplicationLoader.applicationContext.getResources(), bitmap);
    }

    /** Seconds for the shaders of bubbles; they stand still unless the theme asks for movement. */
    float time() {
        return manifest.bubbleFps <= 0 ? 0 : (SystemClock.elapsedRealtime() - start) / 1000f;
    }

    // ---- what the chat draws ----------------------------------------------------------------------

    /** Gives the bubbles and the icons of one chat the look of the theme. */
    public void dress(Map<String, Drawable> drawables) {
        bubble(drawables, in, Theme.key_drawable_msgIn, Theme.key_drawable_msgInSelected, Theme.key_drawable_msgInMedia, Theme.key_drawable_msgInMediaSelected);
        bubble(drawables, out, Theme.key_drawable_msgOut, Theme.key_drawable_msgOutSelected, Theme.key_drawable_msgOutMedia, Theme.key_drawable_msgOutMediaSelected);
        icon(drawables, "check", Theme.key_drawable_msgOutCheck, Theme.key_drawable_msgOutCheckSelected, Theme.key_drawable_msgStickerCheck);
        icon(drawables, "checkRead", Theme.key_drawable_msgOutCheckRead, Theme.key_drawable_msgOutCheckReadSelected);
        icon(drawables, "halfCheck", Theme.key_drawable_msgOutHalfCheck, Theme.key_drawable_msgOutHalfCheckSelected, Theme.key_drawable_msgStickerHalfCheck);
        icon(drawables, "share", Theme.key_drawable_shareIcon);
        icon(drawables, "reply", Theme.key_drawable_replyIcon);
        icon(drawables, "go", Theme.key_drawable_goIcon);
        icon(drawables, "error", Theme.key_drawable_msgError);
    }

    private static void bubble(Map<String, Drawable> drawables, SpiderBubble bubble, String... names) {
        for (String name : names) {
            Drawable d = drawables.get(name);
            if (d instanceof MessageDrawable) {
                ((MessageDrawable) d).spiderBubble = bubble;
            }
        }
    }

    private void icon(Map<String, Drawable> drawables, String icon, String... names) {
        for (String name : names) {
            Drawable old = drawables.get(name);
            if (old == null) {
                continue;
            }
            Drawable own = icon(icon, old.getIntrinsicWidth(), old.getIntrinsicHeight());
            if (own == null) {
                return;
            }
            int colorKey = Theme.getThemeDrawableColorKey(name);
            if (colorKey >= 0) {
                Theme.setDrawableColor(own, hasColor(colorKey) ? color(colorKey) : Theme.getColor(colorKey));
            }
            drawables.put(name, own);
        }
    }

    /** An icon of the theme in the place of one of Telegram's; null: the theme has none. */
    public Drawable icon(String name, int width, int height) {
        SpiderThemeFormat.Icon icon = manifest.icons.get(name);
        Bitmap bitmap = icon == null ? null : picture(icon.file);
        return bitmap == null ? null : new IconDrawable(bitmap, width, height, icon.tint);
    }

    private static final class IconDrawable extends Drawable {
        private final Bitmap bitmap;
        private final int width;
        private final int height;
        private final boolean tint;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
        private final Rect dst = new Rect();

        IconDrawable(Bitmap bitmap, int width, int height, boolean tint) {
            this.bitmap = bitmap;
            this.width = width;
            this.height = height;
            this.tint = tint;
        }

        @Override
        public void draw(Canvas canvas) {
            Rect b = getBounds();
            float k = Math.min(b.width() / (float) bitmap.getWidth(), b.height() / (float) bitmap.getHeight());
            int w = Math.round(bitmap.getWidth() * k), h = Math.round(bitmap.getHeight() * k);
            dst.set(b.centerX() - w / 2, b.centerY() - h / 2, b.centerX() - w / 2 + w, b.centerY() - h / 2 + h);
            canvas.drawBitmap(bitmap, null, dst, paint);
        }

        @Override
        public void setAlpha(int alpha) {
            paint.setAlpha(alpha);
        }

        @Override
        public int getAlpha() {
            return paint.getAlpha();
        }

        @Override
        public void setColorFilter(ColorFilter filter) {
            if (tint) {
                paint.setColorFilter(filter);
            }
        }

        @Override
        public int getIntrinsicWidth() {
            return width;
        }

        @Override
        public int getIntrinsicHeight() {
            return height;
        }

        @Override
        public int getOpacity() {
            return PixelFormat.TRANSLUCENT;
        }
    }
}
