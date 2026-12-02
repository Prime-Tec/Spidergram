/*
 * Spidergram: custom chat themes (.spidertheme).
 * Licensed under GNU GPL v. 2 or later, like the rest of this source tree.
 */

package org.telegram.messenger.spidergram.theme;

import android.content.Context;
import android.content.Intent;
import android.view.View;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.R;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.Components.RecyclerListView;
import org.telegram.ui.Components.UItem;
import org.telegram.ui.Components.UniversalAdapter;
import org.telegram.ui.Components.UniversalFragment;

import java.util.ArrayList;

/** How to make a theme of one's own, step by step, for someone who has never done it. Needs nothing outside the app. */
public class SpiderThemeGuideActivity extends UniversalFragment {

    public static final String TITLE = "Как сделать свою тему";

    private static final int ID_KIT = 1;
    private static final int ID_PROMPT = 2;
    private static final int ID_IMPORT = 3;
    private static final int ID_READ = 4;

    private static final String PROMPT = "Сделай тему для Spidergram (это оформление чатов Telegram) по инструкции из приложенного архива spidertheme-kit.zip. "
            + "Сначала целиком прочитай в нём SPIDERTHEME.md. Проверь тему скриптом spidertheme.py и пришли мне один готовый файл .spidertheme.\n\n"
            + "Какую тему я хочу: ";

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
    public void onActivityResultFragment(int requestCode, int resultCode, Intent data) {
        SpiderThemeImport.onPicked(this, requestCode, resultCode, data);
    }

    @Override
    protected CharSequence getTitle() {
        return TITLE;
    }

    @Override
    protected void fillItems(ArrayList<UItem> items, UniversalAdapter adapter) {
        items.add(UItem.asShadow("Тему делает ИИ, вам нужно только описать, какую вы хотите. Программировать не придётся. "
                + "Подойдёт любой ИИ, который умеет открывать архивы и создавать файлы: ChatGPT, Claude, Codex и похожие."));

        items.add(UItem.asHeader("Шаг 1. Набор для ИИ"));
        items.add(UItem.asButton(ID_KIT, R.drawable.msg_download, "Скачать набор").accent());
        items.add(UItem.asShadow("Архив spidertheme-kit.zip появится в «Загрузках». В нём инструкция, список цветов и проверка готовой темы. Приложите его к сообщению для ИИ."));

        items.add(UItem.asHeader("Шаг 2. Запрос"));
        items.add(UItem.asButton(ID_PROMPT, R.drawable.msg_copy, "Скопировать запрос").accent());
        items.add(UItem.asShadow("Вставьте его в чат с ИИ и допишите своими словами, что хотите. Например:\n\n"
                + "«Ночной город под дождём, капли стекают по стеклу, пузыри полупрозрачные с неоновой рамкой».\n\n"
                + "«Светлая, спокойная, как старая книга: бумажный фон, шрифт с засечками, тонкие рамки».\n\n"
                + "«Фон из моего видео (приложил), сообщения тёмные, чтобы текст хорошо читался».\n\n"
                + "Картинку, видео или шрифт для темы приложите туда же."));

        items.add(UItem.asHeader("Шаг 3. Установка"));
        items.add(UItem.asButton(ID_IMPORT, R.drawable.msg_theme, SpiderThemesActivity.IMPORT).accent());
        items.add(UItem.asShadow("ИИ пришлёт файл с окончанием .spidertheme. Выберите его здесь или отправьте себе в «Избранное» и нажмите на него. "
                + "Сначала откроется предпросмотр.\n\n"
                + "Если тема не подошла, приложение напишет почему. Нажмите «Скопировать» и отправьте этот текст ИИ: он исправит. "
                + "Так же просите и поправки: «сделай фон темнее», «другая форма сообщений». Новая версия заменит старую."));

        items.add(UItem.asButton(ID_READ, R.drawable.msg_info, "Полная инструкция для ИИ"));
        items.add(UItem.asShadow("Всё, что умеет тема: фон, видео, форма и цвет сообщений, шрифт, иконки. Пригодится, если хотите собрать её вручную.\n\n"
                + "Тема не может запускать программы и читать переписку, и видите её только вы. Видео и живой фон расходуют батарею, пока чат открыт; "
                + "в режиме энергосбережения вместо них неподвижная картинка."));
    }

    @Override
    protected void onClick(UItem item, View view, int position, float x, float y) {
        if (item.id == ID_KIT) {
            SpiderThemeKit.save(this);
        } else if (item.id == ID_PROMPT) {
            if (AndroidUtilities.addToClipboard(PROMPT)) {
                BulletinFactory.of(this).createCopyBulletin("Запрос скопирован").show();
            }
        } else if (item.id == ID_IMPORT) {
            SpiderThemeImport.pick(this);
        } else if (item.id == ID_READ) {
            SpiderThemeKit.read(this);
        }
    }

    @Override
    protected boolean onLongClick(UItem item, View view, int position, float x, float y) {
        return false;
    }
}
