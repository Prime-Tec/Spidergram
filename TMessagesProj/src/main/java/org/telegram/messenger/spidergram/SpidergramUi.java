/*
 * Spidergram: end-to-end encryption for chosen Telegram group chats.
 * Licensed under GNU GPL v. 2 or later, like the rest of this source tree.
 */

package org.telegram.messenger.spidergram;

import android.content.Context;
import android.os.SystemClock;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.BetaUpdate;
import org.telegram.messenger.ChatObject;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.MessagesStorage;
import org.telegram.messenger.NotificationCenter;
import org.telegram.messenger.R;
import org.telegram.messenger.UserConfig;
import org.telegram.messenger.Utilities;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.ActionBar.ActionBarMenuItem;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.ChatActivity;
import org.telegram.ui.LaunchActivity;
import org.telegram.ui.Components.Bulletin;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.Components.ChatActivityEnterView;
import org.telegram.ui.Components.LayoutHelper;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;

/**
 * Everything Spidergram shows: the lock button next to the paperclip, the lock next to the time of
 * encrypted messages, the approval prompts, and the admins' "Шифрование Spidergram" menu.
 */
public final class SpidergramUi {

    private SpidergramUi() {
    }

    public static CharSequence menuTitle() {
        return SpiderStrings.MENU_OFF;
    }

    public static CharSequence inputHint() {
        return SpiderStrings.INPUT_HINT;
    }

    /** The menu of a phone number (or a wallet) in an encrypted message: Telegram is asked about it only on this. */
    public static CharSequence lookUpTitle() {
        return SpiderStrings.LOOK_UP;
    }

    /** The hint of the message field while this chat waits for its key. */
    public static CharSequence waitHint() {
        return SpiderStrings.INPUT_HINT_WAIT;
    }

    /** Admins (and the creator) of the chat get the encryption menu; everyone else only the lock. */
    public static boolean canManage(int account, long dialogId) {
        if (!Spidergram.isSupportedDialog(account, dialogId)) {
            return false;
        }
        if (dialogId > 0) {
            // A private chat: either person turns encryption on (not with bots or service accounts).
            TLRPC.User user = MessagesController.getInstance(account).getUser(dialogId);
            return user != null && !user.bot && !user.deleted && !org.telegram.messenger.UserObject.isUserSelf(user)
                    && !org.telegram.messenger.UserObject.isService(user.id) && !org.telegram.messenger.UserObject.isReplyUser(user);
        }
        TLRPC.Chat chat = MessagesController.getInstance(account).getChat(-dialogId);
        if (chat == null || ChatObject.isNotInChat(chat) || ChatObject.isChannelAndNotMegaGroup(chat)) {
            return false;
        }
        return chat.creator || ChatObject.hasAdminRights(chat);
    }

    // ---- lock button next to the paperclip -------------------------------------------------------

    /** The lock is shown in chats where this device takes part in encryption. */
    public static boolean showsLock(int account, long dialogId) {
        return Spidergram.isSupportedDialog(account, dialogId) && (SpiderAuto.isAuto(account, dialogId) || SpiderKeys.hasKeys(account, dialogId));
    }

    /** {@link SpiderLockDrawable#CLOSED}, OPEN or WAITING for this chat and topic. */
    public static int lockState(int account, long dialogId, long topicId) {
        if (!SpiderKeys.hasKeys(account, dialogId)) {
            return SpiderLockDrawable.WAITING;
        }
        return Spidergram.isEncrypted(account, dialogId, topicId) ? SpiderLockDrawable.CLOSED : SpiderLockDrawable.OPEN;
    }

    public static String lockDescription(int state) {
        return state == SpiderLockDrawable.CLOSED ? SpiderStrings.LOCK_DESC_ON : state == SpiderLockDrawable.OPEN ? SpiderStrings.LOCK_DESC_OFF : SpiderStrings.LOCK_DESC_WAIT;
    }

    /** Tap on the lock: switch encryption for this topic, or explain the wait. */
    public static void onLockClick(ChatActivity fragment) {
        if (fragment == null) {
            return;
        }
        final int account = fragment.getCurrentAccount();
        final long dialogId = fragment.getDialogId();
        final long topic = Spidergram.normalizeTopic(account, dialogId, fragment.getTopicId());
        if (!SpiderKeys.hasKeys(account, dialogId)) {
            // Often it is this person who has to approve the other device first: ask right here.
            if (!showPrompt(fragment, true)) {
                showLockInfo(fragment);
            }
            return;
        }
        boolean plainNow = !Spidergram.isEncrypted(account, dialogId, topic);
        if (!plainNow && SpiderSecurityPrefs.isAlwaysEncrypt(account, dialogId)) {
            // A5 "Always encrypt": refuse unlocking and offer direct jump to "Защита чата".
            try {
                BulletinFactory.of(fragment).createSimpleBulletin(
                        R.raw.contact_check,
                        SpiderStrings.SECURITY_ALWAYS_ENCRYPT_BANNER,
                        SpiderStrings.LOCK_SETTINGS,
                        () -> fragment.presentFragment(new SpiderEncryptionActivity(dialogId))
                ).show();
            } catch (Exception ignore) {
            }
            return;
        }
        SpiderKeys.setTopicPlain(account, dialogId, topic, !plainNow);
        refresh(fragment);
        boolean forum = Spidergram.isForum(account, dialogId);
        String text = plainNow
                ? (forum ? SpiderStrings.LOCK_ON_TOPIC : SpiderStrings.LOCK_ON_CHAT)
                : (forum ? SpiderStrings.LOCK_OFF_TOPIC : SpiderStrings.LOCK_OFF_CHAT);
        if (plainNow) {
            bulletin(fragment, text);
            return;
        }
        try {
            BulletinFactory.of(fragment).createSimpleBulletin(R.raw.contact_check, text, SpiderStrings.UNDO, () -> {
                SpiderKeys.setTopicPlain(account, dialogId, topic, false);
                refresh(fragment);
            }).show();
        } catch (Exception ignore) {
        }
    }

    /** Long press on the lock (A6): opens unified "Защита чата" directly. */
    public static void openChatSecurity(ChatActivity fragment) {
        if (fragment == null || fragment.getParentActivity() == null) {
            return;
        }
        fragment.presentFragment(new SpiderEncryptionActivity(fragment.getDialogId()));
    }

    /** Settings top-level row title and quiet status subtitle ("Защита и копия"). */
    public static String securityTitle() {
        return SpiderStrings.SECURITY_TITLE;
    }

    public static String securitySubtitle(int account) {
        long uid = SpiderKeys.uidOf(account);
        if (uid == 0) {
            return SpiderStrings.SECURITY_STATUS_OK;
        }
        if (SpiderArchive.hasKeyError(uid)) {
            return "Ошибка архива — ключи сохранены";
        }
        int pending = SpiderAuto.totalPendingDecisions(account);
        if (pending > 0) {
            return String.format(SpiderStrings.SECURITY_STATUS_PENDING, pending);
        }
        SpiderBackup.Settings s = SpiderBackup.loadSettings(uid);
        if (!SpiderBackup.hasRecoveryCode(uid) || !s.recoveryCodeConfirmed || s.lastBackupAt == 0) {
            return SpiderStrings.SECURITY_STATUS_NO_BACKUP;
        }
        if (s.lastError != null && !s.lastError.isEmpty()) {
            return SpiderStrings.SECURITY_STATUS_BACKUP_FAIL;
        }
        if (SpiderBackup.needsQuietAttention(uid)) {
            return SpiderStrings.SECURITY_STATUS_BACKUP_OLD;
        }
        return SpiderStrings.SECURITY_STATUS_OK;
    }

    /**
     * A5: Biometric / screen-lock confirmation before turning OFF Max Protection (or showing backup recovery code).
     * If the phone has no screen lock configured, suggests setting one and lets the user confirm so nobody is locked out.
     */
    static void authenticateToDisableMaxProtection(BaseFragment fragment, Runnable onConfirmed) {
        if (fragment == null || onConfirmed == null) {
            return;
        }
        android.app.Activity activity = fragment.getParentActivity();
        if (activity == null) {
            return;
        }
        android.app.KeyguardManager km = (android.app.KeyguardManager) activity.getSystemService(Context.KEYGUARD_SERVICE);
        boolean secure = km != null && km.isDeviceSecure();
        if (!secure) {
            AlertDialog.Builder b = new AlertDialog.Builder(activity, fragment.getResourceProvider());
            b.setTitle(SpiderStrings.SECURITY_MAX_OFF_TITLE);
            b.setMessage(SpiderStrings.SECURITY_MAX_OFF_NO_LOCK);
            b.setPositiveButton(SpiderStrings.SECURITY_MAX_OFF_ANYWAY, (d, w) -> onConfirmed.run());
            b.setNegativeButton(SpiderStrings.CANCEL, null);
            fragment.showDialog(b.create());
            return;
        }
        if (activity instanceof androidx.fragment.app.FragmentActivity) {
            try {
                java.util.concurrent.Executor executor = androidx.core.content.ContextCompat.getMainExecutor(activity);
                androidx.biometric.BiometricPrompt prompt = new androidx.biometric.BiometricPrompt(
                        (androidx.fragment.app.FragmentActivity) activity,
                        executor,
                        new androidx.biometric.BiometricPrompt.AuthenticationCallback() {
                            @Override
                            public void onAuthenticationSucceeded(androidx.biometric.BiometricPrompt.AuthenticationResult result) {
                                onConfirmed.run();
                            }
                        }
                );
                androidx.biometric.BiometricPrompt.PromptInfo info = new androidx.biometric.BiometricPrompt.PromptInfo.Builder()
                        .setTitle(SpiderStrings.SECURITY_MAX_OFF_TITLE)
                        .setAllowedAuthenticators(androidx.biometric.BiometricManager.Authenticators.BIOMETRIC_STRONG
                                | androidx.biometric.BiometricManager.Authenticators.DEVICE_CREDENTIAL)
                        .build();
                prompt.authenticate(info);
                return;
            } catch (Throwable e) {
                FileLog.e(e);
            }
        }
        confirm(fragment, SpiderStrings.SECURITY_MAX_OFF_TITLE, "Подтвердите ослабление защиты.", onConfirmed);
    }

    /** Long press on the lock: this device's code and where it stands. */
    public static void showLockInfo(ChatActivity fragment) {
        Context context = fragment == null ? null : fragment.getParentActivity();
        if (context == null) {
            return;
        }
        final int account = fragment.getCurrentAccount();
        final long dialogId = fragment.getDialogId();
        SpiderAuto.Status status = SpiderAuto.status(account, dialogId);
        String code = status.myCode == null ? "—" : status.myCode;
        String state;
        if (!SpiderKeys.hasKeys(account, dialogId)) {
            state = SpiderAuto.isPrivateChat(dialogId) ? SpiderStrings.LOCK_STATE_WAIT_DM : SpiderStrings.LOCK_STATE_WAIT;
        } else if (Spidergram.isEncrypted(account, dialogId, fragment.getTopicId())) {
            state = SpiderStrings.LOCK_STATE_ON;
        } else {
            state = Spidergram.isForum(account, dialogId) ? SpiderStrings.LOCK_STATE_OFF_TOPIC : SpiderStrings.LOCK_STATE_OFF_CHAT;
        }
        AlertDialog.Builder builder = new AlertDialog.Builder(context, fragment.getResourceProvider());
        builder.setTitle(SpiderStrings.TITLE);
        if (SpiderKeys.hasKeys(account, dialogId)) {
            state += "\n\n" + SpiderRelay.stateLine();
        }
        builder.setMessage(String.format(SpiderStrings.LOCK_INFO, code, state));
        builder.setPositiveButton(SpiderStrings.OK, null);
        if (canManage(account, dialogId)) {
            builder.setNeutralButton(SpiderStrings.LOCK_SETTINGS, (dialog, which) -> show(fragment, dialogId));
        } else if (SpiderAuto.isAuto(account, dialogId)) {
            builder.setNeutralButton(SpiderStrings.DEVICES_SHORT, (dialog, which) -> showDevices(fragment, account, dialogId));
        }
        fragment.showDialog(builder.create());
    }

    // ---- ghost mode ------------------------------------------------------------------------------

    private static WeakReference<View> ghostButton = new WeakReference<>(null);
    private static long putOffShown;

    /** The ghost in the bar above the chat list: a tap switches the mode, a long one opens its settings. */
    public static void setUpGhost(BaseFragment fragment, View button) {
        ghostButton = new WeakReference<>(button);
        describeGhost();
        button.setOnClickListener(v -> onGhostClick(fragment));
        button.setOnLongClickListener(v -> {
            fragment.presentFragment(new SpiderGhostActivity());
            return true;
        });
    }

    /** What a screen reader says about it. */
    static void describeGhost() {
        View button = ghostButton.get();
        if (button != null) {
            button.setContentDescription(SpiderGhost.isOn() ? SpiderStrings.GHOST_DESC_ON : SpiderStrings.GHOST_DESC_OFF);
        }
    }

    static void onGhostClick(BaseFragment fragment) {
        boolean on = !SpiderGhost.isOn();
        SpiderGhost.setOn(on);
        describeGhost();
        try {
            BulletinFactory factory = BulletinFactory.of(fragment);
            Bulletin b;
            if (on) {
                b = factory.createSimpleBulletin(new SpiderGhostDrawable(), ghostText(SpiderGhost.parts()), SpiderStrings.GHOST_SET_UP, () -> fragment.presentFragment(new SpiderGhostActivity()));
            } else {
                b = factory.createSimpleBulletin(new SpiderGhostDrawable(), SpiderStrings.GHOST_OFF);
            }
            if (b.getLayout() instanceof Bulletin.LottieLayout) {
                TextView text = ((Bulletin.LottieLayout) b.getLayout()).textView;
                text.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14);
                text.setMaxLines(4);
            }
            b.show();
        } catch (Exception e) {
            FileLog.e(e);
        }
    }

    /** What nobody sees now, in words. */
    static String ghostText(int parts) {
        ArrayList<String> what = new ArrayList<>();
        if ((parts & SpiderGhost.ONLINE) != 0) {
            what.add(SpiderStrings.GHOST_YOU_ONLINE);
        }
        if ((parts & SpiderGhost.READ) != 0) {
            what.add(SpiderStrings.GHOST_YOU_READ);
        }
        if ((parts & SpiderGhost.TYPING) != 0) {
            what.add(SpiderStrings.GHOST_YOU_TYPE);
        }
        if ((parts & SpiderGhost.STORIES) != 0 && what.size() < 3) {
            what.add(SpiderStrings.GHOST_YOU_STORIES); // with everything on, the main three say enough
        }
        if (what.isEmpty()) {
            return SpiderStrings.GHOST_ON_NOTHING;
        }
        String last = what.remove(what.size() - 1);
        return String.format(SpiderStrings.GHOST_ON, what.isEmpty() ? last : android.text.TextUtils.join(", ", what) + " и " + last);
    }

    /** The row in Telegram's privacy settings. */
    public static String ghostTitle() {
        return SpiderStrings.GHOST;
    }

    public static String ghostValue() {
        return SpiderGhost.isOn() ? SpiderStrings.GHOST_VALUE_ON : SpiderStrings.GHOST_VALUE_OFF;
    }

    /** A chat's menu: «Показать, что прочитано». Whether it is shown is decided each time the menu opens. */
    public static ActionBarMenuItem.Item addGhostTell(ActionBarMenuItem menu, int id) {
        ActionBarMenuItem.Item item = menu.lazilyAddSubItem(id, R.drawable.msg_markread, SpiderStrings.GHOST_TELL);
        item.setVisibility(View.GONE);
        return item;
    }

    /** A chat's menu: «Не скрываться здесь». */
    public static ActionBarMenuItem.Item addGhostOpen(ActionBarMenuItem menu, int id) {
        ActionBarMenuItem.Item item = menu.lazilyAddSubItem(id, R.drawable.msg_view_file, SpiderStrings.GHOST_SHOW_HERE);
        item.setVisibility(View.GONE);
        return item;
    }

    /** The chat's menu is about to be shown. */
    public static void updateGhostRows(ChatActivity chat, ActionBarMenuItem.Item tell, ActionBarMenuItem.Item open) {
        final int account = chat.getCurrentAccount();
        final long dialogId = chat.getDialogId();
        if (tell != null) {
            tell.setVisibility(SpiderGhost.hidesReading(account, dialogId) && SpiderGhost.hasSecrets(account, dialogId, chat.getTopicId()) ? View.VISIBLE : View.GONE);
        }
        if (open != null) {
            boolean can = SpiderGhost.canHideIn(account, dialogId);
            open.setVisibility(can ? View.VISIBLE : View.GONE);
            if (can) {
                boolean shown = SpiderGhost.isOpen(account, dialogId);
                open.setText(shown ? SpiderStrings.GHOST_HIDE_HERE : SpiderStrings.GHOST_SHOW_HERE);
                open.setIcon(shown ? R.drawable.msg_stories_stealth2 : R.drawable.msg_view_file);
            }
        }
    }

    public static void onGhostTell(ChatActivity chat) {
        SpiderGhost.tell(chat.getCurrentAccount(), chat.getDialogId(), chat.getTopicId());
        bulletin(chat, SpiderStrings.GHOST_TOLD);
    }

    public static void onGhostOpen(ChatActivity chat) {
        final int account = chat.getCurrentAccount();
        final long dialogId = chat.getDialogId();
        final boolean open = !SpiderGhost.isOpen(account, dialogId);
        SpiderGhost.setOpen(account, dialogId, open);
        if (open) {
            SpiderGhost.onChatOpened(account, dialogId, chat.getTopicId()); // it is on the screen: what was read is told
        }
        bulletin(chat, open ? SpiderStrings.GHOST_SHOWN_HERE : SpiderStrings.GHOST_HIDDEN_HERE);
    }

    /** SpiderGhost: a message is sent a little later, unnoticed. Until then the chat does not show it, so it is said. */
    static void onPutOff(int account, long dialogId) {
        AndroidUtilities.runOnUIThread(() -> {
            ChatActivity chat = chatOnScreen();
            long now = SystemClock.elapsedRealtime();
            if (chat == null || chat.isPaused() || chat.getCurrentAccount() != account || chat.getDialogId() != dialogId
                    || putOffShown != 0 && now - putOffShown < SpiderGhost.LATER_SECONDS * 1000L) {
                return;
            }
            putOffShown = now;
            bulletin(chat, SpiderStrings.GHOST_PUT_OFF);
        });
    }

    // ---- lock next to the time of a message ------------------------------------------------------

    /**
     * The time line of a message bubble: «изменено» becomes «изм.», and an encrypted message gets
     * a small lock right before the time, after the edited mark.
     */
    public static CharSequence decorateTime(MessageObject message, String timeString, boolean edited) {
        if (timeString == null) {
            return null;
        }
        String text = timeString;
        int lockAt = 0;
        if (edited) {
            String label = LocaleController.getString(R.string.EditedMessage);
            if (label != null && !label.isEmpty() && text.startsWith(label)) {
                String shortLabel = shortEdited(label);
                text = shortLabel + text.substring(label.length());
                lockAt = shortLabel.length();
                if (lockAt < text.length() && text.charAt(lockAt) == ' ') {
                    lockAt++;
                }
            }
        }
        int flags = message != null && message.messageOwner != null && message.getId() != 0
                ? SpiderMarks.flagsOf(message.currentAccount, message.getDialogId(), message.getId())
                : 0;
        String badge = null;
        if ((flags & SpiderMarks.FLAG_AUTHOR_UNVERIFIED) != 0) {
            badge = "⚠ " + SpiderStrings.BADGE_UNVERIFIED_AUTHOR;
        } else if ((flags & SpiderMarks.FLAG_LEGACY_FORMAT) != 0) {
            badge = SpiderStrings.BADGE_LEGACY_FORMAT;
        } else if ((flags & SpiderMarks.FLAG_ADMIN_TRANSFERRED) != 0) {
            badge = SpiderStrings.BADGE_ADMIN_TRANSFERRED;
        }
        if (badge != null) {
            return badge + " · " + text;
        }
        String later = SpiderLater.mark(message);
        if (later != null) {
            return later + " · " + text;
        }
        if (!wasEncrypted(message)) {
            return text;
        }
        SpannableStringBuilder sb = new SpannableStringBuilder(text);
        sb.insert(lockAt, SpiderLockSpan.PLACEHOLDER);
        sb.setSpan(new SpiderLockSpan(message), lockAt, lockAt + SpiderLockSpan.PLACEHOLDER.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        return sb;
    }

    /** «изменено» (or the pre-reform «измѣнено») → «изм.»; other languages keep their word. */
    static String shortEdited(String label) {
        if (label.length() > 4 && label.toLowerCase(Locale.ROOT).startsWith("изм")) {
            return label.substring(0, 3) + ".";
        }
        return label;
    }

    /** The lock next to a message: it came encrypted, and from whom it says. */
    static boolean wasEncrypted(MessageObject message) {
        // legacy post-v2, unverified author, or unsigned admin transfer: never show trusted lock
        return cameEncrypted(message) && !(message.getId() != 0 && SpiderMarks.hasUntrustedFlag(message.currentAccount, message.getDialogId(), message.getId()));
    }

    /** It travelled encrypted, whoever wrote it: its text stays on this phone. */
    static boolean cameEncrypted(MessageObject message) {
        if (message == null || message.messageOwner == null || message.scheduled) {
            return false;
        }
        int account = message.currentAccount;
        long dialogId = message.getDialogId();
        int id = message.getId();
        if (id != 0 && SpiderMarks.isEncrypted(account, dialogId, id)) {
            return true; // also covers encrypted messages forwarded into Saved Messages or other chats
        }
        if (id > 0) {
            return false;
        }
        if (Spidergram.leftEncrypted(message.messageOwner)) {
            return true;
        }
        if (!message.isOut()) {
            return false;
        }
        // B4: match how this unsent message will actually leave the device (recorded at send time, unless alwaysEncrypt forces encryption).
        Boolean recorded = message.messageOwner.random_id == 0L ? null
                : SpiderMarks.outgoingEncryption(account, message.messageOwner.random_id);
        if (recorded != null) {
            return recorded || SpiderSecurityPrefs.isAlwaysEncrypt(account, dialogId);
        }
        if (!Spidergram.isSupportedDialog(account, dialogId)) {
            return false;
        }
        return Spidergram.isEncrypted(account, dialogId, message.getTopicId());
    }

    // ---- admins' menu ---------------------------------------------------------------------------

    /** The unified "Защита чата" screen of this chat (available to all participants in encrypted chats). */
    public static void show(final ChatActivity fragment, final long dialogId) {
        if (fragment == null || fragment.getParentActivity() == null) {
            return;
        }
        int account = fragment.getCurrentAccount();
        if (!canManage(account, dialogId) && !showsLock(account, dialogId)) {
            return;
        }
        fragment.presentFragment(new SpiderEncryptionActivity(dialogId));
    }

    // ---- devices and approvals ------------------------------------------------------------------

    /** The chat that is on screen now, to show approval prompts while it is open. */
    private static WeakReference<ChatActivity> current = new WeakReference<>(null);
    /** The same, also for the chat's list of scheduled messages. */
    private static WeakReference<ChatActivity> resumed = new WeakReference<>(null);
    /** Prompts already shown in this run of the app ("ownerUid:dialogId/deviceKey:sentKey"), so a "Позже" sticks. */
    private static final HashSet<String> prompted = new HashSet<>();
    /** Last time ("ownerUid:dialogId" -> uptime ms) joining waited for the admin list. */
    private static final java.util.HashMap<String, Long> joinRetriedAt = new java.util.HashMap<>();
    private static final long JOIN_RETRY_COOLDOWN_MS = 10_000;

    static void forgetAccount(long ownerUid) {
        if (ownerUid == 0) {
            return;
        }
        final String prefix = ownerUid + ":";
        AndroidUtilities.runOnUIThread(() -> {
            prompted.removeIf(s -> s.startsWith(prefix));
            joinRetriedAt.keySet().removeIf(s -> s.startsWith(prefix));
        });
    }

    static void clearPrompted(long ownerUid, long dialogId) {
        if (ownerUid == 0) {
            return;
        }
        final String prefix = SpiderKeys.chatKey(ownerUid, dialogId) + "/";
        AndroidUtilities.runOnUIThread(() -> prompted.removeIf(s -> s.startsWith(prefix)));
    }

    /** ChatActivity.onResume. */
    public static void onChatResumed(ChatActivity fragment) {
        if (fragment == null || fragment.isInPreviewMode()) {
            return;
        }
        resumed = new WeakReference<>(fragment);
        if (fragment.getChatMode() != ChatActivity.MODE_DEFAULT) {
            return;
        }
        int account = fragment.getCurrentAccount();
        long uid = SpiderKeys.uidOf(account);
        long dialogId = fragment.getDialogId();
        current = new WeakReference<>(fragment);
        SpiderNotesUi.look();
        SpiderRelay.wake();
        SpiderKeys.prune();
        SpiderGhost.onChatOpened(account, dialogId, fragment.getTopicId());
        if (SpiderKeys.mayRetryUnreadable()) {
            Utilities.globalQueue.postRunnable(() -> {
                if (SpiderKeys.retryUnreadable()) {
                    AndroidUtilities.runOnUIThread(() -> onKeysChanged(uid, dialogId)); // the Keystore works again, the keys are back
                }
            });
        }
        tryJoin(fragment, dialogId);
        SpiderAuto.onChatOpened(account, dialogId);
        if (SpiderAuto.isAuto(account, dialogId) && !SpiderAuto.isCheckingAdmins(uid, dialogId)) {
            AndroidUtilities.runOnUIThread(() -> showPrompt(fragment), 600);
        }
        if (dialogId > 0 && SpiderAuto.isAuto(account, dialogId)) {
            AndroidUtilities.runOnUIThread(() -> showDeviceNotices(uid, dialogId), 700);
            AndroidUtilities.runOnUIThread(() -> showHistoryOfferBanner(uid, dialogId), 1100);
        }
    }

    private static void showHistoryOfferBanner(long ownerUid, long dialogId) {
        final ChatActivity fragment = current.get();
        if (!matchesOpen(fragment, ownerUid, dialogId) || fragment.isPaused() || fragment != chatOnScreen()) {
            return;
        }
        final int account = fragment.getCurrentAccount();
        List<SpiderAuto.Device> offers = SpiderAuto.pendingHistoryOffers(account, dialogId);
        if (offers.isEmpty()) {
            return;
        }
        final SpiderAuto.Device d = offers.get(0);
        try {
            BulletinFactory.of(fragment).createSimpleBulletin(
                    R.raw.contact_check,
                    String.format(SpiderStrings.SECURITY_HISTORY_OFFER_TEXT, d.code),
                    SpiderStrings.SECURITY_HISTORY_OFFER_BTN,
                    () -> Utilities.globalQueue.postRunnable(() -> {
                        boolean ok = SpiderAuto.sendOwnHistoryToDevice(account, dialogId, d.key);
                        AndroidUtilities.runOnUIThread(() -> bulletin(fragment, ok ? SpiderStrings.SECURITY_HISTORY_SENT : SpiderStrings.SECURITY_HISTORY_FAILED));
                    })
            ).show();
        } catch (Exception ignore) {
        }
    }

    /** The chat (or its scheduled messages) that is the topmost screen, or null. */
    static ChatActivity chatOnScreen() {
        try {
            ChatActivity fragment = resumed.get();
            return fragment == null || fragment.isFinished || fragment.getParentLayout() == null || fragment.getParentLayout().getLastFragment() != fragment ? null : fragment;
        } catch (Exception e) {
            return null; // read from other threads while the screens change
        }
    }

    /** The topic that is open, if this chat is on screen (0 if not: the chat itself). */
    static long topicOnScreen(int account, long dialogId) {
        ChatActivity fragment = resumed.get();
        return fragment != null && fragment.getCurrentAccount() == account && fragment.getDialogId() == dialogId ? fragment.getTopicId() : 0;
    }

    /** The chat on screen (null if none): the backup channel polls faster while one is open. */
    static void redrawLater(final int account, final long dialogId, final int msgId) {
        AndroidUtilities.runOnUIThread(() -> {
            ChatActivity chat = resumed.get();
            if (chat != null && chat.getCurrentAccount() == account && chat.getDialogId() == dialogId) {
                chat.updateVisibleRows(m -> m != null && m.scheduled && m.getId() == msgId);
            }
        });
    }

    static SpiderKeys.ChatRef openChatRef() {
        try {
            ChatActivity fragment = current.get();
            if (fragment == null || fragment.isFinished || fragment.getParentLayout() == null || fragment.getParentLayout().getLastFragment() != fragment) {
                return null;
            }
            long uid = SpiderKeys.uidOf(fragment.getCurrentAccount());
            long dialogId = fragment.getDialogId();
            return uid == 0 || dialogId == 0 ? null : new SpiderKeys.ChatRef(uid, dialogId);
        } catch (Exception e) {
            return null; // read from the backup channel's thread while the screens change
        }
    }

    /** SpiderCircle: this phone takes part now, or does not any more. */
    static void onCircle() {
        SpiderNotesUi.look();
        SpiderCircleActivity.onChanged();
    }

    /** The row in the settings. */
    public static String circleTitle() {
        return SpiderStrings.CIRCLE;
    }

    public static String circleValue() {
        return SpiderCircle.enabled() ? SpiderStrings.GHOST_VALUE_ON : SpiderStrings.GHOST_VALUE_OFF;
    }

    /** What a screen reader calls a status that has come from Spidergram. */
    public static String statusTitle() {
        return SpiderStrings.STATUS;
    }

    /** A status or a colour has been chosen that Telegram does not know of: who is going to see it. Once. */
    static void explainLook() {
        if (SpiderCircle.isLookExplained()) {
            return;
        }
        AndroidUtilities.runOnUIThread(() -> {
            BaseFragment fragment = LaunchActivity.getSafeLastFragment();
            if (fragment == null || fragment.isPaused() || SpiderCircle.isLookExplained()) {
                return;
            }
            if (!(fragment instanceof SpiderCircleActivity)) { // it says so itself
                bulletin(fragment, SpiderStrings.LOOK_FIRST);
            }
            SpiderCircle.setLookExplained();
        }, 700);
    }

    /** Somebody's status has been tapped. For one of Telegram's own an offer of Telegram Premium comes up here. */
    public static void explainStatus(BaseFragment fragment) {
        bulletin(fragment, SpiderStrings.STATUS_OURS);
    }

    /** The backup channel came up or went down: while Telegram is not connected, the header of the chat depends on it. */
    static void onRelayHealth() {
        for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
            if (UserConfig.getInstance(a).isClientActivated()) {
                NotificationCenter.getInstance(a).postNotificationName(NotificationCenter.didUpdateConnectionState);
            }
        }
    }

    private static void redrawOpenChat() {
        ChatActivity fragment = current.get();
        org.telegram.ui.Components.RecyclerListView list = fragment == null ? null : fragment.getChatListView();
        if (list == null) {
            return;
        }
        for (int i = 0; i < list.getChildCount(); i++) {
            list.getChildAt(i).invalidate();
        }
    }

    private static boolean matchesOpen(ChatActivity fragment, long ownerUid, long dialogId) {
        return fragment != null && fragment.getDialogId() == dialogId && SpiderKeys.uidOf(fragment.getCurrentAccount()) == ownerUid;
    }

    /** These messages have been read (ours by somebody: the second tick), shown if their chat is open. */
    static void showRead(long ownerUid, long dialogId, List<Integer> ids) {
        ChatActivity fragment = current.get();
        if (!matchesOpen(fragment, ownerUid, dialogId)) {
            return;
        }
        for (MessageObject o : fragment.messages) {
            if (o != null && o.messageOwner != null && ids.contains(o.getId())) {
                o.setIsRead();
            }
        }
        redrawOpenChat();
    }

    /** An admin turned encryption on here: this device joins by itself (and the lock appears). */
    private static void tryJoin(ChatActivity fragment, long dialogId) {
        int account = fragment.getCurrentAccount();
        long uid = SpiderKeys.uidOf(account);
        int result = SpiderAuto.maybeJoin(account, dialogId);
        if (result == SpiderAuto.JOINED) {
            refresh(fragment);
            bulletin(fragment, SpiderStrings.AUTO_JOINED);
            rereadOpenChat(uid, dialogId);
        } else if (result == SpiderAuto.JOIN_LATER) {
            String ck = SpiderKeys.chatKey(uid, dialogId);
            long nowMs = android.os.SystemClock.uptimeMillis();
            Long prev = joinRetriedAt.get(ck);
            if (prev == null || nowMs - prev >= JOIN_RETRY_COOLDOWN_MS) {
                joinRetriedAt.put(ck, nowMs);
                // The admin/participant list is being loaded: look again in a moment.
                AndroidUtilities.runOnUIThread(() -> {
                    if (!fragment.isPaused() && matchesOpen(fragment, uid, dialogId) && SpiderAuto.maybeJoin(account, dialogId) == SpiderAuto.JOINED) {
                        refresh(fragment);
                        bulletin(fragment, SpiderStrings.AUTO_JOINED);
                        rereadOpenChat(uid, dialogId);
                        AndroidUtilities.runOnUIThread(() -> showPrompt(fragment), 600);
                    }
                }, 3000);
            }
        }
    }

    /** Someone new was seen using Spidergram in a chat (UI thread): if it is open, maybe join now. */
    static void onSpiderSender(long ownerUid, long dialogId) {
        ChatActivity fragment = current.get();
        if (matchesOpen(fragment, ownerUid, dialogId) && !fragment.isPaused() && !SpiderAuto.isAuto(ownerUid, dialogId)) {
            tryJoin(fragment, dialogId);
            if (SpiderAuto.isAuto(ownerUid, dialogId)) {
                AndroidUtilities.runOnUIThread(() -> showPrompt(fragment), 600);
            }
        }
    }

    /** The keys of a chat changed (called on the UI thread): refresh the lock if that chat is open. */
    static void onKeysChanged(long ownerUid, long dialogId) {
        ChatActivity fragment = current.get();
        if (matchesOpen(fragment, ownerUid, dialogId)) {
            refresh(fragment);
            rereadOpenChat(ownerUid, dialogId);
        }
        SpiderEncryptionActivity.onStateChanged(ownerUid, dialogId);
    }

    /**
     * This device has just joined or got a key: messages of the open chat that still show ciphertext
     * are read from the database again (reading decrypts them and handles the key exchange), so
     * nobody has to leave the chat and come back.
     */
    private static void rereadOpenChat(final long ownerUid, final long dialogId) {
        rereadOpenChat(ownerUid, dialogId, false);
    }

    private static void rereadOpenChat(final long ownerUid, final long dialogId, final boolean retried) {
        // A moment later: what came last has to be in the database first.
        AndroidUtilities.runOnUIThread(() -> {
            final ChatActivity fragment = current.get();
            if (!matchesOpen(fragment, ownerUid, dialogId) || fragment.isFinished) {
                return;
            }
            final int account = fragment.getCurrentAccount();
            final ArrayList<MessageObject> old = new ArrayList<>();
            for (MessageObject o : fragment.messages) {
                if (o != null && o.messageOwner != null && o.getId() > 0 && SpiderCodec.looksEncrypted(o.messageOwner.message)) {
                    old.add(o);
                }
            }
            if (old.isEmpty()) {
                return;
            }
            Utilities.globalQueue.postRunnable(() -> {
                final ArrayList<MessageObject> fresh = new ArrayList<>();
                boolean hadMissing = false;
                // Oldest first: a key has to be read before the messages under it.
                for (int i = old.size() - 1; i >= 0; i--) {
                    try {
                        TLRPC.Message before = old.get(i).messageOwner;
                        TLRPC.Message m = MessagesStorage.getInstance(account).getMessage(dialogId, before.id);
                        if (m == null) {
                            hadMissing = true;
                            continue;
                        }
                        if (SpiderCodec.looksEncrypted(m.message)) {
                            continue;
                        }
                        m.id = before.id;
                        m.date = before.date;
                        m.dialog_id = dialogId;
                        m.out = before.out;
                        m.unread = before.unread;
                        m.media_unread = before.media_unread;
                        fresh.add(new MessageObject(account, m, true, true));
                    } catch (Throwable e) {
                        FileLog.e(e);
                    }
                }
                if (!fresh.isEmpty()) {
                    AndroidUtilities.runOnUIThread(() -> NotificationCenter.getInstance(account).postNotificationName(NotificationCenter.replaceMessagesObjects, dialogId, fresh, false));
                }
                if (hadMissing && !retried) {
                    // Messages just received from network may not have flushed to SQLite yet: retry once.
                    AndroidUtilities.runOnUIThread(() -> rereadOpenChat(ownerUid, dialogId, true), 1500);
                }
            });
        }, retried ? 0 : 700);
    }

    /** A device asks for a decision in this chat (called on the UI thread). */
    static void onDecisionNeeded(long ownerUid, long dialogId) {
        ChatActivity fragment = current.get();
        if (matchesOpen(fragment, ownerUid, dialogId) && !fragment.isPaused()) {
            showPrompt(fragment);
        }
    }

    /**
     * The other person of a private chat (or our own account) has a new device: said once, without a question,
     * and only when the chat is really on screen; until then it is kept (UI thread).
     */
    static void showDeviceNotices(long ownerUid, long dialogId) {
        final ChatActivity fragment = current.get();
        if (!matchesOpen(fragment, ownerUid, dialogId) || fragment.isPaused() || fragment != chatOnScreen()) {
            return;
        }
        final int account = fragment.getCurrentAccount();
        List<SpiderAuto.Device> devices = SpiderAuto.takeNotices(ownerUid, dialogId);
        if (devices.isEmpty()) {
            return;
        }
        SpiderAuto.Device d = devices.get(0);
        String text;
        if (devices.size() > 1) {
            text = String.format(SpiderStrings.DM_NEW_DEVICES_BULLETIN, devices.size());
        } else if (d.myAccount) {
            text = String.format(d.historical ? SpiderStrings.DM_MY_OTHER_DEVICE_BULLETIN : SpiderStrings.DM_MY_NEW_DEVICE_BULLETIN, d.code);
        } else {
            text = String.format(d.historical ? SpiderStrings.DM_OTHER_DEVICE_BULLETIN : SpiderStrings.DM_NEW_DEVICE_BULLETIN, SpiderAuto.name(account, d.userId), d.code);
        }
        try {
            BulletinFactory.of(fragment).createSimpleBulletin(R.raw.contact_check, text, SpiderStrings.DEVICES_SHORT, () -> showDevices(fragment, account, dialogId)).show();
        } catch (Exception ignore) {
        }
    }

    /**
     * Who decides about whom: admins about every new device; everyone about new devices of their
     * own account and about whoever sent them the chat key (to accept it).
     */
    private static boolean mayDecide(int account, long dialogId, SpiderAuto.Device d) {
        return d.myAccount || d.sentKey || canManage(account, dialogId);
    }

    /** Non-admins in groups may also locally reject an auto-accepted admin whose key they took on join. */
    private static boolean mayReject(int account, long dialogId, SpiderAuto.Device d) {
        return mayDecide(account, dialogId, d) || d.autoAccepted;
    }

    private static Runnable promptRetry;

    private static void showPrompt(ChatActivity fragment) {
        showPrompt(fragment, false);
    }

    /**
     * Asks about the next device that waits for this person's decision; false if there is none (or
     * it cannot be shown now). If asked for (a tap on the lock), one put off with «Позже» comes back.
     */
    private static boolean showPrompt(ChatActivity fragment, boolean asked) {
        Context context = fragment.getParentActivity();
        if (context == null || fragment.isPaused() || fragment.isInPreviewMode()) {
            return false;
        }
        final int account = fragment.getCurrentAccount();
        final long uid = SpiderKeys.uidOf(account);
        final long dialogId = fragment.getDialogId();
        if (!asked && SpiderAuto.isCheckingAdmins(uid, dialogId)) {
            return false;
        }
        final String keyPrefix = SpiderKeys.chatKey(uid, dialogId) + "/";
        SpiderAuto.Device next = null;
        for (SpiderAuto.Device d : SpiderAuto.needsDecision(account, dialogId)) {
            if (!asked && d.historical && !d.sentKey) {
                continue; // old pre-existing device from history must not trigger a "new device" popup
            }
            String pk = keyPrefix + d.key + (d.sentKey ? ":k" : "");
            if (mayDecide(account, dialogId, d) && (asked || !prompted.contains(pk))) {
                next = d;
                break;
            }
        }
        if (next == null) {
            return false;
        }
        if (fragment.getVisibleDialog() != null) {
            // Another window is open: the question must not get lost because of it.
            if (promptRetry != null) {
                AndroidUtilities.cancelRunOnUIThread(promptRetry);
            }
            promptRetry = () -> showPrompt(fragment);
            AndroidUtilities.runOnUIThread(promptRetry, 1000);
            return false;
        }
        final SpiderAuto.Device d = next;
        prompted.add(keyPrefix + d.key + (d.sentKey ? ":k" : ""));
        String text;
        if (d.myAccount) {
            text = String.format(SpiderStrings.PROMPT_MY_ACCOUNT, d.fullCode);
        } else if (d.sentKey) {
            text = String.format(SpiderStrings.PROMPT_SENT_KEY, SpiderAuto.name(account, d.userId), d.fullCode);
        } else {
            text = String.format(SpiderStrings.PROMPT_OTHER, SpiderAuto.name(account, d.userId), d.fullCode);
            if (d.ownerHasOther) {
                text += String.format(SpiderStrings.PROMPT_OTHER_HAS_OTHER, SpiderAuto.name(account, d.userId));
            }
        }
        AlertDialog.Builder builder = new AlertDialog.Builder(context, fragment.getResourceProvider());
        builder.setTitle(SpiderStrings.PROMPT_TITLE);
        builder.setMessage(text);
        builder.setPositiveButton(SpiderStrings.APPROVE, (dialog, which) -> doApprove(fragment, account, dialogId, d));
        builder.setNeutralButton(SpiderStrings.REJECT, (dialog, which) -> askReject(fragment, account, dialogId, d));
        builder.setNegativeButton(SpiderStrings.LATER, null);
        fragment.showDialog(builder.create(), dialog -> AndroidUtilities.runOnUIThread(() -> showPrompt(fragment), 300));
        return true;
    }

    static void showDevices(BaseFragment fragment, int account, long dialogId) {
        Context context = fragment.getParentActivity();
        if (context == null) {
            return;
        }
        SpiderAuto.Status status = SpiderAuto.status(account, dialogId);
        final List<SpiderAuto.Device> list = SpiderAuto.devices(account, dialogId);
        String head = String.format(SpiderStrings.DEVICES_HEAD, status.myCode == null ? "—" : status.myCode);
        if (list.isEmpty()) {
            head += SpiderStrings.DEVICES_EMPTY;
        }
        CharSequence[] items = new CharSequence[list.size()];
        for (int i = 0; i < list.size(); i++) {
            SpiderAuto.Device d = list.get(i);
            String mark;
            if (d.state == SpiderAuto.STATE_TRUSTED) {
                mark = d.autoTrusted && !d.verified ? "🔓 " : "✅ ";
            } else if (d.state == SpiderAuto.STATE_REJECTED) {
                mark = "⛔ ";
            } else {
                mark = "⏳ ";
            }
            items[i] = mark + deviceName(account, d) + " · " + d.code + (d.left ? SpiderStrings.DEVICE_LEFT : "");
        }
        AlertDialog.Builder builder = new AlertDialog.Builder(context, fragment.getResourceProvider());
        builder.setTitle(SpiderStrings.DEVICES);
        builder.setMessage(head);
        builder.setItems(items, (dialog, which) -> {
            if (which >= 0 && which < list.size()) {
                showDevice(fragment, account, dialogId, list.get(which));
            }
        });
        builder.setPositiveButton(SpiderStrings.OK, null);
        fragment.showDialog(builder.create());
    }

    static void showDevice(BaseFragment fragment, int account, long dialogId, SpiderAuto.Device d) {
        Context context = fragment.getParentActivity();
        if (context == null) {
            return;
        }
        boolean hasKeys = SpiderKeys.hasKeys(account, dialogId);
        long uid = SpiderKeys.uidOf(account);
        boolean v2Fresh = SpiderV2Manager.isV2Chat(uid, dialogId) && (SpiderAuto.isPrivateChat(dialogId) || canManage(account, dialogId));
        boolean decide = mayDecide(account, dialogId, d);
        boolean canAct = decide && (hasKeys || d.sentKey || v2Fresh);
        boolean canReject = mayReject(account, dialogId, d) && (hasKeys || d.sentKey || v2Fresh);
        String state;
        if (d.state == SpiderAuto.STATE_TRUSTED) {
            if (d.autoTrusted) {
                state = d.verified ? SpiderStrings.DEVICE_VERIFIED : SpiderStrings.DEVICE_AUTO_UNVERIFIED;
            } else {
                state = d.approvedByUser == 0 ? SpiderStrings.DEVICE_TRUSTED : String.format(SpiderStrings.DEVICE_TRUSTED_BY, approverName(account, d.approvedByUser));
                if (d.verified && d.approvedByUser != UserConfig.getInstance(account).getClientUserId()) {
                    state += "\n\n" + SpiderStrings.DEVICE_VERIFIED;
                }
            }
        } else if (d.state == SpiderAuto.STATE_REJECTED) {
            state = SpiderStrings.DEVICE_REJECTED;
        } else if (d.myAccount && d.historical) {
            state = canReject ? SpiderStrings.DEVICE_PENDING_OLD_MY : SpiderStrings.DEVICE_PENDING_OLD_MY_NO_ACT;
        } else {
            state = d.unsaid ? SpiderStrings.DEVICE_PENDING_UNSAID : d.ownerHasOther && !d.myAccount ? SpiderStrings.DEVICE_PENDING_HAS_OTHER : SpiderStrings.DEVICE_PENDING;
        }
        if (decide && !canAct && d.state == SpiderAuto.STATE_PENDING) {
            state += "\n\n" + SpiderStrings.DEVICE_PENDING_WAIT_KEY;
        }
        AlertDialog.Builder builder = new AlertDialog.Builder(context, fragment.getResourceProvider());
        builder.setTitle(deviceName(account, d));
        String bodyText = String.format(SpiderStrings.DEVICE_CODE, d.fullCode) + state
                + (decide || d.autoAccepted || SpiderAuto.isPrivateChat(dialogId) ? "" : SpiderStrings.DEVICE_ADMINS_DECIDE);
        boolean canOfferAdminHistory = !SpiderAuto.isPrivateChat(dialogId)
                && canManage(account, dialogId)
                && d.state == SpiderAuto.STATE_TRUSTED
                && !d.left
                && SpiderArchive.hasAnyRecords(SpiderKeys.uidOf(account));
        final AlertDialog[] holder = new AlertDialog[1];
        if (canOfferAdminHistory) {
            ScrollView scroll = new ScrollView(context);
            LinearLayout box = new LinearLayout(context);
            box.setOrientation(LinearLayout.VERTICAL);
            box.setPadding(AndroidUtilities.dp(24), AndroidUtilities.dp(6), AndroidUtilities.dp(24), AndroidUtilities.dp(8));

            TextView msgView = new TextView(context);
            msgView.setText(bodyText);
            msgView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15);
            msgView.setTextColor(Theme.getColor(Theme.key_dialogTextBlack, fragment.getResourceProvider()));
            msgView.setSingleLine(false);
            box.addView(msgView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

            TextView histBtn = new TextView(context);
            histBtn.setText(SpiderStrings.ADMIN_HISTORY_BTN);
            histBtn.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14);
            histBtn.setTypeface(AndroidUtilities.bold());
            histBtn.setGravity(Gravity.CENTER);
            histBtn.setSingleLine(false);
            histBtn.setMinHeight(AndroidUtilities.dp(40));
            histBtn.setPadding(AndroidUtilities.dp(16), AndroidUtilities.dp(9), AndroidUtilities.dp(16), AndroidUtilities.dp(9));
            histBtn.setTextColor(Theme.getColor(Theme.key_featuredStickers_buttonText, fragment.getResourceProvider()));
            histBtn.setBackground(Theme.createSimpleSelectorRoundRectDrawable(
                    AndroidUtilities.dp(8),
                    Theme.getColor(Theme.key_featuredStickers_addButton, fragment.getResourceProvider()),
                    Theme.getColor(Theme.key_featuredStickers_addButtonPressed, fragment.getResourceProvider())));
            histBtn.setOnClickListener(v -> {
                if (holder[0] != null) {
                    holder[0].dismiss();
                }
                askAdminHistory(fragment, account, dialogId, d);
            });
            box.addView(histBtn, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 14, 0, 0));

            scroll.addView(box, new ScrollView.LayoutParams(ScrollView.LayoutParams.MATCH_PARENT, ScrollView.LayoutParams.WRAP_CONTENT));
            builder.setView(scroll);
        } else {
            builder.setMessage(bodyText);
        }
        if (canAct && d.state == SpiderAuto.STATE_PENDING) {
            builder.setPositiveButton(SpiderStrings.APPROVE, (dialog, which) -> askApprove(fragment, account, dialogId, d));
        } else if (d.state == SpiderAuto.STATE_TRUSTED) {
            final boolean nextVerified = !d.verified;
            builder.setPositiveButton(nextVerified ? SpiderStrings.VERIFY : SpiderStrings.UNVERIFY, (dialog, which) -> {
                SpiderAuto.setVerified(account, dialogId, d.key, nextVerified);
                refresh(fragment);
                bulletin(fragment, nextVerified ? SpiderStrings.VERIFIED_DONE : SpiderStrings.UNVERIFIED_DONE);
            });
        }
        if (canReject && d.state != SpiderAuto.STATE_REJECTED) {
            builder.setNeutralButton(SpiderStrings.REJECT, (dialog, which) -> askReject(fragment, account, dialogId, d));
        }
        builder.setNegativeButton(canAct || canReject || d.state == SpiderAuto.STATE_TRUSTED ? SpiderStrings.CANCEL : SpiderStrings.OK, null);
        holder[0] = builder.create();
        fragment.showDialog(holder[0]);
    }

    /** Explicit opt-in admin 30-day group history transfer confirmation (never sent automatically). */
    static void askAdminHistory(BaseFragment fragment, int account, long dialogId, SpiderAuto.Device d) {
        if (fragment == null || d == null || SpiderAuto.isPrivateChat(dialogId) || !canManage(account, dialogId)) {
            return;
        }
        String text = String.format(SpiderStrings.ADMIN_HISTORY_CONFIRM, deviceName(account, d), d.code);
        confirm(fragment, SpiderStrings.ADMIN_HISTORY_TITLE, text, () -> {
            Utilities.globalQueue.postRunnable(() -> {
                int res = SpiderAuto.sendAdminHistoryToDevice(account, dialogId, d.key);
                AndroidUtilities.runOnUIThread(() -> {
                    String msg = res > 0 ? SpiderStrings.ADMIN_HISTORY_SENT
                            : res == 0 ? SpiderStrings.ADMIN_HISTORY_EMPTY
                            : SpiderStrings.ADMIN_HISTORY_FAILED;
                    bulletin(fragment, msg);
                });
            });
        });
    }

    static void askApprove(BaseFragment fragment, int account, long dialogId, SpiderAuto.Device d) {
        String text = d.ownerHasOther && !d.myAccount
                ? String.format(SpiderStrings.APPROVE_CONFIRM_HAS_OTHER, SpiderAuto.name(account, d.userId), d.fullCode)
                : String.format(SpiderStrings.APPROVE_CONFIRM, d.fullCode);
        confirm(fragment, SpiderStrings.APPROVE, text, () -> doApprove(fragment, account, dialogId, d));
    }

    private static void doApprove(BaseFragment fragment, int account, long dialogId, SpiderAuto.Device d) {
        String result = SpiderAuto.approve(account, dialogId, d.key);
        refresh(fragment);
        if (result == null) {
            long uid = SpiderKeys.uidOf(account);
            rereadOpenChat(uid, dialogId); // the key that device sent may have been waiting for this
            if (!SpiderAuto.isPrivateChat(dialogId) && canManage(account, dialogId) && !d.left && SpiderArchive.hasAnyRecords(uid)) {
                try {
                    BulletinFactory.of(fragment).createSimpleBulletin(
                            R.raw.contact_check,
                            SpiderStrings.APPROVED,
                            SpiderStrings.ADMIN_HISTORY_BTN,
                            () -> askAdminHistory(fragment, account, dialogId, d)
                    ).show();
                } catch (Exception ignore) {
                    bulletin(fragment, SpiderStrings.APPROVED);
                }
            } else {
                bulletin(fragment, SpiderStrings.APPROVED);
            }
        } else if ("admin".equals(result)) {
            bulletin(fragment, SpiderStrings.APPROVE_ERR_ADMIN);
        } else if ("no_key".equals(result)) {
            bulletin(fragment, SpiderStrings.APPROVE_ERR_NO_KEY);
        } else if ("rejected".equals(result)) {
            bulletin(fragment, SpiderStrings.APPROVE_ERR_REJECTED);
        } else if ("not_saved".equals(result)) {
            bulletin(fragment, SpiderStrings.NOT_SAVED);
        } else {
            bulletin(fragment, SpiderStrings.APPROVE_ERR_GONE);
        }
    }

    static void askReject(BaseFragment fragment, int account, long dialogId, SpiderAuto.Device d) {
        boolean dm = SpiderAuto.isPrivateChat(dialogId);
        boolean localOnly = !dm && !d.myAccount && !canManage(account, dialogId);
        String text;
        if (dm) {
            text = SpiderStrings.REJECT_CONFIRM_DM;
            if (d.myAccount && d.historical) {
                text += SpiderStrings.REJECT_CONFIRM_DM_OLD_MY;
            }
        } else if (localOnly) {
            text = SpiderStrings.REJECT_CONFIRM_LOCAL;
        } else {
            text = SpiderStrings.REJECT_CONFIRM;
        }
        List<Long> also = SpiderAuto.wouldAlsoLose(account, dialogId, d.key);
        if (!also.isEmpty()) {
            StringBuilder names = new StringBuilder();
            for (Long uid : also) {
                if (names.length() > 0) {
                    names.append(", ");
                }
                names.append(SpiderAuto.name(account, uid));
            }
            text += String.format(SpiderStrings.REJECT_ALSO, names);
        }
        confirm(fragment, SpiderStrings.REJECT, text, () -> {
            boolean done = SpiderAuto.reject(account, dialogId, d.key);
            refresh(fragment);
            bulletin(fragment, done ? SpiderStrings.REJECTED_DONE : SpiderStrings.NOT_SAVED);
        });
    }

    private static String deviceName(int account, SpiderAuto.Device d) {
        return d.myAccount ? (d.historical ? SpiderStrings.DEVICE_MY_OLD_ACCOUNT : SpiderStrings.DEVICE_MY_ACCOUNT) : SpiderAuto.name(account, d.userId);
    }

    private static String approverName(int account, long uid) {
        return uid == UserConfig.getInstance(account).getClientUserId() ? "вы" : SpiderAuto.name(account, uid);
    }

    // ---- updates (Telegram settings → «Обновления Spidergram») -----------------------------------

    public static CharSequence updatesTitle() {
        return SpiderStrings.CHECK_UPDATES;
    }

    public static void checkUpdates(BaseFragment fragment) {
        final Context context = fragment == null ? null : fragment.getParentActivity();
        if (context == null) {
            return;
        }
        final ApplicationLoader loader = ApplicationLoader.applicationLoaderInstance;
        if (loader == null || !loader.isCustomUpdate()) {
            bulletin(fragment, SpiderStrings.UPDATE_UNAVAILABLE);
            return;
        }
        final int account = fragment.getCurrentAccount();
        loader.checkUpdate(true, () -> {
            BetaUpdate update = loader.getUpdate();
            if (update != null) {
                loader.showCustomUpdateAppPopup(context, update, account);
            } else {
                bulletin(fragment, Spidergram.updateCheckFailed ? SpiderStrings.UPDATE_FAILED : SpiderStrings.UPDATE_LATEST);
            }
        });
    }

    // ---- helpers --------------------------------------------------------------------------------

    private static void info(BaseFragment fragment, String title, String text) {
        Context context = fragment.getParentActivity();
        if (context == null) {
            return;
        }
        AlertDialog.Builder builder = new AlertDialog.Builder(context, fragment.getResourceProvider());
        builder.setTitle(title);
        builder.setMessage(text);
        builder.setPositiveButton(SpiderStrings.OK, null);
        fragment.showDialog(builder.create());
    }

    static void confirm(BaseFragment fragment, String title, String text, Runnable onYes) {
        Context context = fragment.getParentActivity();
        if (context == null) {
            return;
        }
        AlertDialog.Builder builder = new AlertDialog.Builder(context, fragment.getResourceProvider());
        builder.setTitle(title);
        builder.setMessage(text);
        builder.setPositiveButton(SpiderStrings.CONTINUE, (dialog, which) -> onYes.run());
        builder.setNegativeButton(SpiderStrings.CANCEL, null);
        fragment.showDialog(builder.create());
    }

    /** After a change: the lock of the open chat and the encryption screen show the new state. */
    static void refresh(BaseFragment fragment) {
        ChatActivity chat = fragment instanceof ChatActivity ? (ChatActivity) fragment : current.get();
        if (chat != null) {
            ChatActivityEnterView enterView = chat.getChatActivityEnterView();
            if (enterView != null) {
                enterView.updateFieldHint(false);
            }
            chat.updateSpiderBadge();
            NotificationCenter.getInstance(chat.getCurrentAccount()).postNotificationName(NotificationCenter.updateInterfaces, MessagesController.UPDATE_MASK_CHAT);
            NotificationCenter.getInstance(chat.getCurrentAccount()).postNotificationName(NotificationCenter.dialogsNeedReload); // the lock in the chat list
            SpiderEncryptionActivity.onStateChanged(SpiderKeys.uidOf(chat.getCurrentAccount()), chat.getDialogId());
        }
        if (fragment instanceof SpiderEncryptionActivity) {
            ((SpiderEncryptionActivity) fragment).update();
        }
    }

    static void bulletin(BaseFragment fragment, String text) {
        try {
            BulletinFactory.of(fragment).createSimpleBulletin(R.raw.contact_check, text).show();
        } catch (Exception ignore) {
        }
    }
}
