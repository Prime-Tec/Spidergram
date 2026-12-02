/*
 * Spidergram: custom chat themes (.spidertheme).
 * Licensed under GNU GPL v. 2 or later, like the rest of this source tree.
 */

package org.telegram.messenger.spidergram.theme;

import android.content.Context;
import android.content.Intent;
import android.view.View;

import org.telegram.messenger.R;
import org.telegram.ui.Components.RecyclerListView;
import org.telegram.ui.Components.UItem;
import org.telegram.ui.Components.UniversalAdapter;
import org.telegram.ui.Components.UniversalFragment;

import java.util.ArrayList;
import java.util.List;

/** The installed custom themes: which one all chats use, or one chat. Opened from Telegram's own theme settings. */
public class SpiderThemesActivity extends UniversalFragment {

    public static final String TITLE = "Темы Spidergram";
    public static final String IMPORT = "Импортировать тему из файла";
    public static final String MENU = "Тема Spidergram";

    private static final int ID_IMPORT = 1;
    private static final int ID_AS_ALL = 2;
    private static final int ID_NONE = 3;
    private static final int ID_GUIDE = 4;
    private static final int ID_PROBLEM = 5;
    private static final int ID_THEME = 100;

    /** 0: the theme of all chats. */
    private final long dialogId;
    private List<SpiderThemes.Installed> themes = new ArrayList<>();

    public SpiderThemesActivity(long dialogId) {
        this.dialogId = dialogId;
    }

    void reload() {
        themes = SpiderThemes.installed();
        if (listView != null && listView.adapter != null) {
            listView.adapter.update(true);
        }
    }

    @Override
    protected boolean useSimpleActionBar() {
        return true;
    }

    @Override
    public View createView(Context context) {
        setHasOwnBackground(true);
        themes = SpiderThemes.installed();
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
        reload();
    }

    @Override
    public void onActivityResultFragment(int requestCode, int resultCode, Intent data) {
        SpiderThemeImport.onPicked(this, requestCode, resultCode, data);
    }

    @Override
    protected CharSequence getTitle() {
        return TITLE;
    }

    @Override
    protected void fillItems(ArrayList<UItem> items, UniversalAdapter adapter) {
        items.add(UItem.asButton(ID_IMPORT, R.drawable.msg_download, IMPORT).accent());
        items.add(UItem.asShadow("Файл .spidertheme можно также открыть нажатием прямо в чате."));

        final String chosen = dialogId == 0 ? SpiderThemes.forAll() : SpiderThemes.forChat(dialogId);
        items.add(UItem.asHeader(dialogId == 0 ? "Для всего Telegram" : "Для этого чата"));
        if (dialogId != 0) {
            items.add(UItem.asRadio(ID_AS_ALL, "Как во всём Telegram").setChecked(chosen == null));
        }
        items.add(UItem.asRadio(ID_NONE, "Без своей темы, как в Telegram").setChecked("".equals(chosen)));
        for (int i = 0; i < themes.size(); i++) {
            SpiderThemes.Installed t = themes.get(i);
            String name = SpiderThemes.isBroken(t.key) ? t.manifest.name + " (выключена: из-за неё закрывалось приложение)" : t.manifest.name;
            items.add(UItem.asRadio(ID_THEME + i, name).setChecked(t.key.equals(chosen)));
        }
        final int own = dialogId == 0 ? SpiderThemes.ownCount() : 0;
        items.add(UItem.asShadow("Долгое нажатие на тему: предпросмотр и удаление.\n\n"
                + (own == 0 ? "" : "Чатов, где тема выбрана отдельно: " + own + ". «Без своей темы» выключит её и там.\n\n")
                + (dialogId == 0 ? "Тема меняет чаты, а её цветами красятся список чатов, настройки и меню. Прежняя тема Telegram вернётся, когда вы её выключите.\n\n" : "")
                + "Без своей темы Spidergram ничего из неё не держит в памяти и не рисует. "
                + "Если выбрать обычную тему в «Настройках чатов», свои темы выключатся во всех чатах."));

        if (SpiderThemes.active() && SpiderThemes.backgroundProblem != null) {
            items.add(UItem.asButton(ID_PROBLEM, R.drawable.msg_info, "Почему фон не движется?").red());
            items.add(UItem.asShadow("В последнем открытом чате вместо видео или живого фона показана картинка."));
        }

        items.add(UItem.asButton(ID_GUIDE, R.drawable.msg_info, SpiderThemeGuideActivity.TITLE).accent());
        items.add(UItem.asShadow("Тему рисует ИИ по вашему описанию: три шага, инструкция для него уже в приложении."));
    }

    @Override
    protected void onClick(UItem item, View view, int position, float x, float y) {
        if (item.id == ID_IMPORT) {
            SpiderThemeImport.pick(this);
        } else if (item.id == ID_PROBLEM) {
            if (SpiderThemes.backgroundProblem != null) {
                SpiderThemeImport.showText(this, "Фон стоит", SpiderThemes.backgroundProblem);
            }
        } else if (item.id == ID_GUIDE) {
            presentFragment(new SpiderThemeGuideActivity());
        } else if (item.id == ID_AS_ALL) {
            SpiderThemes.use(dialogId, null);
            reload();
        } else if (item.id == ID_NONE) {
            SpiderThemes.use(dialogId, "");
            reload();
        } else if (item.id >= ID_THEME && item.id - ID_THEME < themes.size()) {
            SpiderThemes.use(dialogId, themes.get(item.id - ID_THEME).key);
            reload();
        }
    }

    @Override
    protected boolean onLongClick(UItem item, View view, int position, float x, float y) {
        if (item.id >= ID_THEME && item.id - ID_THEME < themes.size()) {
            SpiderThemeImport.show(this, themes.get(item.id - ID_THEME), dialogId);
            return true;
        }
        return false;
    }
}
