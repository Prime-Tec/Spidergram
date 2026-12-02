/*
 * Spidergram: custom chat themes (.spidertheme).
 * Licensed under GNU GPL v. 2 or later, like the rest of this source tree.
 */

package org.telegram.messenger.spidergram.theme;

import android.graphics.Rect;
import android.graphics.drawable.Drawable;
import android.view.View;
import android.view.ViewGroup;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.RecyclerView;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.LiteMode;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.Utilities;
import org.telegram.ui.Cells.ChatMessageCell;
import org.telegram.ui.ChatActivity;
import org.telegram.ui.Components.ChatActivityEnterView;

import java.lang.ref.WeakReference;
import java.util.ArrayList;

/**
 * One open chat with a custom theme: its moving background, the spacing, the changing bubbles. A chat
 * without a custom theme has no session at all.
 */
public final class SpiderThemeSession {

    private static final ArrayList<WeakReference<SpiderThemeSession>> sessions = new ArrayList<>();

    private final WeakReference<ChatActivity> chat;
    private final SpiderTheme theme;
    private final ViewGroup list;
    private final SpiderThemeBackground background;
    private boolean resumed;

    /** The battery is low, or not any more. */
    private final Utilities.Callback<Boolean> powerSaver = this::onPowerSaver;
    private final Runnable guard = SpiderThemes::guardEnd;
    private final Runnable changeLook = this::changeLookByTime;
    private final Runnable animate = this::animateBubbles;

    /** @param wallpaper the view of Telegram's wallpaper: the moving background goes right over it */
    public SpiderThemeSession(ChatActivity chat, SpiderTheme theme, ViewGroup content, View wallpaper, RecyclerView list, ChatActivityEnterView enterView) {
        this.chat = new WeakReference<>(chat);
        this.theme = theme;
        this.list = list;
        // Not LiteMode.FLAG_CHAT_BACKGROUND: that switch is for Telegram's own wallpapers and is off on most phones
        // from the start, while a moving background is what this theme was chosen for. Only power saving stops it.
        if (theme.hasAnimatedBackground() && wallpaper != null) {
            background = new SpiderThemeBackground(content.getContext(), chat.getCurrentAccount(), chat.getDialogId(), theme, this::onClip);
            content.addView(background, content.indexOfChild(wallpaper) + 1, new android.widget.FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
            if ("shader".equals(theme.manifest.background.type)) {
                list.addOnScrollListener(new RecyclerView.OnScrollListener() {
                    @Override
                    public void onScrolled(@NonNull RecyclerView view, int dx, int dy) {
                        background.scrolled(dy);
                    }
                });
            }
        } else {
            background = null;
        }
        if (theme.manifest.gap > 0 || theme.manifest.gapNear > 0) {
            list.addItemDecoration(new Gaps(AndroidUtilities.dp(theme.manifest.gap), AndroidUtilities.dp(theme.manifest.gapNear)));
        }
        if (enterView != null) {
            enterView.setSpiderTheme(theme);
        }
        synchronized (sessions) {
            sessions.add(new WeakReference<>(this));
        }
    }

    /** The view with the moving background; null when the background stands still. */
    public View getView() {
        return background;
    }

    public void onResume() {
        if (resumed) {
            return;
        }
        resumed = true;
        SpiderThemes.guardStart(theme.key);
        AndroidUtilities.runOnUIThread(guard, SpiderThemes.guardTime());
        if (background != null) {
            LiteMode.addOnPowerSaverAppliedListener(powerSaver);
            powerSaver.run(LiteMode.isPowerSaverApplied());
        }
        if (theme.manifest.looks.size() > 1 && theme.manifest.switchEvery > 0) {
            AndroidUtilities.runOnUIThread(changeLook, Math.round(theme.manifest.switchEvery * 1000d));
        }
        if (theme.manifest.bubbleFps > 0) {
            AndroidUtilities.runOnUIThread(animate);
        }
    }

    private void onPowerSaver(boolean on) {
        if (!resumed) {
            return;
        }
        if (on) {
            background.pause();
            SpiderThemes.backgroundProblem = "Включено энергосбережение Telegram (заряд ниже порога или оно включено всегда). Фон оживёт, когда оно выключится.";
        } else if (!background.hasFailed()) {
            SpiderThemes.backgroundProblem = null;
            background.play();
        }
    }

    public void onPause() {
        if (!resumed) {
            return;
        }
        resumed = false;
        AndroidUtilities.cancelRunOnUIThread(guard);
        AndroidUtilities.cancelRunOnUIThread(changeLook);
        AndroidUtilities.cancelRunOnUIThread(animate);
        SpiderThemes.guardEnd();
        if (background != null) {
            LiteMode.removeOnPowerSaverAppliedListener(powerSaver);
            background.pause();
        }
    }

    /** The chat is closed or gets another theme: nothing of this one stays behind. */
    public void destroy() {
        onPause();
        if (background != null) {
            background.release();
            AndroidUtilities.removeFromParent(background);
        }
        synchronized (sessions) {
            for (int i = sessions.size() - 1; i >= 0; i--) {
                SpiderThemeSession s = sessions.get(i).get();
                if (s == null || s == this) {
                    sessions.remove(i);
                }
            }
        }
    }

    // ---- bubbles that change ----------------------------------------------------------------------

    private void onClip() {
        if (theme.manifest.switchOnClip) {
            nextLook();
        }
    }

    private void changeLookByTime() {
        if (resumed) {
            nextLook();
            AndroidUtilities.runOnUIThread(changeLook, Math.round(theme.manifest.switchEvery * 1000d));
        }
    }

    private void nextLook() {
        final int count = theme.manifest.looks.size();
        if (count > 1) {
            theme.look = (theme.look + 1) % count;
            redraw();
        }
    }

    private void animateBubbles() {
        if (resumed) {
            if (!LiteMode.isPowerSaverApplied()) {
                redraw();
            }
            AndroidUtilities.runOnUIThread(animate, 1000 / theme.manifest.bubbleFps);
        }
    }

    private void redraw() {
        list.invalidate(); // albums are painted by the list itself
        for (int i = 0; i < list.getChildCount(); i++) {
            if (list.getChildAt(i) instanceof ChatMessageCell) {
                list.getChildAt(i).invalidate();
            }
        }
    }

    // ---- changing the theme -----------------------------------------------------------------------

    /** The chat comes to the screen: another theme may have been chosen for it meanwhile. */
    public static void onChatResumed(ChatActivity chat) {
        if (chat.getSpiderTheme() != null || SpiderThemes.active()) {
            // not in the middle of showing the chat
            AndroidUtilities.runOnUIThread(() -> sync(chat));
        }
    }

    private static void sync(ChatActivity chat) {
        final SpiderTheme now = chat.getSpiderTheme();
        final SpiderTheme next = SpiderThemes.forDialog(chat.getDialogId());
        if (now == next || now != null && next != null && now.key.equals(next.key)) {
            return;
        }
        chat.setSpiderTheme(next);
    }

    /** Also the chats under the current screen let go of a theme that is not used any more. */
    static void syncAll() {
        final ArrayList<ChatActivity> chats = new ArrayList<>();
        synchronized (sessions) {
            for (WeakReference<SpiderThemeSession> ref : sessions) {
                SpiderThemeSession s = ref.get();
                ChatActivity chat = s == null ? null : s.chat.get();
                if (chat != null && !chats.contains(chat)) {
                    chats.add(chat);
                }
            }
        }
        for (ChatActivity chat : chats) {
            sync(chat);
        }
    }

    // ---- spacing ----------------------------------------------------------------------------------

    private static final class Gaps extends RecyclerView.ItemDecoration {
        private final int gap;
        private final int near;

        Gaps(int gap, int near) {
            this.gap = gap;
            this.near = near;
        }

        @Override
        public void getItemOffsets(@NonNull Rect out, @NonNull View view, @NonNull RecyclerView parent, @NonNull RecyclerView.State state) {
            out.set(0, 0, 0, 0);
            if (!(view instanceof ChatMessageCell)) {
                return;
            }
            final ChatMessageCell cell = (ChatMessageCell) view;
            final MessageObject.GroupedMessagePosition position = cell.getCurrentMessagesGroup() == null ? null : cell.getCurrentPosition();
            if (position != null && position.minY != 0) {
                return; // inside an album nothing moves apart
            }
            out.top = cell.isPinnedTop() ? near : gap;
        }
    }

    /** One of Telegram's icons with the picture of the theme in its place; the old one when the theme has none. */
    public static Drawable icon(SpiderTheme theme, String name, Drawable old) {
        final Drawable own = theme.icon(name, old.getIntrinsicWidth(), old.getIntrinsicHeight());
        return own != null ? own : old;
    }
}
