/*
 * Spidergram: custom chat themes (.spidertheme).
 * Licensed under GNU GPL v. 2 or later, like the rest of this source tree.
 */

package org.telegram.messenger.spidergram.theme;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.media.MediaMetadataRetriever;
import android.os.Build;
import android.text.Spannable;
import android.text.SpannableString;
import android.text.Spanned;
import android.text.TextUtils;

import org.json.JSONObject;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.Utilities;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * Which custom themes are installed and where they are used.
 * <p>
 * The rule that matters most: without a chosen theme nothing of this works. {@link #active()} is then one
 * read of a variable, no file is opened, nothing is loaded, and every hook in the chat stops at it or at a
 * field that is null. Choosing one of Telegram's themes lets go of everything the custom one had in memory.
 */
public final class SpiderThemes {

    private static final String PREF = "spiderThemes";
    private static final String PREF_INSTALLED = "spiderThemesInstalled";
    /** The chat stands a theme for so long: it is not the reason the app dies. */
    private static final long GUARD_MS = 8000;
    private static final int GUARD_LIMIT = 3;

    /** Where the themes are used. Never changed, only replaced. */
    private static final class Choice {
        String all = "";
        final Map<Long, String> chats = new HashMap<>();
    }

    /** Why the moving background of the last opened chat stands still; null when it plays. */
    static volatile String backgroundProblem;

    private static volatile boolean known;
    private static volatile Choice choice;

    /** The themes in memory, the last used one at the end. */
    private static final LinkedHashMap<String, SpiderTheme> loaded = new LinkedHashMap<>(4, .75f, true);
    private static final int KEEP = 2;
    private static final HashSet<String> broken = new HashSet<>();
    private static boolean guardChecked;
    private static boolean started;

    private SpiderThemes() {
    }

    // ---- what is used where -----------------------------------------------------------------------

    /** Whether any custom theme is in use. Cheap enough to be asked for every message. */
    public static boolean active() {
        if (!known) {
            readChoice();
        }
        return choice != null;
    }

    private static synchronized void readChoice() {
        if (known) {
            return;
        }
        Choice c = null;
        try {
            // These settings are in memory anyway: no file is read for this.
            String json = MessagesController.getGlobalMainSettings().getString(PREF, null);
            if (json != null) {
                c = new Choice();
                JSONObject o = new JSONObject(json);
                c.all = o.optString("all", "");
                JSONObject chats = o.optJSONObject("chats");
                if (chats != null && chats.length() > 0) {
                    // Per-chat Spidergram theme entry was removed from the chat menu:
                    // reset any previously saved per-chat themes on upgrade while keeping the global theme.
                    save(c);
                    known = true;
                    return;
                }
            }
        } catch (Exception e) {
            FileLog.e(e);
            c = null;
        }
        choice = isEmpty(c) ? null : c;
        known = true;
    }

    private static boolean isEmpty(Choice c) {
        if (c == null) {
            return true;
        }
        if (!c.all.isEmpty()) {
            return false;
        }
        for (String key : c.chats.values()) {
            if (!key.isEmpty()) {
                return false;
            }
        }
        return true;
    }

    /** The theme for all chats, "" if there is none. */
    public static String forAll() {
        active();
        final Choice c = choice;
        return c == null ? "" : c.all;
    }

    /** The theme of one chat: its key, "" when it has none on purpose, null when it is like all the others. */
    public static String forChat(long dialogId) {
        active();
        final Choice c = choice;
        return c == null ? null : c.chats.get(dialogId);
    }

    private static String keyFor(long dialogId) {
        Choice c = choice;
        if (c == null) {
            return "";
        }
        String own = c.chats.get(dialogId);
        return own != null ? own : c.all;
    }

    /**
     * @param dialogId 0: all chats
     * @param key      "" for no custom theme (for all chats: also not in those that have chosen one of their own),
     *                 null (one chat only) to be like all the others
     */
    public static void use(long dialogId, String key) {
        active();
        synchronized (SpiderThemes.class) {
            Choice old = choice;
            Choice c = new Choice();
            if (old != null) {
                c.all = old.all;
                c.chats.putAll(old.chats);
            }
            if (dialogId == 0) {
                c.all = key == null ? "" : key;
                if (c.all.isEmpty()) {
                    c.chats.clear();
                }
            } else if (key == null) {
                c.chats.remove(dialogId);
            } else {
                c.chats.put(dialogId, key);
            }
            save(c);
        }
        if (!TextUtils.isEmpty(key)) {
            synchronized (loaded) {
                broken.remove(key);
            }
            guardEnd();
        }
        onChanged();
    }

    /** One of Telegram's own themes was chosen: the custom ones are over, in every chat. */
    public static void onTelegramThemeChosen() {
        if (active()) {
            SpiderApp.forget();
            use(0, "");
        }
    }

    /** How many chats have a theme of their own. */
    static int ownCount() {
        active();
        int count = 0;
        final Choice c = choice;
        if (c != null) {
            for (String key : c.chats.values()) {
                count += key.isEmpty() ? 0 : 1;
            }
        }
        return count;
    }

    /** What is chosen now, to come back to it. */
    static Object snapshot() {
        active();
        return choice;
    }

    static void restore(Object snapshot) {
        synchronized (SpiderThemes.class) {
            final Choice c = new Choice();
            if (snapshot != null) {
                c.all = ((Choice) snapshot).all;
                c.chats.putAll(((Choice) snapshot).chats);
            }
            save(c);
        }
        onChanged();
    }

    /** The same for one chat, whose sheet with Telegram's themes is just closing. */
    public static void onTelegramThemeChosen(long dialogId) {
        if (active() && !keyFor(dialogId).isEmpty()) {
            AndroidUtilities.runOnUIThread(() -> use(dialogId, ""), 500);
        }
    }

    private static void save(Choice c) {
        if (c.all.isEmpty()) {
            // "none, unlike the others" means nothing when the others have none
            c.chats.values().removeAll(Collections.singleton(""));
        }
        if (isEmpty(c)) {
            choice = null;
            MessagesController.getGlobalMainSettings().edit().remove(PREF).apply();
            return;
        }
        choice = c;
        try {
            JSONObject chats = new JSONObject();
            for (Map.Entry<Long, String> e : c.chats.entrySet()) {
                chats.put(String.valueOf(e.getKey()), e.getValue());
            }
            MessagesController.getGlobalMainSettings().edit().putString(PREF, new JSONObject().put("all", c.all).put("chats", chats).toString()).apply();
        } catch (Exception e) {
            FileLog.e(e);
        }
    }

    /** Lets go of the themes that are not used any more and gives the open chats their new look. */
    private static void onChanged() {
        synchronized (loaded) {
            final Choice c = choice;
            for (Iterator<String> it = loaded.keySet().iterator(); it.hasNext(); ) {
                String key = it.next();
                if (c == null || !c.all.equals(key) && !c.chats.containsValue(key)) {
                    it.remove();
                }
            }
        }
        AndroidUtilities.runOnUIThread(SpiderThemeSession::syncAll);
        SpiderApp.sync();
    }

    // ---- loading ----------------------------------------------------------------------------------

    /** The theme of a chat, or null: then the chat is drawn by Telegram as always. */
    public static SpiderTheme forDialog(long dialogId) {
        if (!active()) {
            return null;
        }
        String key = keyFor(dialogId);
        return key.isEmpty() ? null : get(key);
    }

    static File dir(String key) {
        return new File(folder(), key);
    }

    /**
     * Telegram has just built the colors of the app; the theme of all chats lays its own over them.
     * @return whether it did
     */
    public static boolean paintApp(android.util.SparseIntArray colors, boolean dark) {
        return active() && SpiderApp.paint(colors, dark);
    }

    static SpiderTheme get(String key) {
        synchronized (loaded) {
            SpiderTheme theme = loaded.get(key);
            if (theme != null) {
                return theme;
            }
            checkGuard();
            if (broken.contains(key)) {
                return null;
            }
            final int before = guardCount(key);
            try {
                writeGuard(key, before + 1);
                theme = SpiderTheme.load(new File(folder(), key));
            } catch (Throwable e) {
                FileLog.e(e);
                broken.add(key);
                return null;
            } finally {
                writeGuard(key, before);
            }
            loaded.put(key, theme);
            for (Iterator<String> it = loaded.keySet().iterator(); loaded.size() > KEEP; ) {
                it.next();
                it.remove();
            }
            return theme;
        }
    }

    /** The theme of all chats is read before the first chat is opened, so that the chat opens at once. */
    public static void preload() {
        final String key = forAll();
        if (key.isEmpty()) {
            return;
        }
        Utilities.globalQueue.postRunnable(() -> get(key));
        if (!started) {
            started = true;
            SpiderApp.onStart();
        }
    }

    // ---- a theme that kills the app is switched off -------------------------------------------------

    private static File guardFile() {
        return new File(folder(), "guard");
    }

    /** A chat with this theme is about to be drawn: written at once, the app may not live to do it later. */
    static void guardStart(String key) {
        writeGuard(key, guardCount(key) + 1);
    }

    /** How many times in a row the app has ended with this theme on the screen. */
    private static int guardCount(String key) {
        String[] last = readGuard();
        return last != null && last[0].equals(key) ? Integer.parseInt(last[1]) : 0;
    }

    /** The chat was closed or has lived long enough. */
    static void guardEnd() {
        Utilities.globalQueue.postRunnable(() -> guardFile().delete());
    }

    static long guardTime() {
        return GUARD_MS;
    }

    private static String[] readGuard() {
        File file = guardFile();
        if (!file.exists()) {
            return null;
        }
        try {
            String[] parts = SpiderTheme.read(file).trim().split(" ");
            Integer.parseInt(parts[1]);
            return parts;
        } catch (Exception e) {
            return null;
        }
    }

    private static void writeGuard(String key, int count) {
        if (count == 0) {
            guardFile().delete();
            return;
        }
        try (FileOutputStream out = new FileOutputStream(guardFile())) {
            out.write((key + " " + count).getBytes("UTF-8"));
        } catch (IOException e) {
            FileLog.e(e);
        }
    }

    /** Several times in a row the app ended right after showing this theme: leave it out, the chat matters more. */
    private static void checkGuard() {
        if (guardChecked) {
            return;
        }
        guardChecked = true;
        String[] last = readGuard();
        if (last != null && Integer.parseInt(last[1]) >= GUARD_LIMIT) {
            broken.add(last[0]);
        }
    }

    /** The theme is chosen but not shown, because it cannot be read or brings the app down. */
    public static boolean isBroken(String key) {
        synchronized (loaded) {
            return broken.contains(key);
        }
    }

    // ---- text -------------------------------------------------------------------------------------

    /** The text of a message as it was without the theme. */
    public static void withoutFont(MessageObject message) {
        strip(message.messageText);
        strip(message.caption);
    }

    private static void strip(CharSequence text) {
        if (text instanceof Spannable) {
            final Spannable s = (Spannable) text;
            for (SpiderFontSpan old : s.getSpans(0, s.length(), SpiderFontSpan.class)) {
                s.removeSpan(old);
            }
        }
    }

    /** Puts the font of the chat's theme on the text of a message; only called while a theme is in use. */
    public static CharSequence withFont(MessageObject message, CharSequence text) {
        if (TextUtils.isEmpty(text) || message == null) {
            return text;
        }
        strip(text);
        final SpiderTheme theme = forDialog(message.getDialogId());
        if (theme == null || !theme.hasFont()) {
            return text;
        }
        final Spannable result = text instanceof Spannable ? (Spannable) text : new SpannableString(text);
        result.setSpan(new SpiderFontSpan(theme), 0, result.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        return result;
    }

    // ---- installed themes -------------------------------------------------------------------------

    /** An installed theme, as the list shows it. */
    public static final class Installed {
        public final String key;
        public final File dir;
        public final SpiderThemeFormat.Manifest manifest;
        public final long size;

        Installed(File dir) throws IOException, SpiderThemeFormat.ThemeException {
            this.key = dir.getName();
            this.dir = dir;
            Set<String> files = SpiderTheme.files(dir);
            this.manifest = SpiderThemeFormat.parse(SpiderTheme.read(new File(dir, SpiderThemeFormat.MANIFEST)), files);
            long sum = 0;
            for (String name : files) {
                sum += new File(dir, name).length();
            }
            this.size = sum;
        }
    }

    /** Whether any theme is installed; known without looking at the disk. */
    public static boolean hasInstalled() {
        return MessagesController.getGlobalMainSettings().getBoolean(PREF_INSTALLED, false);
    }

    private static void noteInstalled() {
        final boolean any = !installed().isEmpty();
        if (any != hasInstalled()) {
            MessagesController.getGlobalMainSettings().edit().putBoolean(PREF_INSTALLED, any).apply();
        }
    }

    private static File folder() {
        File dir = new File(ApplicationLoader.getFilesDirFixed(), "spiderthemes");
        dir.mkdirs();
        return dir;
    }

    /** Reads the disk: only for the screen with the themes. */
    public static List<Installed> installed() {
        ArrayList<Installed> result = new ArrayList<>();
        File[] dirs = folder().listFiles(File::isDirectory);
        if (dirs != null) {
            for (File dir : dirs) {
                if (dir.getName().startsWith("tmp")) {
                    continue;
                }
                try {
                    result.add(new Installed(dir));
                } catch (Exception e) {
                    FileLog.e(e);
                }
            }
        }
        Collections.sort(result, (a, b) -> a.manifest.name.compareToIgnoreCase(b.manifest.name));
        return result;
    }

    public static void delete(String key) {
        active();
        synchronized (SpiderThemes.class) {
            if (choice != null) {
                Choice c = new Choice();
                c.all = choice.all.equals(key) ? "" : choice.all;
                for (Map.Entry<Long, String> e : choice.chats.entrySet()) {
                    if (!e.getValue().equals(key)) {
                        c.chats.put(e.getKey(), e.getValue());
                    }
                }
                save(c);
            }
        }
        onChanged();
        Utilities.globalQueue.postRunnable(() -> {
            wipe(new File(folder(), key));
            SpiderApp.deleteFile(key);
            noteInstalled();
        });
    }

    private static void wipe(File file) {
        File[] list = file.listFiles();
        if (list != null) {
            for (File f : list) {
                wipe(f);
            }
        }
        file.delete();
    }

    /** What came out of an import. */
    public static final class Result {
        public Installed theme;
        /** Nothing to stop for, but worth telling the author. */
        public final List<String> notes = new ArrayList<>();
        /** The theme has an older installed version with the same manifest id. */
        public boolean updated;
        /** Keys of older installed versions with the same manifest id (replaced only if user applies). */
        public final List<String> replacedKeys = new ArrayList<>();
    }

    /**
     * Checks and unpacks a .spidertheme file. Takes a few seconds: not on the UI thread.
     * Never activates or replaces an existing theme automatically: the user must confirm applying it.
     */
    public static Result install(File zip) throws SpiderThemeFormat.ThemeException {
        final Result result = new Result();
        if (zip.length() > SpiderThemeFormat.MAX_ZIP) {
            throw new SpiderThemeFormat.ThemeException("Файл темы больше " + (SpiderThemeFormat.MAX_ZIP >> 20) + " МБ");
        }
        final File temp = new File(folder(), "tmp" + System.nanoTime());
        try {
            final String key = unpack(zip, temp);
            final Set<String> files = SpiderTheme.files(temp);
            if (!files.contains(SpiderThemeFormat.MANIFEST)) {
                throw new SpiderThemeFormat.ThemeException("В архиве нет theme.json (он должен лежать в корне, а не в папке)");
            }
            final SpiderThemeFormat.Manifest manifest = SpiderThemeFormat.parse(SpiderTheme.read(new File(temp, SpiderThemeFormat.MANIFEST)), files);
            result.notes.addAll(manifest.warnings);
            for (String name : SpiderTheme.unknownColors(manifest)) {
                result.notes.add("colors." + name + ": такого цвета в Telegram нет, пропущено");
            }
            for (String name : manifest.colors.keySet()) {
                if (!SpiderThemeFormat.isChatColor(name)) {
                    result.notes.add("colors." + name + ": действует, только если тема включена для всего Telegram, а не для одного чата");
                }
            }
            checkContents(temp, manifest, result.notes);

            final File target = new File(folder(), key);
            final ArrayList<String> replaced = new ArrayList<>();
            for (Installed old : installed()) {
                if (!manifest.id.isEmpty() && manifest.id.equals(old.manifest.id) && !old.key.equals(key)) {
                    replaced.add(old.key);
                }
            }
            wipe(target);
            SpiderApp.deleteFile(key);
            if (!temp.renameTo(target)) {
                throw new SpiderThemeFormat.ThemeException("Не получилось сохранить тему: возможно, на телефоне нет места");
            }
            synchronized (loaded) {
                loaded.remove(key);
                broken.remove(key);
            }
            result.theme = new Installed(target);
            result.updated = !replaced.isEmpty();
            result.replacedKeys.addAll(replaced);
            noteInstalled();
            return result;
        } catch (IOException e) {
            throw new SpiderThemeFormat.ThemeException("Файл темы не читается: " + e.getMessage());
        } finally {
            wipe(temp);
        }
    }

    /** Called only after the user explicitly applies an updated version of a theme. */
    static void finishReplace(List<String> old, String key) {
        if (old == null || old.isEmpty()) {
            return;
        }
        active();
        synchronized (SpiderThemes.class) {
            if (choice != null) {
                Choice c = new Choice();
                c.all = old.contains(choice.all) ? key : choice.all;
                for (Map.Entry<Long, String> e : choice.chats.entrySet()) {
                    c.chats.put(e.getKey(), old.contains(e.getValue()) ? key : e.getValue());
                }
                save(c);
            }
        }
        onChanged();
        final List<String> toClean = new ArrayList<>(old);
        // Delay wiping old folders slightly so the "Отменить" (Undo) bulletin can still restore them.
        Utilities.globalQueue.postRunnable(() -> {
            Choice current = choice;
            for (String one : toClean) {
                boolean inUse = current != null && (one.equals(current.all) || current.chats.containsValue(one));
                if (!inUse) {
                    wipe(new File(folder(), one));
                    SpiderApp.deleteFile(one);
                }
            }
            noteInstalled();
        }, 7000);
    }

    /** @return the name for the theme's folder: the beginning of the hash of the file */
    private static String unpack(File zip, File dir) throws IOException, SpiderThemeFormat.ThemeException {
        final MessageDigest hash;
        try {
            hash = MessageDigest.getInstance("SHA-256");
        } catch (Exception e) {
            throw new IOException(e);
        }
        final byte[] buffer = new byte[64 << 10];
        try (InputStream in = new FileInputStream(zip)) {
            int n;
            while ((n = in.read(buffer)) > 0) {
                hash.update(buffer, 0, n);
            }
        }
        if (!dir.mkdirs()) {
            throw new IOException("нет места");
        }
        long total = 0;
        int count = 0;
        int entries = 0;
        try (ZipInputStream in = new ZipInputStream(new BufferedInputStream(new FileInputStream(zip)))) {
            for (ZipEntry entry = in.getNextEntry(); entry != null; entry = in.getNextEntry()) {
                if (++entries > SpiderThemeFormat.MAX_FILES * 4) {
                    throw new SpiderThemeFormat.ThemeException("В архиве слишком много записей");
                }
                final String name = entry.getName();
                if (entry.isDirectory()) {
                    continue;
                }
                SpiderThemeFormat.checkName(name);
                if (++count > SpiderThemeFormat.MAX_FILES) {
                    throw new SpiderThemeFormat.ThemeException("В архиве больше " + SpiderThemeFormat.MAX_FILES + " файлов");
                }
                final File file = new File(dir, name);
                if (!file.getCanonicalPath().startsWith(dir.getCanonicalPath() + File.separator)) {
                    throw new SpiderThemeFormat.ThemeException("Недопустимое имя файла в архиве: «" + name + "»");
                }
                final File parent = file.getParentFile();
                if (parent != null) {
                    parent.mkdirs();
                }
                final long limit = SpiderThemeFormat.maxSize(name);
                long size = 0;
                try (OutputStream out = new FileOutputStream(file)) {
                    int n;
                    while ((n = in.read(buffer)) > 0) {
                        size += n;
                        total += n;
                        // The sizes in the archive itself cannot be trusted: count what really comes out.
                        if (size > limit) {
                            throw new SpiderThemeFormat.ThemeException("«" + name + "» больше " + (limit >= 1 << 20 ? (limit >> 20) + " МБ" : (limit >> 10) + " КБ"));
                        }
                        if (total > SpiderThemeFormat.MAX_UNPACKED) {
                            throw new SpiderThemeFormat.ThemeException("Распакованная тема больше " + (SpiderThemeFormat.MAX_UNPACKED >> 20) + " МБ");
                        }
                        out.write(buffer, 0, n);
                    }
                }
            }
        }
        if (count == 0) {
            throw new SpiderThemeFormat.ThemeException("Это не zip-архив с темой");
        }
        return Utilities.bytesToHex(hash.digest()).substring(0, 16).toLowerCase(java.util.Locale.US);
    }

    /** Everything that can only be checked on the phone: pictures, fonts, the video and the shaders really work. */
    private static void checkContents(File dir, SpiderThemeFormat.Manifest m, List<String> notes) throws SpiderThemeFormat.ThemeException, IOException {
        for (String name : SpiderTheme.files(dir)) {
            switch (SpiderThemeFormat.extension(name)) {
                case "png":
                case "jpg":
                case "jpeg":
                case "webp": {
                    Bitmap bitmap = SpiderTheme.decode(new File(dir, name), 64, 64);
                    if (bitmap == null) {
                        throw new SpiderThemeFormat.ThemeException("Картинка «" + name + "» не открывается");
                    }
                    bitmap.recycle();
                    break;
                }
                case "ttf":
                case "otf":
                    try {
                        if (android.graphics.Typeface.createFromFile(new File(dir, name)).equals(android.graphics.Typeface.DEFAULT)) {
                            throw new RuntimeException();
                        }
                    } catch (RuntimeException e) {
                        throw new SpiderThemeFormat.ThemeException("Шрифт «" + name + "» не открывается");
                    }
                    break;
            }
        }
        long pixels = 0;
        for (String name : m.textures) {
            final BitmapFactory.Options size = new BitmapFactory.Options();
            size.inJustDecodeBounds = true;
            BitmapFactory.decodeFile(new File(dir, name).getPath(), size);
            if (Math.max(size.outWidth, size.outHeight) > SpiderThemeFormat.MAX_TEXTURE_SIDE) {
                throw new SpiderThemeFormat.ThemeException("«" + name + "»: " + size.outWidth + "×" + size.outHeight + ", а картинки пузырей и иконки бывают до "
                        + SpiderThemeFormat.MAX_TEXTURE_SIDE + " пикселей по большей стороне");
            }
            pixels += (long) size.outWidth * size.outHeight;
        }
        if (pixels > SpiderThemeFormat.MAX_TEXTURE_PIXELS) {
            throw new SpiderThemeFormat.ThemeException("Картинки пузырей и иконки вместе больше " + SpiderThemeFormat.MAX_TEXTURE_PIXELS / 1_000_000 + " млн пикселей");
        }
        if (m.background != null && !m.background.channels.isEmpty()) {
            long channelPixels = 0;
            for (String name : m.background.channels) {
                if (name == null || name.isEmpty()) {
                    continue;
                }
                final BitmapFactory.Options size = new BitmapFactory.Options();
                size.inJustDecodeBounds = true;
                BitmapFactory.decodeFile(new File(dir, name).getPath(), size);
                if (size.outWidth <= 0 || size.outHeight <= 0 || Math.max(size.outWidth, size.outHeight) > SpiderThemeFormat.MAX_TEXTURE_SIDE * 2) {
                    throw new SpiderThemeFormat.ThemeException("«" + name + "»: картинка для шейдера больше "
                            + (SpiderThemeFormat.MAX_TEXTURE_SIDE * 2) + " пикселей по большей стороне");
                }
                channelPixels += (long) size.outWidth * size.outHeight;
            }
            if (channelPixels > SpiderThemeFormat.MAX_TEXTURE_PIXELS * 2) {
                throw new SpiderThemeFormat.ThemeException("Картинки для шейдера вместе слишком большие");
            }
        }
        for (SpiderThemeFormat.Look look : m.looks) {
            checkShaders(dir, look.in, notes);
            checkShaders(dir, look.out, notes);
        }
        final SpiderThemeFormat.Background b = m.background;
        if (b == null || !b.animated()) {
            return;
        }
        Bitmap poster = null;
        if ("video".equals(b.type)) {
            long duration = 0;
            MediaMetadataRetriever video = new MediaMetadataRetriever();
            try {
                video.setDataSource(new File(dir, b.file).getPath());
                String length = video.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
                duration = length == null ? 0 : Long.parseLong(length);
                // The first frame is often black or blurred: the clearest of a few from the beginning.
                final long from = b.clips.isEmpty() ? 0 : b.clips.get(0).start;
                double best = -1;
                for (int i = 0; i < 5; i++) {
                    final long at = from + i * 1500L;
                    final Bitmap frame = i > 0 && at >= duration ? null : video.getFrameAtTime(at * 1000, MediaMetadataRetriever.OPTION_CLOSEST);
                    final double detail = frame == null ? -1 : detail(frame);
                    if (detail > best) {
                        if (poster != null) {
                            poster.recycle();
                        }
                        best = detail;
                        poster = frame;
                    } else if (frame != null) {
                        frame.recycle();
                    }
                }
            } catch (RuntimeException e) {
                FileLog.e(e);
            } finally {
                try {
                    video.release();
                } catch (Exception ignore) {
                }
            }
            if (duration <= 0 || poster == null) {
                throw new SpiderThemeFormat.ThemeException("Видео «" + b.file + "» не открывается на этом телефоне. Надёжнее всего mp4 с H.264");
            }
            for (int i = 0; i < b.clips.size(); i++) {
                SpiderThemeFormat.Clip clip = b.clips.get(i);
                if (clip.start >= duration || clip.end > duration + 500) {
                    throw new SpiderThemeFormat.ThemeException("background.clips[" + i + "]: видео длится " + duration / 1000f + " с, отрывок выходит за его конец");
                }
            }
        } else {
            SpiderShader.Poster drawn = SpiderShader.drawPoster(dir, b);
            if (drawn.error != null) {
                throw new SpiderThemeFormat.ThemeException("Шейдер «" + b.file + "» не собрался:\n" + drawn.error);
            }
            poster = drawn.bitmap;
            if (drawn.millis > 60) {
                notes.add("background: шейдер тяжёлый, один кадр рисуется " + drawn.millis + " мс. На слабых телефонах он будет показан картинкой");
            }
        }
        if (b.poster == null && poster != null) {
            try (OutputStream out = new FileOutputStream(new File(dir, SpiderTheme.AUTO_POSTER))) {
                poster.compress(Bitmap.CompressFormat.JPEG, 90, out);
            }
        }
        if (poster != null) {
            poster.recycle();
        }
    }

    /** How much there is to see in a picture: the sum of the differences between neighbours. */
    private static double detail(Bitmap frame) {
        final Bitmap small = Bitmap.createScaledBitmap(frame, 48, 48, true);
        double sum = 0;
        int before = 0;
        for (int y = 0; y < 48; y++) {
            for (int x = 0; x < 48; x++) {
                final int color = small.getPixel(x, y);
                final int light = (color >> 16 & 255) + (color >> 8 & 255) + (color & 255);
                sum += x == 0 ? 0 : Math.abs(light - before);
                before = light;
            }
        }
        if (small != frame) {
            small.recycle();
        }
        return sum;
    }

    private static void checkShaders(File dir, SpiderThemeFormat.Bubble b, List<String> notes) throws SpiderThemeFormat.ThemeException, IOException {
        if (b == null) {
            return;
        }
        for (SpiderThemeFormat.Fill fill : b.fills) {
            if (!"shader".equals(fill.type)) {
                continue;
            }
            if (Build.VERSION.SDK_INT < 33) {
                String note = "«" + fill.file + "»: шейдеры в пузырях есть с Android 13, здесь будет цвет fallback";
                if (!notes.contains(note)) {
                    notes.add(note);
                }
                continue;
            }
            try {
                Bitmap texture = fill.texture == null ? null : SpiderTheme.decode(new File(dir, fill.texture), 1024, 1024);
                new SpiderFill.Agsl(SpiderTheme.read(new File(dir, fill.file)), texture);
            } catch (RuntimeException e) {
                throw new SpiderThemeFormat.ThemeException("Шейдер «" + fill.file + "» не собрался:\n" + e.getMessage());
            }
        }
    }
}
