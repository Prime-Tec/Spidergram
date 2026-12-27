/*
 * Spidergram: A6 top-level "Защита и копия" settings screen.
 * Licensed under GNU GPL v. 2 or later, like the rest of this source tree.
 */

package org.telegram.messenger.spidergram;

import android.content.Context;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.DialogObject;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.NotificationCenter;
import org.telegram.messenger.R;
import org.telegram.messenger.UserConfig;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.RecyclerListView;
import org.telegram.ui.Components.Switch;
import org.telegram.ui.Components.UItem;
import org.telegram.ui.Components.UniversalAdapter;
import org.telegram.ui.Components.UniversalFragment;

import java.util.ArrayList;
import java.util.List;

/**
 * Top-level Spidergram security & backup hub ("Защита и копия") in exact A6 order:
 * 1. Status card (one phrase + one action)
 * 2. Backup (last backup + Create now + Configure/Restore -> SpiderBackupActivity)
 * 3. In encrypted chats (Max Protection + 5 individual switches)
 * 4. Forbid copying (count of private encrypted chats -> per-chat list, NO global toggle)
 * 5. Ghost mode -> SpiderGhostActivity
 * 6. My devices & codes
 * 7. Encrypted chats list -> SpiderEncryptionActivity ("Защита чата")
 */
public class SpiderSecurityActivity extends UniversalFragment {

    private static final int ID_BACKUP_CREATE = 1;
    private static final int ID_BACKUP_OPEN = 2;
    private static final int ID_MAX_PROTECTION = 3;
    private static final int ID_ALWAYS_ENCRYPT = 4;
    private static final int ID_NO_SCREENSHOTS = 5;
    private static final int ID_NO_KB_LEARN = 6;
    private static final int ID_NOTIFY_MODE = 7;
    private static final int ID_CONFIRM_DEVICES = 8;
    private static final int ID_NO_COPY_LIST = 9;
    private static final int ID_GHOST = 10;
    private static final int ID_MY_CODE = 11;
    private static final int ID_RELEASE_SIGNER = 12;
    private static final int ID_DISMISS_RESTORE_PROMPT = 13;
    private static final int ID_CHAT_BASE = 1000;

    private boolean backupRunning;
    private int myCodeTapCount;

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
    protected RecyclerListView getListViewForSimpleGlass() {
        return listView;
    }

    @Override
    public boolean isSupportEdgeToEdge() {
        return true;
    }

    @Override
    public void onResume() {
        super.onResume();
        SpiderBackup.maybeProbeSavedMessagesForBackup(currentAccount);
        update();
    }

    @Override
    protected CharSequence getTitle() {
        return SpiderStrings.SECURITY_TITLE;
    }

    void update() {
        if (listView != null && listView.adapter != null) {
            listView.adapter.update(true);
        }
    }

    @Override
    protected void fillItems(ArrayList<UItem> items, UniversalAdapter adapter) {
        Context context = getContext();
        if (context == null) {
            return;
        }
        final int account = currentAccount;
        final long uid = SpiderKeys.uidOf(account);
        final SpiderSecurityPrefs.GlobalConfig gc = SpiderSecurityPrefs.getGlobal(uid);
        final SpiderBackup.Settings bSettings = SpiderBackup.loadSettings(uid);
        final boolean hasBackup = bSettings.lastBackupAt > 0;
        final boolean hasCode = SpiderBackup.hasRecoveryCode(uid) && bSettings.recoveryCodeConfirmed;
        final int pendingTotal = SpiderAuto.totalPendingDecisions(account);
        final List<Long> enabledDialogs = SpiderAuto.listEnabledDialogs(account);

        // 1. Status card (one phrase + one action)
        String statusTitle;
        String statusAction = null;
        Runnable statusActionRun = null;
        int lockState = SpiderLockDrawable.CLOSED;
        if (SpiderArchive.hasKeyError(uid)) {
            String err = SpiderArchive.keyErrorMessage(uid);
            statusTitle = TextUtils.isEmpty(err)
                    ? "Ошибка архива: сообщения не сохраняются, старые ключи не удаляются"
                    : "Ошибка архива: " + err;
            lockState = SpiderLockDrawable.WAITING;
        } else if (pendingTotal > 0) {
            statusTitle = String.format(SpiderStrings.SECURITY_STATUS_PENDING, pendingTotal);
            lockState = SpiderLockDrawable.WAITING;
            long firstPendingDialog = findFirstPendingDialog(account, enabledDialogs);
            if (firstPendingDialog != 0) {
                statusAction = "Открыть чат";
                final long targetDid = firstPendingDialog;
                statusActionRun = () -> presentFragment(new SpiderEncryptionActivity(targetDid));
            }
        } else if (bSettings.backupFoundInSavedMessages && !SpiderArchive.hasAnyRecords(uid)) {
            statusTitle = "В Избранном найдена резервная копия";
            statusAction = SpiderStrings.BACKUP_RESTORE;
            statusActionRun = () -> presentFragment(new SpiderBackupActivity());
        } else if (!hasCode || !hasBackup) {
            statusTitle = SpiderStrings.SECURITY_STATUS_NO_BACKUP;
            statusAction = hasCode ? SpiderStrings.SECURITY_BACKUP_CREATE : "Настроить копию";
            statusActionRun = hasCode ? this::runBackupNow : () -> presentFragment(new SpiderBackupActivity());
        } else if (bSettings.lastError != null && !bSettings.lastError.isEmpty()) {
            statusTitle = SpiderStrings.SECURITY_STATUS_BACKUP_FAIL;
            statusAction = "Повторить";
            statusActionRun = this::runBackupNow;
        } else if (SpiderBackup.needsQuietAttention(uid)) {
            statusTitle = SpiderStrings.SECURITY_STATUS_BACKUP_OLD;
            statusAction = SpiderStrings.SECURITY_BACKUP_CREATE;
            statusActionRun = this::runBackupNow;
        } else {
            statusTitle = SpiderStrings.SECURITY_STATUS_OK;
        }
        items.add(UItem.asCustom(statusCard(context, statusTitle, statusAction, statusActionRun, lockState), statusAction != null ? 196 : 160));
        if (bSettings.backupFoundInSavedMessages && !SpiderArchive.hasAnyRecords(uid)) {
            items.add(UItem.asButton(ID_DISMISS_RESTORE_PROMPT, "Не сейчас"));
        }
        items.add(UItem.asShadow(null));

        // 2. Backup section
        items.add(UItem.asHeader(SpiderStrings.SECURITY_BACKUP_HEADER));
        String lastLine = hasBackup
                ? String.format(SpiderStrings.SECURITY_BACKUP_LAST, LocaleController.formatDateTime(bSettings.lastBackupAt, true))
                : SpiderStrings.SECURITY_BACKUP_NEVER;
        items.add(UItem.asButton(ID_BACKUP_CREATE, backupRunning ? "Создание копии..." : SpiderStrings.SECURITY_BACKUP_CREATE).accent());
        items.add(UItem.asButton(ID_BACKUP_OPEN, SpiderStrings.SECURITY_BACKUP_SETUP));
        items.add(UItem.asShadow(lastLine + (bSettings.lastError != null && !bSettings.lastError.isEmpty() ? "\n" + bSettings.lastError : "")));

        // 3. In encrypted chats (A5 switches — full multiline titles & explanations, zero truncation)
        items.add(UItem.asHeader(SpiderStrings.SECURITY_CHATS_SECTION));
        items.add(wrapCustomItem(ID_MAX_PROTECTION, multilineSwitchRow(
                context,
                SpiderStrings.SECURITY_MAX_TITLE,
                SpiderStrings.SECURITY_MAX_SUB,
                gc.maxProtection,
                true,
                true,
                () -> toggleMaxProtection(account, uid)
        )));
        boolean lockedByMax = gc.maxProtection;
        items.add(wrapCustomItem(ID_ALWAYS_ENCRYPT, multilineSwitchRow(
                context,
                SpiderStrings.SECURITY_ALWAYS_ENCRYPT,
                lockedByMax ? SpiderStrings.SECURITY_MAX_FORCED_SUB : SpiderStrings.SECURITY_ALWAYS_ENCRYPT_SUB,
                lockedByMax || gc.alwaysEncrypt,
                !lockedByMax,
                true,
                () -> toggleAlwaysEncrypt(account, uid)
        )));
        items.add(wrapCustomItem(ID_NO_SCREENSHOTS, multilineSwitchRow(
                context,
                SpiderStrings.SECURITY_NO_SCREENSHOTS,
                lockedByMax ? SpiderStrings.SECURITY_MAX_FORCED_SUB : SpiderStrings.SECURITY_NO_SCREENSHOTS_SUB,
                lockedByMax || gc.noScreenshots,
                !lockedByMax,
                true,
                () -> toggleNoScreenshots(account, uid)
        )));
        items.add(wrapCustomItem(ID_NO_KB_LEARN, multilineSwitchRow(
                context,
                SpiderStrings.SECURITY_NO_KB_LEARN,
                lockedByMax ? SpiderStrings.SECURITY_MAX_FORCED_SUB : SpiderStrings.SECURITY_NO_KB_LEARN_SUB,
                lockedByMax || gc.noKeyboardLearning,
                !lockedByMax,
                true,
                () -> toggleNoKbLearn(account, uid)
        )));
        int effNotify = lockedByMax ? SpiderSecurityPrefs.NOTIFY_NOTHING : gc.notifyMode;
        items.add(wrapCustomItem(ID_NOTIFY_MODE, multilineValueRow(
                context,
                SpiderStrings.SECURITY_NOTIFY,
                notifyModeLabel(effNotify),
                !lockedByMax,
                false,
                true,
                () -> {
                    SpiderSecurityPrefs.GlobalConfig cur = SpiderSecurityPrefs.getGlobal(uid);
                    if (!cur.maxProtection) {
                        pickNotifyMode(uid, cur);
                    }
                }
        )));
        items.add(wrapCustomItem(ID_CONFIRM_DEVICES, multilineSwitchRow(
                context,
                SpiderStrings.SECURITY_CONFIRM_DEVICES,
                lockedByMax ? SpiderStrings.SECURITY_MAX_FORCED_SUB : SpiderStrings.SECURITY_CONFIRM_DEVICES_SUB,
                lockedByMax || gc.confirmNewDevices,
                !lockedByMax,
                false,
                () -> toggleConfirmDevices(uid)
        )));
        items.add(UItem.asShadow(null));

        // 4. Forbid copying (per-chat DM list only — NO global toggle!)
        int noCopyCount = 0;
        for (long did : enabledDialogs) {
            if (did > 0 && SpiderNoCopy.forbids(account, did)) {
                noCopyCount++;
            }
        }
        items.add(UItem.asButton(ID_NO_COPY_LIST, SpiderStrings.SECURITY_NOCOPY_LIST, String.valueOf(noCopyCount)));
        items.add(UItem.asShadow(SpiderStrings.SECURITY_NOCOPY_LIST_NOTE));

        // 5. Ghost mode
        items.add(UItem.asButton(ID_GHOST, SpiderStrings.GHOST, SpidergramUi.ghostValue()));
        items.add(UItem.asShadow(null));

        // 6. My devices (2-line row so the full 24-digit code is never truncated)
        items.add(UItem.asHeader(SpiderStrings.SECURITY_MY_DEVICES));
        String myCode = SpiderAuto.myDeviceCode(account);
        items.add(wrapCustomItem(ID_MY_CODE, multilineValueRow(
                context,
                SpiderStrings.SCREEN_THIS_PHONE,
                myCode == null ? "—" : myCode,
                true,
                true,
                false,
                () -> handleMyCodeClick(account)
        )));
        String codeShadow = "Нажмите, чтобы скопировать код этого телефона.";
        if (SpiderV2Manager.hasCodeFormatNotice(uid)) {
            codeShadow = SpiderStrings.V2_CODE_UPDATED_NOTICE + "\n" + codeShadow;
        }
        items.add(UItem.asShadow(codeShadow));

        // 7. Encrypted chats
        items.add(UItem.asHeader(SpiderStrings.SECURITY_CHATS_LIST));
        if (enabledDialogs.isEmpty()) {
            items.add(UItem.asShadow(SpiderStrings.SECURITY_CHATS_EMPTY));
        } else {
            for (int i = 0; i < enabledDialogs.size(); i++) {
                long did = enabledDialogs.get(i);
                String name = DialogObject.getShortName(account, did);
                int pend = SpiderAuto.needsDecision(account, did).size();
                UItem row = UItem.asButton(ID_CHAT_BASE + i, name, pend > 0 ? "⏳ " + pend : "🔒");
                row.dialogId = did;
                items.add(row);
            }
            items.add(UItem.asShadow(null));
        }

        // Owner-only release update signing screen (A1): hidden for all other accounts.
        if (SpiderUpdateSignerActivity.isVisibleForAccount(account)) {
            items.add(UItem.asHeader("Выпуск обновлений"));
            items.add(UItem.asButton(ID_RELEASE_SIGNER, "Подпись обновлений"));
            items.add(UItem.asShadow("Видно только владельцу."));
        }
    }

    @Override
    protected void onClick(UItem item, View view, int position, float x, float y) {
        final int account = currentAccount;
        final long uid = SpiderKeys.uidOf(account);
        if (item.id >= ID_CHAT_BASE && item.dialogId != 0) {
            presentFragment(new SpiderEncryptionActivity(item.dialogId));
            return;
        }
        switch (item.id) {
            case ID_BACKUP_CREATE:
                if (!SpiderBackup.hasRecoveryCode(uid) || !SpiderBackup.loadSettings(uid).recoveryCodeConfirmed) {
                    presentFragment(new SpiderBackupActivity());
                } else {
                    runBackupNow();
                }
                break;
            case ID_BACKUP_OPEN:
                presentFragment(new SpiderBackupActivity());
                break;
            case ID_MAX_PROTECTION:
                toggleMaxProtection(account, uid);
                break;
            case ID_ALWAYS_ENCRYPT:
                toggleAlwaysEncrypt(account, uid);
                break;
            case ID_NO_SCREENSHOTS:
                toggleNoScreenshots(account, uid);
                break;
            case ID_NO_KB_LEARN:
                toggleNoKbLearn(account, uid);
                break;
            case ID_NOTIFY_MODE: {
                SpiderSecurityPrefs.GlobalConfig gc = SpiderSecurityPrefs.getGlobal(uid);
                if (gc.maxProtection) return;
                pickNotifyMode(uid, gc);
                break;
            }
            case ID_CONFIRM_DEVICES:
                toggleConfirmDevices(uid);
                break;
            case ID_NO_COPY_LIST:
                presentFragment(new NoCopyChatsActivity());
                break;
            case ID_GHOST:
                presentFragment(new SpiderGhostActivity());
                break;
            case ID_MY_CODE:
                handleMyCodeClick(account);
                break;
            case ID_RELEASE_SIGNER:
                if (SpiderUpdateSignerActivity.canOpenForAccount(account)) {
                    presentFragment(new SpiderUpdateSignerActivity());
                }
                break;
            case ID_DISMISS_RESTORE_PROMPT:
                SpiderBackup.dismissRestorePrompt(uid);
                update();
                break;
        }
    }

    @Override
    protected boolean onLongClick(UItem item, View view, int position, float x, float y) {
        return false;
    }

    private void toggleMaxProtection(int account, long uid) {
        SpiderSecurityPrefs.GlobalConfig gc = SpiderSecurityPrefs.getGlobal(uid);
        if (!gc.maxProtection) {
            gc.maxProtection = true;
            SpiderSecurityPrefs.setGlobal(uid, gc);
            SpiderSecurityPrefs.touchMyConfirmTimestamp(uid, 0);
            SpiderAuto.onConfirmDevicesSettingChanged(uid, 0);
            notifySecurityChanged(account);
            update();
        } else {
            SpidergramUi.authenticateToDisableMaxProtection(this, () -> {
                SpiderSecurityPrefs.GlobalConfig cur = SpiderSecurityPrefs.getGlobal(uid);
                cur.maxProtection = false;
                SpiderSecurityPrefs.setGlobal(uid, cur);
                SpiderSecurityPrefs.touchMyConfirmTimestamp(uid, 0);
                SpiderAuto.onConfirmDevicesSettingChanged(uid, 0);
                notifySecurityChanged(account);
                update();
            });
        }
    }

    private void toggleAlwaysEncrypt(int account, long uid) {
        SpiderSecurityPrefs.GlobalConfig gc = SpiderSecurityPrefs.getGlobal(uid);
        if (gc.maxProtection) return;
        gc.alwaysEncrypt = !gc.alwaysEncrypt;
        SpiderSecurityPrefs.setGlobal(uid, gc);
        notifySecurityChanged(account);
        update();
    }

    private void toggleNoScreenshots(int account, long uid) {
        SpiderSecurityPrefs.GlobalConfig gc = SpiderSecurityPrefs.getGlobal(uid);
        if (gc.maxProtection) return;
        gc.noScreenshots = !gc.noScreenshots;
        SpiderSecurityPrefs.setGlobal(uid, gc);
        notifySecurityChanged(account);
        update();
    }

    private void toggleNoKbLearn(int account, long uid) {
        SpiderSecurityPrefs.GlobalConfig gc = SpiderSecurityPrefs.getGlobal(uid);
        if (gc.maxProtection) return;
        gc.noKeyboardLearning = !gc.noKeyboardLearning;
        SpiderSecurityPrefs.setGlobal(uid, gc);
        notifySecurityChanged(account);
        update();
    }

    private void toggleConfirmDevices(long uid) {
        SpiderSecurityPrefs.GlobalConfig gc = SpiderSecurityPrefs.getGlobal(uid);
        if (gc.maxProtection) return;
        gc.confirmNewDevices = !gc.confirmNewDevices;
        SpiderSecurityPrefs.setGlobal(uid, gc);
        SpiderSecurityPrefs.touchMyConfirmTimestamp(uid, 0);
        SpiderAuto.onConfirmDevicesSettingChanged(uid, 0);
        update();
    }

    private void handleMyCodeClick(int account) {
        String code = SpiderAuto.myDeviceCode(account);
        if (code != null) {
            AndroidUtilities.addToClipboard(code);
            SpidergramUi.bulletin(this, "Код устройства скопирован");
        }
        if (SpiderUpdateSignerActivity.canOpenForAccount(account)) {
            myCodeTapCount++;
            if (myCodeTapCount >= 7) {
                myCodeTapCount = 0;
                presentFragment(new SpiderUpdateSignerActivity());
            }
        }
    }

    private static UItem wrapCustomItem(int id, View view) {
        UItem item = UItem.asCustom(id, view);
        item.intValue = LayoutHelper.WRAP_CONTENT;
        return item;
    }

    private View multilineSwitchRow(
            Context context,
            String title,
            String subtitle,
            boolean checked,
            boolean enabled,
            boolean divider,
            Runnable onClick
    ) {
        LinearLayout outer = new LinearLayout(context);
        outer.setOrientation(LinearLayout.VERTICAL);

        LinearLayout row = new LinearLayout(context);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(AndroidUtilities.dp(20), AndroidUtilities.dp(12), AndroidUtilities.dp(18), AndroidUtilities.dp(12));
        row.setAlpha(enabled ? 1.0f : 0.52f);
        if (enabled && onClick != null) {
            row.setBackground(Theme.getSelectorDrawable(false));
            row.setOnClickListener(v -> onClick.run());
        }

        LinearLayout textCol = new LinearLayout(context);
        textCol.setOrientation(LinearLayout.VERTICAL);

        TextView titleView = new TextView(context);
        titleView.setText(title);
        titleView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 16);
        titleView.setTextColor(getThemedColor(Theme.key_windowBackgroundWhiteBlackText));
        titleView.setSingleLine(false);
        titleView.setMaxLines(2);
        textCol.addView(titleView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        if (!TextUtils.isEmpty(subtitle)) {
            TextView subView = new TextView(context);
            subView.setText(subtitle);
            subView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
            subView.setTextColor(getThemedColor(Theme.key_windowBackgroundWhiteGrayText2));
            subView.setSingleLine(false);
            subView.setMaxLines(3);
            subView.setLineSpacing(AndroidUtilities.dp(2), 1.0f);
            textCol.addView(subView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 3, 0, 0));
        }

        row.addView(textCol, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1.0f, Gravity.CENTER_VERTICAL, 0, 0, 14, 0));

        Switch sw = new Switch(context, getResourceProvider());
        sw.setColors(Theme.key_switchTrack, Theme.key_switchTrackChecked, Theme.key_windowBackgroundWhite, Theme.key_windowBackgroundWhite);
        sw.setChecked(checked, false);
        sw.setClickable(false);
        sw.setFocusable(false);
        row.addView(sw, LayoutHelper.createLinear(37, 20, Gravity.CENTER_VERTICAL));

        outer.addView(row, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        if (divider) {
            View div = new View(context);
            div.setBackgroundColor(getThemedColor(Theme.key_divider));
            outer.addView(div, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 1, 20, 0, 0, 0));
        }
        return outer;
    }

    private View multilineValueRow(
            Context context,
            String title,
            String value,
            boolean enabled,
            boolean monospaceValue,
            boolean divider,
            Runnable onClick
    ) {
        LinearLayout outer = new LinearLayout(context);
        outer.setOrientation(LinearLayout.VERTICAL);

        LinearLayout col = new LinearLayout(context);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(AndroidUtilities.dp(20), AndroidUtilities.dp(12), AndroidUtilities.dp(20), AndroidUtilities.dp(12));
        col.setAlpha(enabled ? 1.0f : 0.52f);
        if (enabled && onClick != null) {
            col.setBackground(Theme.getSelectorDrawable(false));
            col.setOnClickListener(v -> onClick.run());
        }

        TextView titleView = new TextView(context);
        titleView.setText(title);
        titleView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 16);
        titleView.setTextColor(getThemedColor(Theme.key_windowBackgroundWhiteBlackText));
        titleView.setSingleLine(false);
        titleView.setMaxLines(2);
        col.addView(titleView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        TextView valView = new TextView(context);
        valView.setText(value);
        valView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, monospaceValue ? 14 : 13.5f);
        valView.setTextColor(getThemedColor(enabled ? Theme.key_windowBackgroundWhiteBlueText4 : Theme.key_windowBackgroundWhiteGrayText2));
        if (monospaceValue) {
            valView.setTypeface(Typeface.MONOSPACE);
        }
        valView.setSingleLine(false);
        valView.setMaxLines(2);
        col.addView(valView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 3, 0, 0));

        outer.addView(col, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        if (divider) {
            View div = new View(context);
            div.setBackgroundColor(getThemedColor(Theme.key_divider));
            outer.addView(div, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 1, 20, 0, 0, 0));
        }
        return outer;
    }

    private void pickNotifyMode(long uid, SpiderSecurityPrefs.GlobalConfig gc) {
        Context ctx = getParentActivity();
        if (ctx == null) return;
        CharSequence[] opts = new CharSequence[]{
                SpiderStrings.SECURITY_NOTIFY_NAME_TEXT,
                SpiderStrings.SECURITY_NOTIFY_NAME_ONLY,
                SpiderStrings.SECURITY_NOTIFY_NOTHING
        };
        AlertDialog.Builder b = new AlertDialog.Builder(ctx, getResourceProvider());
        b.setTitle(SpiderStrings.SECURITY_NOTIFY);
        b.setItems(opts, (d, which) -> {
            gc.notifyMode = which == 0 ? SpiderSecurityPrefs.NOTIFY_NAME_AND_TEXT
                    : which == 1 ? SpiderSecurityPrefs.NOTIFY_NAME_ONLY
                    : SpiderSecurityPrefs.NOTIFY_NOTHING;
            SpiderSecurityPrefs.setGlobal(uid, gc);
            update();
        });
        b.setNegativeButton(SpiderStrings.CANCEL, null);
        showDialog(b.create());
    }

    private void runBackupNow() {
        if (backupRunning) return;
        backupRunning = true;
        update();
        SpiderBackup.createBackupAsync(currentAccount, true, res -> {
            backupRunning = false;
            update();
            if (res.ok) {
                SpidergramUi.bulletin(this, String.format(SpiderStrings.BACKUP_DONE, res.recordsCount));
            } else {
                SpidergramUi.bulletin(this, res.error == null || res.error.isEmpty() ? SpiderStrings.SECURITY_STATUS_BACKUP_FAIL : res.error);
            }
        });
    }

    private static void notifySecurityChanged(int account) {
        SpidergramUi.refresh(null);
        NotificationCenter.getInstance(account).postNotificationName(NotificationCenter.updateInterfaces, org.telegram.messenger.MessagesController.UPDATE_MASK_CHAT);
    }

    static String notifyModeLabel(int mode) {
        if (mode == SpiderSecurityPrefs.NOTIFY_NAME_ONLY) return SpiderStrings.SECURITY_NOTIFY_NAME_ONLY;
        if (mode == SpiderSecurityPrefs.NOTIFY_NOTHING) return SpiderStrings.SECURITY_NOTIFY_NOTHING;
        return SpiderStrings.SECURITY_NOTIFY_NAME_TEXT;
    }

    private static long findFirstPendingDialog(int account, List<Long> dialogs) {
        for (long did : dialogs) {
            if (!SpiderAuto.needsDecision(account, did).isEmpty()) {
                return did;
            }
        }
        return 0;
    }

    private View statusCard(Context context, String title, String actionLabel, Runnable action, int lockState) {
        LinearLayout card = new LinearLayout(context);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setGravity(Gravity.CENTER_HORIZONTAL);

        FrameLayout circle = new FrameLayout(context);
        GradientDrawable bg = new GradientDrawable();
        bg.setShape(GradientDrawable.OVAL);
        bg.setColor(getThemedColor(Theme.key_featuredStickers_addButton));
        circle.setBackground(bg);
        ImageView icon = new ImageView(context);
        SpiderLockDrawable drawable = new SpiderLockDrawable();
        drawable.setLockState(lockState);
        icon.setImageDrawable(drawable);
        icon.setScaleType(ImageView.ScaleType.CENTER);
        icon.setScaleX(1.5f);
        icon.setScaleY(1.5f);
        circle.addView(icon, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));
        card.addView(circle, LayoutHelper.createLinear(68, 68, Gravity.CENTER_HORIZONTAL, 0, 20, 0, 0));

        TextView titleView = new TextView(context);
        titleView.setText(title);
        titleView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 19);
        titleView.setTypeface(AndroidUtilities.bold());
        titleView.setTextColor(getThemedColor(Theme.key_windowBackgroundWhiteBlackText));
        titleView.setGravity(Gravity.CENTER);
        card.addView(titleView, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_HORIZONTAL, 24, 14, 24, 0));

        if (actionLabel != null && action != null) {
            TextView btn = new TextView(context);
            btn.setText(actionLabel);
            btn.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14);
            btn.setTypeface(AndroidUtilities.bold());
            btn.setGravity(Gravity.CENTER);
            btn.setTextColor(getThemedColor(Theme.key_featuredStickers_buttonText));
            btn.setPadding(AndroidUtilities.dp(20), 0, AndroidUtilities.dp(20), 0);
            btn.setBackground(Theme.createSimpleSelectorRoundRectDrawable(AndroidUtilities.dp(8),
                    getThemedColor(Theme.key_featuredStickers_addButton), getThemedColor(Theme.key_featuredStickers_addButtonPressed)));
            btn.setOnClickListener(v -> action.run());
            card.addView(btn, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, 36, Gravity.CENTER_HORIZONTAL, 0, 12, 0, 14));
        }
        return card;
    }

    /** Sub-screen showing per-chat NoCopy switches for private encrypted chats (NO global toggle). */
    public static class NoCopyChatsActivity extends UniversalFragment {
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
        protected RecyclerListView getListViewForSimpleGlass() {
            return listView;
        }

        @Override
        public boolean isSupportEdgeToEdge() {
            return true;
        }

        @Override
        protected CharSequence getTitle() {
            return SpiderStrings.SECURITY_NOCOPY_LIST;
        }

        @Override
        protected void fillItems(ArrayList<UItem> items, UniversalAdapter adapter) {
            List<Long> dialogs = SpiderAuto.listEnabledDialogs(currentAccount);
            int count = 0;
            for (long did : dialogs) {
                if (did <= 0) continue;
                count++;
                String name = DialogObject.getShortName(currentAccount, did);
                boolean byMe = SpiderNoCopy.byMe(currentAccount, did);
                boolean byThem = SpiderNoCopy.byThem(currentAccount, did);
                String sub = byMe && byThem ? "Включено вами и собеседником"
                        : byMe ? "Включено вами (действует у обоих)"
                        : byThem ? "Включено собеседником"
                        : "Выключено";
                UItem row = UItem.asButtonCheck(count, name, sub).setChecked(byMe);
                row.dialogId = did;
                items.add(row);
            }
            if (count == 0) {
                items.add(UItem.asShadow(SpiderStrings.SECURITY_NOCOPY_EMPTY));
            } else {
                items.add(UItem.asShadow(SpiderStrings.SECURITY_NOCOPY_LIST_NOTE));
            }
        }

        @Override
        protected void onClick(UItem item, View view, int position, float x, float y) {
            if (item.dialogId > 0) {
                org.telegram.messenger.MessagesController.getInstance(currentAccount)
                        .toggleChatNoForwards(item.dialogId, !SpiderNoCopy.byMe(currentAccount, item.dialogId));
                if (listView != null && listView.adapter != null) {
                    listView.adapter.update(true);
                }
            }
        }

        @Override
        protected boolean onLongClick(UItem item, View view, int position, float x, float y) {
            return false;
        }
    }
}
