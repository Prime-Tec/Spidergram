/*
 * Spidergram: end-to-end encryption for chosen Telegram group chats.
 * Licensed under GNU GPL v. 2 or later, like the rest of this source tree.
 */

package org.telegram.messenger.spidergram;

import static org.telegram.messenger.AndroidUtilities.dp;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffColorFilter;
import android.graphics.Rect;
import android.graphics.drawable.Drawable;
import android.view.Gravity;
import android.view.View;

import androidx.annotation.NonNull;
import androidx.core.content.ContextCompat;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.DialogObject;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.NotificationCenter;
import org.telegram.messenger.R;
import org.telegram.messenger.UserObject;
import org.telegram.tgnet.TLRPC;
import org.telegram.tgnet.tl.TL_stars;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.AnimatedEmojiDrawable;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.RecyclerListView;
import org.telegram.ui.Components.Text;
import org.telegram.ui.Components.UItem;
import org.telegram.ui.Components.UniversalAdapter;
import org.telegram.ui.Components.UniversalFragment;
import org.telegram.ui.PeerColorActivity;
import org.telegram.ui.SelectAnimatedEmojiDialog;

import java.lang.ref.WeakReference;
import java.util.ArrayList;

/** What Telegram sells and those who have Spidergram give each other: whether to take part, and how one looks to them. */
public class SpiderCircleActivity extends UniversalFragment implements NotificationCenter.NotificationCenterDelegate {

    private static final int ID_ON = 1;
    private static final int ID_STATUS = 2;
    private static final int ID_COLOURS = 3;

    /** The screen that is open now, refreshed when this phone begins or stops to take part. */
    private static WeakReference<SpiderCircleActivity> open = new WeakReference<>(null);

    private StatusRow status;
    private PeerColorActivity.ChangeNameColorCell colours;
    private SelectAnimatedEmojiDialog.SelectAnimatedEmojiDialogWindow popup;

    /** On the UI thread. */
    static void onChanged() {
        SpiderCircleActivity screen = open.get();
        if (screen != null) {
            screen.update();
        }
    }

    @Override
    public boolean onFragmentCreate() {
        getNotificationCenter().addObserver(this, NotificationCenter.userEmojiStatusUpdated);
        getNotificationCenter().addObserver(this, NotificationCenter.updateInterfaces);
        getNotificationCenter().addObserver(this, NotificationCenter.currentUserPremiumStatusChanged);
        return super.onFragmentCreate();
    }

    @Override
    public void onFragmentDestroy() {
        getNotificationCenter().removeObserver(this, NotificationCenter.userEmojiStatusUpdated);
        getNotificationCenter().removeObserver(this, NotificationCenter.updateInterfaces);
        getNotificationCenter().removeObserver(this, NotificationCenter.currentUserPremiumStatusChanged);
        if (open.get() == this) {
            open = new WeakReference<>(null);
        }
        super.onFragmentDestroy();
    }

    @Override
    public void didReceivedNotification(int id, int account, Object... args) {
        update();
    }

    @Override
    protected boolean useSimpleActionBar() {
        return true;
    }

    @Override
    public View createView(Context context) {
        setHasOwnBackground(true);
        status = new StatusRow(context, getResourceProvider());
        status.setOnClickListener(v -> chooseStatus());
        colours = new PeerColorActivity.ChangeNameColorCell(currentAccount, 0, context, getResourceProvider());
        colours.setBackground(Theme.getSelectorDrawable(false));
        colours.setOnClickListener(v -> presentFragment(new PeerColorActivity(0).setOnApplied(this)));
        showLook(false);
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
    public void onPause() {
        super.onPause();
        if (popup != null) {
            popup.dismiss();
        }
    }

    @Override
    protected CharSequence getTitle() {
        return SpiderStrings.CIRCLE;
    }

    private void update() {
        if (listView != null && listView.adapter != null) {
            showLook(true);
            listView.adapter.update(true);
        }
    }

    private void showLook(boolean animated) {
        TLRPC.User me = getUserConfig().getCurrentUser();
        status.set(UserObject.getEmojiStatusDocumentId(me), animated);
        colours.set(me);
        colours.invalidate();
    }

    @Override
    protected void fillItems(ArrayList<UItem> items, UniversalAdapter adapter) {
        final boolean on = SpiderCircle.enabled();
        final boolean waiting = on && !SpiderCircle.on(currentAccount);
        items.add(UItem.asCheck(ID_ON, SpiderStrings.CIRCLE).setChecked(on));
        items.add(UItem.asShadow(waiting ? SpiderStrings.CIRCLE_WAITING + "\n\n" + SpiderStrings.CIRCLE_INFO : SpiderStrings.CIRCLE_INFO));
        if (SpiderLook.isOpen(currentAccount)) { // with Telegram Premium everybody sees them, and they are chosen in the profile
            items.add(UItem.asHeader(SpiderStrings.CIRCLE_LOOK));
            items.add(row(ID_STATUS, status));
            items.add(row(ID_COLOURS, colours));
            items.add(UItem.asShadow(SpiderStrings.CIRCLE_LOOK_INFO));
        }
    }

    private static UItem row(int id, View view) {
        UItem item = UItem.asCustom(view, 50);
        item.id = id;
        return item;
    }

    @Override
    protected void onClick(UItem item, View view, int position, float x, float y) {
        if (item.id == ID_ON) {
            SpiderCircle.setEnabled(!SpiderCircle.enabled());
            update();
        }
    }

    @Override
    protected boolean onLongClick(UItem item, View view, int position, float x, float y) {
        return false;
    }

    // ---- the status ----------------------------------------------------------------------------------------------

    /** Telegram's own window for it, as at the name in the profile. */
    private void chooseStatus() {
        if (popup != null || !status.isAttachedToWindow() || !SpiderLook.isOpen(currentAccount)) {
            return;
        }
        int[] at = new int[2];
        status.getLocationInWindow(at);
        final boolean up = at[1] + status.getHeight() > AndroidUtilities.displaySize.y / 2;
        final int height = (int) Math.min(dp(410 - 16 - 64), AndroidUtilities.displaySize.y * .75f);
        final int width = (int) Math.min(dp(340 - 16), AndroidUtilities.displaySize.x * .95f);
        final Rect image = status.placeImage();
        status.image.removeOldDrawable();
        status.image.play();
        final int yoff = up ? -image.centerY() + dp(12) - height : -(status.getHeight() - image.centerY()) - dp(16);
        final int xoff = image.centerX() - (status.getWidth() - width);
        SelectAnimatedEmojiDialog layout = new SelectAnimatedEmojiDialog(this, getContext(), true, xoff,
                up ? SelectAnimatedEmojiDialog.TYPE_EMOJI_STATUS_TOP : SelectAnimatedEmojiDialog.TYPE_EMOJI_STATUS, true, getResourceProvider(), up ? 24 : 16) {
            @Override
            protected void onEmojiSelected(View emojiView, Long documentId, TLRPC.Document document, TL_stars.TL_starGiftUnique gift, Integer until) {
                TLRPC.EmojiStatus chosen = new TLRPC.TL_emojiStatusEmpty();
                if (documentId != null) {
                    TLRPC.TL_emojiStatus s = new TLRPC.TL_emojiStatus();
                    s.document_id = documentId;
                    if (until != null) {
                        s.flags |= 1;
                        s.until = until;
                    }
                    chosen = s;
                }
                getMessagesController().updateEmojiStatus(chosen);
                if (popup != null) {
                    popup.dismiss();
                }
            }

            @Override
            protected float getScrimDrawableTranslationY() {
                return 0;
            }
        };
        TLRPC.User me = getUserConfig().getCurrentUser();
        layout.setExpireDateHint(me == null ? 0 : DialogObject.getEmojiStatusUntil(me.emoji_status));
        layout.useAccentForPlus = true;
        layout.setSelected(UserObject.getEmojiStatusDocumentId(me));
        layout.setSaveState(3);
        layout.setScrimDrawable(status.image, status);
        popup = new SelectAnimatedEmojiDialog.SelectAnimatedEmojiDialogWindow(layout, LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT) {
            @Override
            public void dismiss() {
                super.dismiss();
                popup = null;
            }
        };
        popup.showAsDropDown(status, 0, yoff, Gravity.TOP | Gravity.RIGHT);
        popup.dimBehind();
    }

    /** Looks like the row with the colours below it, and has the status itself at the end. */
    private static final class StatusRow extends View {

        final AnimatedEmojiDrawable.SwapAnimatedEmojiDrawable image = new AnimatedEmojiDrawable.SwapAnimatedEmojiDrawable(this, dp(24));

        private final Theme.ResourcesProvider resources;
        private final Drawable icon;
        private final Text title = new Text(SpiderStrings.STATUS, 16);
        private final Text none = new Text(LocaleController.getString(R.string.UserReplyIconOff), 16);
        private int iconColour;
        private boolean any;

        StatusRow(Context context, Theme.ResourcesProvider resources) {
            super(context);
            this.resources = resources;
            icon = ContextCompat.getDrawable(context, R.drawable.msg_smile_status).mutate();
            setBackground(Theme.getSelectorDrawable(false));
            setContentDescription(SpiderStrings.STATUS);
        }

        void set(Long documentId, boolean animated) {
            any = documentId != null;
            if (any) {
                image.set(documentId, animated);
            } else {
                image.set((Drawable) null, animated);
            }
            invalidate();
        }

        /** Where the status is, in this row. */
        Rect placeImage() {
            final int size = dp(24);
            final int left = LocaleController.isRTL ? dp(21) : getWidth() - dp(21) - size;
            final int top = (getHeight() - size) / 2;
            image.setBounds(left, top, left + size, top + size);
            return new Rect(image.getBounds());
        }

        @Override
        protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(dp(50), MeasureSpec.EXACTLY));
        }

        @Override
        protected void onDraw(@NonNull Canvas canvas) {
            final int width = getWidth();
            final float middle = getHeight() / 2f;
            final int colour = Theme.getColor(Theme.key_windowBackgroundWhiteBlueText4, resources);
            if (iconColour != colour) {
                icon.setColorFilter(new PorterDuffColorFilter(iconColour = colour, PorterDuff.Mode.SRC_IN));
            }
            final int x = LocaleController.isRTL ? width - dp(32) : dp(32);
            icon.setBounds(x - icon.getIntrinsicWidth() / 2, (getHeight() - icon.getIntrinsicHeight()) / 2,
                    x + icon.getIntrinsicWidth() / 2, (getHeight() + icon.getIntrinsicHeight()) / 2);
            icon.draw(canvas);
            title.ellipsize(width - dp(71 + 70));
            title.draw(canvas, LocaleController.isRTL ? width - dp(71) - title.getWidth() : dp(71), middle, colour, 1f);
            if (!any) {
                none.draw(canvas, LocaleController.isRTL ? dp(21) : width - dp(21) - none.getWidth(), middle, colour, 1f);
            }
            placeImage();
            image.setColor(Theme.getColor(Theme.key_profile_verifiedBackground, resources));
            image.draw(canvas);
            canvas.drawLine(LocaleController.isRTL ? 0 : dp(71), getHeight() - 1, width - (LocaleController.isRTL ? dp(71) : 0), getHeight() - 1, Theme.dividerPaint);
        }

        @Override
        protected void onAttachedToWindow() {
            super.onAttachedToWindow();
            image.attach();
        }

        @Override
        protected void onDetachedFromWindow() {
            super.onDetachedFromWindow();
            image.detach();
        }
    }
}
