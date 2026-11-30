/*
 * Spidergram: end-to-end encryption for chosen Telegram group chats.
 * Licensed under GNU GPL v. 2 or later, like the rest of this source tree.
 */

package org.telegram.messenger.spidergram;

import android.content.Context;
import android.text.SpannableStringBuilder;
import android.text.Spanned;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.BetaUpdate;
import org.telegram.messenger.ChatObject;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.R;
import org.telegram.messenger.UserConfig;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ChatActivity;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.Components.ChatActivityEnterView;

import java.lang.ref.WeakReference;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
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

    /** Admins (and the creator) of the chat get the encryption menu; everyone else only the lock. */
    public static boolean canManage(int account, long dialogId) {
        if (!Spidergram.isSupportedDialog(dialogId)) {
            return false;
        }
        TLRPC.Chat chat = MessagesController.getInstance(account).getChat(-dialogId);
        return chat != null && (chat.creator || ChatObject.hasAdminRights(chat));
    }

    // ---- lock button next to the paperclip -------------------------------------------------------

    /** The lock is shown in chats where this device takes part in encryption. */
    public static boolean showsLock(int account, long dialogId) {
        return Spidergram.isSupportedDialog(dialogId) && (SpiderAuto.isAuto(dialogId) || SpiderKeys.hasKeys(dialogId));
    }

    /** {@link SpiderLockDrawable#CLOSED}, OPEN or WAITING for this chat and topic. */
    public static int lockState(int account, long dialogId, long topicId) {
        if (!SpiderKeys.hasKeys(dialogId)) {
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
        if (!SpiderKeys.hasKeys(dialogId)) {
            showLockInfo(fragment);
            return;
        }
        boolean plainNow = !Spidergram.isEncrypted(account, dialogId, topic);
        SpiderKeys.setTopicPlain(dialogId, topic, !plainNow);
        refresh(fragment);
        boolean forum = Spidergram.isForum(account, dialogId);
        String text = plainNow
                ? (forum ? SpiderStrings.LOCK_ON_TOPIC : SpiderStrings.LOCK_ON_CHAT)
                : (forum ? SpiderStrings.LOCK_OFF_TOPIC : SpiderStrings.LOCK_OFF_CHAT);
        bulletin(fragment, text);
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
        if (!SpiderKeys.hasKeys(dialogId)) {
            state = SpiderStrings.LOCK_STATE_WAIT;
        } else if (Spidergram.isEncrypted(account, dialogId, fragment.getTopicId())) {
            state = SpiderStrings.LOCK_STATE_ON;
        } else {
            state = Spidergram.isForum(account, dialogId) ? SpiderStrings.LOCK_STATE_OFF_TOPIC : SpiderStrings.LOCK_STATE_OFF_CHAT;
        }
        AlertDialog.Builder builder = new AlertDialog.Builder(context, fragment.getResourceProvider());
        builder.setTitle(SpiderStrings.TITLE);
        builder.setMessage(String.format(SpiderStrings.LOCK_INFO, code, state));
        builder.setPositiveButton(SpiderStrings.OK, null);
        if (canManage(account, dialogId)) {
            builder.setNeutralButton(SpiderStrings.LOCK_SETTINGS, (dialog, which) -> show(fragment, dialogId));
        } else if (SpiderAuto.isAuto(dialogId)) {
            builder.setNeutralButton(SpiderStrings.DEVICES_SHORT, (dialog, which) -> showDevices(fragment, account, dialogId));
        }
        fragment.showDialog(builder.create());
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
        if (!wasEncrypted(message)) {
            return text;
        }
        SpannableStringBuilder sb = new SpannableStringBuilder(text);
        sb.insert(lockAt, SpiderLockSpan.PLACEHOLDER);
        sb.setSpan(new SpiderLockSpan(), lockAt, lockAt + SpiderLockSpan.PLACEHOLDER.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        return sb;
    }

    /** «изменено» (or the pre-reform «измѣнено») → «изм.»; other languages keep their word. */
    static String shortEdited(String label) {
        if (label.length() > 4 && label.toLowerCase(Locale.ROOT).startsWith("изм")) {
            return label.substring(0, 3) + ".";
        }
        return label;
    }

    private static boolean wasEncrypted(MessageObject message) {
        if (message == null || message.messageOwner == null || message.scheduled) {
            return false;
        }
        long dialogId = message.getDialogId();
        if (!Spidergram.isSupportedDialog(dialogId)) {
            return false;
        }
        int id = message.getId();
        if (id > 0) {
            return SpiderMarks.isEncrypted(dialogId, id);
        }
        // Still being sent: it goes out the way this topic sends now.
        return message.isOut() && Spidergram.isEncrypted(message.currentAccount, dialogId, message.getTopicId());
    }

    // ---- admins' menu ---------------------------------------------------------------------------

    public static void show(final ChatActivity fragment, final long dialogId) {
        final Context context = fragment.getParentActivity();
        if (context == null || !Spidergram.isSupportedDialog(dialogId)) {
            return;
        }
        final int account = fragment.getCurrentAccount();
        final List<SpiderKeys.Key> keys = SpiderKeys.keys(dialogId);
        final SpiderAuto.Status auto = SpiderAuto.status(account, dialogId);
        final ArrayList<CharSequence> items = new ArrayList<>();
        final ArrayList<Runnable> actions = new ArrayList<>();
        String message;

        if (auto.auto) {
            if (auto.waitingForKey) {
                message = String.format(SpiderStrings.STATUS_AUTO_WAIT, auto.devices);
            } else {
                long left = Math.max(0, (auto.keyCreated + SpiderAuto.ROTATE_AFTER - SpiderKeys.now() + 86399) / 86400);
                String date = new SimpleDateFormat("d MMM", new Locale("ru")).format(new Date(auto.keyCreated * 1000));
                message = String.format(SpiderStrings.STATUS_AUTO_ON, date, left, auto.devices);
            }
            if (auto.pending > 0) {
                message += String.format(SpiderStrings.STATUS_PENDING, auto.pending);
            }
            message += SpiderStrings.STATUS_KEEP;
            items.add(SpiderStrings.DEVICES);
            actions.add(() -> showDevices(fragment, account, dialogId));
            if (keys.isEmpty()) {
                items.add(SpiderStrings.CREATE_GROUP_KEY);
                actions.add(() -> {
                    SpiderAuto.rotate(account, dialogId);
                    refresh(fragment);
                });
            } else {
                items.add(SpiderStrings.ROTATE_NOW);
                actions.add(() -> confirm(fragment, SpiderStrings.ROTATE_NOW, SpiderStrings.ROTATE_NOW_CONFIRM, () -> {
                    SpiderAuto.rotate(account, dialogId);
                    refresh(fragment);
                }));
            }
            items.add(SpiderStrings.DISABLE_AUTO);
            actions.add(() -> confirm(fragment, SpiderStrings.DISABLE_AUTO, SpiderStrings.DISABLE_AUTO_CONFIRM, () -> {
                SpiderAuto.disable(dialogId);
                refresh(fragment);
            }));
        } else {
            message = keys.isEmpty() ? SpiderStrings.STATUS_NONE : SpiderStrings.STATUS_LEGACY;
            items.add(SpiderStrings.ENABLE_AUTO);
            actions.add(() -> {
                SpiderAuto.enable(account, dialogId);
                refresh(fragment);
                bulletin(fragment, SpiderStrings.ENABLED);
            });
        }
        if (!keys.isEmpty()) {
            items.add(SpiderStrings.DELETE);
            actions.add(() -> confirm(fragment, SpiderStrings.DELETE, SpiderStrings.DELETE_CONFIRM, () -> {
                SpiderAuto.disable(dialogId);
                SpiderKeys.removeAll(dialogId);
                SpiderMarks.forget(dialogId);
                refresh(fragment);
            }));
        }

        AlertDialog.Builder builder = new AlertDialog.Builder(context, fragment.getResourceProvider());
        builder.setTitle(SpiderStrings.TITLE);
        builder.setMessage(message);
        builder.setItems(items.toArray(new CharSequence[0]), (dialog, which) -> {
            if (which >= 0 && which < actions.size()) {
                actions.get(which).run();
            }
        });
        builder.setNegativeButton(SpiderStrings.CANCEL, null);
        fragment.showDialog(builder.create());
    }

    // ---- devices and approvals ------------------------------------------------------------------

    /** The chat that is on screen now, to show approval prompts while it is open. */
    private static WeakReference<ChatActivity> current = new WeakReference<>(null);
    /** Prompts already shown in this run of the app ("dialogId/deviceKey"), so a "Позже" sticks. */
    private static final HashSet<String> prompted = new HashSet<>();
    /** Chats where joining waited for the admin list once in this run. */
    private static final HashSet<Long> joinRetried = new HashSet<>();

    /** ChatActivity.onResume. */
    public static void onChatResumed(ChatActivity fragment) {
        if (fragment == null) {
            return;
        }
        long dialogId = fragment.getDialogId();
        current = new WeakReference<>(fragment);
        SpiderKeys.prune();
        tryJoin(fragment, dialogId);
        SpiderAuto.onChatOpened(fragment.getCurrentAccount(), dialogId);
        if (SpiderAuto.isAuto(dialogId)) {
            AndroidUtilities.runOnUIThread(() -> showPrompt(fragment), 600);
        }
    }

    /** An admin turned encryption on here: this device joins by itself (and the lock appears). */
    private static void tryJoin(ChatActivity fragment, long dialogId) {
        int account = fragment.getCurrentAccount();
        int result = SpiderAuto.maybeJoin(account, dialogId);
        if (result == SpiderAuto.JOINED) {
            refresh(fragment);
            bulletin(fragment, SpiderStrings.AUTO_JOINED);
        } else if (result == SpiderAuto.JOIN_LATER && joinRetried.add(dialogId)) {
            // The admin list is being loaded: look again in a moment.
            AndroidUtilities.runOnUIThread(() -> {
                if (!fragment.isPaused() && fragment.getDialogId() == dialogId && SpiderAuto.maybeJoin(account, dialogId) == SpiderAuto.JOINED) {
                    refresh(fragment);
                    bulletin(fragment, SpiderStrings.AUTO_JOINED);
                    AndroidUtilities.runOnUIThread(() -> showPrompt(fragment), 600);
                }
            }, 3000);
        }
    }

    /** Someone new was seen using Spidergram in a chat (UI thread): if it is open, maybe join now. */
    static void onSpiderSender(long dialogId) {
        ChatActivity fragment = current.get();
        if (fragment != null && !fragment.isPaused() && fragment.getDialogId() == dialogId && !SpiderAuto.isAuto(dialogId)) {
            tryJoin(fragment, dialogId);
            if (SpiderAuto.isAuto(dialogId)) {
                AndroidUtilities.runOnUIThread(() -> showPrompt(fragment), 600);
            }
        }
    }

    /** The keys of a chat changed (called on the UI thread): refresh the lock if that chat is open. */
    static void onKeysChanged(long dialogId) {
        ChatActivity fragment = current.get();
        if (fragment != null && fragment.getDialogId() == dialogId) {
            refresh(fragment);
        }
    }

    /** A device asks for a decision in this chat (called on the UI thread). */
    static void onDecisionNeeded(long dialogId) {
        ChatActivity fragment = current.get();
        if (fragment != null && !fragment.isPaused() && fragment.getDialogId() == dialogId) {
            showPrompt(fragment);
        }
    }

    /**
     * Who decides about whom: admins about every new device; everyone about new devices of their
     * own account and about whoever sent them the chat key (to accept it).
     */
    private static boolean mayDecide(int account, long dialogId, SpiderAuto.Device d) {
        return d.myAccount || d.sentKey || canManage(account, dialogId);
    }

    private static void showPrompt(ChatActivity fragment) {
        Context context = fragment.getParentActivity();
        if (context == null || fragment.isPaused() || fragment.getVisibleDialog() != null) {
            return;
        }
        final int account = fragment.getCurrentAccount();
        final long dialogId = fragment.getDialogId();
        SpiderAuto.Device next = null;
        for (SpiderAuto.Device d : SpiderAuto.needsDecision(account, dialogId)) {
            if (mayDecide(account, dialogId, d) && !prompted.contains(dialogId + "/" + d.key)) {
                next = d;
                break;
            }
        }
        if (next == null) {
            return;
        }
        final SpiderAuto.Device d = next;
        prompted.add(dialogId + "/" + d.key);
        String text;
        if (d.myAccount) {
            text = String.format(SpiderStrings.PROMPT_MY_ACCOUNT, d.code);
        } else if (d.sentKey) {
            text = String.format(SpiderStrings.PROMPT_SENT_KEY, SpiderAuto.name(account, d.userId), d.code);
        } else {
            text = String.format(SpiderStrings.PROMPT_OTHER, SpiderAuto.name(account, d.userId), d.code);
        }
        AlertDialog.Builder builder = new AlertDialog.Builder(context, fragment.getResourceProvider());
        builder.setTitle(SpiderStrings.PROMPT_TITLE);
        builder.setMessage(text);
        builder.setPositiveButton(SpiderStrings.APPROVE, (dialog, which) -> doApprove(fragment, account, dialogId, d));
        builder.setNeutralButton(SpiderStrings.REJECT, (dialog, which) -> askReject(fragment, account, dialogId, d));
        builder.setNegativeButton(SpiderStrings.LATER, null);
        fragment.showDialog(builder.create(), dialog -> AndroidUtilities.runOnUIThread(() -> showPrompt(fragment), 300));
    }

    private static void showDevices(ChatActivity fragment, int account, long dialogId) {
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
            String mark = d.state == SpiderAuto.STATE_TRUSTED ? "✅ " : d.state == SpiderAuto.STATE_REJECTED ? "⛔ " : "⏳ ";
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

    private static void showDevice(ChatActivity fragment, int account, long dialogId, SpiderAuto.Device d) {
        Context context = fragment.getParentActivity();
        if (context == null) {
            return;
        }
        String state;
        if (d.state == SpiderAuto.STATE_TRUSTED) {
            state = d.approvedByUser == 0 ? SpiderStrings.DEVICE_TRUSTED : String.format(SpiderStrings.DEVICE_TRUSTED_BY, approverName(account, d.approvedByUser));
        } else if (d.state == SpiderAuto.STATE_REJECTED) {
            state = SpiderStrings.DEVICE_REJECTED;
        } else {
            state = d.ownerHasOther && !d.myAccount ? SpiderStrings.DEVICE_PENDING_OWNER : SpiderStrings.DEVICE_PENDING;
        }
        boolean decide = mayDecide(account, dialogId, d);
        AlertDialog.Builder builder = new AlertDialog.Builder(context, fragment.getResourceProvider());
        builder.setTitle(deviceName(account, d));
        builder.setMessage(String.format(SpiderStrings.DEVICE_CODE, d.code) + state + (decide ? "" : SpiderStrings.DEVICE_ADMINS_DECIDE));
        if (decide && d.state == SpiderAuto.STATE_PENDING) {
            builder.setPositiveButton(SpiderStrings.APPROVE, (dialog, which) -> askApprove(fragment, account, dialogId, d));
        }
        if (decide && d.state != SpiderAuto.STATE_REJECTED) {
            builder.setNeutralButton(SpiderStrings.REJECT, (dialog, which) -> askReject(fragment, account, dialogId, d));
        }
        builder.setNegativeButton(decide ? SpiderStrings.CANCEL : SpiderStrings.OK, null);
        fragment.showDialog(builder.create());
    }

    private static void askApprove(ChatActivity fragment, int account, long dialogId, SpiderAuto.Device d) {
        if (d.ownerHasOther && !d.myAccount) {
            info(fragment, SpiderStrings.APPROVE, String.format(SpiderStrings.APPROVE_OWNER, SpiderAuto.name(account, d.userId)));
            return;
        }
        confirm(fragment, SpiderStrings.APPROVE, String.format(SpiderStrings.APPROVE_CONFIRM, d.code), () -> doApprove(fragment, account, dialogId, d));
    }

    private static void doApprove(ChatActivity fragment, int account, long dialogId, SpiderAuto.Device d) {
        String result = SpiderAuto.approve(account, dialogId, d.key);
        if (result == null) {
            refresh(fragment);
            bulletin(fragment, SpiderStrings.APPROVED);
        } else if ("owner".equals(result)) {
            info(fragment, SpiderStrings.APPROVE, String.format(SpiderStrings.APPROVE_OWNER, SpiderAuto.name(account, d.userId)));
        }
    }

    private static void askReject(ChatActivity fragment, int account, long dialogId, SpiderAuto.Device d) {
        String text = SpiderStrings.REJECT_CONFIRM;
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
            SpiderAuto.reject(account, dialogId, d.key);
            refresh(fragment);
            bulletin(fragment, SpiderStrings.REJECTED_DONE);
        });
    }

    private static String deviceName(int account, SpiderAuto.Device d) {
        return d.myAccount ? SpiderStrings.DEVICE_MY_ACCOUNT : SpiderAuto.name(account, d.userId);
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

    private static void info(ChatActivity fragment, String title, String text) {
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

    private static void confirm(ChatActivity fragment, String title, String text, Runnable onYes) {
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

    private static void refresh(ChatActivity fragment) {
        ChatActivityEnterView enterView = fragment.getChatActivityEnterView();
        if (enterView != null) {
            enterView.updateFieldHint(false);
        }
    }

    private static void bulletin(BaseFragment fragment, String text) {
        try {
            BulletinFactory.of(fragment).createSimpleBulletin(R.raw.contact_check, text).show();
        } catch (Exception ignore) {
        }
    }
}
