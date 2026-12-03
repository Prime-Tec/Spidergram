package org.telegram.ui.Components;

import android.content.Context;
import android.text.TextUtils;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.Toast;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.MediaController;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.R;
import org.telegram.messenger.Utilities;
import org.telegram.messenger.spidergram.SpiderMusic;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.LaunchActivity;
import org.telegram.ui.ActionBar.Theme;


public final class SpiderMusicUi {
    private SpiderMusicUi() {}

    private static String text(int id) { return LocaleController.getString(id); }

    static void addTrackOptions(ItemOptions options, Context context, MessageObject track, Runnable dismissPlayer) {
        if (!track.isMusic()) return;
        if (SpiderMusic.canSave(track)) {
            options.add(R.drawable.msg_add, text(R.string.SpiderPlaylistAdd), () -> {
                SpiderMusic.Track ref = SpiderMusic.capture(track);
                if (ref == null) return;
                options.dismiss();
                dismissPlayer.run();
                open(context, track.currentAccount, ref);
            });
        }
        if (track.getDialogId() == 0 || track.getDocument() == null || track.getDocument().id == 0) return;
        boolean muted = SpiderMusic.isMuted(track);
        options.add(R.drawable.msg_notifications, text(muted ? R.string.SpiderTrackUnmute : R.string.SpiderTrackMute), () -> {
            options.dismiss();
            SpiderMusic.setMuted(track, !muted);
            MediaController.getInstance().spiderMusicPreferencesChanged();
            Toast.makeText(context, text(muted ? R.string.SpiderTrackUnmuted : R.string.SpiderTrackMuted), Toast.LENGTH_SHORT).show();
        });
    }

    public static void open(Context context, int account, SpiderMusic.Track adding) {
        if (context == null) return;
        BaseFragment parent = LaunchActivity.getSafeLastFragment();
        if (parent != null && parent.getCurrentAccount() == account) {
            parent.presentFragment(SpiderPlaylistsActivity.create(account, adding));
        }
    }

    static void askName(Context context, Theme.ResourcesProvider theme, String previous, Utilities.Callback<String> callback) {
        FrameLayout frame = new FrameLayout(context);
        EditText input = new EditText(context);
        input.setSingleLine(true);
        input.setFilters(new android.text.InputFilter[]{new android.text.InputFilter.LengthFilter(80)});
        input.setTextColor(Theme.getColor(Theme.key_dialogTextBlack, theme));
        input.setText(previous);
        input.setHint(text(R.string.SpiderPlaylistName));
        frame.addView(input, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 24, 6, 24, 0));
        AlertDialog dialog = new AlertDialog.Builder(context, theme).setTitle(text(R.string.SpiderPlaylistName))
            .setView(frame).setNegativeButton(text(R.string.Cancel), null)
            .setPositiveButton(text(R.string.Save), null).create();
        dialog.show();
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            String name = input.getText().toString().trim();
            if (TextUtils.isEmpty(name)) {
                input.setError(text(R.string.SpiderPlaylistName));
                return;
            }
            AndroidUtilities.hideKeyboard(input);
            dialog.dismiss();
            callback.run(name);
        });
    }
}
