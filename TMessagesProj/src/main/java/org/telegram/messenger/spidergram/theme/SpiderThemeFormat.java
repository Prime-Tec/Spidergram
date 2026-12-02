/*
 * Spidergram: custom chat themes (.spidertheme).
 * Licensed under GNU GPL v. 2 or later, like the rest of this source tree.
 */

package org.telegram.messenger.spidergram.theme;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * The theme.json of a .spidertheme file: data only, no code of the app. Plain Java, so that the same
 * rules can be checked on a computer. The format is described in SPIDERTHEME.md of the kit for
 * AI agents (TMessagesProj_AppStandalone/src/main/assets/spidertheme, the app hands it out itself); a
 * field that is read here has to be described there and checked in its spidertheme.py.
 */
public final class SpiderThemeFormat {

    public static final int FORMAT = 1;
    public static final String EXTENSION = ".spidertheme";
    public static final String MANIFEST = "theme.json";

    public static final long MAX_ZIP = 60L << 20;
    public static final long MAX_UNPACKED = 90L << 20;
    public static final int MAX_FILES = 80;
    public static final int MAX_MANIFEST = 256 << 10;
    public static final int MAX_SHADER = 64 << 10;
    public static final int MAX_FONT = 6 << 20;
    public static final int MAX_IMAGE = 12 << 20;
    public static final int MAX_CLIPS = 64;
    public static final int MAX_VARIANTS = 12;
    public static final int MAX_LAYERS = 6;
    /** Pictures of bubbles and icons stay in memory while the chat is open. */
    public static final int MAX_TEXTURE_SIDE = 1024;
    public static final long MAX_TEXTURE_PIXELS = 8_000_000;

    private static final Set<String> EXTENSIONS = new HashSet<>(Arrays.asList(
            "json", "attheme", "txt", "md", "jpg", "jpeg", "png", "webp", "mp4", "webm", "glsl", "agsl", "ttf", "otf"));

    /** The lock of encrypted messages is not here on purpose: a theme must not be able to hide or fake it. */
    public static final List<String> ICONS = Collections.unmodifiableList(Arrays.asList(
            "send", "attach", "emoji", "keyboard", "voice", "video",
            "check", "checkRead", "halfCheck", "share", "reply", "go", "error"));

    /**
     * Menus and windows over the chat. Telegram paints some of their parts in the colors of the chat and others in
     * those of the app; with two different themes that gave white letters on white. They keep the app's colors.
     */
    private static final String[] NOT_CHAT = {"actionBarDefaultSubmenu", "dialog", "undo_", "chat_attach", "groupcreate_", "player_", "picker_", "voipgroup_"};

    public static boolean isChatColor(String name) {
        for (String prefix : NOT_CHAT) {
            if (name.startsWith(prefix)) {
                return false;
            }
        }
        return true;
    }

    private SpiderThemeFormat() {
    }

    /** Why a file is not a theme, in words for the person (and the AI) who made it. */
    public static final class ThemeException extends Exception {
        public ThemeException(String message) {
            super(message);
        }
    }

    // ---- model ------------------------------------------------------------------------------------

    public static final class Manifest {
        public String id = "";
        public String name = "";
        public String author = "";
        public String description = "";
        /** "app": the colors of the user's own theme stay; "light" or "dark": Telegram's light or dark colors. */
        public String base = "app";
        public String attheme;
        public final Map<String, Integer> colors = new LinkedHashMap<>();
        /** The theme of all chats also colors the rest of the app; the four colors are 0 when they follow from the theme. */
        public boolean paintApp = true;
        public int appBackground;
        public int appSurface;
        public int appText;
        public int appAccent;
        public Background background;
        /** The looks of the bubbles; more than one when they take turns. Empty: Telegram's own bubbles. */
        public final List<Look> looks = new ArrayList<>();
        public boolean switchOnClip;
        public float switchEvery;
        public int bubbleFps;
        public String fontText;
        public String fontBold;
        public float fontScale = 1f;
        public float letterSpacing;
        public final Map<String, Icon> icons = new LinkedHashMap<>();
        public float gap;
        public float gapNear;
        /** The pictures of the bubbles and the icons. */
        public final Set<String> textures = new LinkedHashSet<>();
        /** Fields that are not part of the format: most often a typo. */
        public final List<String> warnings = new ArrayList<>();
    }

    public static final class Look {
        public Bubble in;
        public Bubble out;
    }

    public static final class Background {
        public String type;
        public int[] colors = new int[0];
        public float angle;
        public String file;
        public String poster;
        public float dim;
        public float blur;
        public boolean parallax;
        public float speed = 1f;
        public boolean shuffle;
        public final List<Clip> clips = new ArrayList<>();
        public int fps = 30;
        public float scale = .5f;
        public float posterTime = 3f;
        public final List<String> channels = new ArrayList<>();

        public boolean animated() {
            return "video".equals(type) || "shader".equals(type);
        }
    }

    /** A piece of the video, in milliseconds. */
    public static final class Clip {
        public long start;
        public long end = -1;
        public float dim = -1;
    }

    public static final class Bubble {
        public final List<Fill> fills = new ArrayList<>();
        public String shape = "round";
        /** top left, top right, bottom right, bottom left of an incoming bubble; mirrored for outgoing ones */
        public float[] radius = {17, 17, 17, 17};
        public float near = 6;
        public float pixel = 3;
        public String tail = "telegram";
        public SvgShape path;
        public Wobble wobble;
        public Stroke stroke;
        public Shadow shadow;
        public int selected = 0x2A808080;
    }

    public static final class Wobble {
        public String form = "sine";
        public float amplitude;
        public float length = 40;
        public int seed = 1;
    }

    public static final class Stroke {
        public Fill fill;
        public float width = 1;
        public float[] dash;
        public float glow;
        public int glowColor;
    }

    public static final class Shadow {
        public int color;
        public float blur;
        public float dx;
        public float dy;
    }

    public static final class Fill {
        public String type = "solid";
        public int color;
        public int[] colors = new int[0];
        public float[] stops;
        public float angle;
        public float centerX = .5f;
        public float centerY = .5f;
        public float radius = 1f;
        public boolean screen;
        public String file;
        public String mode = "tile";
        public float scale = 1f;
        public int[] slice;
        public boolean smooth = true;
        public float opacity = 1f;
        public String blend = "normal";
        public String texture;
        public int fallback;
    }

    public static final class Icon {
        public String file;
        public boolean tint = true;
    }

    /**
     * An own outline: an absolute path (M L H V C Q Z) in a box of w x h dp. Coordinates up to the split
     * stay at the left (top) edge of the bubble, the others at its right (bottom) edge.
     */
    public static final class SvgShape {
        public float width;
        public float height;
        public float splitX;
        public float splitY;
        /** One letter (M L C Q Z) for each entry of {@link #steps}; H and V are already turned into L. */
        public final StringBuilder letters = new StringBuilder();
        public final List<float[]> steps = new ArrayList<>();
    }

    // ---- files ------------------------------------------------------------------------------------

    /** A name inside the archive: plain, relative, with a known extension. */
    public static void checkName(String name) throws ThemeException {
        if (name.length() > 120 || !name.matches("[A-Za-z0-9_][A-Za-z0-9_./-]*") || name.contains("..") || name.contains("//")) {
            throw new ThemeException("Недопустимое имя файла в архиве: «" + name + "». Можно латинские буквы, цифры, _ - . и /");
        }
        if (!EXTENSIONS.contains(extension(name))) {
            throw new ThemeException("Файлы такого типа в теме не нужны: «" + name + "»");
        }
    }

    public static long maxSize(String name) {
        switch (extension(name)) {
            case "json":
                return MAX_MANIFEST;
            case "glsl":
            case "agsl":
                return MAX_SHADER;
            case "attheme":
            case "txt":
            case "md":
                return 1 << 20;
            case "ttf":
            case "otf":
                return MAX_FONT;
            case "mp4":
            case "webm":
                return MAX_UNPACKED;
            default:
                return MAX_IMAGE;
        }
    }

    public static String extension(String name) {
        int dot = name.lastIndexOf('.');
        return dot < 0 ? "" : name.substring(dot + 1).toLowerCase(Locale.US);
    }

    // ---- reading ----------------------------------------------------------------------------------

    public static Manifest parse(String json, Set<String> files) throws ThemeException {
        JSONObject root;
        try {
            root = new JSONObject(json);
        } catch (JSONException e) {
            throw new ThemeException("theme.json не читается как JSON: " + e.getMessage());
        }
        Manifest m = new Manifest();
        Node node = new Node(root, "", files, m.warnings);
        int format = node.integer("format", -1, -1, Integer.MAX_VALUE);
        if (format < 1) {
            throw new ThemeException("В theme.json нет поля \"format\": 1");
        }
        if (format > FORMAT) {
            throw new ThemeException("Тема сделана для более новой версии Spidergram (format " + format + "). Обновите приложение.");
        }
        m.name = node.text("name", "", 60);
        if (m.name.isEmpty()) {
            throw new ThemeException("В theme.json нет поля \"name\" (название темы)");
        }
        m.id = node.text("id", "", 60);
        if (!m.id.isEmpty() && !m.id.matches("[a-z0-9_-]+")) {
            throw new ThemeException("id: можно строчные латинские буквы, цифры, _ и -");
        }
        m.author = node.text("author", "", 60);
        m.description = node.text("description", "", 400);
        m.base = node.choice("base", "app", "app", "light", "dark");
        m.attheme = node.file("attheme", "attheme");

        Node colors = node.child("colors");
        if (colors != null) {
            for (String key : colors.keys()) {
                m.colors.put(key, colors.color(key, 0));
            }
        }
        if (root.opt("app") instanceof Boolean) {
            m.paintApp = node.bool("app", true);
        } else {
            Node app = node.child("app");
            if (app != null) {
                m.appBackground = app.solid("background");
                m.appSurface = app.solid("surface");
                m.appText = app.solid("text");
                m.appAccent = app.solid("accent");
                app.done();
            }
        }
        Node background = node.child("background");
        if (background != null) {
            m.background = background(background);
        }
        Node bubbles = node.child("bubbles");
        if (bubbles != null) {
            bubbles(m, bubbles);
        }
        Node fonts = node.child("fonts");
        if (fonts != null) {
            m.fontText = fonts.file("text", "ttf", "otf");
            m.fontBold = fonts.file("bold", "ttf", "otf");
            m.fontScale = fonts.number("scale", 1f, .7f, 1.5f);
            m.letterSpacing = fonts.number("letterSpacing", 0, -.05f, .3f);
            fonts.done();
        }
        Node icons = node.child("icons");
        if (icons != null) {
            for (String key : icons.keys()) {
                if (!ICONS.contains(key)) {
                    throw new ThemeException("icons: нет иконки «" + key + "». Есть: " + join(ICONS));
                }
                Icon icon = new Icon();
                if (icons.isObject(key)) {
                    Node one = icons.child(key);
                    icon.file = one.file("file", "png", "webp");
                    icon.tint = one.bool("tint", true);
                    one.done();
                } else {
                    icon.file = icons.file(key, "png", "webp");
                }
                if (icon.file == null) {
                    throw new ThemeException("icons." + key + ": нужен файл png или webp");
                }
                m.icons.put(key, icon);
            }
        }
        Node spacing = node.child("spacing");
        if (spacing != null) {
            m.gap = spacing.number("message", 0, 0, 24);
            m.gapNear = spacing.number("near", 0, 0, 16);
            spacing.done();
        }
        node.done();
        for (Look look : m.looks) {
            addTextures(m, look.in);
            addTextures(m, look.out);
        }
        for (Icon icon : m.icons.values()) {
            m.textures.add(icon.file);
        }
        return m;
    }

    private static void addTextures(Manifest m, Bubble b) {
        if (b == null) {
            return;
        }
        for (Fill fill : b.fills) {
            if ("image".equals(fill.type)) {
                m.textures.add(fill.file);
            } else if (fill.texture != null) {
                m.textures.add(fill.texture);
            }
        }
    }

    private static Background background(Node n) throws ThemeException {
        Background b = new Background();
        b.type = n.choice("type", null, "color", "gradient", "mesh", "image", "video", "shader");
        b.dim = n.number("dim", 0, 0, .95f);
        b.parallax = n.bool("parallax", false);
        switch (b.type) {
            case "color":
                b.colors = new int[]{n.color("color", 0xff000000) | 0xff000000};
                break;
            case "gradient":
                b.colors = opaque(n.colors("colors", 2, 8));
                b.angle = n.number("angle", 180, -360, 360);
                break;
            case "mesh":
                b.colors = opaque(n.colors("colors", 3, 4));
                break;
            case "image":
                b.file = n.need("file", "jpg", "jpeg", "png", "webp");
                b.blur = n.number("blur", 0, 0, 25);
                break;
            case "video":
                b.file = n.need("file", "mp4", "webm");
                b.poster = n.file("poster", "jpg", "jpeg", "png", "webp");
                b.speed = n.number("speed", 1, .25f, 2);
                b.shuffle = "shuffle".equals(n.choice("order", "sequence", "sequence", "shuffle"));
                for (Node c : n.children("clips", MAX_CLIPS)) {
                    Clip clip = new Clip();
                    clip.start = Math.round(c.number("start", 0, 0, 36000) * 1000d);
                    float end = c.number("end", -1, -1, 36000);
                    clip.end = end < 0 ? -1 : Math.round(end * 1000d);
                    if (clip.end >= 0 && clip.end - clip.start < 1000) {
                        throw new ThemeException(c.path + ": отрывок короче секунды");
                    }
                    clip.dim = c.number("dim", -1, -1, .95f);
                    c.done();
                    b.clips.add(clip);
                }
                break;
            case "shader":
                b.file = n.need("file", "glsl");
                b.poster = n.file("poster", "jpg", "jpeg", "png", "webp");
                b.fps = n.integer("fps", 30, 5, 60);
                b.scale = n.number("scale", .5f, .1f, 1);
                b.posterTime = n.number("posterTime", 3, 0, 3600);
                b.channels.addAll(n.files("channels", 4, "jpg", "jpeg", "png", "webp"));
                break;
        }
        n.done();
        return b;
    }

    private static void bubbles(Manifest m, Node n) throws ThemeException {
        JSONObject in = n.raw("in");
        JSONObject out = n.raw("out");
        m.bubbleFps = n.integer("fps", 0, 0, 30);
        Node change = n.child("switch");
        if (change != null) {
            m.switchOnClip = change.bool("clip", false);
            m.switchEvery = change.number("every", 0, 0, 3600);
            if (m.switchEvery > 0 && m.switchEvery < 2) {
                throw new ThemeException("bubbles.switch.every: не чаще раза в 2 секунды");
            }
            change.done();
        }
        List<Node> variants = n.children("variants", MAX_VARIANTS);
        if (variants.isEmpty()) {
            m.looks.add(look(in, out, n));
        }
        for (Node v : variants) {
            m.looks.add(look(merge(in, v.raw("in")), merge(out, v.raw("out")), v));
            v.done();
        }
        n.done();
        if (m.looks.size() > 1 && !m.switchOnClip && m.switchEvery == 0) {
            m.warnings.add("bubbles.variants: без bubbles.switch виден только первый вариант");
        }
        if (m.switchOnClip && (m.background == null || m.background.clips.isEmpty())) {
            m.warnings.add("bubbles.switch.clip: у фона нет отрывков (background.clips)");
        }
    }

    private static Look look(JSONObject in, JSONObject out, Node parent) throws ThemeException {
        Look look = new Look();
        if (in != null) {
            look.in = bubble(new Node(in, parent.at("in"), parent.files, parent.warnings));
        }
        if (out != null) {
            look.out = bubble(new Node(out, parent.at("out"), parent.files, parent.warnings));
        }
        return look;
    }

    /** A variant names only what differs from bubbles.in and bubbles.out. */
    private static JSONObject merge(JSONObject base, JSONObject own) throws ThemeException {
        if (base == null || own == null) {
            return own == null ? base : own;
        }
        try {
            JSONObject result = new JSONObject(base.toString());
            for (Iterator<String> it = own.keys(); it.hasNext(); ) {
                String key = it.next();
                result.put(key, own.get(key));
            }
            return result;
        } catch (JSONException e) {
            throw new ThemeException(String.valueOf(e.getMessage()));
        }
    }

    private static Bubble bubble(Node n) throws ThemeException {
        Bubble b = new Bubble();
        b.fills.addAll(fills(n, "fill"));
        if (b.fills.isEmpty()) {
            throw new ThemeException(n.path + ": нужна заливка \"fill\"");
        }
        b.shape = n.choice("shape", "round", "round", "squircle", "cut", "notch", "pixel", "path");
        b.radius = n.numbers("radius", b.radius, 4, 0, 40);
        b.near = n.number("nearRadius", Math.min(6, b.radius[3]), 0, 40);
        b.pixel = n.number("pixel", 3, 1, 10);
        b.tail = n.choice("tail", "round".equals(b.shape) ? "telegram" : "none", "telegram", "none", "triangle", "dots");
        if ("telegram".equals(b.tail) && !"round".equals(b.shape)) {
            throw new ThemeException(n.path + ".tail: \"telegram\" бывает только у shape \"round\"; возьмите \"triangle\", \"dots\" или \"none\"");
        }
        if ("path".equals(b.shape)) {
            Node p = n.child("path");
            if (p == null) {
                throw new ThemeException(n.path + ": для shape \"path\" нужно поле \"path\"");
            }
            b.path = svg(p);
            b.tail = "none";
        }
        Node w = n.child("wobble");
        if (w != null) {
            b.wobble = new Wobble();
            b.wobble.form = w.choice("form", "sine", "sine", "zigzag", "sketch");
            b.wobble.amplitude = w.number("amplitude", 2, 0, 6);
            b.wobble.length = w.number("length", 40, 6, 400);
            b.wobble.seed = w.integer("seed", 1, 0, 1000000);
            w.done();
        }
        Node s = n.child("stroke");
        if (s != null) {
            b.stroke = new Stroke();
            List<Fill> fill = fills(s, "fill");
            if (fill.isEmpty()) {
                Fill solid = new Fill();
                solid.color = s.color("color", 0xffffffff);
                fill.add(solid);
            }
            if (fill.size() != 1 || "shader".equals(fill.get(0).type) || "image".equals(fill.get(0).type)) {
                throw new ThemeException(s.path + ".fill: у обводки один цвет или один градиент");
            }
            b.stroke.fill = fill.get(0);
            b.stroke.width = s.number("width", 1, .25f, 8);
            b.stroke.dash = s.numbers("dash", null, 2, .5f, 100);
            b.stroke.glow = s.number("glow", 0, 0, 24);
            b.stroke.glowColor = s.color("glowColor", b.stroke.fill.color != 0 ? b.stroke.fill.color : 0xffffffff);
            s.done();
        }
        Node d = n.child("shadow");
        if (d != null) {
            b.shadow = new Shadow();
            b.shadow.color = d.color("color", 0x50000000);
            b.shadow.blur = d.number("blur", 4, .1f, 24);
            b.shadow.dx = d.number("dx", 0, -12, 12);
            b.shadow.dy = d.number("dy", 1, -12, 12);
            d.done();
        }
        b.selected = n.color("selected", b.selected);
        n.done();
        return b;
    }

    /** A color, one fill or a list of them, painted one over another. */
    private static List<Fill> fills(Node n, String key) throws ThemeException {
        ArrayList<Fill> result = new ArrayList<>();
        if (!n.has(key)) {
            return result;
        }
        if (n.isObject(key)) {
            result.add(fill(n.child(key)));
            return result;
        }
        if (!n.isArray(key)) {
            Fill solid = new Fill();
            solid.color = n.color(key, 0);
            result.add(solid);
            return result;
        }
        n.seen.add(key);
        JSONArray list = n.object.optJSONArray(key);
        if (list.length() > MAX_LAYERS) {
            throw new ThemeException(n.at(key) + ": не больше " + MAX_LAYERS + " слоёв");
        }
        for (int i = 0; i < list.length(); i++) {
            String where = n.at(key) + "[" + i + "]";
            JSONObject o = list.optJSONObject(i);
            if (o != null) {
                result.add(fill(new Node(o, where, n.files, n.warnings)));
            } else {
                Fill solid = new Fill();
                solid.color = parseColor(where, list.opt(i));
                result.add(solid);
            }
        }
        return result;
    }

    private static Fill fill(Node n) throws ThemeException {
        Fill f = new Fill();
        f.type = n.choice("type", "solid", "solid", "linear", "radial", "image", "shader");
        f.opacity = n.number("opacity", 1, 0, 1);
        f.blend = n.choice("blend", "normal", "normal", "multiply", "screen", "overlay", "add", "darken", "lighten");
        switch (f.type) {
            case "solid":
                f.color = n.color("color", 0xffffffff);
                break;
            case "linear":
            case "radial":
                f.colors = n.colors("colors", 2, 8);
                f.stops = n.numbers("stops", null, f.colors.length, 0, 1);
                for (int i = 1; f.stops != null && i < f.stops.length; i++) {
                    if (f.stops[i] < f.stops[i - 1]) {
                        throw new ThemeException(n.path + ".stops: числа должны идти по возрастанию");
                    }
                }
                f.screen = "screen".equals(n.choice("scope", "bubble", "bubble", "screen"));
                if ("linear".equals(f.type)) {
                    f.angle = n.number("angle", 180, -360, 360);
                } else {
                    float[] center = n.numbers("center", new float[]{.5f, .5f}, 2, -1, 2);
                    f.centerX = center[0];
                    f.centerY = center[1];
                    f.radius = n.number("radius", 1, .05f, 4);
                }
                break;
            case "image":
                f.file = n.need("file", "png", "webp", "jpg", "jpeg");
                f.mode = n.choice("mode", "tile", "tile", "stretch", "cover", "nineslice");
                f.scale = n.number("scale", 1, .05f, 8);
                f.smooth = n.bool("smooth", true);
                f.screen = "screen".equals(n.choice("scope", "bubble", "bubble", "screen"));
                float[] slice = n.numbers("slice", null, 4, 0, 4096);
                if ("nineslice".equals(f.mode)) {
                    if (slice == null) {
                        throw new ThemeException(n.path + ": для nineslice нужно \"slice\": [слева, сверху, справа, снизу] в пикселях картинки");
                    }
                    f.slice = new int[]{Math.round(slice[0]), Math.round(slice[1]), Math.round(slice[2]), Math.round(slice[3])};
                }
                break;
            case "shader":
                f.file = n.need("file", "agsl");
                f.texture = n.file("texture", "png", "webp", "jpg", "jpeg");
                if (!n.has("fallback")) {
                    throw new ThemeException(n.path + ": нужен цвет \"fallback\" для Android до 13, где шейдеров в пузырях нет");
                }
                f.fallback = n.color("fallback", 0);
                break;
        }
        n.done();
        return f;
    }

    private static SvgShape svg(Node n) throws ThemeException {
        SvgShape s = new SvgShape();
        float[] box = n.numbers("box", null, 2, 8, 400);
        if (box == null) {
            throw new ThemeException(n.path + ": нужно \"box\": [ширина, высота]");
        }
        s.width = box[0];
        s.height = box[1];
        float[] split = n.numbers("split", new float[]{box[0] / 2, box[1] / 2}, 2, 0, 400);
        s.splitX = split[0];
        s.splitY = split[1];
        String d = n.text("d", "", 8000);
        n.done();
        readPath(s, d, n.path + ".d");
        return s;
    }

    private static void readPath(SvgShape s, String d, String where) throws ThemeException {
        int i = 0;
        char letter = 0;
        float x = 0, y = 0, startX = 0, startY = 0;
        while (true) {
            i = skipSpace(d, i);
            if (i >= d.length()) {
                break;
            }
            char c = d.charAt(i);
            if (Character.isLetter(c)) {
                i++;
                if ("MLHVCQZz".indexOf(c) < 0) {
                    throw new ThemeException(where + ": команда «" + c + "» не поддерживается. Есть M L H V C Q Z, только заглавные (абсолютные координаты)");
                }
                if (s.steps.isEmpty() && c != 'M') {
                    throw new ThemeException(where + ": контур начинается с M");
                }
                if (c == 'Z' || c == 'z') {
                    s.letters.append('Z');
                    s.steps.add(new float[0]);
                    x = startX;
                    y = startY;
                    letter = 0;
                    continue;
                }
                letter = c;
            } else if (letter == 0) {
                throw new ThemeException(where + ": на месте " + i + " ждали букву команды");
            }
            float[] v = new float[letter == 'C' ? 6 : letter == 'Q' ? 4 : letter == 'H' || letter == 'V' ? 1 : 2];
            for (int k = 0; k < v.length; k++) {
                i = skipSpace(d, i);
                int from = i;
                if (i < d.length() && (d.charAt(i) == '-' || d.charAt(i) == '+')) {
                    i++;
                }
                while (i < d.length() && (d.charAt(i) >= '0' && d.charAt(i) <= '9' || d.charAt(i) == '.')) {
                    i++;
                }
                try {
                    v[k] = Float.parseFloat(d.substring(from, i));
                } catch (NumberFormatException e) {
                    throw new ThemeException(where + ": после «" + letter + "» ждали число (место " + from + ")");
                }
                if (v[k] < -20 || v[k] > 420) {
                    throw new ThemeException(where + ": число " + v[k] + " вне контура");
                }
            }
            if (letter == 'H') {
                v = new float[]{v[0], y};
            } else if (letter == 'V') {
                v = new float[]{x, v[0]};
            }
            x = v[v.length - 2];
            y = v[v.length - 1];
            s.letters.append(letter == 'H' || letter == 'V' ? 'L' : letter);
            s.steps.add(v);
            if (letter == 'M') {
                startX = x;
                startY = y;
                letter = 'L';
            }
            if (s.steps.size() > 400) {
                throw new ThemeException(where + ": слишком много точек (больше 400)");
            }
        }
        if (s.steps.size() < 3) {
            throw new ThemeException(where + ": контур пустой");
        }
    }

    private static int skipSpace(String d, int i) {
        while (i < d.length() && (Character.isWhitespace(d.charAt(i)) || d.charAt(i) == ',')) {
            i++;
        }
        return i;
    }

    // ---- helpers ----------------------------------------------------------------------------------

    private static int[] opaque(int[] colors) {
        for (int i = 0; i < colors.length; i++) {
            colors[i] |= 0xff000000;
        }
        return colors;
    }

    private static String join(List<String> list) {
        StringBuilder sb = new StringBuilder();
        for (String s : list) {
            sb.append(sb.length() == 0 ? "" : ", ").append(s);
        }
        return sb.toString();
    }

    /** #RGB, #RRGGBB or #AARRGGBB (the alpha goes first, as everywhere in Android). */
    private static int parseColor(String where, Object value) throws ThemeException {
        if (value instanceof String) {
            String s = ((String) value).trim();
            if (s.matches("#[0-9a-fA-F]{3}")) {
                s = "#" + s.charAt(1) + s.charAt(1) + s.charAt(2) + s.charAt(2) + s.charAt(3) + s.charAt(3);
            }
            if (s.matches("#[0-9a-fA-F]{6}")) {
                return (int) (0xff000000L | Long.parseLong(s.substring(1), 16));
            }
            if (s.matches("#[0-9a-fA-F]{8}")) {
                return (int) Long.parseLong(s.substring(1), 16);
            }
        }
        throw new ThemeException(where + ": цвет пишется как \"#RRGGBB\" или \"#AARRGGBB\", а не " + value);
    }

    /** One object of theme.json: remembers which fields were read, so that the others can be named. */
    private static final class Node {
        final JSONObject object;
        final String path;
        final Set<String> files;
        final List<String> warnings;
        final Set<String> seen = new HashSet<>();

        Node(JSONObject object, String path, Set<String> files, List<String> warnings) {
            this.object = object;
            this.path = path;
            this.files = files;
            this.warnings = warnings;
        }

        String at(String key) {
            return path.isEmpty() ? key : path + "." + key;
        }

        boolean has(String key) {
            return object.has(key) && !object.isNull(key);
        }

        boolean isObject(String key) {
            return object.opt(key) instanceof JSONObject;
        }

        boolean isArray(String key) {
            return object.opt(key) instanceof JSONArray;
        }

        List<String> keys() {
            ArrayList<String> result = new ArrayList<>();
            for (Iterator<String> it = object.keys(); it.hasNext(); ) {
                String key = it.next();
                if (!"comment".equals(key)) {
                    result.add(key);
                }
            }
            return result;
        }

        JSONObject raw(String key) throws ThemeException {
            seen.add(key);
            if (!has(key)) {
                return null;
            }
            if (!isObject(key)) {
                throw new ThemeException(at(key) + ": нужен объект { … }");
            }
            return object.optJSONObject(key);
        }

        Node child(String key) throws ThemeException {
            JSONObject o = raw(key);
            return o == null ? null : new Node(o, at(key), files, warnings);
        }

        List<Node> children(String key, int max) throws ThemeException {
            seen.add(key);
            ArrayList<Node> result = new ArrayList<>();
            if (!has(key)) {
                return result;
            }
            JSONArray list = object.optJSONArray(key);
            if (list == null) {
                throw new ThemeException(at(key) + ": нужен список [ … ]");
            }
            if (list.length() > max) {
                throw new ThemeException(at(key) + ": не больше " + max);
            }
            for (int i = 0; i < list.length(); i++) {
                JSONObject o = list.optJSONObject(i);
                if (o == null) {
                    throw new ThemeException(at(key) + "[" + i + "]: нужен объект { … }");
                }
                result.add(new Node(o, at(key) + "[" + i + "]", files, warnings));
            }
            return result;
        }

        String text(String key, String def, int max) throws ThemeException {
            seen.add(key);
            if (!has(key)) {
                return def;
            }
            Object v = object.opt(key);
            if (!(v instanceof String)) {
                throw new ThemeException(at(key) + ": нужна строка");
            }
            String s = ((String) v).trim();
            if (s.length() > max) {
                throw new ThemeException(at(key) + ": не длиннее " + max + " знаков");
            }
            return s;
        }

        String choice(String key, String def, String... options) throws ThemeException {
            String s = text(key, def, 100);
            for (String option : options) {
                if (option.equals(s)) {
                    return s;
                }
            }
            throw new ThemeException(at(key) + ": " + (s == null ? "поле обязательно" : "нет варианта «" + s + "»") + ". Есть: " + join(Arrays.asList(options)));
        }

        boolean bool(String key, boolean def) throws ThemeException {
            seen.add(key);
            if (!has(key)) {
                return def;
            }
            Object v = object.opt(key);
            if (!(v instanceof Boolean)) {
                throw new ThemeException(at(key) + ": нужно true или false");
            }
            return (Boolean) v;
        }

        float number(String key, float def, float min, float max) throws ThemeException {
            seen.add(key);
            return has(key) ? check(at(key), object.opt(key), min, max) : def;
        }

        private static float check(String where, Object v, float min, float max) throws ThemeException {
            if (!(v instanceof Number)) {
                throw new ThemeException(where + ": нужно число");
            }
            float f = ((Number) v).floatValue();
            if (Float.isNaN(f) || f < min || f > max) {
                throw new ThemeException(where + ": " + v + " вне пределов " + trim(min) + "…" + trim(max));
            }
            return f;
        }

        private static String trim(float f) {
            return f == Math.rint(f) ? String.valueOf((long) f) : String.valueOf(f);
        }

        int integer(String key, int def, int min, int max) throws ThemeException {
            seen.add(key);
            if (!has(key)) {
                return def;
            }
            Object v = object.opt(key);
            if (!(v instanceof Number) || ((Number) v).doubleValue() != Math.rint(((Number) v).doubleValue())) {
                throw new ThemeException(at(key) + ": нужно целое число");
            }
            long l = ((Number) v).longValue();
            if (l < min || l > max) {
                throw new ThemeException(at(key) + ": " + l + " вне пределов " + min + "…" + max);
            }
            return (int) l;
        }

        /** A list of exactly count numbers; a single number stands for all of them. */
        float[] numbers(String key, float[] def, int count, float min, float max) throws ThemeException {
            seen.add(key);
            if (!has(key)) {
                return def;
            }
            float[] result = new float[count];
            JSONArray list = object.optJSONArray(key);
            if (list == null) {
                Arrays.fill(result, check(at(key), object.opt(key), min, max));
                return result;
            }
            if (list.length() != count) {
                throw new ThemeException(at(key) + ": нужно чисел: " + count + ", а не " + list.length());
            }
            for (int i = 0; i < count; i++) {
                result[i] = check(at(key) + "[" + i + "]", list.opt(i), min, max);
            }
            return result;
        }

        int color(String key, int def) throws ThemeException {
            seen.add(key);
            return has(key) ? parseColor(at(key), object.opt(key)) : def;
        }

        /** A color without transparency, 0 when there is none. */
        int solid(String key) throws ThemeException {
            final int color = color(key, 0);
            return color == 0 ? 0 : color | 0xff000000;
        }

        int[] colors(String key, int min, int max) throws ThemeException {
            seen.add(key);
            JSONArray list = object.optJSONArray(key);
            if (list == null || list.length() < min || list.length() > max) {
                throw new ThemeException(at(key) + ": нужен список цветов, от " + min + " до " + max);
            }
            int[] result = new int[list.length()];
            for (int i = 0; i < result.length; i++) {
                result[i] = parseColor(at(key) + "[" + i + "]", list.opt(i));
            }
            return result;
        }

        String file(String key, String... extensions) throws ThemeException {
            String name = text(key, null, 120);
            return name == null ? null : checkFile(at(key), name, extensions);
        }

        String need(String key, String... extensions) throws ThemeException {
            String name = file(key, extensions);
            if (name == null) {
                throw new ThemeException(at(key) + ": поле обязательно");
            }
            return name;
        }

        List<String> files(String key, int max, String... extensions) throws ThemeException {
            seen.add(key);
            ArrayList<String> result = new ArrayList<>();
            if (!has(key)) {
                return result;
            }
            JSONArray list = object.optJSONArray(key);
            if (list == null || list.length() > max) {
                throw new ThemeException(at(key) + ": нужен список файлов, не больше " + max);
            }
            for (int i = 0; i < list.length(); i++) {
                result.add(checkFile(at(key) + "[" + i + "]", String.valueOf(list.opt(i)), extensions));
            }
            return result;
        }

        private String checkFile(String where, String name, String... extensions) throws ThemeException {
            if (!files.contains(name)) {
                throw new ThemeException(where + ": в архиве нет файла «" + name + "»");
            }
            if (!Arrays.asList(extensions).contains(extension(name))) {
                throw new ThemeException(where + ": нужен файл " + join(Arrays.asList(extensions)) + ", а не «" + name + "»");
            }
            return name;
        }

        void done() {
            for (String key : keys()) {
                String warning = at(key) + ": такого поля в формате нет, пропущено";
                if (!seen.contains(key) && !warnings.contains(warning)) {
                    warnings.add(warning);
                }
            }
        }
    }
}
