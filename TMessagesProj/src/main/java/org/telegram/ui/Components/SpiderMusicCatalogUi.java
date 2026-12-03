package org.telegram.ui.Components;

import android.content.Context;
import android.text.InputType;
import android.widget.EditText;
import android.widget.Toast;

import org.telegram.messenger.ChatObject;
import org.telegram.messenger.DialogObject;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.R;
import org.telegram.messenger.spidergram.SpiderMusicCatalog;
import org.telegram.messenger.spidergram.SpiderOwnMusic;
import org.telegram.messenger.spidergram.Spidergram;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ChatActivity;

import java.util.ArrayList;

public final class SpiderMusicCatalogUi {
    private SpiderMusicCatalogUi() {}

    private static String text(int id) { return LocaleController.getString(id); }

    public static void show(ChatActivity chat, int account, long dialogId) {
        Context context = chat.getParentActivity();
        if (context == null || dialogId == 0) return;
        long source = SpiderMusicCatalog.source(account);
        ArrayList<CharSequence> labels = new ArrayList<>();
        ArrayList<Runnable> actions = new ArrayList<>();
        boolean allowed = !DialogObject.isEncryptedDialog(dialogId) &&
            !Spidergram.isEncrypted(account, dialogId, chat.getTopicId());

        if (source == dialogId) {
            labels.add(text(R.string.SpiderCatalogClear));
            actions.add(() -> SpiderMusicCatalog.setSource(account, 0));
        } else if (SpiderMusicCatalog.canUseSource(account, dialogId)) {
            labels.add(text(R.string.SpiderCatalogSelect));
            TLRPC.Chat channel = MessagesController.getInstance(account).getChat(-dialogId);
            boolean own = channel != null && (channel.creator || ChatObject.hasAdminRights(channel));
            String about = text(R.string.SpiderCatalogCaptionInfo) +
                (own ? "" : "\n\n" + text(R.string.SpiderCatalogForeign));
            actions.add(() -> new AlertDialog.Builder(context, chat.getResourceProvider())
                .setTitle(text(R.string.SpiderCatalogSelect))
                .setMessage(about)
                .setPositiveButton(text(R.string.OK), (dialog, which) -> SpiderMusicCatalog.setSource(account, dialogId))
                .setNegativeButton(text(R.string.Cancel), null).show());
        }

        boolean enabled = SpiderMusicCatalog.enabled(account, dialogId);
        if (source != 0 && source != dialogId && (allowed || enabled)) {
            labels.add(text(enabled ? R.string.SpiderCatalogDisable : R.string.SpiderCatalogEnable));
            actions.add(() -> SpiderMusicCatalog.setEnabled(account, dialogId, !enabled));
        }
        if (allowed && source != 0) {
            labels.add(text(R.string.SpiderOwnServer));
            actions.add(() -> {
                EditText host = new EditText(context);
                host.setSingleLine(true);
                host.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
                host.setText(SpiderOwnMusic.origin(account));
                host.setHint("https://music.example.org");
                new AlertDialog.Builder(context, chat.getResourceProvider())
                    .setTitle(text(R.string.SpiderOwnServer))
                    .setMessage(text(R.string.SpiderOwnServerHint))
                    .setView(host)
                    .setNegativeButton(text(R.string.Cancel), null)
                    .setPositiveButton(text(R.string.OK), (dialog, which) -> {
                        if (!SpiderOwnMusic.setOrigin(account, host.getText().toString())) {
                            Toast.makeText(context, text(R.string.SpiderOwnBadServer), Toast.LENGTH_LONG).show();
                        }
                    })
                    .show();
            });
        }
        AlertDialog.Builder builder = new AlertDialog.Builder(context, chat.getResourceProvider())
            .setTitle(text(R.string.SpiderCatalogMenu))
            .setNegativeButton(text(R.string.Close), null);
        if (labels.isEmpty()) {
            builder.setMessage(text(allowed ? R.string.SpiderCatalogNoSource : R.string.SpiderCatalogEncrypted));
        } else {
            // Telegram's alert shows the explanatory text and the choices together.
            builder.setMessage(text(R.string.SpiderCatalogBehavior));
            builder.setItems(labels.toArray(new CharSequence[0]), (dialog, which) -> actions.get(which).run());
        }
        builder.show();
    }
}
