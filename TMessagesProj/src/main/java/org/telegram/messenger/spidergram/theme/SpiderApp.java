/*
 * Spidergram: custom chat themes (.spidertheme).
 * Licensed under GNU GPL v. 2 or later, like the rest of this source tree.
 */

package org.telegram.messenger.spidergram.theme;

import android.app.Activity;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.util.SparseIntArray;

import org.json.JSONObject;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.Utilities;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.ActionBar.ThemeColors;
import org.telegram.utils.wallpaper.drawable.MotionBackgroundDrawable;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

/**
 * The theme of all chats also colors the rest of the app: the list of chats, the settings, menus and windows.
 * Telegram builds its table of colors as always and the theme's colors are laid over it at the end (see
 * {@link #paint}); Telegram's own theme is not touched and is back as soon as nothing is laid over it. The colors are
 * worked out once, when the theme is chosen, and kept in a small file.
 */
final class SpiderApp {

    /** Grows when the colors are worked out differently: they are made anew then. */
    private static final int VERSION = 1;
    private static final String PREF_BEFORE = "spiderThemesBefore";
    private static final String PREF_SHOWN = "spiderThemesShown";
    /** The theme for which the app was switched to light or dark; also remembered between starts. */
    private static String shownKey;

    /** White letters and icons lie on these. */
    private static final Set<String> FILLS = new HashSet<>(Arrays.asList(
            "featuredStickers_addButton", "featuredStickers_addButton2", "featuredStickers_addButtonPressed", "chats_unreadCounter", "chats_actionBackground",
            "chats_actionPressedBackground", "chats_archiveBackground", "chats_archivePullDownBackgroundActive", "switchTrackChecked", "switch2TrackChecked",
            "switchTrackBlueChecked", "checkbox", "checkboxSquareBackground", "dialogCheckboxSquareBackground", "dialogRoundCheckBox", "dialogFloatingButton",
            "dialogFloatingButtonPressed", "picker_badge", "passport_authorizeBackground", "contacts_inviteBackground", "profile_actionBackground",
            "chat_goDownButtonCounterBackground", "chat_attachCheckBoxBackground", "topics_unreadCounter"));
    private static final Set<String> ON_FILLS = new HashSet<>(Arrays.asList(
            "featuredStickers_buttonText", "chats_unreadCounterText", "chats_actionIcon", "checkboxCheck", "checkboxSquareCheck", "dialogRoundCheckBoxCheck",
            "dialogCheckboxSquareCheck", "dialogFloatingIcon", "picker_badgeText", "chats_mentionIcon", "chats_archiveText", "passport_authorizeText",
            "contacts_inviteText", "chats_archiveIcon", "chat_attachCheckBoxCheck", "chat_goDownButtonCounter"));
    /** Colors that mean somebody or something, or belong to a screen with a look of its own. */
    private static final String[] LEFT_ALONE = {"avatar_", "color_", "premium", "stories_", "voipgroup_", "statisticChartLine", "gift_", "code_", "chat_wallpaper", "chat_serviceBackground", "wallet_"};

    private static String loadedKey;
    private static SparseIntArray loaded;
    private static boolean loadedDark;

    private SpiderApp() {
    }

    // ---- Telegram builds its colors ---------------------------------------------------------------

    /** @return whether the colors of a custom theme lie in the table now */
    static synchronized boolean paint(SparseIntArray table, boolean dark) {
        final String key = SpiderThemes.forAll();
        if (key.isEmpty()) {
            loadedKey = null;
            loaded = null;
            return false;
        }
        // The person may have switched to the other mode (day or night): then Telegram shows its own colors.
        if (!load(key) || loadedDark != dark) {
            return false;
        }
        for (int i = 0; i < loaded.size(); i++) {
            table.put(loaded.keyAt(i), loaded.valueAt(i));
        }
        return true;
    }

    private static boolean load(String key) {
        if (key.equals(loadedKey)) {
            return loaded != null;
        }
        loadedKey = key;
        loaded = null;
        final File file = file(key);
        if (file.exists()) {
            final SparseIntArray colors = Theme.getThemeFileValues(file, null, null);
            colors.delete(Theme.key_wallpaperFileOffset);
            if (colors.size() > 100) {
                loaded = colors;
                loadedDark = SpiderRamp.isDark(colors.get(Theme.key_windowBackgroundWhite));
            }
        }
        return loaded != null;
    }

    private static File appDir() {
        File dir = new File(ApplicationLoader.getFilesDirFixed(), "spiderthemes_app");
        dir.mkdirs();
        return dir;
    }

    private static File file(String key) {
        return new File(appDir(), key + "_v" + VERSION + ".colors.txt");
    }

    static void deleteFile(String key) {
        if (key == null || key.isEmpty()) {
            return;
        }
        file(key).delete();
        synchronized (SpiderApp.class) {
            if (key.equals(loadedKey)) {
                loadedKey = null;
                loaded = null;
            }
        }
    }

    // ---- a theme is chosen or not any more --------------------------------------------------------

    /** Brings the app in line with the choice; called after every change of it and at the start. */
    static void sync() {
        Utilities.globalQueue.postRunnable(() -> {
            final String key = SpiderThemes.forAll();
            if (!key.isEmpty() && !file(key).exists()) {
                final SpiderTheme theme = SpiderThemes.get(key);
                if (theme != null && theme.paintsApp()) {
                    write(theme);
                    synchronized (SpiderApp.class) {
                        loadedKey = null;
                    }
                }
            }
            AndroidUtilities.runOnUIThread(SpiderApp::show, 250);
        });
    }

    private static void show() {
        final String key = SpiderThemes.forAll();
        final boolean wanted, dark;
        synchronized (SpiderApp.class) {
            wanted = !key.isEmpty() && load(key);
            dark = loadedDark;
            if (key.isEmpty()) {
                loadedKey = null; // without a theme paint() is not even called
                loaded = null;
            }
        }
        if (!wanted) {
            final Theme.ThemeInfo before = restore();
            if (Theme.isSpiderPalette() || before != null) {
                Theme.switchThemeWithReveal(before != null ? before : Theme.getActiveTheme(), false, -1, null);
            }
            return;
        }
        final Theme.ThemeInfo active = Theme.getActiveTheme();
        final boolean otherMode = active.isDark() != dark;
        if (key.equals(shownKey) && (otherMode || Theme.isSpiderPalette())) {
            return; // all is well, or the person has switched Telegram to the other mode with this theme on: let it be
        }
        remember();
        shownKey = key;
        MessagesController.getGlobalMainSettings().edit().putString(PREF_SHOWN, key).apply();
        Theme.switchThemeWithReveal(otherMode ? other(dark) : active, false, -1, null);
    }

    /** At the start: nothing happens unless the colors are missing (the app was updated). */
    static void onStart() {
        shownKey = MessagesController.getGlobalMainSettings().getString(PREF_SHOWN, null);
        sync();
    }

    /** What Telegram looked like before the first custom theme. */
    private static void remember() {
        final SharedPreferences prefs = MessagesController.getGlobalMainSettings();
        if (!prefs.contains(PREF_BEFORE)) {
            try {
                prefs.edit().putString(PREF_BEFORE, new JSONObject()
                        .put("day", Theme.getCurrentTheme().getKey())
                        .put("active", Theme.getActiveTheme().getKey())
                        .put("night", Theme.selectedAutoNightType).toString()).apply();
            } catch (Exception e) {
                FileLog.e(e);
            }
        }
        if (Theme.selectedAutoNightType != Theme.AUTO_NIGHT_TYPE_NONE) {
            // as when one of Telegram's own themes is chosen by hand
            setAutoNight(Theme.AUTO_NIGHT_TYPE_NONE);
        }
    }

    private static Theme.ThemeInfo restore() {
        final SharedPreferences prefs = MessagesController.getGlobalMainSettings();
        final String json = prefs.getString(PREF_BEFORE, null);
        shownKey = null;
        if (json == null) {
            return null;
        }
        prefs.edit().remove(PREF_BEFORE).remove(PREF_SHOWN).apply();
        try {
            final JSONObject o = new JSONObject(json);
            final int night = o.optInt("night", Theme.AUTO_NIGHT_TYPE_NONE);
            Theme.ThemeInfo theme = Theme.getTheme(o.optString(night == Theme.AUTO_NIGHT_TYPE_NONE ? "active" : "day"));
            if (night != Theme.AUTO_NIGHT_TYPE_NONE) {
                setAutoNight(night);
                AndroidUtilities.runOnUIThread(() -> Theme.checkAutoNightThemeConditions(true), 1200);
            }
            return theme;
        } catch (Exception e) {
            FileLog.e(e);
            return null;
        }
    }

    /** One of Telegram's themes was chosen by hand: there is nothing to go back to. */
    static void forget() {
        MessagesController.getGlobalMainSettings().edit().remove(PREF_BEFORE).remove(PREF_SHOWN).apply();
        shownKey = null;
    }

    private static void setAutoNight(int type) {
        Theme.selectedAutoNightType = type;
        Theme.saveAutoNightThemeConfig();
        Theme.cancelAutoNightThemeCallbacks();
    }

    /** The light or dark theme of Telegram that was used last. */
    private static Theme.ThemeInfo other(boolean dark) {
        final SharedPreferences prefs = ApplicationLoader.applicationContext.getSharedPreferences("themeconfig", Activity.MODE_PRIVATE);
        final String name = dark ? prefs.getString("lastDarkTheme", "Dark Blue") : prefs.getString("lastDayTheme", "Blue");
        Theme.ThemeInfo theme = Theme.getTheme(name);
        if (theme == null || theme.isDark() != dark) {
            theme = Theme.getTheme(dark ? "Dark Blue" : "Blue");
        }
        return theme != null ? theme : Theme.getActiveTheme();
    }

    // ---- the colors -------------------------------------------------------------------------------

    private static void write(SpiderTheme theme) {
        final SparseIntArray colors = build(theme);
        final StringBuilder sb = new StringBuilder();
        for (int i = 0; i < colors.size(); i++) {
            final String name = ThemeColors.getStringName(colors.keyAt(i));
            if (name != null) {
                sb.append(name).append('=').append(colors.valueAt(i)).append('\n');
            }
        }
        final File file = file(theme.key);
        final File temp = new File(file.getPath() + ".tmp");
        try (FileOutputStream out = new FileOutputStream(temp)) {
            out.write(sb.toString().getBytes("UTF-8"));
        } catch (IOException e) {
            FileLog.e(e);
            return;
        }
        temp.renameTo(file);
    }

    private static SparseIntArray build(SpiderTheme theme) {
        final SpiderThemeFormat.Manifest m = theme.manifest;
        final int bubble = theme.color(Theme.key_chat_inBubble);
        final int surface = m.appSurface != 0 ? m.appSurface : theme.isSet(Theme.key_chat_messagePanelBackground) ? theme.color(Theme.key_chat_messagePanelBackground) : bubble;
        final int text = m.appText != 0 ? m.appText : theme.isSet(Theme.key_chat_messagePanelText) ? theme.color(Theme.key_chat_messagePanelText) : theme.color(Theme.key_chat_messageTextIn);
        // The lists decide whether the app is light or dark, not the "base" of the chats: a dark chat may have a light panel.
        final int[] base = SpiderTheme.baseColors(SpiderRamp.isDark(surface));
        final int[] anchors = {base[Theme.key_windowBackgroundGray], base[Theme.key_windowBackgroundWhite], base[Theme.key_windowBackgroundWhiteBlackText], base[Theme.key_featuredStickers_addButton]};
        int accent = m.appAccent;
        for (int k : new int[]{Theme.key_chat_inReplyNameText, Theme.key_chat_messageLinkIn, Theme.key_chat_messagePanelSend}) {
            if (accent == 0 && theme.isSet(k)) {
                accent = theme.color(k);
            }
        }
        if (accent == 0 && !m.looks.isEmpty()) {
            accent = theme.color(Theme.key_chat_outBubble);
        }
        final SpiderRamp ramp = new SpiderRamp(m.appBackground != 0 ? m.appBackground : average(theme.wallpaper(), surface), surface, text, accent == 0 ? anchors[3] : accent, anchors);

        final SparseIntArray result = new SparseIntArray(base.length);
        for (int k = 0; k < base.length; k++) {
            final String name = ThemeColors.getStringName(k);
            if (name == null || isLeftAlone(name)) {
                continue;
            }
            final boolean fromChat = name.startsWith("chat_") && theme.hasColor(k);
            if (base[k] == 0 && !fromChat) {
                continue;
            }
            if (ON_FILLS.contains(name)) {
                result.put(k, 0xffffffff);
            } else if (FILLS.contains(name) && !SpiderRamp.isGrey(base[k])) {
                result.put(k, ramp.fill);
            } else if (fromChat) {
                result.put(k, theme.color(k));
            } else {
                result.put(k, ramp.map(base[k]));
            }
        }
        if (m.appBackground != 0) {
            result.put(Theme.key_windowBackgroundGray, SpiderRamp.opaque(m.appBackground));
        }
        // what the author has set by name outside the chats
        for (java.util.Map.Entry<String, Integer> e : m.colors.entrySet()) {
            final int k = ThemeColors.stringKeyToInt(e.getKey());
            if (k >= 0 && !isLeftAlone(e.getKey())) {
                result.put(k, e.getValue());
            }
        }
        // Telegram and Spidergram security indicators count on these being solid/visible
        for (int k : new int[]{
                Theme.key_windowBackgroundWhite, Theme.key_windowBackgroundGray,
                Theme.key_actionBarDefault, Theme.key_actionBarDefaultArchived,
                Theme.key_actionBarDefaultTitle, Theme.key_actionBarDefaultIcon,
                Theme.key_windowBackgroundWhiteBlackText, Theme.key_dialogBackground, Theme.key_dialogTextBlack,
                Theme.key_chats_name, Theme.key_chats_muteIcon, Theme.key_chat_messagePanelIcons
        }) {
            if (result.indexOfKey(k) >= 0) {
                result.put(k, SpiderRamp.opaque(result.get(k)));
            }
        }
        for (int k : new int[]{Theme.key_windowBackgroundWhite, Theme.key_windowBackgroundGray, Theme.key_actionBarDefault, Theme.key_actionBarDefaultArchived}) {
            result.put(k, SpiderRamp.opaque(result.get(k, ramp.surface)));
        }
        return result;
    }

    private static boolean isLeftAlone(String name) {
        for (String prefix : LEFT_ALONE) {
            if (name.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }

    /** What color the wallpaper is on the whole. */
    private static int average(Drawable wallpaper, int none) {
        if (wallpaper instanceof ColorDrawable) {
            return ((ColorDrawable) wallpaper).getColor();
        }
        if (wallpaper instanceof MotionBackgroundDrawable) {
            final int[] colors = ((MotionBackgroundDrawable) wallpaper).getColors();
            return SpiderRamp.mix(SpiderRamp.mix(colors[0], colors[1], .5f), colors[2], .33f);
        }
        if (wallpaper instanceof BitmapDrawable) {
            final Bitmap src = ((BitmapDrawable) wallpaper).getBitmap();
            final Bitmap small = Bitmap.createScaledBitmap(src, 16, 16, true);
            int r = 0, g = 0, b = 0;
            for (int i = 0; i < 256; i++) {
                final int c = small.getPixel(i % 16, i / 16);
                r += c >> 16 & 255;
                g += c >> 8 & 255;
                b += c & 255;
            }
            if (small != src) {
                small.recycle();
            }
            return 0xff000000 | r / 256 << 16 | g / 256 << 8 | b / 256;
        }
        return none;
    }
}
