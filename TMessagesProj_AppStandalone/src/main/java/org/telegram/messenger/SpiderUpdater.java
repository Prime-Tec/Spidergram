/*
 * Spidergram: updates from the project's GitHub releases.
 * Licensed under GNU GPL v. 2 or later, like the rest of this source tree.
 */

package org.telegram.messenger;

import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.os.Build;
import android.text.TextUtils;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;
import org.telegram.messenger.spidergram.SpiderUpdateVerify;
import org.telegram.messenger.spidergram.Spidergram;
import org.telegram.ui.LaunchActivity;
import org.telegram.ui.web.HttpGetFileTask;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

/**
 * Checks the latest release of github.com/Prime-Tec/Spidergram, downloads its APK and opens the
 * system installer. The CI workflow publishes update.json next to the APK:
 * {"version": "13.3.1", "version_code": 734600018, "file_url": "...apk", "sha256": "...", "changelog": "...",
 *  "patches": [{"from_code": 734600017, "from_sha256": "...", "url": "...spdpatch", "sha256": "..."}]}
 *
 * If there is a patch from the installed version (and the installed APK is exactly the one it was
 * made from), only the patch is downloaded and the new APK is rebuilt on the phone (SpiderPatch).
 * Anything unexpected on that path falls back to downloading the full APK.
 *
 * Before the installer is opened the APK must match the published SHA-256, carry this app's
 * package name and be signed by the same certificate as the installed app. Android checks the
 * signature again when it installs, so a file from anywhere else cannot replace Spidergram.
 */
public class SpiderUpdater {

    private static final String REPO = org.telegram.messenger.spidergram.SpiderLab.ON ? "https://updates.invalid/" : "https://github.com/Prime-Tec/Spidergram/releases/";
    private static final String INFO_URL = REPO + "latest/download/update.json";
    private static final String SIG_URL = REPO + "latest/download/update.json.sig";
    private static final String FILE_PREFIX = REPO + "download/";

    private static final long CHECK_INTERVAL = 6L * 60 * 60 * 1000;
    private static final long CHECK_INTERVAL_PAUSED = 24L * 60 * 60 * 1000;

    private static SpiderUpdater instance;

    public static SpiderUpdater getInstance() {
        if (instance == null) {
            instance = new SpiderUpdater();
        }
        return instance;
    }

    private String version;
    private int versionCode;
    private String changelog;
    private String fileUrl;
    private String sha256;
    private String patchUrl;
    private String patchSha;
    private String patchFromSha;
    private String path;
    private long lastCheck;

    private boolean firstCheck = true;
    private boolean checking;
    private boolean downloading;
    private float downloadingProgress;
    private HttpGetFileTask downloadingTask;
    private final Runnable scheduledCheck = () -> checkForUpdate(false, null);

    private SpiderUpdater() {
        load();
    }

    // ---- state ----------------------------------------------------------------------------------

    private SharedPreferences prefs() {
        return ApplicationLoader.applicationContext.getSharedPreferences("spidergram_update", Activity.MODE_PRIVATE);
    }

    private void load() {
        SharedPreferences p = prefs();
        version = p.getString("version", null);
        versionCode = p.getInt("versionCode", 0);
        changelog = p.getString("changelog", null);
        fileUrl = p.getString("fileUrl", null);
        sha256 = p.getString("sha256", null);
        patchUrl = p.getString("patchUrl", null);
        patchSha = p.getString("patchSha", null);
        patchFromSha = p.getString("patchFrom", null);
        path = p.getString("path", null);
        lastCheck = p.getLong("lastCheck", 0L);
        if (currentVersionCode() >= versionCode || !TextUtils.isEmpty(path) && !new File(path).exists()) {
            deleteDownloaded();
            clearUpdate();
            save();
        }
    }

    private void clearUpdate() {
        version = null;
        versionCode = 0;
        changelog = null;
        fileUrl = null;
        sha256 = null;
        patchUrl = null;
        patchSha = null;
        patchFromSha = null;
    }

    private void save() {
        SharedPreferences.Editor e = prefs().edit();
        putOrRemove(e, "version", version);
        putOrRemove(e, "changelog", changelog);
        putOrRemove(e, "fileUrl", fileUrl);
        putOrRemove(e, "sha256", sha256);
        putOrRemove(e, "patchUrl", patchUrl);
        putOrRemove(e, "patchSha", patchSha);
        putOrRemove(e, "patchFrom", patchFromSha);
        putOrRemove(e, "path", path);
        if (versionCode == 0) {
            e.remove("versionCode");
        } else {
            e.putInt("versionCode", versionCode);
        }
        e.putLong("lastCheck", lastCheck);
        e.apply();
    }

    private static void putOrRemove(SharedPreferences.Editor e, String key, String value) {
        if (TextUtils.isEmpty(value)) {
            e.remove(key);
        } else {
            e.putString(key, value);
        }
    }

    private void deleteDownloaded() {
        if (!TextUtils.isEmpty(path)) {
            try {
                new File(path).delete();
            } catch (Exception e) {
                FileLog.e(e);
            }
        }
        path = null;
    }

    // ---- checking -------------------------------------------------------------------------------

    public void checkForUpdate(boolean force, Runnable whenDone) {
        if (org.telegram.messenger.spidergram.SpiderLab.ON) { // the test bench has no updates
            if (whenDone != null) {
                whenDone.run();
            }
            return;
        }
        if (checking) {
            if (whenDone != null) {
                AndroidUtilities.runOnUIThread(whenDone, 1500);
            }
            return;
        }
        if (firstCheck) {
            force = true;
        }
        long interval = ApplicationLoader.mainInterfacePaused ? CHECK_INTERVAL_PAUSED : CHECK_INTERVAL;
        if (!force && System.currentTimeMillis() - lastCheck < interval) {
            if (whenDone != null) {
                whenDone.run();
            }
            return;
        }
        checking = true;
        firstCheck = false;
        Utilities.globalQueue.postRunnable(() -> {
            byte[] jsonBytes = fetchBytes(INFO_URL, 64 * 1024, "application/json");
            byte[] sigBytes = jsonBytes == null ? null : fetchBytes(SIG_URL, 512, null);
            AndroidUtilities.runOnUIThread(() -> {
                checking = false;
                onInfo(jsonBytes, sigBytes);
                AndroidUtilities.cancelRunOnUIThread(scheduledCheck);
                AndroidUtilities.runOnUIThread(scheduledCheck, CHECK_INTERVAL);
                if (whenDone != null) {
                    whenDone.run();
                }
            });
        });
    }

    private void onInfo(byte[] jsonBytes, byte[] sigBytes) {
        int oldCode = versionCode;
        try {
            if (jsonBytes == null) {
                throw new IllegalStateException("no response");
            }
            if (sigBytes == null || !SpiderUpdateVerify.verify(jsonBytes, sigBytes, SpiderUpdateVerify.PLATFORM_ANDROID)) {
                throw new IllegalStateException("update.json signature missing or invalid");
            }
            String body = new String(jsonBytes, StandardCharsets.UTF_8);
            JSONObject json = new JSONObject(body);
            String newVersion = json.getString("version");
            int newCode = json.getInt("version_code");
            String newUrl = json.getString("file_url");
            String newSha = json.getString("sha256").toLowerCase(Locale.US);
            String newChangelog = json.optString("changelog", null);
            if (!newUrl.startsWith(FILE_PREFIX) || !newSha.matches("[0-9a-f]{64}")) {
                throw new IllegalStateException("unexpected update.json");
            }
            Spidergram.updateCheckFailed = false;
            int current = currentVersionCode();
            if (newCode > current) {
                if (newCode != versionCode || !newSha.equals(sha256)) {
                    deleteDownloaded();
                }
                version = newVersion;
                versionCode = newCode;
                fileUrl = newUrl;
                sha256 = newSha;
                changelog = newChangelog;
                patchUrl = null;
                patchSha = null;
                patchFromSha = null;
                JSONArray patches = json.optJSONArray("patches");
                for (int i = 0; patches != null && i < patches.length(); i++) {
                    JSONObject p = patches.getJSONObject(i);
                    String url = p.optString("url", "");
                    String sha = p.optString("sha256", "").toLowerCase(Locale.US);
                    String from = p.optString("from_sha256", "").toLowerCase(Locale.US);
                    if (p.optInt("from_code") == current && url.startsWith(FILE_PREFIX) && sha.matches("[0-9a-f]{64}") && from.matches("[0-9a-f]{64}")) {
                        patchUrl = url;
                        patchSha = sha;
                        patchFromSha = from;
                    }
                }
            } else {
                deleteDownloaded();
                clearUpdate();
            }
            lastCheck = System.currentTimeMillis();
            save();
        } catch (Exception e) {
            Spidergram.updateCheckFailed = true;
            FileLog.e(e);
        }
        if (versionCode != oldCode) {
            NotificationCenter.getGlobalInstance().postNotificationName(NotificationCenter.appUpdateAvailable);
        }
    }

    private static byte[] fetchBytes(String address, int maxBytes, String accept) {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(address).openConnection();
            c.setConnectTimeout(15000);
            c.setReadTimeout(15000);
            c.setInstanceFollowRedirects(true);
            if (accept != null) {
                c.setRequestProperty("Accept", accept);
            }
            if (c.getResponseCode() != 200) {
                return null;
            }
            try (InputStream in = c.getInputStream()) {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                byte[] buf = new byte[4096];
                int n;
                while ((n = in.read(buf)) != -1) {
                    out.write(buf, 0, n);
                    if (out.size() > maxBytes) {
                        return null;
                    }
                }
                return out.toByteArray();
            }
        } catch (Exception e) {
            FileLog.e(e);
            return null;
        } finally {
            if (c != null) {
                c.disconnect();
            }
        }
    }

    public BetaUpdate getUpdate() {
        if (version == null || versionCode == 0) {
            return null;
        }
        return new BetaUpdate(version, versionCode, changelog);
    }

    // ---- downloading ----------------------------------------------------------------------------

    /**
     * The update button. Several releases may have come out since the last check (it runs every
     * few hours), so look again first: the button always installs the newest one, in one step.
     */
    public void downloadUpdate() {
        if (downloading || versionCode == 0 || TextUtils.isEmpty(fileUrl)) {
            return;
        }
        checkForUpdate(true, this::startDownload);
    }

    private void startDownload() {
        if (downloading || versionCode == 0 || TextUtils.isEmpty(fileUrl)) {
            return;
        }
        if (getDownloadedFile() != null) {
            openInstaller();
            return;
        }
        downloading = true;
        downloadingProgress = 0.0f;
        NotificationCenter.getGlobalInstance().postNotificationName(NotificationCenter.appUpdateLoading);
        if (!TextUtils.isEmpty(patchUrl) && !TextUtils.isEmpty(patchSha) && !TextUtils.isEmpty(patchFromSha)) {
            downloadPatch();
        } else {
            downloadFull();
        }
    }

    /** The installed APK, if it is a single file the patch can be applied to. */
    private static File installedApk() {
        try {
            android.content.pm.ApplicationInfo info = ApplicationLoader.applicationContext.getApplicationInfo();
            if (info.splitSourceDirs != null && info.splitSourceDirs.length > 0) {
                return null;
            }
            File f = new File(info.sourceDir);
            return f.canRead() ? f : null;
        } catch (Exception e) {
            FileLog.e(e);
            return null;
        }
    }

    /** Downloads only the difference and rebuilds the APK; falls back to the full APK on any problem. */
    private void downloadPatch() {
        final String url = patchUrl;
        final String expectedPatchSha = patchSha;
        final String fromSha = patchFromSha;
        final String expectedSha = sha256;
        final int expectedCode = versionCode;
        Utilities.globalQueue.postRunnable(() -> {
            File installed = installedApk();
            boolean fits = false;
            try {
                fits = installed != null && fromSha.equals(SpiderPatch.sha256(installed));
            } catch (Exception e) {
                FileLog.e(e);
            }
            if (!fits) {
                FileLog.d("spidergram update: installed APK is not the patch base, downloading the full APK");
                AndroidUtilities.runOnUIThread(this::downloadFull);
                return;
            }
            AndroidUtilities.runOnUIThread(() -> {
                if (!downloading) {
                    return;
                }
                downloadingTask = new HttpGetFileTask(
                        patch -> {
                            if (!downloading) {
                                return;
                            }
                            if (patch == null) {
                                downloadFull();
                                return;
                            }
                            Utilities.globalQueue.postRunnable(() -> {
                                File out = new File(patch.getParentFile(), "spidergram-" + expectedCode + ".apk");
                                boolean good = false;
                                try {
                                    if (expectedPatchSha.equals(SpiderPatch.sha256(patch))) {
                                        SpiderPatch.apply(installed, patch, out);
                                        good = verify(out, expectedSha, expectedCode) == null;
                                    }
                                } catch (Exception e) {
                                    FileLog.e(e);
                                }
                                try {
                                    patch.delete();
                                } catch (Exception ignore) {
                                }
                                if (!good) {
                                    out.delete();
                                }
                                final boolean ok = good;
                                AndroidUtilities.runOnUIThread(() -> {
                                    if (!downloading) {
                                        return;
                                    }
                                    if (ok) {
                                        finishDownload(out, false);
                                    } else {
                                        FileLog.d("spidergram update: patch did not apply, downloading the full APK");
                                        downloadFull();
                                    }
                                });
                            });
                        },
                        progress -> {
                            downloadingProgress = progress;
                            NotificationCenter.getGlobalInstance().postNotificationName(NotificationCenter.appUpdateLoading);
                        }
                ).setOverrideExtension("spdpatch").setMaxSize(300L * 1024 * 1024);
                downloadingTask.execute(url);
            });
        });
    }

    private void downloadFull() {
        if (!downloading) {
            return;
        }
        downloadingProgress = 0.0f;
        NotificationCenter.getGlobalInstance().postNotificationName(NotificationCenter.appUpdateLoading);
        final String expectedSha = sha256;
        final int expectedCode = versionCode;
        downloadingTask = new HttpGetFileTask(
                file -> {
                    if (!downloading) {
                        return;
                    }
                    if (file == null) {
                        finishDownload(null, false);
                        return;
                    }
                    Utilities.globalQueue.postRunnable(() -> {
                        String failure = verify(file, expectedSha, expectedCode);
                        boolean ok = failure == null;
                        if (!ok) {
                            try {
                                file.delete();
                            } catch (Exception ignore) {
                            }
                        }
                        AndroidUtilities.runOnUIThread(() -> {
                            rejectReason = failure;
                            finishDownload(ok ? file : null, !ok);
                        });
                    });
                },
                progress -> {
                    downloadingProgress = progress;
                    NotificationCenter.getGlobalInstance().postNotificationName(NotificationCenter.appUpdateLoading);
                }
        ).setOverrideExtension("apk").setMaxSize(300L * 1024 * 1024);
        downloadingTask.execute(fileUrl);
    }

    private void finishDownload(File file, boolean rejected) {
        downloading = false;
        downloadingTask = null;
        if (file != null) {
            deleteDownloaded();
            path = file.getAbsolutePath();
            downloadingProgress = 1.0f;
            save();
        }
        NotificationCenter.getGlobalInstance().postNotificationName(NotificationCenter.appUpdateAvailable);
        if (rejected) {
            showRejected(rejectReason, lastReport);
        } else if (file == null) {
            toast("Не удалось скачать обновление, попробуйте ещё раз");
        } else {
            openInstaller();
        }
    }

    private void openInstaller() {
        File file = getDownloadedFile();
        Activity activity = LaunchActivity.instance;
        if (file != null && activity != null && !ApplicationLoader.mainInterfacePaused) {
            AndroidUtilities.openForView(file, "Spidergram.apk", "application/vnd.android.package-archive", activity, null, false);
        }
    }

    public void cancelDownloadingUpdate() {
        if (!downloading) {
            return;
        }
        if (downloadingTask != null) {
            downloadingTask.cancel(false);
        }
        downloading = false;
        NotificationCenter.getGlobalInstance().postNotificationName(NotificationCenter.appUpdateAvailable);
    }

    public boolean isDownloading() {
        return downloading;
    }

    public float getDownloadingProgress() {
        return downloadingProgress;
    }

    public File getDownloadedFile() {
        if (path == null) {
            return null;
        }
        File file = new File(path);
        if (!file.exists()) {
            path = null;
            save();
            return null;
        }
        return file;
    }

    // ---- verification ---------------------------------------------------------------------------

    /** Why the last downloaded update was refused (shown to the user), and a report to copy. */
    private String rejectReason;
    private static volatile String lastReport;

    /**
     * SHA-256 as published, our package, a newer version, and signed by the same certificate as
     * this app. Returns null if the file is good, otherwise what is wrong with it.
     */
    private static String verify(File file, String expectedSha, int expectedCode) {
        StringBuilder report = new StringBuilder();
        report.append("Spidergram update check\n")
                .append("Android ").append(Build.VERSION.RELEASE).append(" (SDK ").append(Build.VERSION.SDK_INT).append("), ")
                .append(Build.MANUFACTURER).append(' ').append(Build.MODEL).append('\n')
                .append("installed ").append(currentVersionCode()).append(", expected ").append(expectedCode).append('\n');
        String reason = null;
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            long size = 0;
            try (InputStream in = new FileInputStream(file)) {
                byte[] buf = new byte[64 * 1024];
                int n;
                while ((n = in.read(buf)) != -1) {
                    md.update(buf, 0, n);
                    size += n;
                }
            }
            String sha = hex(md.digest());
            report.append("file ").append(size).append(" bytes, sha256 ").append(sha, 0, 16)
                    .append(", published ").append(expectedSha == null ? "?" : expectedSha.substring(0, Math.min(16, expectedSha.length()))).append('\n');
            if (!sha.equals(expectedSha)) {
                reason = "Файл обновления повреждён при скачивании (контрольная сумма не совпала). Попробуйте ещё раз, лучше через другую сеть.";
                return reason;
            }
            Context context = ApplicationLoader.applicationContext;
            PackageManager pm = context.getPackageManager();
            // Android 9 reads the signature of a downloaded APK only for GET_SIGNATURES: ask for both.
            int flags = Build.VERSION.SDK_INT >= 28 ? PackageManager.GET_SIGNING_CERTIFICATES | PackageManager.GET_SIGNATURES : PackageManager.GET_SIGNATURES;
            PackageInfo apk = pm.getPackageArchiveInfo(file.getAbsolutePath(), flags);
            PackageInfo self = pm.getPackageInfo(context.getPackageName(), flags);
            report.append("apk ").append(apk == null ? "unreadable" : apk.packageName + " " + apk.versionCode).append('\n');
            if (apk == null || !context.getPackageName().equals(apk.packageName)) {
                reason = "Скачанный файл не читается как Spidergram. Попробуйте ещё раз.";
                return reason;
            }
            if (apk.versionCode != expectedCode || apk.versionCode <= self.versionCode) {
                reason = "Версия в скачанном файле не та, что ожидалась.";
                return reason;
            }
            Set<String> a = signers(apk);
            Set<String> b = signers(self);
            report.append("signers apk ").append(shortList(a)).append(", app ").append(shortList(b)).append('\n');
            if (a.isEmpty() || !a.equals(b)) {
                reason = a.isEmpty()
                        ? "Телефон не смог прочитать подпись скачанного файла."
                        : "Обновление подписано не тем ключом, что установленный Spidergram. Скорее всего, он был установлен из другой сборки.";
                return reason;
            }
            return null;
        } catch (Throwable e) {
            FileLog.e(e);
            report.append("error ").append(e.getClass().getSimpleName()).append(": ").append(e.getMessage()).append('\n');
            reason = "Не удалось проверить скачанный файл.";
            return reason;
        } finally {
            if (reason != null) {
                report.append("result: ").append(reason);
                FileLog.e("spidergram update rejected: " + report);
            }
            lastReport = report.toString();
        }
    }

    /** Certificate hashes of an APK or of this app; signingInfo when the system gives it, the older field otherwise. */
    private static Set<String> signers(PackageInfo info) throws Exception {
        Signature[] sigs = null;
        if (Build.VERSION.SDK_INT >= 28 && info.signingInfo != null) {
            sigs = info.signingInfo.getApkContentsSigners();
        }
        if (sigs == null || sigs.length == 0) {
            sigs = info.signatures;
        }
        Set<String> out = new HashSet<>();
        if (sigs != null) {
            for (Signature s : sigs) {
                out.add(hex(MessageDigest.getInstance("SHA-256").digest(s.toByteArray())));
            }
        }
        return out;
    }

    private static String shortList(Set<String> hashes) {
        if (hashes.isEmpty()) {
            return "none";
        }
        StringBuilder sb = new StringBuilder();
        for (String h : hashes) {
            if (sb.length() > 0) {
                sb.append('/');
            }
            sb.append(h, 0, Math.min(16, h.length()));
        }
        return sb.toString();
    }

    /** The update was refused: say why, and offer the report so it can be sent to whoever maintains the app. */
    private void showRejected(String reason, String report) {
        String text = "Обновление не прошло проверку и удалено.\n\n" + (reason == null ? "" : reason);
        Activity activity = LaunchActivity.instance;
        if (activity == null || activity.isFinishing() || ApplicationLoader.mainInterfacePaused) {
            toast(text);
            return;
        }
        try {
            org.telegram.ui.ActionBar.AlertDialog.Builder builder = new org.telegram.ui.ActionBar.AlertDialog.Builder(activity);
            builder.setTitle("Обновление Spidergram");
            builder.setMessage(text + "\n\nЕсли повторится, нажмите «Скопировать отчёт» и пришлите его в чат: в отчёте только версии, модель телефона и контрольные суммы.");
            builder.setPositiveButton("Скопировать отчёт", (dialog, which) -> {
                AndroidUtilities.addToClipboard(report == null ? text : report);
                toast("Отчёт скопирован");
            });
            builder.setNegativeButton("Закрыть", null);
            builder.show();
        } catch (Exception e) {
            FileLog.e(e);
            toast(text);
        }
    }

    private static String hex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte x : bytes) {
            sb.append(String.format(Locale.US, "%02x", x & 0xff));
        }
        return sb.toString();
    }

    private static void toast(String text) {
        try {
            Toast.makeText(ApplicationLoader.applicationContext, text, Toast.LENGTH_LONG).show();
        } catch (Exception ignore) {
        }
    }

    private static int currentVersionCode() {
        try {
            Context c = ApplicationLoader.applicationContext;
            return c.getPackageManager().getPackageInfo(c.getPackageName(), 0).versionCode;
        } catch (Exception e) {
            FileLog.e(e);
            return 0;
        }
    }
}
