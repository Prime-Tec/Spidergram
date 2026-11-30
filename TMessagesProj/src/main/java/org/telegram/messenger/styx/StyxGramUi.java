/*
 * Styxgram: end-to-end encryption for chosen Telegram group chats.
 * Licensed under GNU GPL v. 2 or later, like the rest of this source tree.
 */

package org.telegram.messenger.styx;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.R;
import org.telegram.messenger.UserObject;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ChatActivity;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.Components.ChatActivityEnterView;
import org.telegram.ui.Components.QRCodeBottomSheet;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/** The "Шифрование Styx" item in the chat menu. */
public final class StyxGramUi {

    private StyxGramUi() {
    }

    public static CharSequence menuTitle() {
        return StyxStrings.MENU_OFF;
    }

    public static CharSequence inputHint() {
        return StyxCodec.MARKER + " " + StyxStrings.INPUT_HINT;
    }

    public static void show(final ChatActivity fragment, final long dialogId) {
        final Context context = fragment.getParentActivity();
        if (context == null || !StyxGram.isSupportedDialog(dialogId)) {
            return;
        }
        final int account = fragment.getCurrentAccount();
        final List<StyxKeys.Key> keys = StyxKeys.keys(dialogId);
        final StyxAuto.Status auto = StyxAuto.status(account, dialogId);
        final boolean sending = StyxKeys.isSendEnabled(dialogId);
        final ArrayList<CharSequence> items = new ArrayList<>();
        final ArrayList<Runnable> actions = new ArrayList<>();
        String message;

        if (auto.auto) {
            if (auto.waitingForKey) {
                message = String.format(StyxStrings.STATUS_AUTO_WAIT, auto.devices);
            } else {
                long left = Math.max(0, (auto.keyCreated + StyxAuto.ROTATE_AFTER - StyxKeys.now() + 86399) / 86400);
                String date = new SimpleDateFormat("d MMM", new Locale("ru")).format(new Date(auto.keyCreated * 1000));
                message = String.format(StyxStrings.STATUS_AUTO_ON, date, left, auto.devices);
                if (!sending) {
                    message += StyxStrings.STATUS_SEND_OFF;
                }
            }
            items.add(StyxStrings.CODES);
            actions.add(() -> showCodes(fragment, account, dialogId));
            if (keys.isEmpty()) {
                items.add(StyxStrings.CREATE_GROUP_KEY);
                actions.add(() -> {
                    StyxAuto.rotate(account, dialogId);
                    refresh(fragment);
                });
            } else {
                items.add(StyxStrings.ROTATE_NOW);
                actions.add(() -> confirm(fragment, StyxStrings.ROTATE_NOW, StyxStrings.ROTATE_NOW_CONFIRM, () -> {
                    StyxAuto.rotate(account, dialogId);
                    refresh(fragment);
                }));
                items.add(sending ? StyxStrings.SEND_OFF : StyxStrings.SEND_ON);
                actions.add(() -> {
                    StyxKeys.setSendEnabled(dialogId, !sending);
                    refresh(fragment);
                });
                final StyxKeys.Key current = keys.get(0);
                items.add(StyxStrings.SHOW_QR);
                actions.add(() -> showQr(fragment, current, StyxStrings.QR_HELP));
            }
            items.add(StyxStrings.DISABLE_AUTO);
            actions.add(() -> confirm(fragment, StyxStrings.DISABLE_AUTO, StyxStrings.DISABLE_AUTO_CONFIRM, () -> {
                StyxAuto.disable(dialogId);
                refresh(fragment);
            }));
        } else if (keys.isEmpty()) {
            message = StyxStrings.STATUS_NONE;
            items.add(StyxStrings.ENABLE_AUTO);
            actions.add(() -> {
                StyxAuto.enable(account, dialogId);
                refresh(fragment);
                bulletin(fragment, StyxStrings.ENABLED);
            });
            items.add(StyxStrings.PASTE);
            actions.add(() -> paste(fragment, dialogId));
            items.add(StyxStrings.MANUAL_CREATE);
            actions.add(() -> {
                StyxKeys.Key key = StyxKeys.generate(dialogId);
                refresh(fragment);
                showQr(fragment, key, StyxStrings.CREATED);
            });
        } else {
            final StyxKeys.Key current = keys.get(0);
            message = String.format(sending ? StyxStrings.STATUS_ON : StyxStrings.STATUS_OFF, StyxKeys.fingerprint(current));
            if (keys.size() > 1) {
                message += String.format(StyxStrings.STATUS_OLD, keys.size() - 1);
            }
            items.add(StyxStrings.ENABLE_AUTO_TOO);
            actions.add(() -> {
                StyxAuto.enable(account, dialogId);
                refresh(fragment);
                bulletin(fragment, StyxStrings.ENABLED);
            });
            items.add(StyxStrings.SHOW_QR);
            actions.add(() -> showQr(fragment, current, StyxStrings.QR_HELP));
            items.add(StyxStrings.COPY);
            actions.add(() -> {
                AndroidUtilities.addToClipboard(StyxKeys.export(current));
                bulletin(fragment, StyxStrings.COPIED);
            });
            items.add(sending ? StyxStrings.SEND_OFF : StyxStrings.SEND_ON);
            actions.add(() -> {
                StyxKeys.setSendEnabled(dialogId, !sending);
                refresh(fragment);
            });
            items.add(StyxStrings.ROTATE);
            actions.add(() -> confirm(fragment, StyxStrings.ROTATE, StyxStrings.ROTATE_CONFIRM, () -> {
                StyxKeys.Key key = StyxKeys.generate(dialogId);
                refresh(fragment);
                showQr(fragment, key, StyxStrings.CREATED);
            }));
            items.add(StyxStrings.PASTE);
            actions.add(() -> paste(fragment, dialogId));
        }
        if (!keys.isEmpty()) {
            items.add(StyxStrings.DELETE);
            actions.add(() -> confirm(fragment, StyxStrings.DELETE, StyxStrings.DELETE_CONFIRM, () -> {
                StyxAuto.disable(dialogId);
                StyxKeys.removeAll(dialogId);
                refresh(fragment);
            }));
        }

        AlertDialog.Builder builder = new AlertDialog.Builder(context, fragment.getResourceProvider());
        builder.setTitle(StyxStrings.TITLE);
        builder.setMessage(message);
        builder.setItems(items.toArray(new CharSequence[0]), (dialog, which) -> {
            if (which >= 0 && which < actions.size()) {
                actions.get(which).run();
            }
        });
        builder.setNegativeButton(StyxStrings.CANCEL, null);
        fragment.showDialog(builder.create());
    }

    private static void showCodes(ChatActivity fragment, int account, long dialogId) {
        Context context = fragment.getParentActivity();
        if (context == null) {
            return;
        }
        StyxAuto.Status status = StyxAuto.status(account, dialogId);
        StringBuilder text = new StringBuilder(String.format(StyxStrings.CODES_HEAD, status.myCode == null ? "—" : status.myCode));
        List<Object[]> codes = StyxAuto.codes(account, dialogId);
        if (codes.isEmpty()) {
            text.append(StyxStrings.CODES_EMPTY);
        }
        MessagesController controller = MessagesController.getInstance(account);
        for (Object[] row : codes) {
            long uid = (Long) row[0];
            TLRPC.User user = controller.getUser(uid);
            String name = user == null ? "id" + uid : UserObject.getUserName(user);
            text.append(name).append(": ").append(row[1]);
            if ((Boolean) row[2]) {
                text.append(StyxStrings.CODES_LEFT);
            }
            text.append('\n');
        }
        AlertDialog.Builder builder = new AlertDialog.Builder(context, fragment.getResourceProvider());
        builder.setTitle(StyxStrings.CODES);
        builder.setMessage(text.toString().trim());
        builder.setPositiveButton(StyxStrings.OK, null);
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
            StyxKeys.Key key = StyxKeys.importKey(dialogId, text);
            refresh(fragment);
            bulletin(fragment, String.format(StyxStrings.IMPORTED, StyxKeys.fingerprint(key)));
        } catch (IllegalStateException e) {
            bulletin(fragment, StyxStrings.OTHER_CHAT);
        } catch (IllegalArgumentException e) {
            bulletin(fragment, StyxStrings.BAD_KEY);
        }
    }

    private static void showQr(ChatActivity fragment, StyxKeys.Key key, String help) {
        Context context = fragment.getParentActivity();
        if (context == null) {
            return;
        }
        String title = StyxStrings.TITLE + " · " + StyxKeys.fingerprint(key);
        fragment.showDialog(new QRCodeBottomSheet(context, title, StyxKeys.export(key), help, false, fragment.getResourceProvider()));
    }

    private static void confirm(ChatActivity fragment, String title, String text, Runnable onYes) {
        Context context = fragment.getParentActivity();
        if (context == null) {
            return;
        }
        AlertDialog.Builder builder = new AlertDialog.Builder(context, fragment.getResourceProvider());
        builder.setTitle(title);
        builder.setMessage(text);
        builder.setPositiveButton(StyxStrings.CONTINUE, (dialog, which) -> onYes.run());
        builder.setNegativeButton(StyxStrings.CANCEL, null);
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
