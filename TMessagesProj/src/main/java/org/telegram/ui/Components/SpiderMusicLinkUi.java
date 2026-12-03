package org.telegram.ui.Components;

import android.app.Activity;
import android.os.Bundle;
import android.widget.Toast;

import org.telegram.messenger.LocaleController;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.R;
import org.telegram.messenger.spidergram.SpiderMusicCatalog;
import org.telegram.messenger.spidergram.SpiderMusicLink;
import org.telegram.messenger.spidergram.SpiderOwnMusic;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ChatActivity;

public final class SpiderMusicLinkUi {
    private SpiderMusicLinkUi() {}

    public static void addActions(ChatActivity chat, ItemOptions menu, int account, long dialogId, long topicId, String url) {
        Activity activity = chat.getParentActivity();
        if (activity == null || SpiderMusicLink.key(url) == null) return;

        long source = SpiderMusicCatalog.source(account);
        if (source == 0 || source == dialogId) return;
        menu.add(R.drawable.msg_search, text(R.string.SpiderLinkFindCatalog), () -> {
            if (SpiderMusicCatalog.get(account).requestLink(dialogId, topicId, url)) {
                show(activity, text(R.string.SpiderLinkCatalogQueued));
            }
        });
        String endpoint = SpiderOwnMusic.origin(account);
        if (endpoint.isEmpty() || !SpiderMusicCatalog.canUseSource(account, source)) return;
        menu.add(R.drawable.msg_search, text(R.string.SpiderOwnSearch), () ->
            chat.showDialog(new AlertDialog.Builder(activity, chat.getResourceProvider())
                .setTitle(text(R.string.SpiderOwnSearch))
                .setMessage(LocaleController.formatString(R.string.SpiderOwnDisclosure, endpoint))
                .setNegativeButton(text(R.string.Cancel), null)
                .setPositiveButton(text(R.string.Open), (d, w) -> {
                    if (chat.isPaused() || activity.isFinishing() || !endpoint.equals(SpiderOwnMusic.origin(account))
                            || chat.getDialogId() != dialogId || chat.getTopicId() != topicId ||
                            org.telegram.messenger.spidergram.Spidergram.isEncrypted(account, dialogId, topicId)) return;
                    SpiderOwnMusic.resolve(account, source, url, id -> {
                        if (activity.isFinishing() || chat.isPaused() || chat.getCurrentAccount() != account) return;
                        if (id <= 0) {
                            show(activity, text(id == -1 ? R.string.SpiderOwnMissing : R.string.SpiderOwnUnavailable));
                            return;
                        }
                        Bundle args = new Bundle();
                        args.putLong("chat_id", -source);
                        args.putInt("message_id", id);
                        if (!MessagesController.getInstance(account).checkCanOpenChat(args, chat)) return;
                        ChatActivity destination = new ChatActivity(args);
                        destination.setCurrentAccount(account);
                        chat.presentFragment(destination);
                    });
                })
                .create()));
    }

    private static void show(Activity activity, String message) {
        Toast.makeText(activity, message, Toast.LENGTH_SHORT).show();
    }

    private static String text(int id) { return LocaleController.getString(id); }
}
