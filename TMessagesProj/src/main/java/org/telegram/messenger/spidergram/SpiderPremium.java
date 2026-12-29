package org.telegram.messenger.spidergram;

import org.telegram.messenger.MessageObject;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.MessagesStorage;
import org.telegram.messenger.UserConfig;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ChatActivity;

import java.util.ArrayList;

/**
 * Features that Telegram's app keeps for Premium although nothing but the app itself checks: they
 * are open to everyone here. Whatever Telegram's server decides (file size, limits, download speed...)
 * still needs a real subscription, so {@link UserConfig#isPremium()} keeps telling the truth and is
 * not touched. What other people see (reactions, animated emoji, effects, a status, colours) goes past
 * Telegram to those who have Spidergram: {@link SpiderNotes}, {@link SpiderLook}.
 */
public final class SpiderPremium {

    public static final boolean ON = true;

    private static final String PREF_ALL_CHATS = "spiderAllChatsPosition";
    private static final String PREF_FOLDERS = "spiderFolderOrder";
    /** The id of the "All chats" tab in the folder order. */
    private static final Integer ALL_CHATS_ID = 0;
    private static final int FOLDER_COLORS = 7;

    private SpiderPremium() {
    }

    public static boolean unlocked(int account) {
        return ON || isPremium(account);
    }

    /** {@link UserConfig#hasPremiumOnAccounts()} for things of the app as a whole: icons, the fourth account. */
    public static boolean unlockedOnAccounts() {
        return ON || UserConfig.hasPremiumOnAccounts();
    }

    private static boolean isPremium(int account) {
        return UserConfig.getInstance(account).isPremium();
    }

    // ---- encrypted chats ------------------------------------------------------------------------

    /**
     * True if a message written in this chat now goes out encrypted. The server then sees neither
     * custom emoji nor stickers, so it has nothing to refuse.
     */
    public static boolean sealedChat(int account, long dialogId, BaseFragment fragment) {
        if (!ON || dialogId == 0) {
            return false;
        }
        long topic = 0;
        if (fragment instanceof ChatActivity) {
            ChatActivity chat = (ChatActivity) fragment;
            if (chat.getDialogId() == dialogId) {
                if (chat.getChatMode() != 0) {
                    return false;
                }
                topic = chat.getTopicId();
            }
        }
        return Spidergram.isEncrypted(account, dialogId, topic);
    }

    public static boolean sealedChat(BaseFragment fragment) {
        return fragment instanceof ChatActivity && sealedChat(fragment.getCurrentAccount(), ((ChatActivity) fragment).getDialogId(), fragment);
    }

    /**
     * A message that travelled encrypted. Translation is done by servers: they either hold only the
     * ciphertext, or would have to be given the text.
     */
    public static boolean isSealed(MessageObject message) {
        if (message != null && message.scheduled) {
            // Shown without a lock (its number is not one of the chat's), but it is kept and goes out encrypted.
            // The lock may have been opened since: in a chat with keys any of them may be one of those.
            return SpiderKeys.hasKeys(message.currentAccount, message.getDialogId()) || SpiderGuard.waits(message.currentAccount, message.getDialogId());
        }
        return SpidergramUi.cameEncrypted(message);
    }

    // ---- folders --------------------------------------------------------------------------------

    /** Without Premium the server does not keep folder colors: the ones picked here stay. */
    public static int folderColor(int account, int local, int remote) {
        return folderTagsAreLocal(account) && local >= 0 ? local : remote;
    }

    public static boolean folderTagsAreLocal(int account) {
        return ON && !isPremium(account);
    }

    /** Tags switched on without Premium: folders that have no color yet get one, as the server would do. */
    public static void colorFolders(int account) {
        ArrayList<MessagesController.DialogFilter> filters = MessagesController.getInstance(account).getDialogFilters();
        for (int i = 0; i < filters.size(); i++) {
            MessagesController.DialogFilter filter = filters.get(i);
            if (!filter.isDefault() && filter.color < 0) {
                filter.color = i % FOLDER_COLORS;
                MessagesStorage.getInstance(account).saveDialogFilter(filter, false, false);
            }
        }
    }

    /** The order to send: without Premium the server wants "All chats" first, its real place is kept here. */
    public static void serverOrder(int account, ArrayList<Integer> order) {
        if (ON && !isPremium(account) && order.remove(ALL_CHATS_ID)) {
            order.add(0, ALL_CHATS_ID);
        }
    }

    /** Remembers where "All chats" stands after the tabs were moved. */
    public static void rememberOrder(int account, ArrayList<MessagesController.DialogFilter> filters) {
        if (!ON) {
            return;
        }
        ArrayList<Integer> all = new ArrayList<>();
        for (MessagesController.DialogFilter filter : filters) {
            all.add(filter.id);
        }
        String folders = SpiderFolders.order(all);
        MessagesController.getMainSettings(account).edit().putString(PREF_FOLDERS, folders).apply();
        int position = 0;
        for (int i = 0; i < filters.size(); i++) {
            if (filters.get(i).isDefault()) {
                position = i;
                break;
            }
        }
        MessagesController.getMainSettings(account).edit().putInt(PREF_ALL_CHATS, position).apply();
    }

    /** The order that came from the server, with "All chats" put back to where it was moved here. */
    public static void restoreOrder(int account, ArrayList<Integer> order) {
        if (ON) {
            SpiderFolders.restore(MessagesController.getMainSettings(account).getString(PREF_FOLDERS, null), order);
        }
        if (!ON || isPremium(account)) {
            return;
        }
        int position = MessagesController.getMainSettings(account).getInt(PREF_ALL_CHATS, 0);
        if (position > 0 && order.remove(ALL_CHATS_ID)) {
            order.add(Math.min(position, order.size()), ALL_CHATS_ID);
        }
    }

    // ---- profile photo made of an emoji ---------------------------------------------------------

    /**
     * A background only Premium may describe to the server: the finished video is uploaded instead of
     * the description (emoji + colors), like any other video photo.
     */
    public static TLRPC.VideoSize avatarMarkup(int account, boolean premiumBackground, TLRPC.VideoSize markup) {
        return ON && premiumBackground && !isPremium(account) ? null : markup;
    }
}
