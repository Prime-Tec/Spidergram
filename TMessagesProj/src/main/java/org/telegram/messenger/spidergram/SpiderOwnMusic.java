package org.telegram.messenger.spidergram;

import android.content.SharedPreferences;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.UserConfig;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import javax.net.ssl.HttpsURLConnection;

/** Explicit lookup at an operator-configured server; never invoked for automatic chat imports. */
public final class SpiderOwnMusic {
    private static final String PREF = "own_music_origin";
    private static final ThreadPoolExecutor EXECUTOR = new ThreadPoolExecutor(
            0, 1, 15, TimeUnit.SECONDS, new ArrayBlockingQueue<>(4));

    public interface Result {
        void done(int messageId);
    }

    private SpiderOwnMusic() {}

    public static String origin(int account) {
        SharedPreferences p = SpiderMusic.prefs(account);
        return p == null ? "" : p.getString(PREF, "");
    }

    public static String validOrigin(String input) {
        if (input == null || input.length() > 255) return null;
        input = input.trim();
        if (input.isEmpty()) return "";
        try {
            URI u = URI.create(input);
            if (!"https".equalsIgnoreCase(u.getScheme()) || u.getHost() == null ||
                    u.getUserInfo() != null || u.getQuery() != null || u.getFragment() != null ||
                    u.getPort() != -1 || (!u.getPath().isEmpty() && !"/".equals(u.getPath()))) return null;
            return "https://" + u.getHost().toLowerCase(java.util.Locale.ROOT);
        } catch (IllegalArgumentException ex) {
            return null;
        }
    }

    public static boolean setOrigin(int account, String value) {
        SharedPreferences p = SpiderMusic.prefs(account);
        String clean = validOrigin(value);
        if (p == null || clean == null) return false;
        p.edit().putString(PREF, clean).apply();
        return true;
    }

    public static void resolve(int account, long source, String url, Result callback) {
        long self = UserConfig.getInstance(account).getClientUserId();
        String endpoint = validOrigin(origin(account));
        String key = SpiderMusicLink.key(url);
        if (endpoint == null || endpoint.isEmpty() || self == 0 || source >= 0 || key == null ||
                !SpiderMusicCatalog.canUseSource(account, source)) {
            callback.done(0);
            return;
        }
        try {
            EXECUTOR.execute(() -> {
                int result = request(endpoint, -source, key);
                AndroidUtilities.runOnUIThread(() -> {
                    if (self == UserConfig.getInstance(account).getClientUserId() &&
                            endpoint.equals(origin(account)) && source == SpiderMusicCatalog.source(account) &&
                            SpiderMusicCatalog.canUseSource(account, source)) {
                        callback.done(result);
                    }
                });
            });
        } catch (RejectedExecutionException ignored) {
            callback.done(0);
        }
    }

    private static int request(String endpoint, long expectedChannel, String key) {
        HttpsURLConnection client = null;
        try {
            client = (HttpsURLConnection) URI.create(endpoint + "/v1/resolve").toURL().openConnection();
            client.setInstanceFollowRedirects(false);
            client.setUseCaches(false);
            client.setConnectTimeout(5000);
            client.setReadTimeout(5000);
            client.setRequestMethod("POST");
            client.setRequestProperty("Content-Type", "application/json");
            // The default one names the phone model and the Android build.
            client.setRequestProperty("User-Agent", "Spidergram");
            client.setDoOutput(true);
            byte[] data = new JSONObject().put("key", key).toString().getBytes(StandardCharsets.UTF_8);
            client.setFixedLengthStreamingMode(data.length);
            try (OutputStream out = client.getOutputStream()) {
                out.write(data);
            }
            int status = client.getResponseCode();
            if (status == 404) return -1;
            if (status != 200) return 0;
            try (InputStream in = client.getInputStream()) {
                ByteArrayOutputStream body = new ByteArrayOutputStream();
                byte[] buffer = new byte[128];
                int n;
                while ((n = in.read(buffer)) != -1) {
                    if (body.size() + n > 512) return 0;
                    body.write(buffer, 0, n);
                }
                JSONObject match = new JSONObject(new String(body.toByteArray(), StandardCharsets.UTF_8));
                long channel = match.getLong("channel_id");
                long id = match.getLong("message_id");
                return channel == expectedChannel && id > 0 && id <= Integer.MAX_VALUE ? (int) id : 0;
            }
        } catch (Exception ignored) {
            // No URL, lookup key, or network error content is written to app logs.
            return 0;
        } finally {
            if (client != null) client.disconnect();
        }
    }
}
