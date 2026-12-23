/*
 * Spidergram: end-to-end encryption for chosen Telegram group chats.
 * Licensed under GNU GPL v. 2 or later, like the rest of this source tree.
 */

package org.telegram.messenger.spidergram;

import android.content.Context;
import android.view.View;

import org.telegram.messenger.R;
import org.telegram.ui.Components.ItemOptions;
import org.telegram.ui.Components.RecyclerListView;
import org.telegram.ui.Components.UItem;
import org.telegram.ui.Components.UniversalAdapter;
import org.telegram.ui.Components.UniversalFragment;
import org.telegram.ui.UsersSelectActivity;

import java.util.ArrayList;

/** The settings of the ghost mode: what it hides, when it tells after all, and the chats it leaves out. */
public class SpiderGhostActivity extends UniversalFragment {

    private static final int ID_ON = 1;
    private static final int ID_READ = 2;
    private static final int ID_ONLINE = 3;
    private static final int ID_TYPING = 4;
    private static final int ID_STORIES = 5;
    private static final int ID_ANSWER = 6;
    private static final int ID_LATER = 7;
    private static final int ID_ADD = 8;

    @Override
    protected boolean useSimpleActionBar() {
        return true;
    }

    @Override
    public View createView(Context context) {
        setHasOwnBackground(true);
        fragmentView = super.createView(context);
        listView.setSections();
        listView.setSectionsDrawBackground(true);
        return fragmentView;
    }

    @Override
    protected RecyclerListView getListViewForSimpleGlass() {
        return listView;
    }

    @Override
    public boolean isSupportEdgeToEdge() {
        return true;
    }

    @Override
    public void onResume() {
        super.onResume();
        update();
    }

    @Override
    protected CharSequence getTitle() {
        return SpiderStrings.GHOST;
    }

    private void update() {
        if (listView != null && listView.adapter != null) {
            listView.adapter.update(true);
        }
    }

    @Override
    protected void fillItems(ArrayList<UItem> items, UniversalAdapter adapter) {
        final int parts = SpiderGhost.parts();
        items.add(UItem.asCheck(ID_ON, SpiderStrings.GHOST).setChecked(SpiderGhost.isOn()));
        items.add(UItem.asShadow(SpiderStrings.GHOST_INFO));

        items.add(UItem.asHeader(SpiderStrings.GHOST_HIDE));
        items.add(UItem.asCheck(ID_READ, SpiderStrings.GHOST_HIDE_READ).setChecked((parts & SpiderGhost.READ) != 0));
        items.add(UItem.asCheck(ID_ONLINE, SpiderStrings.GHOST_HIDE_ONLINE).setChecked((parts & SpiderGhost.ONLINE) != 0));
        items.add(UItem.asCheck(ID_TYPING, SpiderStrings.GHOST_HIDE_TYPING).setChecked((parts & SpiderGhost.TYPING) != 0));
        items.add(UItem.asCheck(ID_STORIES, SpiderStrings.GHOST_HIDE_STORIES).setChecked((parts & SpiderGhost.STORIES) != 0));
        items.add(UItem.asShadow(SpiderStrings.GHOST_HIDE_INFO));

        if ((parts & SpiderGhost.READ) != 0) {
            items.add(UItem.asCheck(ID_ANSWER, SpiderStrings.GHOST_ANSWER).setChecked(SpiderGhost.tellsOnAnswer()));
            items.add(UItem.asShadow(SpiderStrings.GHOST_ANSWER_INFO));
        }
        if ((parts & SpiderGhost.ONLINE) != 0) {
            items.add(UItem.asCheck(ID_LATER, SpiderStrings.GHOST_LATER).setChecked(SpiderGhost.isUnnoticed()));
            items.add(UItem.asShadow(SpiderStrings.GHOST_LATER_INFO));
        }

        items.add(UItem.asHeader(SpiderStrings.GHOST_OPEN));
        for (long dialogId : SpiderGhost.openChats(currentAccount)) {
            items.add(UItem.asFilterChat(true, dialogId));
        }
        items.add(UItem.asButton(ID_ADD, R.drawable.msg_add, SpiderStrings.GHOST_OPEN_ADD).accent());
        items.add(UItem.asShadow(SpiderStrings.GHOST_OPEN_INFO));
    }

    @Override
    protected void onClick(UItem item, View view, int position, float x, float y) {
        if (item.viewType == UniversalAdapter.VIEW_TYPE_FILTER_CHAT) {
            final long dialogId = item.dialogId;
            ItemOptions.makeOptions(this, view)
                    .add(R.drawable.msg_delete, SpiderStrings.GHOST_OPEN_REMOVE, true, () -> {
                        SpiderGhost.setOpen(currentAccount, dialogId, false);
                        update();
                    })
                    .show();
            return;
        }
        switch (item.id) {
            case ID_ON:
                SpiderGhost.setOn(!SpiderGhost.isOn());
                SpidergramUi.describeGhost();
                break;
            case ID_READ:
                flip(SpiderGhost.READ);
                break;
            case ID_ONLINE:
                flip(SpiderGhost.ONLINE);
                break;
            case ID_TYPING:
                flip(SpiderGhost.TYPING);
                break;
            case ID_STORIES:
                flip(SpiderGhost.STORIES);
                break;
            case ID_ANSWER:
                SpiderGhost.setTellsOnAnswer(!SpiderGhost.tellsOnAnswer());
                break;
            case ID_LATER:
                SpiderGhost.setUnnoticed(!SpiderGhost.isUnnoticed());
                break;
            case ID_ADD:
                pickChats();
                return;
            default:
                return;
        }
        update();
    }

    private static void flip(int part) {
        SpiderGhost.setPart(part, (SpiderGhost.parts() & part) == 0);
    }

    private void pickChats() {
        final ArrayList<Long> before = SpiderGhost.openChats(currentAccount);
        UsersSelectActivity picker = new UsersSelectActivity(true, new ArrayList<>(before), 0);
        picker.noChatTypes = true;
        picker.allowSelf = false;
        picker.setDelegate((ids, flags) -> {
            for (long dialogId : before) {
                if (!ids.contains(dialogId)) {
                    SpiderGhost.setOpen(currentAccount, dialogId, false);
                }
            }
            for (long dialogId : ids) {
                SpiderGhost.setOpen(currentAccount, dialogId, true);
            }
            update();
        });
        presentFragment(picker);
    }

    @Override
    protected boolean onLongClick(UItem item, View view, int position, float x, float y) {
        return false;
    }
}
