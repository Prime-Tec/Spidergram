/*
 * Styxgram: end-to-end encryption for chosen Telegram group chats.
 * Licensed under GNU GPL v. 2 or later, like the rest of this source tree.
 */

package org.telegram.messenger.styx;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.R;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ChatActivity;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.Components.ChatActivityEnterView;
import org.telegram.ui.Components.QRCodeBottomSheet;

import java.util.ArrayList;
import java.util.List;

/** The "Шифрование Styx" item in the chat menu: create, receive, show and rotate the chat key. */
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
        final List<StyxKeys.Key> keys = StyxKeys.keys(dialogId);
        final ArrayList<CharSequence> items = new ArrayList<>();
        final ArrayList<Runnable> actions = new ArrayList<>();
        String message;
        if (keys.isEmpty()) {
            message = StyxStrings.STATUS_NONE;
            items.add(StyxStrings.CREATE);
            actions.add(() -> {
                StyxKeys.Key key = StyxKeys.generate(dialogId);
                refresh(fragment);
                showQr(fragment, key, StyxStrings.CREATED);
            });
            items.add(StyxStrings.PASTE);
            actions.add(() -> paste(fragment, dialogId));
        } else {
            final StyxKeys.Key current = keys.get(0);
            final boolean sending = StyxKeys.isSendEnabled(dialogId);
            message = String.format(sending ? StyxStrings.STATUS_ON : StyxStrings.STATUS_OFF, StyxKeys.fingerprint(current));
            if (keys.size() > 1) {
                message += String.format(StyxStrings.STATUS_OLD, keys.size() - 1);
            }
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
            items.add(StyxStrings.DELETE);
            actions.add(() -> confirm(fragment, StyxStrings.DELETE, StyxStrings.DELETE_CONFIRM, () -> {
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
