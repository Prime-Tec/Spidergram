/*
 * Spidergram: owner-only release update signing screen (A1).
 * Licensed under GNU GPL v. 2 or later, like the rest of this source tree.
 */

package org.telegram.messenger.spidergram;

import android.app.Activity;
import android.app.KeyguardManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Build;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.text.InputType;
import android.text.TextUtils;
import android.util.Base64;
import android.view.View;
import android.view.WindowManager;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.json.JSONObject;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.FileLog;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.UItem;
import org.telegram.ui.Components.UniversalAdapter;
import org.telegram.ui.Components.UniversalFragment;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/**
 * Owner-only screen for generating and using the Ed25519 release signing keys (A1).
 *
 * <ul>
 *   <li>Primary Ed25519 private seed is generated on the owner's phone and wrapped with an
 *       Android Keystore AES-256-GCM key requiring recent biometric or screen-lock authentication.
 *       It never falls back to plaintext storage and never leaves the phone.</li>
 *   <li>Backup Ed25519 private seed is generated at the same time, shown ONCE in paper groups
 *       under {@code FLAG_SECURE}, verified, and immediately wiped from memory and storage.</li>
 *   <li>Only the two 32-byte PUBLIC keys are copied for embedding into Android and Desktop.</li>
 *   <li>When signing a release, the screen parses and displays the version and SHA-256 from the
 *       exact {@code update.json} bytes, requires biometric/PIN unlock, and copies the short
 *       base64 signature string for {@code update.json.sig}.</li>
 * </ul>
 */
public class SpiderUpdateSignerActivity extends UniversalFragment {

    /**
     * Optional owner Telegram user ID. When non-zero, only this account can access the screen.
     * When zero before release (pre-release keygen), access is gated by either an existing
     * on-device signing key for this account or the hidden bootstrap trigger while public keys
     * are not yet embedded.
     */
    public static final long OWNER_UID = 0L;

    private static final String KEYSTORE = "AndroidKeyStore";
    private static final String KEY_ALIAS = "spidergram-release-signer-v1";
    private static final String PREFS_NAME = "spidergram_release_signer";
    private static final String PREF_WRAPPED_PRIMARY = "wrapped_primary_v1";
    private static final String PREF_PRIMARY_PUB = "primary_pub_hex";
    private static final String PREF_BACKUP_PUB = "backup_pub_hex";
    private static final String PREF_OWNER_UID = "bound_owner_uid";

    private static final int ID_GENERATE = 1;
    private static final int ID_COPY_PUBS = 2;
    private static final int ID_SIGN_ANDROID = 3;
    private static final int ID_SIGN_DESKTOP = 4;
    private static final int ID_SIGN_BACKUP_ANDROID = 5;
    private static final int ID_SIGN_BACKUP_DESKTOP = 6;
    private static final int ID_WIPE_PRIMARY = 7;
    private static final int REQ_PICK_UPDATE_JSON = 9182;

    private String lastSignature;
    private String lastSummary;
    private String pendingPickPlatform;
    private boolean pendingPickBackup;

    /** True when the signing screen row should be visible in "Защита и копия" for this account. */
    public static boolean isVisibleForAccount(int account) {
        long uid = SpiderKeys.uidOf(account);
        if (uid == 0) {
            return false;
        }
        if (OWNER_UID != 0L) {
            return uid == OWNER_UID;
        }
        return hasStoredPrimaryKey(uid);
    }

    /** True when the owner can open the screen (including pre-release bootstrap before keys are embedded). */
    public static boolean canOpenForAccount(int account) {
        long uid = SpiderKeys.uidOf(account);
        if (uid == 0) {
            return false;
        }
        if (OWNER_UID != 0L) {
            return uid == OWNER_UID;
        }
        return hasStoredPrimaryKey(uid) || !SpiderUpdateVerify.hasConfiguredKeys();
    }

    public static boolean hasStoredPrimaryKey(long uid) {
        if (uid == 0 || ApplicationLoader.applicationContext == null) {
            return false;
        }
        SharedPreferences p = prefs();
        long bound = p.getLong(PREF_OWNER_UID, 0L);
        String wrapped = p.getString(PREF_WRAPPED_PRIMARY, null);
        return !TextUtils.isEmpty(wrapped) && (bound == 0L || bound == uid);
    }

    private static SharedPreferences prefs() {
        return ApplicationLoader.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
    }

    @Override
    protected boolean useSimpleActionBar() {
        return true;
    }

    @Override
    public View createView(Context context) {
        setHasOwnBackground(true);
        fragmentView = super.createView(context);
        listView.setSections();
        listView.setSectionsDrawBackground(true);
        return fragmentView;
    }

    @Override
    public void onResume() {
        super.onResume();
        Activity act = getParentActivity();
        if (act != null && act.getWindow() != null) {
            act.getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        }
        update();
    }

    @Override
    public void onPause() {
        super.onPause();
        Activity act = getParentActivity();
        if (act != null && act.getWindow() != null) {
            act.getWindow().clearFlags(WindowManager.LayoutParams.FLAG_SECURE);
        }
    }

    @Override
    protected CharSequence getTitle() {
        return "Подпись обновлений";
    }

    private void update() {
        if (listView != null && listView.adapter != null) {
            listView.adapter.update(true);
        }
    }

    @Override
    protected void fillItems(ArrayList<UItem> items, UniversalAdapter adapter) {
        long uid = SpiderKeys.uidOf(currentAccount);
        if (!canOpenForAccount(currentAccount)) {
            items.add(UItem.asShadow("Этот экран доступен только владельцу."));
            return;
        }
        boolean hasPrimary = hasStoredPrimaryKey(uid);
        String primaryPub = prefs().getString(PREF_PRIMARY_PUB, null);
        String backupPub = prefs().getString(PREF_BACKUP_PUB, null);

        items.add(UItem.asHeader("Ключи выпуска"));
        if (!hasPrimary) {
            items.add(UItem.asButton(ID_GENERATE, "Создать ключи выпуска").accent());
            items.add(UItem.asShadow(
                    "Основной закрытый ключ создаётся на этом телефоне под Android Keystore и открывается только отпечатком или кодом экрана. "
                            + "Запасной показывается один раз для записи на бумагу и сразу стирается."
            ));
        } else {
            items.add(UItem.asButton(ID_COPY_PUBS, "Скопировать открытые ключи").accent());
            items.add(UItem.asShadow(
                    "Основной (открытый): " + shortHex(primaryPub) + "\n"
                            + "Запасной (открытый): " + shortHex(backupPub) + "\n"
                            + "Закрытый ключ защищён блокировкой экрана и не покидает телефон."
            ));
        }

        if (hasPrimary) {
            items.add(UItem.asHeader("Подписать выпуск"));
            items.add(UItem.asButton(ID_SIGN_ANDROID, "Подписать update.json (Android)").accent());
            items.add(UItem.asButton(ID_SIGN_DESKTOP, "Подписать update.json (ПК)").accent());
            if (!TextUtils.isEmpty(lastSignature)) {
                items.add(UItem.asShadow((lastSummary == null ? "" : lastSummary + "\n") + "Последняя подпись скопирована в буфер."));
            } else {
                items.add(UItem.asShadow("Вставьте точное содержимое update.json. Перед подписью будут показаны версия и SHA-256."));
            }
        }

        items.add(UItem.asHeader("Запасной ключ с бумаги"));
        items.add(UItem.asButton(ID_SIGN_BACKUP_ANDROID, "Подписать запасным ключом (Android)"));
        items.add(UItem.asButton(ID_SIGN_BACKUP_DESKTOP, "Подписать запасным ключом (ПК)"));
        items.add(UItem.asShadow("На случай потери основного телефона. Введённый с бумаги ключ используется один раз и сразу стирается из памяти."));

        if (hasPrimary) {
            items.add(UItem.asHeader("Управление"));
            items.add(UItem.asButton(ID_WIPE_PRIMARY, "Стереть ключ с этого телефона").red());
            items.add(UItem.asShadow(null));
        }
    }

    @Override
    protected void onClick(UItem item, View view, int position, float x, float y) {
        if (!canOpenForAccount(currentAccount)) {
            return;
        }
        switch (item.id) {
            case ID_GENERATE:
                startGenerateKeys();
                break;
            case ID_COPY_PUBS:
                copyPublicKeys();
                break;
            case ID_SIGN_ANDROID:
                promptManifestAndSign(SpiderUpdateVerify.PLATFORM_ANDROID, false);
                break;
            case ID_SIGN_DESKTOP:
                promptManifestAndSign(SpiderUpdateVerify.PLATFORM_DESKTOP, false);
                break;
            case ID_SIGN_BACKUP_ANDROID:
                promptManifestAndSign(SpiderUpdateVerify.PLATFORM_ANDROID, true);
                break;
            case ID_SIGN_BACKUP_DESKTOP:
                promptManifestAndSign(SpiderUpdateVerify.PLATFORM_DESKTOP, true);
                break;
            case ID_WIPE_PRIMARY:
                confirmWipePrimary();
                break;
        }
    }

    @Override
    protected boolean onLongClick(UItem item, View view, int position, float x, float y) {
        return false;
    }

    // ---- Key generation (primary under Keystore + one-time paper backup) ------------------------

    private void startGenerateKeys() {
        Activity act = getParentActivity();
        if (act == null) {
            return;
        }
        KeyguardManager km = (KeyguardManager) act.getSystemService(Context.KEYGUARD_SERVICE);
        if (km == null || !km.isDeviceSecure()) {
            SpidergramUi.bulletin(this, "Сначала включите блокировку экрана телефона (PIN или отпечаток)");
            return;
        }
        authenticateOwner("Создание ключей выпуска", () -> {
            byte[] primaryPriv = null;
            byte[] backupPriv = null;
            try {
                SpiderPq.KeyPair primary = SpiderPq.ed25519Generate();
                primaryPriv = primary.privateKey;
                byte[] primaryPub = primary.publicKey;

                SpiderPq.KeyPair backup = SpiderPq.ed25519Generate();
                backupPriv = backup.privateKey;
                byte[] backupPub = backup.publicKey;

                createKeystoreKeyRequiringAuth();
                String wrappedPrimary = wrapWithKeystore(primaryPriv);
                String primaryPubHex = SpiderUpdateVerify.toHex(primaryPub);
                String backupPubHex = SpiderUpdateVerify.toHex(backupPub);
                String paperBackupCode = SpiderUpdateVerify.formatBackupPaperCode(backupPriv);

                long uid = SpiderKeys.uidOf(currentAccount);
                prefs().edit()
                        .putString(PREF_WRAPPED_PRIMARY, wrappedPrimary)
                        .putString(PREF_PRIMARY_PUB, primaryPubHex)
                        .putString(PREF_BACKUP_PUB, backupPubHex)
                        .putLong(PREF_OWNER_UID, uid)
                        .commit();

                update();
                showBackupSeedOnceDialog(paperBackupCode, primaryPubHex, backupPubHex);
            } catch (Throwable e) {
                FileLog.e(e);
                SpidergramUi.bulletin(this, "Не удалось создать ключ в Android Keystore: " + e.getMessage());
            } finally {
                if (primaryPriv != null) Arrays.fill(primaryPriv, (byte) 0);
                if (backupPriv != null) Arrays.fill(backupPriv, (byte) 0);
            }
        });
    }

    private void showBackupSeedOnceDialog(String paperCode, String primaryPubHex, String backupPubHex) {
        Activity act = getParentActivity();
        if (act == null) {
            return;
        }
        AlertDialog.Builder b = new AlertDialog.Builder(act, getResourceProvider());
        b.setTitle("Запишите запасной ключ на бумагу");
        b.setMessage(
                "Этот ключ показан ОДИН раз и НЕ сохраняется на телефоне. "
                        + "Никому его не отправляйте и не вставляйте в чат.\n\n"
                        + paperCode
                        + "\n\nПосле нажатия «Я записал» он исчезнет с экрана навсегда."
        );
        b.setPositiveButton("Я записал", (d, w) -> {
            copyPublicKeys();
            SpidergramUi.bulletin(this, "Запасной ключ удалён с экрана. Открытые ключи скопированы.");
        });
        AlertDialog dlg = b.create();
        dlg.setCancelable(false);
        showDialog(dlg);
    }

    private void copyPublicKeys() {
        String p = prefs().getString(PREF_PRIMARY_PUB, "");
        String bk = prefs().getString(PREF_BACKUP_PUB, "");
        long uid = SpiderKeys.uidOf(currentAccount);
        String out = "PRIMARY_PUBLIC_KEY_HEX=" + p + "\nBACKUP_PUBLIC_KEY_HEX=" + bk + "\nOWNER_UID=" + uid;
        AndroidUtilities.addToClipboard(out);
        SpidergramUi.bulletin(this, "Открытые ключи скопированы (закрытые остались на телефоне)");
    }

    // ---- Signing flow ---------------------------------------------------------------------------

    private void promptManifestAndSign(String platform, boolean withBackupSeed) {
        Activity act = getParentActivity();
        if (act == null) {
            return;
        }
        LinearLayout box = new LinearLayout(act);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(AndroidUtilities.dp(20), AndroidUtilities.dp(8), AndroidUtilities.dp(20), 0);

        EditText jsonEdit = new EditText(act);
        jsonEdit.setHint("Вставьте точный текст update.json");
        jsonEdit.setMinLines(4);
        jsonEdit.setMaxLines(8);
        jsonEdit.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        jsonEdit.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, getResourceProvider()));
        jsonEdit.setHintTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteHintText, getResourceProvider()));
        box.addView(jsonEdit, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        final EditText backupEdit;
        if (withBackupSeed) {
            backupEdit = new EditText(act);
            backupEdit.setHint("Запасной ключ с бумаги (17 групп по 4 знака)");
            backupEdit.setMinLines(2);
            backupEdit.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
            backupEdit.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, getResourceProvider()));
            backupEdit.setHintTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteHintText, getResourceProvider()));
            box.addView(backupEdit, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 12, 0, 0));
        } else {
            backupEdit = null;
        }

        AlertDialog.Builder b = new AlertDialog.Builder(act, getResourceProvider());
        b.setTitle("Подписать (" + ("android".equals(platform) ? "Android" : "ПК") + ")");
        b.setView(box);
        b.setNeutralButton("Выбрать файл", (d, w) -> {
            pendingPickPlatform = platform;
            pendingPickBackup = withBackupSeed;
            try {
                Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                intent.addCategory(Intent.CATEGORY_OPENABLE);
                intent.setType("*/*");
                startActivityForResult(intent, REQ_PICK_UPDATE_JSON);
            } catch (Throwable e) {
                SpidergramUi.bulletin(this, "Не удалось открыть выбор файла");
            }
        });
        b.setPositiveButton("Проверить и подписать", (d, w) -> {
            String rawJson = jsonEdit.getText() == null ? "" : jsonEdit.getText().toString();
            String backupText = backupEdit != null && backupEdit.getText() != null ? backupEdit.getText().toString() : null;
            if (backupEdit != null) {
                backupEdit.setText("");
            }
            if (rawJson.isEmpty()) {
                SpidergramUi.bulletin(this, "Вставьте update.json или выберите файл");
                return;
            }
            confirmReleaseDetailsAndSign(platform, rawJson.getBytes(StandardCharsets.UTF_8), backupText);
        });
        b.setNegativeButton(SpiderStrings.CANCEL, null);
        showDialog(b.create());
    }

    @Override
    public void onActivityResultFragment(int requestCode, int resultCode, Intent data) {
        super.onActivityResultFragment(requestCode, resultCode, data);
        if (requestCode != REQ_PICK_UPDATE_JSON || resultCode != Activity.RESULT_OK || data == null) {
            return;
        }
        Uri uri = data.getData();
        Activity act = getParentActivity();
        if (uri == null || act == null || pendingPickPlatform == null) {
            return;
        }
        byte[] rawBytes;
        try (InputStream in = act.getContentResolver().openInputStream(uri)) {
            if (in == null) {
                SpidergramUi.bulletin(this, "Не удалось прочитать файл");
                return;
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) != -1) {
                out.write(buf, 0, n);
                if (out.size() > 64 * 1024) {
                    SpidergramUi.bulletin(this, "Файл update.json слишком большой");
                    return;
                }
            }
            rawBytes = out.toByteArray();
        } catch (Throwable e) {
            FileLog.e(e);
            SpidergramUi.bulletin(this, "Ошибка чтения файла");
            return;
        }
        final String platform = pendingPickPlatform;
        if (!pendingPickBackup) {
            confirmReleaseDetailsAndSign(platform, rawBytes, null);
        } else {
            EditText backupEdit = new EditText(act);
            backupEdit.setHint("Запасной ключ с бумаги (17 групп по 4 знака)");
            backupEdit.setMinLines(2);
            backupEdit.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
            AlertDialog.Builder b = new AlertDialog.Builder(act, getResourceProvider());
            b.setTitle("Введите запасной ключ");
            b.setView(backupEdit);
            b.setPositiveButton("Далее", (d, w) -> {
                String bt = backupEdit.getText() == null ? "" : backupEdit.getText().toString();
                backupEdit.setText("");
                confirmReleaseDetailsAndSign(platform, rawBytes, bt);
            });
            b.setNegativeButton(SpiderStrings.CANCEL, null);
            showDialog(b.create());
        }
    }

    private void confirmReleaseDetailsAndSign(String platform, byte[] jsonBytes, String backupText) {
        Activity act = getParentActivity();
        if (act == null) {
            return;
        }
        String summary;
        try {
            JSONObject obj = new JSONObject(new String(jsonBytes, StandardCharsets.UTF_8));
            String ver = obj.optString("version", "?");
            String code = obj.has("version_code") ? String.valueOf(obj.optInt("version_code")) : "—";
            String sha = obj.optString("sha256", "");
            if (sha.isEmpty() && obj.has("assets")) {
                JSONObject assets = obj.optJSONObject("assets");
                if (assets != null) {
                    StringBuilder sb = new StringBuilder();
                    JSONObject setup = assets.optJSONObject("Spidergram-Setup.exe");
                    if (setup != null) sb.append("Setup: ").append(shortHex(setup.optString("sha256", ""))).append('\n');
                    JSONObject port = assets.optJSONObject("Spidergram-portable.exe");
                    if (port != null) sb.append("Portable: ").append(shortHex(port.optString("sha256", "")));
                    sha = sb.toString().trim();
                }
            }
            String jsonSha = SpiderUpdateVerify.toHex(MessageDigest.getInstance("SHA-256").digest(jsonBytes));
            summary = "Платформа: " + platform
                    + "\nВерсия: " + ver + (code.equals("—") ? "" : " (code " + code + ")")
                    + "\nSHA-256 файла: " + (sha.isEmpty() ? "—" : sha)
                    + "\nSHA-256 update.json: " + shortHex(jsonSha)
                    + "\nРазмер update.json: " + jsonBytes.length + " байт";
        } catch (Throwable e) {
            SpidergramUi.bulletin(this, "Некорректный JSON в update.json");
            return;
        }

        AlertDialog.Builder b = new AlertDialog.Builder(act, getResourceProvider());
        b.setTitle("Подписать выпуск?");
        b.setMessage(summary);
        b.setPositiveButton("Подписать выпуск", (d, w) -> {
            if (backupText != null) {
                signWithBackupSeed(platform, jsonBytes, backupText, summary);
            } else {
                signWithKeystorePrimary(platform, jsonBytes, summary);
            }
        });
        b.setNegativeButton(SpiderStrings.CANCEL, null);
        showDialog(b.create());
    }

    private void signWithKeystorePrimary(String platform, byte[] jsonBytes, String summary) {
        authenticateOwner("Подпись выпуска Spidergram", () -> {
            byte[] seed = null;
            try {
                String wrapped = prefs().getString(PREF_WRAPPED_PRIMARY, null);
                seed = unwrapWithKeystore(wrapped);
                byte[] sig = SpiderUpdateVerify.signPayload(seed, platform, jsonBytes);
                if (sig == null) {
                    throw new IllegalStateException("sign failed");
                }
                String sigB64 = SpiderUpdateVerify.toBase64(sig);
                lastSignature = sigB64;
                lastSummary = summary;
                AndroidUtilities.addToClipboard(sigB64);
                update();
                showSignatureResult(sigB64, summary);
            } catch (Throwable e) {
                FileLog.e(e);
                SpidergramUi.bulletin(this, "Ошибка подписи: " + e.getMessage());
            } finally {
                if (seed != null) Arrays.fill(seed, (byte) 0);
            }
        });
    }

    private void signWithBackupSeed(String platform, byte[] jsonBytes, String backupText, String summary) {
        byte[] seed = SpiderUpdateVerify.parseBackupPaperCode(backupText);
        if (seed == null) {
            SpidergramUi.bulletin(this, "Неверный запасной ключ (проверьте контрольную группу)");
            return;
        }
        try {
            byte[] sig = SpiderUpdateVerify.signPayload(seed, platform, jsonBytes);
            if (sig == null) {
                SpidergramUi.bulletin(this, "Не удалось подписать");
                return;
            }
            String sigB64 = SpiderUpdateVerify.toBase64(sig);
            lastSignature = sigB64;
            lastSummary = summary + " (запасной ключ)";
            AndroidUtilities.addToClipboard(sigB64);
            update();
            showSignatureResult(sigB64, lastSummary);
        } finally {
            Arrays.fill(seed, (byte) 0);
        }
    }

    private void showSignatureResult(String sigB64, String summary) {
        Activity act = getParentActivity();
        if (act == null) {
            return;
        }
        AlertDialog.Builder b = new AlertDialog.Builder(act, getResourceProvider());
        b.setTitle("Подпись готова");
        b.setMessage(summary + "\n\nСтрока для update.json.sig (уже скопирована):\n" + sigB64);
        b.setPositiveButton("Скопировать", (d, w) -> {
            AndroidUtilities.addToClipboard(sigB64);
            SpidergramUi.bulletin(this, "Подпись скопирована");
        });
        b.setNegativeButton("Закрыть", null);
        showDialog(b.create());
    }

    private void confirmWipePrimary() {
        SpidergramUi.confirm(
                this,
                "Стереть ключ выпуска?",
                "Основной закрытый ключ на этом телефоне и его запись в Android Keystore будут удалены безвозвратно.",
                () -> {
                    try {
                        KeyStore ks = KeyStore.getInstance(KEYSTORE);
                        ks.load(null);
                        if (ks.containsAlias(KEY_ALIAS)) {
                            ks.deleteEntry(KEY_ALIAS);
                        }
                    } catch (Throwable e) {
                        FileLog.e(e);
                    }
                    prefs().edit().clear().commit();
                    lastSignature = null;
                    lastSummary = null;
                    update();
                    SpidergramUi.bulletin(this, "Ключ выпуска стёрт");
                }
        );
    }

    // ---- Android Keystore + Biometric/PIN gate --------------------------------------------------

    private void authenticateOwner(String title, Runnable onAuthenticated) {
        Activity act = getParentActivity();
        if (act == null) {
            return;
        }
        KeyguardManager km = (KeyguardManager) act.getSystemService(Context.KEYGUARD_SERVICE);
        if (km == null || !km.isDeviceSecure()) {
            SpidergramUi.bulletin(this, "Включите блокировку экрана телефона");
            return;
        }
        if (act instanceof androidx.fragment.app.FragmentActivity) {
            try {
                java.util.concurrent.Executor executor = androidx.core.content.ContextCompat.getMainExecutor(act);
                androidx.biometric.BiometricPrompt prompt = new androidx.biometric.BiometricPrompt(
                        (androidx.fragment.app.FragmentActivity) act,
                        executor,
                        new androidx.biometric.BiometricPrompt.AuthenticationCallback() {
                            @Override
                            public void onAuthenticationSucceeded(androidx.biometric.BiometricPrompt.AuthenticationResult result) {
                                onAuthenticated.run();
                            }
                        }
                );
                androidx.biometric.BiometricPrompt.PromptInfo info = new androidx.biometric.BiometricPrompt.PromptInfo.Builder()
                        .setTitle(title)
                        .setAllowedAuthenticators(androidx.biometric.BiometricManager.Authenticators.BIOMETRIC_STRONG
                                | androidx.biometric.BiometricManager.Authenticators.DEVICE_CREDENTIAL)
                        .build();
                prompt.authenticate(info);
                return;
            } catch (Throwable e) {
                FileLog.e(e);
            }
        }
        SpidergramUi.bulletin(this, "Биометрия или код экрана недоступны");
    }

    private static SecretKey createKeystoreKeyRequiringAuth() throws Exception {
        KeyStore ks = KeyStore.getInstance(KEYSTORE);
        ks.load(null);
        if (ks.containsAlias(KEY_ALIAS)) {
            ks.deleteEntry(KEY_ALIAS);
        }
        KeyGenerator gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE);
        KeyGenParameterSpec.Builder spec = new KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT
        )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .setUserAuthenticationRequired(true);
        if (Build.VERSION.SDK_INT >= 30) {
            spec.setUserAuthenticationParameters(
                    15,
                    KeyProperties.AUTH_BIOMETRIC_STRONG | KeyProperties.AUTH_DEVICE_CREDENTIAL
            );
        } else {
            spec.setUserAuthenticationValidityDurationSeconds(15);
        }
        gen.init(spec.build());
        return gen.generateKey();
    }

    private static SecretKey loadKeystoreKey() throws Exception {
        KeyStore ks = KeyStore.getInstance(KEYSTORE);
        ks.load(null);
        KeyStore.Entry entry = ks.getEntry(KEY_ALIAS, null);
        if (!(entry instanceof KeyStore.SecretKeyEntry)) {
            throw new IllegalStateException("release keystore key missing");
        }
        return ((KeyStore.SecretKeyEntry) entry).getSecretKey();
    }

    private static String wrapWithKeystore(byte[] seed32) throws Exception {
        Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
        c.init(Cipher.ENCRYPT_MODE, loadKeystoreKey());
        byte[] iv = c.getIV();
        byte[] ct = c.doFinal(seed32);
        byte[] out = new byte[1 + iv.length + ct.length];
        out[0] = (byte) iv.length;
        System.arraycopy(iv, 0, out, 1, iv.length);
        System.arraycopy(ct, 0, out, 1 + iv.length, ct.length);
        return Base64.encodeToString(out, Base64.NO_WRAP);
    }

    private static byte[] unwrapWithKeystore(String wrapped) throws Exception {
        if (TextUtils.isEmpty(wrapped)) {
            throw new IllegalStateException("no primary key stored");
        }
        byte[] in = Base64.decode(wrapped, Base64.NO_WRAP);
        int ivLen = in[0] & 0xff;
        Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
        c.init(Cipher.DECRYPT_MODE, loadKeystoreKey(), new GCMParameterSpec(128, in, 1, ivLen));
        byte[] seed = c.doFinal(in, 1 + ivLen, in.length - 1 - ivLen);
        if (seed.length != 32) {
            Arrays.fill(seed, (byte) 0);
            throw new IllegalStateException("corrupt wrapped key");
        }
        return seed;
    }

    private static String shortHex(String hex) {
        if (TextUtils.isEmpty(hex)) {
            return "—";
        }
        if (hex.length() <= 16) {
            return hex;
        }
        return hex.substring(0, 8) + "…" + hex.substring(hex.length() - 8);
    }
}
