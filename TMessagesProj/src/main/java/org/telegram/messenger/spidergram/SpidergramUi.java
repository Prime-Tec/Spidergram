/*
 * Spidergram: end-to-end encryption for chosen Telegram group chats.
 * Licensed under GNU GPL v. 2 or later, like the rest of this source tree.
 */

package org.telegram.messenger.spidergram;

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
            items.add(SpiderStrings.CODES);
            actions.add(() -> showCodes(fragment, account, dialogId));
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

    private static void showCodes(ChatActivity fragment, int account, long dialogId) {
        Context context = fragment.getParentActivity();
        if (context == null) {
            return;
        }
        SpiderAuto.Status status = SpiderAuto.status(account, dialogId);
        StringBuilder text = new StringBuilder(String.format(SpiderStrings.CODES_HEAD, status.myCode == null ? "—" : status.myCode));
        List<Object[]> codes = SpiderAuto.codes(account, dialogId);
        if (codes.isEmpty()) {
            text.append(SpiderStrings.CODES_EMPTY);
        }
        MessagesController controller = MessagesController.getInstance(account);
        for (Object[] row : codes) {
            long uid = (Long) row[0];
            TLRPC.User user = controller.getUser(uid);
            String name = user == null ? "id" + uid : UserObject.getUserName(user);
            text.append(name).append(": ").append(row[1]);
            if ((Boolean) row[2]) {
                text.append(SpiderStrings.CODES_LEFT);
            }
            text.append('\n');
        }
        AlertDialog.Builder builder = new AlertDialog.Builder(context, fragment.getResourceProvider());
        builder.setTitle(SpiderStrings.CODES);
        builder.setMessage(text.toString().trim());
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
