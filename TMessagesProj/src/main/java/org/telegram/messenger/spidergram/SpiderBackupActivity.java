/*
 * Spidergram: A4 + A6 Encrypted Backup wizard (3 steps) & settings / restore screen.
 * Licensed under GNU GPL v. 2 or later, like the rest of this source tree.
 */

package org.telegram.messenger.spidergram;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.graphics.Typeface;
import android.net.Uri;
import android.provider.DocumentsContract;
import android.text.InputType;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.Utilities;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.RecyclerListView;
import org.telegram.ui.Components.UItem;
import org.telegram.ui.Components.UniversalAdapter;
import org.telegram.ui.Components.UniversalFragment;
import org.telegram.ui.UsersSelectActivity;

import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Backup configuration, 3-step first-backup wizard, and restore screen ("Резервная копия").
 */
public class SpiderBackupActivity extends UniversalFragment {

    private static final int ID_WIZARD_NEXT_1 = 1;
    private static final int ID_WIZARD_COPY_CODE = 2;
    private static final int ID_WIZARD_VERIFY_CODE = 3;
    private static final int ID_CREATE_NOW = 4;
    private static final int ID_RESTORE = 5;
    private static final int ID_DEST = 6;
    private static final int ID_SCHEDULE = 7;
    private static final int ID_WIFI_ONLY = 8;
    private static final int ID_CHARGING_ONLY = 9;
    private static final int ID_MAX_FILE_SIZE = 10;
    private static final int ID_EXCLUDED_CHATS = 11;
    private static final int ID_SHOW_CODE = 12;
    private static final int ID_ROTATE_CODE = 13;
    private static final int ID_SCHEDULE_HOUR = 14;
    private static final int ID_MEDIA_BASE = 100;

    private static final int REQ_PICK_BACKUP_FILE = 41901;
    private static final int REQ_PICK_BACKUP_FOLDER = 41902;

    private static final String[] MEDIA_LABELS = new String[]{
            "Фотографии",
            "Видео",
            "Кружки (видеосообщения)",
            "Голосовые сообщения",
            "Музыка",
            "Документы и файлы",
            "Стикеры и гифки"
    };

    private int wizardStep; // 0 = configured, 1..3 = first-backup wizard
    private String pendingCode;
    private boolean busy;
    private SpiderBackup.Estimate cachedEstimate;

    @Override
    protected boolean useSimpleActionBar() {
        return true;
    }

    @Override
    public View createView(Context context) {
        setHasOwnBackground(true);
        long uid = SpiderKeys.uidOf(currentAccount);
        SpiderBackup.Settings s = SpiderBackup.loadSettings(uid);
        wizardStep = (SpiderBackup.hasRecoveryCode(uid) && s.recoveryCodeConfirmed) ? 0 : 1;
        fragmentView = super.createView(context);
        listView.setSections();
        listView.setSectionsDrawBackground(true);
        refreshEstimateAsync();
        return fragmentView;
    }

    @Override
    protected RecyclerListView getListViewForSimpleGlass() {
        return listView;
    }

    @Override
    public boolean isSupportEdgeToEdge() {
        return true;
    }

    @Override
    protected CharSequence getTitle() {
        return SpiderStrings.BACKUP_TITLE;
    }

    private void update() {
        if (listView != null && listView.adapter != null) {
            listView.adapter.update(true);
        }
    }

    private void refreshEstimateAsync() {
        final long uid = SpiderKeys.uidOf(currentAccount);
        final SpiderBackup.Settings s = SpiderBackup.loadSettings(uid);
        Utilities.globalQueue.postRunnable(() -> {
            SpiderBackup.Estimate est = SpiderBackup.estimateSize(uid, s);
            AndroidUtilities.runOnUIThread(() -> {
                cachedEstimate = est;
                update();
            });
        });
    }

    @Override
    protected void fillItems(ArrayList<UItem> items, UniversalAdapter adapter) {
        Context context = getContext();
        if (context == null) return;
        final long uid = SpiderKeys.uidOf(currentAccount);
        final SpiderBackup.Settings s = SpiderBackup.loadSettings(uid);

        if (wizardStep == 1) {
            items.add(UItem.asHeader(SpiderStrings.BACKUP_STEP1_TITLE));
            items.add(UItem.asShadow(SpiderStrings.BACKUP_STEP1_BODY));
            items.add(UItem.asButton(ID_WIZARD_NEXT_1, SpiderStrings.CONTINUE).accent());
            items.add(UItem.asButton(ID_RESTORE, SpiderStrings.BACKUP_RESTORE));
            items.add(UItem.asShadow(null));
            return;
        }

        if (wizardStep == 2) {
            if (pendingCode == null) {
                pendingCode = SpiderBackup.hasRecoveryCode(uid)
                        ? SpiderBackup.getRecoveryCode(uid)
                        : SpiderBackup.createOrRotateRecoveryCode(uid);
            }
            items.add(UItem.asHeader(SpiderStrings.BACKUP_STEP2_TITLE));
            items.add(UItem.asCustom(codeCard(context, pendingCode == null ? "—" : pendingCode), 120));
            items.add(UItem.asShadow(SpiderStrings.BACKUP_STEP2_SUB));
            items.add(UItem.asButton(ID_WIZARD_COPY_CODE, SpiderStrings.BACKUP_STEP2_COPY));
            items.add(UItem.asButton(ID_WIZARD_VERIFY_CODE, SpiderStrings.BACKUP_STEP2_SAVED).accent());
            items.add(UItem.asShadow(null));
            return;
        }

        // Step 3 (first setup) OR normal configured screen
        if (wizardStep == 3) {
            items.add(UItem.asHeader(SpiderStrings.BACKUP_STEP3_TITLE));
        } else {
            String lastLine = s.lastBackupAt > 0
                    ? String.format(SpiderStrings.SECURITY_BACKUP_LAST, LocaleController.formatDateTime(s.lastBackupAt, true))
                    : SpiderStrings.SECURITY_BACKUP_NEVER;
            items.add(UItem.asButton(ID_CREATE_NOW, busy ? "Создание копии..." : SpiderStrings.SECURITY_BACKUP_CREATE).accent());
            items.add(UItem.asButton(ID_RESTORE, SpiderStrings.BACKUP_RESTORE));
            items.add(UItem.asShadow(lastLine + (s.lastError != null && !s.lastError.isEmpty() ? "\n" + s.lastError : "")));
        }

        String destValue;
        if (s.destination == SpiderBackup.DEST_FOLDER) {
            if (!TextUtils.isEmpty(s.folderLabel)) {
                destValue = "Папка: " + s.folderLabel;
            } else if (!TextUtils.isEmpty(s.folderUri)) {
                destValue = "Выбранная папка";
            } else {
                destValue = "Папка не выбрана";
            }
        } else {
            destValue = "Избранное";
        }
        items.add(UItem.asButton(ID_DEST, SpiderStrings.BACKUP_DEST, destValue));
        items.add(UItem.asButton(ID_SCHEDULE, SpiderStrings.BACKUP_SCHED, scheduleLabel(s.schedule)));
        if (s.schedule != SpiderBackup.SCHEDULE_OFF) {
            items.add(UItem.asButton(ID_SCHEDULE_HOUR, "Время копии",
                    String.format(Locale.US, "%02d:00", Math.max(0, Math.min(23, s.scheduleHour)))));
            items.add(UItem.asCheck(ID_WIFI_ONLY, SpiderStrings.BACKUP_WIFI_ONLY).setChecked(s.wifiOnly));
            items.add(UItem.asCheck(ID_CHARGING_ONLY, SpiderStrings.BACKUP_CHARGING_ONLY).setChecked(s.chargingOnly));
        }
        items.add(UItem.asButton(ID_MAX_FILE_SIZE, "Макс. размер файла", maxFileSizeLabel(s.maxFileSizeBytes)));
        items.add(UItem.asButton(ID_EXCLUDED_CHATS, "Исключённые чаты", String.valueOf(s.excludedDialogs.size())));

        String estLine = cachedEstimate == null
                ? "Подсчёт размера копии..."
                : String.format("Оценка копии: %d сообщ., %d файлов (~%s)",
                        cachedEstimate.recordsCount, cachedEstimate.filesCount, AndroidUtilities.formatFileSize(cachedEstimate.estimatedBytes));
        items.add(UItem.asShadow(estLine));

        items.add(UItem.asHeader(SpiderStrings.BACKUP_MEDIA_HEADER));
        for (int i = 0; i < SpiderBackupCodec.MEDIA_CATEGORY_COUNT; i++) {
            int p = i < s.mediaPolicies.length ? s.mediaPolicies[i] : SpiderBackupCodec.FILE_POLICY_RELAY_ONLY;
            final int cat = i;
            items.add(UItem.asCustom(ID_MEDIA_BASE + i, mediaPolicyRow(context, MEDIA_LABELS[i], policyLabel(p), () -> pickMediaPolicy(uid, s, cat), i + 1 < SpiderBackupCodec.MEDIA_CATEGORY_COUNT)));
        }
        items.add(UItem.asShadow("По умолчанию сохраняются только файлы из запасного канала, которых нет на серверах Telegram."));

        if (wizardStep == 3) {
            items.add(UItem.asButton(ID_CREATE_NOW, busy ? "Создание копии..." : SpiderStrings.BACKUP_CREATE_FIRST).accent());
            items.add(UItem.asShadow(null));
        } else {
            items.add(UItem.asHeader("Код от копии"));
            items.add(UItem.asButton(ID_SHOW_CODE, SpiderStrings.BACKUP_SHOW_CODE));
            items.add(UItem.asButton(ID_ROTATE_CODE, SpiderStrings.BACKUP_ROTATE_CODE).red());
            items.add(UItem.asShadow("Храните код от копии отдельно от файла. Без него копию невозможно открыть."));
        }
    }

    @Override
    protected void onClick(UItem item, View view, int position, float x, float y) {
        final long uid = SpiderKeys.uidOf(currentAccount);
        final SpiderBackup.Settings s = SpiderBackup.loadSettings(uid);

        if (item.id >= ID_MEDIA_BASE && item.id < ID_MEDIA_BASE + SpiderBackupCodec.MEDIA_CATEGORY_COUNT) {
            pickMediaPolicy(uid, s, item.id - ID_MEDIA_BASE);
            return;
        }
        switch (item.id) {
            case ID_WIZARD_NEXT_1:
                wizardStep = 2;
                update();
                break;
            case ID_WIZARD_COPY_CODE:
                if (pendingCode != null) {
                    AndroidUtilities.addToClipboard(pendingCode);
                    SpidergramUi.bulletin(this, "Код от копии скопирован");
                }
                break;
            case ID_WIZARD_VERIFY_CODE:
                showVerifyTwoGroupsDialog(uid);
                break;
            case ID_CREATE_NOW:
                runBackupNow();
                break;
            case ID_RESTORE:
                openRestorePicker();
                break;
            case ID_DEST:
                pickDestination(uid, s);
                break;
            case ID_SCHEDULE:
                pickSchedule(uid, s);
                break;
            case ID_SCHEDULE_HOUR:
                pickScheduleHour(uid, s);
                break;
            case ID_WIFI_ONLY:
                s.wifiOnly = !s.wifiOnly;
                SpiderBackup.saveSettings(uid, s);
                update();
                break;
            case ID_CHARGING_ONLY:
                s.chargingOnly = !s.chargingOnly;
                SpiderBackup.saveSettings(uid, s);
                update();
                break;
            case ID_MAX_FILE_SIZE:
                pickMaxFileSize(uid, s);
                break;
            case ID_EXCLUDED_CHATS:
                pickExcludedChats(uid, s);
                break;
            case ID_SHOW_CODE:
                SpidergramUi.authenticateToDisableMaxProtection(this, () -> {
                    String code = SpiderBackup.getRecoveryCode(uid);
                    Context ctx = getParentActivity();
                    if (ctx == null || code == null) return;
                    AlertDialog.Builder b = new AlertDialog.Builder(ctx, getResourceProvider());
                    b.setTitle("Код от копии");
                    b.setMessage(code);
                    b.setPositiveButton(SpiderStrings.BACKUP_STEP2_COPY, (d, w) -> {
                        AndroidUtilities.addToClipboard(code);
                        SpidergramUi.bulletin(this, "Код от копии скопирован");
                    });
                    b.setNegativeButton(SpiderStrings.OK, null);
                    showDialog(b.create());
                });
                break;
            case ID_ROTATE_CODE:
                SpidergramUi.confirm(this, SpiderStrings.BACKUP_ROTATE_CODE,
                        "Будет создан новый 30-значный код от копии. Старые копии по-прежнему открываются старым кодом, а новые — новым.", () -> {
                    pendingCode = SpiderBackup.createOrRotateRecoveryCode(uid);
                    wizardStep = 2;
                    update();
                });
                break;
        }
    }

    @Override
    protected boolean onLongClick(UItem item, View view, int position, float x, float y) {
        return false;
    }

    private void showVerifyTwoGroupsDialog(long uid) {
        Context ctx = getParentActivity();
        if (ctx == null || pendingCode == null) return;
        String[] groups = pendingCode.split("-");
        if (groups.length != 6) return;
        SecureRandom rng = new SecureRandom();
        int g1 = rng.nextInt(6);
        int g2 = (g1 + 1 + rng.nextInt(5)) % 6;
        if (g1 > g2) {
            int tmp = g1; g1 = g2; g2 = tmp;
        }
        final int idx1 = g1;
        final int idx2 = g2;

        LinearLayout layout = new LinearLayout(ctx);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setPadding(AndroidUtilities.dp(24), AndroidUtilities.dp(8), AndroidUtilities.dp(24), 0);

        EditText in1 = new EditText(ctx);
        in1.setHint("Группа №" + (idx1 + 1) + " (5 цифр)");
        in1.setInputType(InputType.TYPE_CLASS_NUMBER);
        in1.setTextColor(getThemedColor(Theme.key_windowBackgroundWhiteBlackText));
        layout.addView(in1);

        EditText in2 = new EditText(ctx);
        in2.setHint("Группа №" + (idx2 + 1) + " (5 цифр)");
        in2.setInputType(InputType.TYPE_CLASS_NUMBER);
        in2.setTextColor(getThemedColor(Theme.key_windowBackgroundWhiteBlackText));
        layout.addView(in2);

        AlertDialog.Builder b = new AlertDialog.Builder(ctx, getResourceProvider());
        b.setTitle(SpiderStrings.BACKUP_STEP2_VERIFY_TITLE);
        b.setMessage(String.format(SpiderStrings.BACKUP_STEP2_VERIFY_MSG, idx1 + 1, idx2 + 1));
        b.setView(layout);
        b.setPositiveButton(SpiderStrings.CONTINUE, (d, w) -> {
            String v1 = in1.getText() == null ? "" : in1.getText().toString().trim();
            String v2 = in2.getText() == null ? "" : in2.getText().toString().trim();
            if (groups[idx1].equals(v1) && groups[idx2].equals(v2)) {
                SpiderBackup.markRecoveryCodeConfirmed(uid);
                pendingCode = null;
                wizardStep = 3;
                update();
            } else {
                SpidergramUi.bulletin(this, SpiderStrings.BACKUP_STEP2_VERIFY_ERR);
            }
        });
        b.setNegativeButton(SpiderStrings.CANCEL, null);
        showDialog(b.create());
    }

    private void runBackupNow() {
        if (busy) return;
        busy = true;
        update();
        SpiderBackup.createBackupAsync(currentAccount, true, res -> {
            busy = false;
            if (res.ok) {
                wizardStep = 0;
                SpidergramUi.bulletin(this, String.format(SpiderStrings.BACKUP_DONE, res.recordsCount));
            } else {
                SpidergramUi.bulletin(this, res.error == null || res.error.isEmpty() ? SpiderStrings.SECURITY_STATUS_BACKUP_FAIL : res.error);
            }
            update();
        });
    }

    private void openRestorePicker() {
        Activity act = getParentActivity();
        if (act == null) return;
        try {
            Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            intent.addCategory(Intent.CATEGORY_OPENABLE);
            intent.setType("*/*");
            intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
            startActivityForResult(intent, REQ_PICK_BACKUP_FILE);
        } catch (Throwable e) {
            SpidergramUi.bulletin(this, "Не удалось открыть выбор файла");
        }
    }

    @Override
    public void onActivityResultFragment(int requestCode, int resultCode, Intent data) {
        super.onActivityResultFragment(requestCode, resultCode, data);
        if (resultCode != Activity.RESULT_OK || data == null) {
            return;
        }
        if (requestCode == REQ_PICK_BACKUP_FOLDER) {
            Uri treeUri = data.getData();
            Activity act = getParentActivity();
            if (treeUri != null && act != null) {
                try {
                    int flags = data.getFlags()
                            & (Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
                    if (flags == 0) {
                        flags = Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION;
                    }
                    act.getContentResolver().takePersistableUriPermission(treeUri, flags);
                    long uid = SpiderKeys.uidOf(currentAccount);
                    SpiderBackup.Settings s = SpiderBackup.loadSettings(uid);
                    s.destination = SpiderBackup.DEST_FOLDER;
                    s.folderUri = treeUri.toString();
                    s.folderLabel = shortFolderLabel(treeUri);
                    s.lastError = "";
                    SpiderBackup.saveSettings(uid, s);
                    SpidergramUi.bulletin(this, "Папка для копий выбрана");
                    update();
                } catch (Throwable e) {
                    SpidergramUi.bulletin(this, "Не удалось получить постоянный доступ к папке");
                }
            }
            return;
        }
        if (requestCode != REQ_PICK_BACKUP_FILE) {
            return;
        }
        List<Uri> uris = new ArrayList<>();
        if (data.getClipData() != null) {
            for (int i = 0; i < data.getClipData().getItemCount(); i++) {
                Uri u = data.getClipData().getItemAt(i).getUri();
                if (u != null) uris.add(u);
            }
        } else if (data.getData() != null) {
            uris.add(data.getData());
        }
        if (!uris.isEmpty()) {
            askRestoreCodeAndImport(uris);
        }
    }

    private void askRestoreCodeAndImport(List<Uri> uris) {
        Context ctx = getParentActivity();
        if (ctx == null) return;
        EditText input = new EditText(ctx);
        input.setHint("XXXXX-XXXXX-XXXXX-XXXXX-XXXXX-XXXXX");
        input.setTextColor(getThemedColor(Theme.key_windowBackgroundWhiteBlackText));
        LinearLayout wrap = new LinearLayout(ctx);
        wrap.setPadding(AndroidUtilities.dp(24), AndroidUtilities.dp(8), AndroidUtilities.dp(24), 0);
        wrap.addView(input, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        AlertDialog.Builder b = new AlertDialog.Builder(ctx, getResourceProvider());
        b.setTitle(SpiderStrings.BACKUP_RESTORE);
        b.setMessage("Введите 30-значный код от копии:");
        b.setView(wrap);
        b.setPositiveButton("Восстановить", (d, w) -> {
            final String code = input.getText() == null ? "" : input.getText().toString().trim();
            SpiderBackup.restoreFromUrisAsync(currentAccount, uris, code, res -> {
                if (res.ok) {
                    SpidergramUi.bulletin(this, String.format("Восстановлено сообщений: %d, файлов: %d", res.recordsImported, res.filesRestored));
                    refreshEstimateAsync();
                } else {
                    String msg = res.errorCode != null ? SpiderBackup.friendlyError(res.errorCode) : res.errorMessage;
                    SpidergramUi.bulletin(this, msg == null || msg.isEmpty() ? SpiderStrings.BACKUP_ERR_CORRUPTED : msg);
                }
            });
        });
        b.setNegativeButton(SpiderStrings.CANCEL, null);
        showDialog(b.create());
    }

    private void pickDestination(long uid, SpiderBackup.Settings s) {
        Context ctx = getParentActivity();
        if (ctx == null) return;
        AlertDialog.Builder b = new AlertDialog.Builder(ctx, getResourceProvider());
        b.setTitle(SpiderStrings.BACKUP_DEST);
        b.setItems(new CharSequence[]{SpiderStrings.BACKUP_DEST_SAVED, SpiderStrings.BACKUP_DEST_FOLDER}, (d, w) -> {
            if (w == 1) {
                openFolderPicker();
            } else {
                s.destination = SpiderBackup.DEST_SAVED_MESSAGES;
                SpiderBackup.saveSettings(uid, s);
                update();
            }
        });
        b.setNegativeButton(SpiderStrings.CANCEL, null);
        showDialog(b.create());
    }

    private void openFolderPicker() {
        Activity act = getParentActivity();
        if (act == null) return;
        try {
            Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                    | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                    | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
            startActivityForResult(intent, REQ_PICK_BACKUP_FOLDER);
        } catch (Throwable e) {
            SpidergramUi.bulletin(this, "Не удалось открыть выбор папки");
        }
    }

    private static String shortFolderLabel(Uri treeUri) {
        try {
            String docId = DocumentsContract.getTreeDocumentId(treeUri);
            if (!TextUtils.isEmpty(docId)) {
                int slash = docId.lastIndexOf('/');
                int colon = docId.lastIndexOf(':');
                int cut = Math.max(slash, colon);
                if (cut >= 0 && cut + 1 < docId.length()) {
                    return docId.substring(cut + 1);
                }
                return docId;
            }
        } catch (Throwable ignore) {
        }
        return "Папка";
    }

    private void pickScheduleHour(long uid, SpiderBackup.Settings s) {
        Context ctx = getParentActivity();
        if (ctx == null) return;
        CharSequence[] hours = new CharSequence[24];
        for (int h = 0; h < 24; h++) {
            hours[h] = String.format(Locale.US, "%02d:00", h);
        }
        AlertDialog.Builder b = new AlertDialog.Builder(ctx, getResourceProvider());
        b.setTitle("Время автоматической копии");
        b.setItems(hours, (d, w) -> {
            s.scheduleHour = w;
            SpiderBackup.saveSettings(uid, s);
            update();
        });
        b.setNegativeButton(SpiderStrings.CANCEL, null);
        showDialog(b.create());
    }

    private void pickSchedule(long uid, SpiderBackup.Settings s) {
        Context ctx = getParentActivity();
        if (ctx == null) return;
        AlertDialog.Builder b = new AlertDialog.Builder(ctx, getResourceProvider());
        b.setTitle(SpiderStrings.BACKUP_SCHED);
        b.setItems(new CharSequence[]{
                SpiderStrings.BACKUP_SCHED_DAILY,
                SpiderStrings.BACKUP_SCHED_WEEKLY,
                SpiderStrings.BACKUP_SCHED_MONTHLY,
                SpiderStrings.BACKUP_SCHED_OFF
        }, (d, w) -> {
            s.schedule = w == 0 ? SpiderBackup.SCHEDULE_DAILY
                    : w == 1 ? SpiderBackup.SCHEDULE_WEEKLY
                    : w == 2 ? SpiderBackup.SCHEDULE_MONTHLY
                    : SpiderBackup.SCHEDULE_OFF;
            SpiderBackup.saveSettings(uid, s);
            update();
        });
        b.setNegativeButton(SpiderStrings.CANCEL, null);
        showDialog(b.create());
    }

    private void pickMediaPolicy(long uid, SpiderBackup.Settings s, int category) {
        Context ctx = getParentActivity();
        if (ctx == null) return;
        AlertDialog.Builder b = new AlertDialog.Builder(ctx, getResourceProvider());
        b.setTitle(MEDIA_LABELS[category]);
        b.setItems(new CharSequence[]{
                "Только те, которых нет в Telegram",
                "Сохранять все",
                "Не сохранять"
        }, (d, w) -> {
            s.mediaPolicies[category] = w == 1 ? SpiderBackupCodec.FILE_POLICY_ALL
                    : w == 2 ? SpiderBackupCodec.FILE_POLICY_NONE
                    : SpiderBackupCodec.FILE_POLICY_RELAY_ONLY;
            SpiderBackup.saveSettings(uid, s);
            refreshEstimateAsync();
            update();
        });
        b.setNegativeButton(SpiderStrings.CANCEL, null);
        showDialog(b.create());
    }

    private void pickMaxFileSize(long uid, SpiderBackup.Settings s) {
        Context ctx = getParentActivity();
        if (ctx == null) return;
        final long[] sizes = new long[]{10L << 20, 50L << 20, 200L << 20, 0L};
        AlertDialog.Builder b = new AlertDialog.Builder(ctx, getResourceProvider());
        b.setTitle("Максимальный размер файла");
        b.setItems(new CharSequence[]{"До 10 МБ", "До 50 МБ", "До 200 МБ", "Без ограничения"}, (d, w) -> {
            s.maxFileSizeBytes = sizes[w];
            SpiderBackup.saveSettings(uid, s);
            refreshEstimateAsync();
            update();
        });
        b.setNegativeButton(SpiderStrings.CANCEL, null);
        showDialog(b.create());
    }

    private void pickExcludedChats(long uid, SpiderBackup.Settings s) {
        ArrayList<Long> before = new ArrayList<>(s.excludedDialogs);
        UsersSelectActivity picker = new UsersSelectActivity(true, new ArrayList<>(before), 0);
        picker.noChatTypes = true;
        picker.allowSelf = false;
        picker.setDelegate((ids, flags) -> {
            s.excludedDialogs.clear();
            if (ids != null) s.excludedDialogs.addAll(ids);
            SpiderBackup.saveSettings(uid, s);
            refreshEstimateAsync();
            update();
        });
        presentFragment(picker);
    }

    private View codeCard(Context context, String code) {
        LinearLayout box = new LinearLayout(context);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setGravity(Gravity.CENTER);
        box.setPadding(AndroidUtilities.dp(20), AndroidUtilities.dp(16), AndroidUtilities.dp(20), AndroidUtilities.dp(16));
        TextView tv = new TextView(context);
        tv.setText(code);
        tv.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 17);
        tv.setTextColor(getThemedColor(Theme.key_windowBackgroundWhiteBlackText));
        tv.setGravity(Gravity.CENTER);
        tv.setTextIsSelectable(true);
        box.addView(tv, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        return box;
    }

    private static String scheduleLabel(int sched) {
        if (sched == SpiderBackup.SCHEDULE_DAILY) return SpiderStrings.BACKUP_SCHED_DAILY;
        if (sched == SpiderBackup.SCHEDULE_WEEKLY) return SpiderStrings.BACKUP_SCHED_WEEKLY;
        if (sched == SpiderBackup.SCHEDULE_MONTHLY) return SpiderStrings.BACKUP_SCHED_MONTHLY;
        return SpiderStrings.BACKUP_SCHED_OFF;
    }

    private View mediaPolicyRow(Context context, String title, String value, Runnable onClick, boolean divider) {
        LinearLayout outer = new LinearLayout(context);
        outer.setOrientation(LinearLayout.VERTICAL);
        outer.setBackgroundColor(getThemedColor(Theme.key_windowBackgroundWhite));

        LinearLayout col = new LinearLayout(context);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(AndroidUtilities.dp(20), AndroidUtilities.dp(11), AndroidUtilities.dp(20), AndroidUtilities.dp(11));
        col.setBackground(Theme.getSelectorDrawable(false));
        col.setOnClickListener(v -> onClick.run());

        TextView titleView = new TextView(context);
        titleView.setText(title);
        titleView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 16);
        titleView.setTextColor(getThemedColor(Theme.key_windowBackgroundWhiteBlackText));
        titleView.setSingleLine(false);
        titleView.setMaxLines(2);
        col.addView(titleView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        TextView valView = new TextView(context);
        valView.setText(value);
        valView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13.5f);
        valView.setTextColor(getThemedColor(Theme.key_windowBackgroundWhiteBlueText4));
        valView.setSingleLine(false);
        valView.setMaxLines(2);
        col.addView(valView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 2, 0, 0));

        outer.addView(col, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        if (divider) {
            View div = new View(context);
            div.setBackgroundColor(getThemedColor(Theme.key_divider));
            outer.addView(div, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 1, 20, 0, 0, 0));
        }
        return outer;
    }

    private static String policyLabel(int p) {
        if (p == SpiderBackupCodec.FILE_POLICY_ALL) return "Все файлы";
        if (p == SpiderBackupCodec.FILE_POLICY_NONE) return "Не сохранять";
        return "Только те, которых нет в Telegram";
    }

    private static String maxFileSizeLabel(long bytes) {
        if (bytes <= 0) return "Без ограничения";
        return "До " + (bytes >> 20) + " МБ";
    }
}
