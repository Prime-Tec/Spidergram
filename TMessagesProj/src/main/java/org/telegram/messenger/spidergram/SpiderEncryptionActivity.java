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
        final boolean dm = SpiderAuto.isPrivateChat(dialogId);
        final SpiderAuto.Status status = SpiderAuto.status(account, dialogId);
        final List<SpiderKeys.Key> keys = SpiderKeys.keysForAccount(account, dialogId);

        // status card
        String title;
        String subtitle;
        int lock;
        if (status.auto && !keys.isEmpty()) {
            long left = Math.max(0, (status.keyCreated + SpiderAuto.ROTATE_AFTER - SpiderKeys.now() + 86399) / 86400);
            title = SpiderStrings.SCREEN_ON;
            subtitle = String.format(SpiderStrings.SCREEN_ON_SUB, left, status.devices, plural(status.devices, "устройство", "устройства", "устройств"));
            lock = SpiderLockDrawable.CLOSED;
        } else if (status.auto) {
            title = dm ? SpiderStrings.SCREEN_WAIT_DM : SpiderStrings.SCREEN_WAIT;
            subtitle = dm ? SpiderStrings.SCREEN_WAIT_SUB_DM : SpiderStrings.SCREEN_WAIT_SUB;
            lock = SpiderLockDrawable.WAITING;
        } else if (!keys.isEmpty()) {
            title = SpiderStrings.SCREEN_LEGACY;
            subtitle = SpiderStrings.SCREEN_LEGACY_SUB;
            lock = SpiderLockDrawable.CLOSED;
        } else {
            title = SpiderStrings.SCREEN_OFF;
            subtitle = SpiderStrings.SCREEN_OFF_SUB;
            lock = SpiderLockDrawable.OPEN;
        }
        items.add(UItem.asCustom(statusCard(context, title, subtitle, lock), 186));

        if (!status.auto) {
            items.add(UItem.asShadow(null));
            items.add(UItem.asButton(ID_ENABLE, SpiderStrings.ENABLE_AUTO).accent());
            items.add(UItem.asShadow(keys.isEmpty() ? (dm ? SpiderStrings.SCREEN_OFF_INFO_DM : SpiderStrings.SCREEN_OFF_INFO) : SpiderStrings.STATUS_LEGACY));
            if (!keys.isEmpty()) {
                items.add(UItem.asButton(ID_DELETE, SpiderStrings.DELETE).red());
                items.add(UItem.asShadow(null));
            }
            return;
        }
        items.add(UItem.asShadow(null));

        List<SpiderAuto.Device> devices = SpiderAuto.devices(account, dialogId);
        List<SpiderAuto.Device> pending = SpiderAuto.needsDecision(account, dialogId);
        java.util.HashSet<String> pendingKeys = new java.util.HashSet<>();
        for (SpiderAuto.Device d : pending) {
            pendingKeys.add(d.key);
        }
        if (!pending.isEmpty()) {
            items.add(UItem.asHeader(SpiderStrings.SCREEN_PENDING));
            for (SpiderAuto.Device d : pending) {
                items.add(UItem.asCustom(pendingRow(context, d), 118));
            }
            items.add(UItem.asShadow(SpiderStrings.SCREEN_PENDING_INFO));
        }

        items.add(UItem.asHeader(SpiderStrings.SCREEN_DEVICES));
        TLRPC.User self = MessagesController.getInstance(account).getUser(UserConfig.getInstance(account).getClientUserId());
        items.add(UItem.asCustom(deviceRow(context, self, SpiderStrings.SCREEN_THIS_PHONE,
                String.format(SpiderStrings.SCREEN_MY_CODE, status.myCode == null ? "—" : status.myCode), false, null), 64));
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
            items.add(UItem.asCustom(deviceRow(context, user, name, sub, showCheck,
                    v -> SpidergramUi.showDevice(this, account, dialogId, d)), 64));
        }
        items.add(UItem.asShadow(shownDevices > 0 ? SpiderStrings.SCREEN_DEVICES_INFO : (devices.isEmpty() ? SpiderStrings.SCREEN_DEVICES_EMPTY : null)));

        if (dm && (!keys.isEmpty() || SpiderNoCopy.byMe(account, dialogId))) {
            items.add(UItem.asCheck(ID_NO_COPY, SpiderStrings.NO_COPY).setChecked(SpiderNoCopy.byMe(account, dialogId)));
            items.add(UItem.asShadow(SpiderNoCopy.byThem(account, dialogId) ? SpiderStrings.NO_COPY_THEIRS + ".\n\n" + SpiderNoCopy.note(account, dialogId) : SpiderNoCopy.note(account, dialogId)));
        }

        items.add(UItem.asHeader(SpiderStrings.SCREEN_MORE));
        if (keys.isEmpty()) {
            items.add(UItem.asButton(ID_CREATE_KEY, dm ? SpiderStrings.CREATE_KEY_DM : SpiderStrings.CREATE_GROUP_KEY));
        } else {
            items.add(UItem.asButton(ID_ROTATE, SpiderStrings.ROTATE_NOW));
        }
        items.add(UItem.asButton(ID_DISABLE, SpiderStrings.DISABLE_AUTO));
        if (!keys.isEmpty()) {
            items.add(UItem.asButton(ID_DELETE, SpiderStrings.DELETE).red());
        }
        items.add(UItem.asShadow(SpiderStrings.SCREEN_KEEP));
    }

    @Override
    protected void onClick(UItem item, View view, int position, float x, float y) {
        final int account = currentAccount;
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
                    long uid = SpiderKeys.uidOf(account);
                    SpiderAuto.disable(uid, dialogId);
                    SpiderKeys.removeAll(uid, dialogId);
                    SpiderMarks.forget(uid, dialogId);
                    SpidergramUi.refresh(this);
                });
                break;
        }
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
        card.addView(titleView, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_HORIZONTAL, 24, 16, 24, 0));

        TextView subView = new TextView(context);
        subView.setText(subtitle);
        subView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14);
        subView.setTextColor(getThemedColor(Theme.key_windowBackgroundWhiteGrayText));
        subView.setGravity(Gravity.CENTER);
        card.addView(subView, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_HORIZONTAL, 24, 6, 24, 18));
        return card;
    }

    private View deviceRow(Context context, TLRPC.User user, String name, String sub, boolean trusted, View.OnClickListener onClick) {
        FrameLayout row = new FrameLayout(context);
        if (onClick != null) {
            row.setBackground(Theme.getSelectorDrawable(false));
            row.setOnClickListener(onClick);
        }
        row.addView(avatar(context, user), LayoutHelper.createFrame(42, 42, Gravity.LEFT | Gravity.CENTER_VERTICAL, 16, 0, 0, 0));
        LinearLayout texts = new LinearLayout(context);
        texts.setOrientation(LinearLayout.VERTICAL);
        texts.addView(text(context, name, 16, Theme.key_windowBackgroundWhiteBlackText, false), LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        texts.addView(text(context, sub, 14, Theme.key_windowBackgroundWhiteGrayText, false), LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 2, 0, 0));
        row.addView(texts, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.LEFT | Gravity.CENTER_VERTICAL, 72, 0, trusted ? 52 : 16, 0));
        if (trusted) {
            row.addView(new CheckView(context, getThemedColor(Theme.key_windowBackgroundWhiteGreenText)), LayoutHelper.createFrame(24, 24, Gravity.RIGHT | Gravity.CENTER_VERTICAL, 0, 0, 18, 0));
        }
        return row;
    }

    private View pendingRow(Context context, SpiderAuto.Device d) {
        final int account = currentAccount;
        FrameLayout row = new FrameLayout(context);
        TLRPC.User user = MessagesController.getInstance(account).getUser(d.userId);
        String name = d.myAccount
                ? (d.historical ? SpiderStrings.SCREEN_MY_OLD_DEVICE : SpiderStrings.SCREEN_MY_NEW_DEVICE)
                : SpiderAuto.name(account, d.userId) + (d.historical ? SpiderStrings.SCREEN_OLD_DEVICE : SpiderStrings.SCREEN_NEW_DEVICE);
        row.addView(avatar(context, user), LayoutHelper.createFrame(42, 42, Gravity.LEFT | Gravity.TOP, 16, 12, 0, 0));
        row.addView(text(context, name, 16, Theme.key_windowBackgroundWhiteBlackText, true), LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.LEFT | Gravity.TOP, 72, 12, 16, 0));
        row.addView(text(context, String.format(SpiderStrings.SCREEN_CODE, d.fullCode), 14, Theme.key_windowBackgroundWhiteGrayText, false), LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.LEFT | Gravity.TOP, 72, 36, 16, 0));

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

        row.addView(buttons, LayoutHelper.createFrame(LayoutHelper.WRAP_CONTENT, 36, Gravity.LEFT | Gravity.TOP, 72, 66, 16, 0));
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

    private TextView text(Context context, String value, int sizeDp, int colorKey, boolean bold) {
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
