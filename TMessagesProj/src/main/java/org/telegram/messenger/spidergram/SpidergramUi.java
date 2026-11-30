/*
 * Spidergram: end-to-end encryption for chosen Telegram group chats.
 * Licensed under GNU GPL v. 2 or later, like the rest of this source tree.
 */

package org.telegram.messenger.spidergram;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.BetaUpdate;
import org.telegram.messenger.R;
import org.telegram.messenger.UserConfig;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ChatActivity;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.Components.ChatActivityEnterView;
import org.telegram.ui.Components.QRCodeBottomSheet;

import java.lang.ref.WeakReference;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;

/** The "Шифрование Spidergram" item in the chat menu. */
public final class SpidergramUi {

    private SpidergramUi() {
    }

    public static CharSequence menuTitle() {
        return SpiderStrings.MENU_OFF;
    }

    public static CharSequence inputHint() {
        return SpiderCodec.MARKER + " " + SpiderStrings.INPUT_HINT;
    }

    public static void show(final ChatActivity fragment, final long dialogId) {
        final Context context = fragment.getParentActivity();
        if (context == null || !Spidergram.isSupportedDialog(dialogId)) {
            return;
        }
        final int account = fragment.getCurrentAccount();
        final List<SpiderKeys.Key> keys = SpiderKeys.keys(dialogId);
        final SpiderAuto.Status auto = SpiderAuto.status(account, dialogId);
        final boolean sending = SpiderKeys.isSendEnabled(dialogId);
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
                if (!sending) {
                    message += SpiderStrings.STATUS_SEND_OFF;
                }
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
                items.add(sending ? SpiderStrings.SEND_OFF : SpiderStrings.SEND_ON);
                actions.add(() -> {
                    SpiderKeys.setSendEnabled(dialogId, !sending);
                    refresh(fragment);
                });
                final SpiderKeys.Key current = keys.get(0);
                items.add(SpiderStrings.SHOW_QR);
                actions.add(() -> showQr(fragment, current, SpiderStrings.QR_HELP));
            }
            items.add(SpiderStrings.DISABLE_AUTO);
            actions.add(() -> confirm(fragment, SpiderStrings.DISABLE_AUTO, SpiderStrings.DISABLE_AUTO_CONFIRM, () -> {
                SpiderAuto.disable(dialogId);
                refresh(fragment);
            }));
        } else if (keys.isEmpty()) {
            message = SpiderStrings.STATUS_NONE;
            items.add(SpiderStrings.ENABLE_AUTO);
            actions.add(() -> {
                SpiderAuto.enable(account, dialogId);
                refresh(fragment);
                bulletin(fragment, SpiderStrings.ENABLED);
            });
            items.add(SpiderStrings.PASTE);
            actions.add(() -> paste(fragment, dialogId));
            items.add(SpiderStrings.MANUAL_CREATE);
            actions.add(() -> {
                SpiderKeys.Key key = SpiderKeys.generate(dialogId);
                refresh(fragment);
                showQr(fragment, key, SpiderStrings.CREATED);
            });
        } else {
            final SpiderKeys.Key current = keys.get(0);
            message = String.format(sending ? SpiderStrings.STATUS_ON : SpiderStrings.STATUS_OFF, SpiderKeys.fingerprint(current));
            if (keys.size() > 1) {
                message += String.format(SpiderStrings.STATUS_OLD, keys.size() - 1);
            }
            message += SpiderStrings.STATUS_KEEP;
            items.add(SpiderStrings.ENABLE_AUTO_TOO);
            actions.add(() -> {
                SpiderAuto.enable(account, dialogId);
                refresh(fragment);
                bulletin(fragment, SpiderStrings.ENABLED);
            });
            items.add(SpiderStrings.SHOW_QR);
            actions.add(() -> showQr(fragment, current, SpiderStrings.QR_HELP));
            items.add(SpiderStrings.COPY);
            actions.add(() -> {
                AndroidUtilities.addToClipboard(SpiderKeys.export(current));
                bulletin(fragment, SpiderStrings.COPIED);
            });
            items.add(sending ? SpiderStrings.SEND_OFF : SpiderStrings.SEND_ON);
            actions.add(() -> {
                SpiderKeys.setSendEnabled(dialogId, !sending);
                refresh(fragment);
            });
            items.add(SpiderStrings.ROTATE);
            actions.add(() -> confirm(fragment, SpiderStrings.ROTATE, SpiderStrings.ROTATE_CONFIRM, () -> {
                SpiderKeys.Key key = SpiderKeys.generate(dialogId);
                refresh(fragment);
                showQr(fragment, key, SpiderStrings.CREATED);
            }));
            items.add(SpiderStrings.PASTE);
            actions.add(() -> paste(fragment, dialogId));
        }
        if (!keys.isEmpty()) {
            items.add(SpiderStrings.DELETE);
            actions.add(() -> confirm(fragment, SpiderStrings.DELETE, SpiderStrings.DELETE_CONFIRM, () -> {
                SpiderAuto.disable(dialogId);
                SpiderKeys.removeAll(dialogId);
                refresh(fragment);
            }));
        }
        items.add(SpiderStrings.CHECK_UPDATES);
        actions.add(() -> checkUpdates(fragment));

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

    /** ChatActivity.onResume. */
    public static void onChatResumed(ChatActivity fragment) {
        if (fragment == null) {
            return;
        }
        long dialogId = fragment.getDialogId();
        current = new WeakReference<>(fragment);
        SpiderKeys.prune();
        SpiderAuto.onChatOpened(fragment.getCurrentAccount(), dialogId);
        if (SpiderAuto.isAuto(dialogId)) {
            AndroidUtilities.runOnUIThread(() -> showPrompt(fragment), 600);
        }
    }

    /** A device asks for a decision in this chat (called on the UI thread). */
    static void onDecisionNeeded(long dialogId) {
        ChatActivity fragment = current.get();
        if (fragment != null && !fragment.isPaused() && fragment.getDialogId() == dialogId) {
            showPrompt(fragment);
        }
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
            if (!prompted.contains(dialogId + "/" + d.key)) {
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
        AlertDialog.Builder builder = new AlertDialog.Builder(context, fragment.getResourceProvider());
        builder.setTitle(deviceName(account, d));
        builder.setMessage(String.format(SpiderStrings.DEVICE_CODE, d.code) + state);
        if (d.state == SpiderAuto.STATE_PENDING) {
            builder.setPositiveButton(SpiderStrings.APPROVE, (dialog, which) -> askApprove(fragment, account, dialogId, d));
        }
        if (d.state != SpiderAuto.STATE_REJECTED) {
            builder.setNeutralButton(SpiderStrings.REJECT, (dialog, which) -> askReject(fragment, account, dialogId, d));
        }
        builder.setNegativeButton(SpiderStrings.CANCEL, null);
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

    // ---- updates --------------------------------------------------------------------------------

    private static void checkUpdates(ChatActivity fragment) {
        final Context context = fragment.getParentActivity();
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

    private static void paste(ChatActivity fragment, long dialogId) {
        Context context = fragment.getParentActivity();
        if (context == null) {
            return;
        }
        String text = null;
        try {
            ClipboardManager clipboard = (ClipboardManager) context.getSystemService(Context.CLIPBOARD_SERVICE);
            ClipData clip = clipboard == null ? null : clipboard.getPrimaryClip();
            if (clip != null && clip.getItemCount() > 0) {
                CharSequence c = clip.getItemAt(0).coerceToText(context);
                text = c == null ? null : c.toString();
            }
        } catch (Exception ignore) {
        }
        try {
            SpiderKeys.Key key = SpiderKeys.importKey(dialogId, text);
            refresh(fragment);
            bulletin(fragment, String.format(SpiderStrings.IMPORTED, SpiderKeys.fingerprint(key)));
        } catch (IllegalStateException e) {
            bulletin(fragment, SpiderStrings.OTHER_CHAT);
        } catch (IllegalArgumentException e) {
            bulletin(fragment, SpiderStrings.BAD_KEY);
        }
    }

    private static void showQr(ChatActivity fragment, SpiderKeys.Key key, String help) {
        Context context = fragment.getParentActivity();
        if (context == null) {
            return;
        }
        String title = SpiderStrings.TITLE + " · " + SpiderKeys.fingerprint(key);
        fragment.showDialog(new QRCodeBottomSheet(context, title, SpiderKeys.export(key), help, false, fragment.getResourceProvider()));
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

    private static void bulletin(ChatActivity fragment, String text) {
        try {
            BulletinFactory.of(fragment).createSimpleBulletin(R.raw.contact_check, text).show();
        } catch (Exception ignore) {
        }
    }
}
