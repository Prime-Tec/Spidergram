/*
 * Spidergram: end-to-end encryption for chosen Telegram group chats.
 * Licensed under GNU GPL v. 2 or later, like the rest of this source tree.
 */

package org.telegram.messenger.spidergram;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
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
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.UserConfig;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.AvatarDrawable;
import org.telegram.ui.Components.BackupImageView;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.RecyclerListView;
import org.telegram.ui.Components.UItem;
import org.telegram.ui.Components.UniversalAdapter;
import org.telegram.ui.Components.UniversalFragment;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.List;

/**
 * The admins' encryption screen of a chat: status, devices waiting for approval (with the buttons
 * right in the row), all devices with their codes, and the rare actions at the bottom.
 */
public class SpiderEncryptionActivity extends UniversalFragment {

    private static final int ID_ENABLE = 1;
    private static final int ID_ROTATE = 2;
    private static final int ID_CREATE_KEY = 3;
    private static final int ID_DISABLE = 4;
    private static final int ID_DELETE = 5;
    private static final int ID_NO_COPY = 6;
    private static final int ID_CHAT_MAX = 10;
    private static final int ID_CHAT_ALWAYS_ENC = 11;
    private static final int ID_CHAT_NO_SHOTS = 12;
    private static final int ID_CHAT_NO_KB = 13;
    private static final int ID_CHAT_NOTIFY = 14;
    private static final int ID_CHAT_CONFIRM_DEV = 15;

    /** The screen that is open now, refreshed when key-exchange messages arrive. */
    private static WeakReference<SpiderEncryptionActivity> open = new WeakReference<>(null);

    private final long dialogId;

    public SpiderEncryptionActivity(long dialogId) {
        this.dialogId = dialogId;
    }

    public long getDialogId() {
        return dialogId;
    }

    static void onStateChanged(long ownerUid, long dialogId) {
        SpiderEncryptionActivity screen = open.get();
        if (screen != null && screen.dialogId == dialogId && SpiderKeys.uidOf(screen.currentAccount) == ownerUid) {
            screen.update();
        }
    }

    void update() {
        if (listView != null && listView.adapter != null) {
            listView.adapter.update(true);
        }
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
        open = new WeakReference<>(this);
        update();
    }

    @Override
    public void onFragmentDestroy() {
        if (open.get() == this) {
            open = new WeakReference<>(null);
        }
        super.onFragmentDestroy();
    }

    @Override
    protected CharSequence getTitle() {
        return SpiderStrings.SCREEN_TITLE;
    }

    // ---- content --------------------------------------------------------------------------------

    @Override
    protected void fillItems(ArrayList<UItem> items, UniversalAdapter adapter) {
        Context context = getContext();
        if (context == null) {
            return;
        }
        final int account = currentAccount;
        final long uid = SpiderKeys.uidOf(account);
        final boolean dm = SpiderAuto.isPrivateChat(dialogId);
        final boolean canManage = SpidergramUi.canManage(account, dialogId);
        final SpiderAuto.Status status = SpiderAuto.status(account, dialogId);
        final boolean hasAnyKeys = SpiderKeys.hasKeys(account, dialogId);
        final SpiderV2Manager.UpgradeStatus v2 = SpiderV2Manager.upgradeStatus(account, dialogId);

        // 1. Top status card (status + device code + backup channel state)
        String title;
        String subtitle;
        int lock;
        if (status.auto && v2.onV2) {
            title = SpiderStrings.V2_ACTIVE_TITLE;
            subtitle = String.format(SpiderStrings.V2_ACTIVE_SUB, status.devices, plural(status.devices, "устройство", "устройства", "устройств"))
                    + "\n" + SpiderRelay.stateLine();
            lock = SpiderLockDrawable.CLOSED;
        } else if (status.auto && hasAnyKeys) {
            long left = Math.max(0, (status.keyCreated + SpiderAuto.ROTATE_AFTER - SpiderKeys.now() + 86399) / 86400);
            title = SpiderStrings.SCREEN_ON;
            subtitle = String.format(SpiderStrings.SCREEN_ON_SUB, left, status.devices, plural(status.devices, "устройство", "устройства", "устройств"))
                    + "\n" + SpiderRelay.stateLine();
            lock = SpiderLockDrawable.CLOSED;
        } else if (status.auto) {
            title = dm ? SpiderStrings.SCREEN_WAIT_DM : SpiderStrings.SCREEN_WAIT;
            subtitle = dm ? SpiderStrings.SCREEN_WAIT_SUB_DM : SpiderStrings.SCREEN_WAIT_SUB;
            lock = SpiderLockDrawable.WAITING;
        } else if (hasAnyKeys) {
            title = SpiderStrings.SCREEN_LEGACY;
            subtitle = SpiderStrings.SCREEN_LEGACY_SUB;
            lock = SpiderLockDrawable.CLOSED;
        } else {
            title = SpiderStrings.SCREEN_OFF;
            subtitle = SpiderStrings.SCREEN_OFF_SUB;
            lock = SpiderLockDrawable.OPEN;
        }
        items.add(wrapCustomItem(0, statusCard(context, title, subtitle, lock)));

        if (!status.auto) {
            items.add(UItem.asShadow(null));
            if (canManage) {
                items.add(UItem.asButton(ID_ENABLE, SpiderStrings.ENABLE_AUTO).accent());
            }
            items.add(UItem.asShadow(!hasAnyKeys ? (dm ? SpiderStrings.SCREEN_OFF_INFO_DM : SpiderStrings.SCREEN_OFF_INFO) : SpiderStrings.STATUS_LEGACY));
            if (hasAnyKeys) {
                items.add(UItem.asButton(ID_DELETE, SpiderStrings.DELETE).red());
                items.add(UItem.asShadow(null));
            }
            return;
        }
        String topShadow = status.peerOutdatedConfirmWarning ? SpiderStrings.SECURITY_PEER_OLD_CONFIRM : null;
        if (status.peerNeedsUpdateForV2 && !hasAnyKeys) {
            topShadow = topShadow == null ? SpiderStrings.LEGACY_V1_PEER_UPDATE : topShadow + "\n\n" + SpiderStrings.LEGACY_V1_PEER_UPDATE;
        }
        if (!v2.onV2 && v2.waitingPeers.isEmpty() && v2.v2ReadySince > 0L) {
            String readyMsg = v2.daysUntilV2 > 0
                    ? String.format(SpiderStrings.V2_UPGRADE_READY_DAYS, v2.daysUntilV2)
                    : SpiderStrings.V2_UPGRADE_READY_SOON;
            topShadow = topShadow == null ? readyMsg : topShadow + "\n\n" + readyMsg;
        }
        items.add(UItem.asShadow(topShadow));

        // 1b. B5: Devices holding back v1 -> v2 upgrade (and disable option if silent >10 days)
        if (!v2.onV2 && !v2.waitingPeers.isEmpty()) {
            items.add(UItem.asHeader(SpiderStrings.V2_UPGRADE_WAITING_HEADER));
            for (SpiderV2Manager.WaitingPeer wp : v2.waitingPeers) {
                boolean canDisable = canManage || dm || wp.userId == uid;
                items.add(wrapCustomItem(0, waitingPeerRow(context, wp, canDisable)));
            }
            items.add(UItem.asShadow(SpiderStrings.V2_UPGRADE_WAITING_INFO));
        }

        // 2. Pending 1-tap confirmations and own-device history transfer offers
        List<SpiderAuto.Device> devices = SpiderAuto.devices(account, dialogId);
        List<SpiderAuto.Device> pending = SpiderAuto.needsDecision(account, dialogId);
        java.util.HashSet<String> pendingKeys = new java.util.HashSet<>();
        for (SpiderAuto.Device d : pending) {
            pendingKeys.add(d.key);
        }
        if (!pending.isEmpty()) {
            items.add(UItem.asHeader(SpiderStrings.SCREEN_PENDING));
            for (SpiderAuto.Device d : pending) {
                items.add(wrapCustomItem(0, pendingRow(context, d)));
            }
            items.add(UItem.asShadow(SpiderStrings.SCREEN_PENDING_INFO));
        }

        List<SpiderAuto.Device> histOffers = SpiderAuto.pendingHistoryOffers(account, dialogId);
        if (!histOffers.isEmpty()) {
            items.add(UItem.asHeader(SpiderStrings.SECURITY_HISTORY_OFFER_HEADER));
            for (SpiderAuto.Device d : histOffers) {
                items.add(wrapCustomItem(0, historyOfferRow(context, d)));
            }
            items.add(UItem.asShadow("Старые сообщения передаются зашифрованными напрямую на ваше новое устройство."));
        }

        // 3. Per-chat A5 security toggles (available to ALL participants; 2-line rows -> zero truncation!)
        SpiderSecurityPrefs.ChatOverride co = SpiderSecurityPrefs.getChatOverride(uid, dialogId);
        SpiderSecurityPrefs.Effective eff = SpiderSecurityPrefs.effective(uid, dialogId);
        items.add(UItem.asHeader(SpiderStrings.SECURITY_CHAT_SECTION));
        boolean maxOn = eff.maxProtection;
        items.add(wrapCustomItem(ID_CHAT_MAX, chatSettingRow(
                context,
                SpiderStrings.SECURITY_MAX_TITLE,
                triLabel(co.maxProtection, eff.maxProtection),
                true,
                true,
                () -> handleChatSecurityClick(account, uid, ID_CHAT_MAX)
        )));
        items.add(wrapCustomItem(ID_CHAT_ALWAYS_ENC, chatSettingRow(
                context,
                SpiderStrings.SECURITY_ALWAYS_ENCRYPT,
                maxOn ? SpiderStrings.SECURITY_TRI_ON : triLabel(co.alwaysEncrypt, eff.alwaysEncrypt),
                !maxOn,
                true,
                () -> handleChatSecurityClick(account, uid, ID_CHAT_ALWAYS_ENC)
        )));
        items.add(wrapCustomItem(ID_CHAT_NO_SHOTS, chatSettingRow(
                context,
                SpiderStrings.SECURITY_NO_SCREENSHOTS,
                maxOn ? SpiderStrings.SECURITY_TRI_ON : triLabel(co.noScreenshots, eff.noScreenshots),
                !maxOn,
                true,
                () -> handleChatSecurityClick(account, uid, ID_CHAT_NO_SHOTS)
        )));
        items.add(wrapCustomItem(ID_CHAT_NO_KB, chatSettingRow(
                context,
                SpiderStrings.SECURITY_NO_KB_LEARN,
                maxOn ? SpiderStrings.SECURITY_TRI_ON : triLabel(co.noKeyboardLearning, eff.noKeyboardLearning),
                !maxOn,
                true,
                () -> handleChatSecurityClick(account, uid, ID_CHAT_NO_KB)
        )));
        String ntVal = maxOn ? SpiderStrings.SECURITY_NOTIFY_NOTHING
                : (co.notifyMode == SpiderSecurityPrefs.NOTIFY_INHERIT
                ? SpiderStrings.SECURITY_TRI_INHERIT
                : SpiderSecurityActivity.notifyModeLabel(co.notifyMode));
        items.add(wrapCustomItem(ID_CHAT_NOTIFY, chatSettingRow(
                context,
                SpiderStrings.SECURITY_NOTIFY,
                ntVal,
                !maxOn,
                dm,
                () -> handleChatSecurityClick(account, uid, ID_CHAT_NOTIFY)
        )));
        if (dm) {
            items.add(wrapCustomItem(ID_CHAT_CONFIRM_DEV, chatSettingRow(
                    context,
                    SpiderStrings.SECURITY_CONFIRM_DEVICES,
                    maxOn ? SpiderStrings.SECURITY_TRI_ON : triLabel(co.confirmNewDevices, eff.confirmNewDevices),
                    !maxOn,
                    false,
                    () -> handleChatSecurityClick(account, uid, ID_CHAT_CONFIRM_DEV)
            )));
        }
        items.add(UItem.asShadow(status.confirmByPeer ? SpiderStrings.SECURITY_CONFIRM_BY_PEER
                : (maxOn ? SpiderStrings.SECURITY_MAX_FORCED_SUB : null)));

        // 4. Forbid copying (DM only, applies to both sides)
        if (dm && (hasAnyKeys || SpiderNoCopy.byMe(account, dialogId))) {
            items.add(UItem.asCheck(ID_NO_COPY, SpiderStrings.NO_COPY).setChecked(SpiderNoCopy.byMe(account, dialogId)));
            items.add(UItem.asShadow(SpiderNoCopy.byThem(account, dialogId) ? SpiderStrings.NO_COPY_THEIRS + ".\n\n" + SpiderNoCopy.note(account, dialogId) : SpiderNoCopy.note(account, dialogId)));
        }

        // 5. Devices in chat (auto-height rows so the full device code is never truncated)
        items.add(UItem.asHeader(SpiderStrings.SCREEN_DEVICES));
        TLRPC.User self = MessagesController.getInstance(account).getUser(UserConfig.getInstance(account).getClientUserId());
        items.add(wrapCustomItem(0, deviceRow(context, self, SpiderStrings.SCREEN_THIS_PHONE,
                String.format(SpiderStrings.SCREEN_MY_CODE, status.myCode == null ? "—" : status.myCode), false, v -> {
                    if (status.myCode != null) {
                        AndroidUtilities.addToClipboard(status.myCode);
                        SpidergramUi.bulletin(this, "Код устройства скопирован");
                    }
                })));
        int shownDevices = 0;
        for (SpiderAuto.Device d : devices) {
            if (pendingKeys.contains(d.key)) {
                continue; // listed above, with buttons
            }
            shownDevices++;
            TLRPC.User user = MessagesController.getInstance(account).getUser(d.userId);
            String name = d.myAccount ? (d.historical ? SpiderStrings.DEVICE_MY_OLD_ACCOUNT : SpiderStrings.DEVICE_MY_ACCOUNT) : SpiderAuto.name(account, d.userId);
            String sub;
            boolean showCheck = false;
            if (d.state == SpiderAuto.STATE_TRUSTED) {
                if (d.autoTrusted) {
                    sub = d.verified ? SpiderStrings.SCREEN_VERIFIED : SpiderStrings.SCREEN_AUTO_UNVERIFIED;
                    showCheck = d.verified;
                } else {
                    sub = d.approvedByUser == 0 ? SpiderStrings.SCREEN_TRUSTED
                            : d.approvedByUser == UserConfig.getInstance(account).getClientUserId() ? SpiderStrings.SCREEN_TRUSTED_BY_ME
                            : String.format(SpiderStrings.SCREEN_TRUSTED_BY, SpiderAuto.name(account, d.approvedByUser));
                    showCheck = true;
                }
            } else if (d.state == SpiderAuto.STATE_REJECTED) {
                sub = SpiderStrings.SCREEN_REJECTED;
            } else {
                sub = SpiderStrings.SCREEN_PENDING_SHORT;
            }
            if (d.left) {
                sub += SpiderStrings.DEVICE_LEFT;
            }
            items.add(wrapCustomItem(0, deviceRow(context, user, name, sub, showCheck,
                    v -> SpidergramUi.showDevice(this, account, dialogId, d))));
        }
        String devInfo = shownDevices > 0 ? SpiderStrings.SCREEN_DEVICES_INFO : (devices.isEmpty() ? SpiderStrings.SCREEN_DEVICES_EMPTY : null);
        if (v2.showCodeFormatNotice) {
            devInfo = devInfo == null ? SpiderStrings.V2_CODE_UPDATED_NOTICE : SpiderStrings.V2_CODE_UPDATED_NOTICE + "\n\n" + devInfo;
        }
        items.add(UItem.asShadow(devInfo));

        // 6. Rare actions at bottom
        items.add(UItem.asHeader(SpiderStrings.SCREEN_MORE));
        if (canManage) {
            if (!hasAnyKeys) {
                items.add(UItem.asButton(ID_CREATE_KEY, dm ? SpiderStrings.CREATE_KEY_DM : SpiderStrings.CREATE_GROUP_KEY));
            } else {
                items.add(UItem.asButton(ID_ROTATE, SpiderStrings.ROTATE_NOW));
            }
            items.add(UItem.asButton(ID_DISABLE, SpiderStrings.DISABLE_AUTO));
        }
        if (hasAnyKeys) {
            items.add(UItem.asButton(ID_DELETE, SpiderStrings.DELETE).red());
        }
        items.add(UItem.asShadow(SpiderStrings.SCREEN_KEEP));
    }

    @Override
    protected void onClick(UItem item, View view, int position, float x, float y) {
        final int account = currentAccount;
        final long uid = SpiderKeys.uidOf(account);
        if (item.id >= ID_CHAT_MAX && item.id <= ID_CHAT_CONFIRM_DEV) {
            handleChatSecurityClick(account, uid, item.id);
            return;
        }
        if (item.id != ID_DELETE && !SpidergramUi.canManage(account, dialogId)) {
            return;
        }
        switch (item.id) {
            case ID_ENABLE:
                SpiderAuto.enable(account, dialogId);
                SpidergramUi.refresh(this);
                SpidergramUi.bulletin(this, SpiderStrings.ENABLED);
                break;
            case ID_CREATE_KEY: {
                boolean dm = SpiderAuto.isPrivateChat(dialogId);
                SpidergramUi.confirm(this, dm ? SpiderStrings.CREATE_KEY_DM : SpiderStrings.CREATE_GROUP_KEY,
                        dm ? SpiderStrings.CREATE_KEY_DM_CONFIRM : SpiderStrings.CREATE_GROUP_KEY_CONFIRM, () -> {
                    SpiderAuto.rotate(account, dialogId);
                    SpidergramUi.refresh(this);
                    SpidergramUi.bulletin(this, SpiderStrings.ROTATED);
                });
                break;
            }
            case ID_ROTATE:
                SpidergramUi.confirm(this, SpiderStrings.ROTATE_NOW, SpiderStrings.ROTATE_NOW_CONFIRM, () -> {
                    SpiderAuto.rotate(account, dialogId);
                    SpidergramUi.refresh(this);
                    SpidergramUi.bulletin(this, SpiderStrings.ROTATED);
                });
                break;
            case ID_NO_COPY:
                MessagesController.getInstance(account).toggleChatNoForwards(dialogId, !SpiderNoCopy.byMe(account, dialogId));
                update();
                break;
            case ID_DISABLE:
                SpidergramUi.confirm(this, SpiderStrings.DISABLE_AUTO, SpiderStrings.DISABLE_AUTO_CONFIRM, () -> {
                    SpiderAuto.disable(account, dialogId);
                    SpidergramUi.refresh(this);
                });
                break;
            case ID_DELETE:
                SpidergramUi.confirm(this, SpiderStrings.DELETE,
                        SpiderAuto.isPrivateChat(dialogId) ? SpiderStrings.DELETE_CONFIRM_DM : SpiderStrings.DELETE_CONFIRM, () -> {
                    SpiderAuto.disable(uid, dialogId);
                    SpiderKeys.removeAll(uid, dialogId);
                    SpiderV2Manager.forgetChatKeys(uid, dialogId);
                    SpiderMarks.forget(uid, dialogId);
                    SpidergramUi.refresh(this);
                });
                break;
        }
    }

    private void handleChatSecurityClick(int account, long uid, int id) {
        Context ctx = getParentActivity();
        if (ctx == null || uid == 0) return;
        SpiderSecurityPrefs.ChatOverride co = SpiderSecurityPrefs.getChatOverride(uid, dialogId);
        SpiderSecurityPrefs.Effective eff = SpiderSecurityPrefs.effective(uid, dialogId);
        if (id != ID_CHAT_MAX && eff.maxProtection) {
            return;
        }
        if (id == ID_CHAT_NOTIFY) {
            CharSequence[] opts = new CharSequence[]{
                    SpiderStrings.SECURITY_TRI_INHERIT,
                    SpiderStrings.SECURITY_NOTIFY_NAME_TEXT,
                    SpiderStrings.SECURITY_NOTIFY_NAME_ONLY,
                    SpiderStrings.SECURITY_NOTIFY_NOTHING
            };
            org.telegram.ui.ActionBar.AlertDialog.Builder b = new org.telegram.ui.ActionBar.AlertDialog.Builder(ctx, getResourceProvider());
            b.setTitle(SpiderStrings.SECURITY_NOTIFY);
            b.setItems(opts, (d, w) -> {
                co.notifyMode = w == 0 ? SpiderSecurityPrefs.NOTIFY_INHERIT
                        : w == 1 ? SpiderSecurityPrefs.NOTIFY_NAME_AND_TEXT
                        : w == 2 ? SpiderSecurityPrefs.NOTIFY_NAME_ONLY
                        : SpiderSecurityPrefs.NOTIFY_NOTHING;
                SpiderSecurityPrefs.setChatOverride(uid, dialogId, co);
                update();
            });
            b.setNegativeButton(SpiderStrings.CANCEL, null);
            showDialog(b.create());
            return;
        }
        String title = id == ID_CHAT_MAX ? SpiderStrings.SECURITY_MAX_TITLE
                : id == ID_CHAT_ALWAYS_ENC ? SpiderStrings.SECURITY_ALWAYS_ENCRYPT
                : id == ID_CHAT_NO_SHOTS ? SpiderStrings.SECURITY_NO_SCREENSHOTS
                : id == ID_CHAT_NO_KB ? SpiderStrings.SECURITY_NO_KB_LEARN
                : SpiderStrings.SECURITY_CONFIRM_DEVICES;
        CharSequence[] opts = new CharSequence[]{
                SpiderStrings.SECURITY_TRI_INHERIT,
                SpiderStrings.SECURITY_TRI_ON,
                SpiderStrings.SECURITY_TRI_OFF
        };
        org.telegram.ui.ActionBar.AlertDialog.Builder b = new org.telegram.ui.ActionBar.AlertDialog.Builder(ctx, getResourceProvider());
        b.setTitle(title);
        b.setItems(opts, (d, w) -> {
            final int val = w == 1 ? SpiderSecurityPrefs.OVERRIDE_ON
                    : w == 2 ? SpiderSecurityPrefs.OVERRIDE_OFF
                    : SpiderSecurityPrefs.OVERRIDE_INHERIT;
            Runnable apply = () -> {
                if (id == ID_CHAT_MAX) co.maxProtection = val;
                else if (id == ID_CHAT_ALWAYS_ENC) co.alwaysEncrypt = val;
                else if (id == ID_CHAT_NO_SHOTS) co.noScreenshots = val;
                else if (id == ID_CHAT_NO_KB) co.noKeyboardLearning = val;
                else if (id == ID_CHAT_CONFIRM_DEV) co.confirmNewDevices = val;
                SpiderSecurityPrefs.setChatOverride(uid, dialogId, co);
                if (id == ID_CHAT_MAX || id == ID_CHAT_CONFIRM_DEV) {
                    SpiderSecurityPrefs.touchMyConfirmTimestamp(uid, dialogId);
                    SpiderAuto.onConfirmDevicesSettingChanged(uid, dialogId);
                }
                SpidergramUi.refresh(this);
                org.telegram.messenger.NotificationCenter.getInstance(account)
                        .postNotificationName(org.telegram.messenger.NotificationCenter.updateInterfaces, MessagesController.UPDATE_MASK_CHAT);
                update();
            };
            boolean disablingMax = id == ID_CHAT_MAX && eff.maxProtection && (val == SpiderSecurityPrefs.OVERRIDE_OFF
                    || (val == SpiderSecurityPrefs.OVERRIDE_INHERIT && !SpiderSecurityPrefs.getGlobal(uid).maxProtection));
            if (disablingMax) {
                SpidergramUi.authenticateToDisableMaxProtection(this, apply);
            } else {
                apply.run();
            }
        });
        b.setNegativeButton(SpiderStrings.CANCEL, null);
        showDialog(b.create());
    }

    private static String triLabel(int ov, boolean eff) {
        if (ov == SpiderSecurityPrefs.OVERRIDE_ON) return SpiderStrings.SECURITY_TRI_ON;
        if (ov == SpiderSecurityPrefs.OVERRIDE_OFF) return SpiderStrings.SECURITY_TRI_OFF;
        return SpiderStrings.SECURITY_TRI_INHERIT;
    }

    private static UItem wrapCustomItem(int id, View view) {
        UItem item = id != 0 ? UItem.asCustom(id, view) : UItem.asCustom(view);
        item.intValue = LayoutHelper.WRAP_CONTENT;
        return item;
    }

    private View chatSettingRow(
            Context context,
            String title,
            String value,
            boolean enabled,
            boolean divider,
            Runnable onClick
    ) {
        LinearLayout outer = new LinearLayout(context);
        outer.setOrientation(LinearLayout.VERTICAL);

        LinearLayout col = new LinearLayout(context);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(AndroidUtilities.dp(20), AndroidUtilities.dp(11), AndroidUtilities.dp(20), AndroidUtilities.dp(11));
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
        valView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13.5f);
        valView.setTextColor(getThemedColor(enabled ? Theme.key_windowBackgroundWhiteBlueText4 : Theme.key_windowBackgroundWhiteGrayText2));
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

    private View historyOfferRow(Context context, SpiderAuto.Device d) {
        final int account = currentAccount;
        LinearLayout row = new LinearLayout(context);
        row.setOrientation(LinearLayout.VERTICAL);
        row.setPadding(AndroidUtilities.dp(16), AndroidUtilities.dp(12), AndroidUtilities.dp(16), AndroidUtilities.dp(12));
        TextView titleView = text(context, String.format(SpiderStrings.SECURITY_HISTORY_OFFER_TEXT, d.code), 14, Theme.key_windowBackgroundWhiteBlackText, true);
        titleView.setSingleLine(false);
        titleView.setMaxLines(3);
        titleView.setEllipsize(null);
        row.addView(titleView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        LinearLayout buttons = new LinearLayout(context);
        buttons.setOrientation(LinearLayout.HORIZONTAL);
        buttons.setGravity(Gravity.CENTER_VERTICAL);

        TextView sendBtn = new TextView(context);
        sendBtn.setText(SpiderStrings.SECURITY_HISTORY_OFFER_BTN);
        sendBtn.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14);
        sendBtn.setTypeface(AndroidUtilities.bold());
        sendBtn.setGravity(Gravity.CENTER);
        sendBtn.setTextColor(getThemedColor(Theme.key_featuredStickers_buttonText));
        sendBtn.setPadding(AndroidUtilities.dp(16), 0, AndroidUtilities.dp(16), 0);
        sendBtn.setBackground(Theme.createSimpleSelectorRoundRectDrawable(AndroidUtilities.dp(8),
                getThemedColor(Theme.key_featuredStickers_addButton), getThemedColor(Theme.key_featuredStickers_addButtonPressed)));
        sendBtn.setOnClickListener(v -> {
            org.telegram.messenger.Utilities.globalQueue.postRunnable(() -> {
                boolean ok = SpiderAuto.sendOwnHistoryToDevice(account, dialogId, d.key);
                AndroidUtilities.runOnUIThread(() -> {
                    SpidergramUi.bulletin(this, ok ? SpiderStrings.SECURITY_HISTORY_SENT : SpiderStrings.SECURITY_HISTORY_FAILED);
                    update();
                });
            });
        });
        buttons.addView(sendBtn, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, 36));

        TextView laterBtn = new TextView(context);
        laterBtn.setText(SpiderStrings.LATER);
        laterBtn.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14);
        laterBtn.setTypeface(AndroidUtilities.bold());
        laterBtn.setGravity(Gravity.CENTER);
        laterBtn.setTextColor(getThemedColor(Theme.key_windowBackgroundWhiteGrayText));
        laterBtn.setPadding(AndroidUtilities.dp(14), 0, AndroidUtilities.dp(14), 0);
        laterBtn.setOnClickListener(v -> {
            SpiderAuto.dismissHistoryOffer(account, dialogId, d.key);
            update();
        });
        buttons.addView(laterBtn, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, 36, 8, 0, 0, 0));
        row.addView(buttons, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, 36, 0, 10, 0, 0));
        return row;
    }

    @Override
    protected boolean onLongClick(UItem item, View view, int position, float x, float y) {
        return false;
    }

    // ---- rows -----------------------------------------------------------------------------------

    private View statusCard(Context context, String title, String subtitle, int lockState) {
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
        if (lockState == SpiderLockDrawable.WAITING) {
            // the clock cut-out must show the circle, not the screen behind it
            icon.setLayerType(View.LAYER_TYPE_HARDWARE, null);
        }
        circle.addView(icon, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));
        card.addView(circle, LayoutHelper.createLinear(72, 72, Gravity.CENTER_HORIZONTAL, 0, 22, 0, 0));

        TextView titleView = new TextView(context);
        titleView.setText(title);
        titleView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 20);
        titleView.setTypeface(AndroidUtilities.bold());
        titleView.setTextColor(getThemedColor(Theme.key_windowBackgroundWhiteBlackText));
        titleView.setGravity(Gravity.CENTER);
        titleView.setSingleLine(false);
        card.addView(titleView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_HORIZONTAL, 24, 16, 24, 0));

        TextView subView = new TextView(context);
        subView.setText(subtitle);
        subView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14);
        subView.setTextColor(getThemedColor(Theme.key_windowBackgroundWhiteGrayText));
        subView.setGravity(Gravity.CENTER);
        subView.setSingleLine(false);
        card.addView(subView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_HORIZONTAL, 24, 6, 24, 18));
        return card;
    }

    private View waitingPeerRow(Context context, SpiderV2Manager.WaitingPeer wp, boolean canDisable) {
        final int account = currentAccount;
        final long uid = SpiderKeys.uidOf(account);
        LinearLayout row = new LinearLayout(context);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setPadding(AndroidUtilities.dp(16), AndroidUtilities.dp(12), AndroidUtilities.dp(16), AndroidUtilities.dp(12));
        TLRPC.User user = MessagesController.getInstance(account).getUser(wp.userId);
        row.addView(avatar(context, user), LayoutHelper.createLinear(42, 42, Gravity.LEFT | Gravity.TOP, 0, 0, 14, 0));

        String peerName = wp.userId == uid ? SpiderStrings.DEVICE_MY_ACCOUNT : SpiderAuto.name(account, wp.userId);
        String line;
        if (wp.silentOver10Days) {
            line = String.format(SpiderStrings.V2_UPGRADE_WAITING_SILENT, peerName, wp.code, wp.silentDays);
        } else if (wp.missingPreKey) {
            line = String.format(SpiderStrings.V2_UPGRADE_WAITING_NO_KEY, peerName, wp.code);
        } else {
            line = String.format(SpiderStrings.V2_UPGRADE_WAITING_DEVICE, peerName, wp.code);
        }

        LinearLayout content = new LinearLayout(context);
        content.setOrientation(LinearLayout.VERTICAL);

        TextView descView = text(context, line, 14.5f, Theme.key_windowBackgroundWhiteBlackText, false);
        descView.setSingleLine(false);
        descView.setMaxLines(4);
        descView.setEllipsize(null);
        content.addView(descView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        if (wp.silentOver10Days && canDisable) {
            TextView disableBtn = new TextView(context);
            disableBtn.setText(SpiderStrings.V2_UPGRADE_DISABLE_BTN);
            disableBtn.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14);
            disableBtn.setTypeface(AndroidUtilities.bold());
            disableBtn.setGravity(Gravity.CENTER);
            disableBtn.setSingleLine(false);
            disableBtn.setMinHeight(AndroidUtilities.dp(36));
            disableBtn.setTextColor(getThemedColor(Theme.key_text_RedRegular));
            disableBtn.setPadding(AndroidUtilities.dp(14), AndroidUtilities.dp(6), AndroidUtilities.dp(14), AndroidUtilities.dp(6));
            disableBtn.setBackground(Theme.createSimpleSelectorRoundRectDrawable(
                    AndroidUtilities.dp(8),
                    Theme.multAlpha(getThemedColor(Theme.key_text_RedRegular), 0.10f),
                    Theme.multAlpha(getThemedColor(Theme.key_text_RedRegular), 0.22f)));
            disableBtn.setOnClickListener(v -> SpidergramUi.confirm(
                    this,
                    SpiderStrings.V2_UPGRADE_DISABLE_TITLE,
                    String.format(SpiderStrings.V2_UPGRADE_DISABLE_CONFIRM, peerName, wp.code),
                    () -> {
                        SpiderAuto.disableSilentDevice(account, dialogId, wp.deviceKey);
                        SpidergramUi.refresh(this);
                        SpidergramUi.bulletin(this, SpiderStrings.V2_UPGRADE_DISABLED_DONE);
                    }
            ));
            content.addView(disableBtn, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 0, 8, 0, 0));
        }

        row.addView(content, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1.0f));
        return row;
    }

    private View deviceRow(Context context, TLRPC.User user, String name, String sub, boolean trusted, View.OnClickListener onClick) {
        FrameLayout row = new FrameLayout(context);
        row.setMinimumHeight(AndroidUtilities.dp(64));
        if (onClick != null) {
            row.setBackground(Theme.getSelectorDrawable(false));
            row.setOnClickListener(onClick);
        }
        row.addView(avatar(context, user), LayoutHelper.createFrame(42, 42, Gravity.LEFT | Gravity.CENTER_VERTICAL, 16, 10, 0, 10));
        LinearLayout texts = new LinearLayout(context);
        texts.setOrientation(LinearLayout.VERTICAL);
        texts.addView(text(context, name, 16, Theme.key_windowBackgroundWhiteBlackText, false), LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        TextView subView = text(context, sub, 13.5f, Theme.key_windowBackgroundWhiteGrayText, false);
        subView.setSingleLine(false);
        subView.setMaxLines(2);
        subView.setEllipsize(null);
        texts.addView(subView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 2, 0, 0));
        row.addView(texts, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.LEFT | Gravity.CENTER_VERTICAL, 72, 10, trusted ? 52 : 16, 10));
        if (trusted) {
            row.addView(new CheckView(context, getThemedColor(Theme.key_windowBackgroundWhiteGreenText)), LayoutHelper.createFrame(24, 24, Gravity.RIGHT | Gravity.CENTER_VERTICAL, 0, 0, 18, 0));
        }
        return row;
    }

    private View pendingRow(Context context, SpiderAuto.Device d) {
        final int account = currentAccount;
        LinearLayout row = new LinearLayout(context);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setPadding(AndroidUtilities.dp(16), AndroidUtilities.dp(12), AndroidUtilities.dp(16), AndroidUtilities.dp(12));
        TLRPC.User user = MessagesController.getInstance(account).getUser(d.userId);
        String name = d.myAccount
                ? (d.historical ? SpiderStrings.SCREEN_MY_OLD_DEVICE : SpiderStrings.SCREEN_MY_NEW_DEVICE)
                : SpiderAuto.name(account, d.userId) + (d.historical ? SpiderStrings.SCREEN_OLD_DEVICE : SpiderStrings.SCREEN_NEW_DEVICE);
        row.addView(avatar(context, user), LayoutHelper.createLinear(42, 42, Gravity.LEFT | Gravity.TOP, 0, 0, 14, 0));

        LinearLayout content = new LinearLayout(context);
        content.setOrientation(LinearLayout.VERTICAL);
        TextView nameView = text(context, name, 16, Theme.key_windowBackgroundWhiteBlackText, true);
        nameView.setSingleLine(false);
        nameView.setMaxLines(2);
        nameView.setEllipsize(null);
        content.addView(nameView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        TextView codeView = text(context, String.format(SpiderStrings.SCREEN_CODE, d.fullCode), 14, Theme.key_windowBackgroundWhiteGrayText, false);
        codeView.setSingleLine(false);
        codeView.setMaxLines(2);
        codeView.setEllipsize(null);
        content.addView(codeView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 2, 0, 0));

        LinearLayout buttons = new LinearLayout(context);
        buttons.setOrientation(LinearLayout.HORIZONTAL);
        buttons.setGravity(Gravity.CENTER_VERTICAL);

        TextView approve = new TextView(context);
        approve.setText(SpiderStrings.APPROVE);
        approve.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14);
        approve.setTypeface(AndroidUtilities.bold());
        approve.setGravity(Gravity.CENTER);
        approve.setTextColor(getThemedColor(Theme.key_featuredStickers_buttonText));
        approve.setPadding(AndroidUtilities.dp(18), 0, AndroidUtilities.dp(18), 0);
        approve.setBackground(Theme.createSimpleSelectorRoundRectDrawable(AndroidUtilities.dp(8), getThemedColor(Theme.key_featuredStickers_addButton), getThemedColor(Theme.key_featuredStickers_addButtonPressed)));
        approve.setOnClickListener(v -> SpidergramUi.askApprove(this, account, dialogId, d));
        buttons.addView(approve, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, 36));

        TextView reject = new TextView(context);
        reject.setText(SpiderStrings.REJECT);
        reject.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14);
        reject.setTypeface(AndroidUtilities.bold());
        reject.setGravity(Gravity.CENTER);
        reject.setTextColor(getThemedColor(Theme.key_text_RedRegular));
        reject.setPadding(AndroidUtilities.dp(14), 0, AndroidUtilities.dp(14), 0);
        reject.setBackground(Theme.createSimpleSelectorRoundRectDrawable(AndroidUtilities.dp(8), 0, Theme.multAlpha(getThemedColor(Theme.key_text_RedRegular), 0.12f)));
        reject.setOnClickListener(v -> SpidergramUi.askReject(this, account, dialogId, d));
        buttons.addView(reject, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, 36, 8, 0, 0, 0));

        content.addView(buttons, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, 36, 0, 10, 0, 0));
        row.addView(content, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1.0f));
        return row;
    }

    private BackupImageView avatar(Context context, TLRPC.User user) {
        BackupImageView image = new BackupImageView(context);
        image.setRoundRadius(AndroidUtilities.dp(21));
        AvatarDrawable avatarDrawable = new AvatarDrawable();
        if (user != null) {
            avatarDrawable.setInfo(currentAccount, user);
            image.setForUserOrChat(user, avatarDrawable);
        } else {
            image.setImageDrawable(avatarDrawable);
        }
        return image;
    }

    private TextView text(Context context, String value, float sizeDp, int colorKey, boolean bold) {
        TextView view = new TextView(context);
        view.setText(value);
        view.setTextSize(TypedValue.COMPLEX_UNIT_DIP, sizeDp);
        view.setTextColor(getThemedColor(colorKey));
        view.setSingleLine(true);
        view.setEllipsize(TextUtils.TruncateAt.END);
        if (bold) {
            view.setTypeface(AndroidUtilities.bold());
        }
        return view;
    }

    private static String plural(int n, String one, String few, String many) {
        int m10 = n % 10;
        int m100 = n % 100;
        if (m10 == 1 && m100 != 11) {
            return one;
        }
        if (m10 >= 2 && m10 <= 4 && (m100 < 12 || m100 > 14)) {
            return few;
        }
        return many;
    }

    /** A green check mark for approved devices. */
    private static final class CheckView extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path path = new Path();

        CheckView(Context context, int color) {
            super(context);
            paint.setColor(color);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(AndroidUtilities.dp(2.2f));
            paint.setStrokeCap(Paint.Cap.ROUND);
            paint.setStrokeJoin(Paint.Join.ROUND);
        }

        @Override
        protected void onDraw(Canvas canvas) {
            float w = getWidth();
            float h = getHeight();
            path.reset();
            path.moveTo(w * 0.18f, h * 0.52f);
            path.lineTo(w * 0.40f, h * 0.74f);
            path.lineTo(w * 0.84f, h * 0.28f);
            canvas.drawPath(path, paint);
        }
    }
}
