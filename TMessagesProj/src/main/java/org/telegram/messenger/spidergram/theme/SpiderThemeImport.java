/*
 * Spidergram: custom chat themes (.spidertheme).
 * Licensed under GNU GPL v. 2 or later, like the rest of this source tree.
 */

package org.telegram.messenger.spidergram.theme;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.FileLoader;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.R;
import org.telegram.messenger.Utilities;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.BottomSheet;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.ChatActivity;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Stories.recorder.ButtonWithCounterView;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.List;
import java.util.Locale;

/** Opens a theme file, from a chat or from the phone, and asks where to use it. */
public final class SpiderThemeImport {

    private static final int REQUEST = 9107;

    private SpiderThemeImport() {
    }

    // ---- from a chat ------------------------------------------------------------------------------

    public static boolean isTheme(MessageObject message) {
        String name = message == null ? null : message.getDocumentName();
        return name != null && name.toLowerCase(Locale.US).endsWith(SpiderThemeFormat.EXTENSION);
    }

    public static void open(BaseFragment fragment, MessageObject message, long dialogId) {
        File file = null;
        if (!TextUtils.isEmpty(message.messageOwner.attachPath)) {
            file = new File(message.messageOwner.attachPath);
        }
        if (file == null || !file.exists()) {
            file = FileLoader.getInstance(message.currentAccount).getPathToMessage(message.messageOwner);
        }
        open(fragment, file, dialogId);
    }

    public static void open(BaseFragment fragment, File file, long dialogId) {
        if (file == null || !file.exists()) {
            return;
        }
        install(fragment, () -> file, null, dialogId);
    }

    // ---- from the phone ---------------------------------------------------------------------------

    /** The system's own file picker: it needs no permission. The fragment passes the answer to {@link #onPicked}. */
    public static void pick(BaseFragment fragment) {
        try {
            Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            intent.addCategory(Intent.CATEGORY_OPENABLE);
            intent.setType("*/*");
            fragment.startActivityForResult(intent, REQUEST);
        } catch (Exception e) {
            FileLog.e(e);
        }
    }

    public static void onPicked(BaseFragment fragment, int request, int result, Intent data) {
        final Uri uri = request == REQUEST && result == Activity.RESULT_OK && data != null ? data.getData() : null;
        if (uri == null) {
            return;
        }
        final File copy = new File(ApplicationLoader.applicationContext.getCacheDir(), "import" + SpiderThemeFormat.EXTENSION);
        install(fragment, () -> {
            long size = 0;
            try (InputStream in = ApplicationLoader.applicationContext.getContentResolver().openInputStream(uri); OutputStream out = new FileOutputStream(copy)) {
                byte[] buffer = new byte[64 << 10];
                int n;
                while (in != null && (n = in.read(buffer)) > 0) {
                    size += n;
                    if (size > SpiderThemeFormat.MAX_ZIP) {
                        throw new SpiderThemeFormat.ThemeException("Файл темы больше " + (SpiderThemeFormat.MAX_ZIP >> 20) + " МБ");
                    }
                    out.write(buffer, 0, n);
                }
            }
            return copy;
        }, copy, 0);
    }

    // ---- check and unpack -------------------------------------------------------------------------

    private interface Source {
        File get() throws Exception;
    }

    private static void install(BaseFragment fragment, Source source, File toDelete, long dialogId) {
        final Context context = fragment.getParentActivity();
        if (context == null) {
            return;
        }
        final AlertDialog progress = new AlertDialog(context, AlertDialog.ALERT_TYPE_SPINNER, fragment.getResourceProvider());
        progress.setCanCancel(false);
        progress.showDelayed(150);
        Utilities.globalQueue.postRunnable(() -> {
            SpiderThemes.Result result = null;
            SpiderTheme theme = null;
            String error = null;
            try {
                result = SpiderThemes.install(source.get());
                theme = SpiderTheme.load(result.theme.dir);
            } catch (SpiderThemeFormat.ThemeException e) {
                error = e.getMessage();
            } catch (Throwable e) {
                FileLog.e(e);
                error = "Тема не открылась: " + e;
            }
            if (toDelete != null) {
                toDelete.delete();
            }
            final SpiderThemes.Result r = result;
            final SpiderTheme t = theme;
            final String problem = error;
            AndroidUtilities.runOnUIThread(() -> {
                try {
                    progress.dismiss();
                } catch (Exception ignore) {
                }
                if (fragment.getParentActivity() == null) {
                    return;
                }
                if (problem != null) {
                    showError(fragment, problem);
                } else {
                    show(fragment, r.theme, t, r.notes, r.replacedKeys, dialogId, true);
                }
                if (fragment instanceof SpiderThemesActivity) {
                    ((SpiderThemesActivity) fragment).reload();
                }
            });
        });
    }

    /** The text is meant for the one who makes the theme: it can be copied and given to the AI. */
    private static void showError(BaseFragment fragment, String error) {
        showText(fragment, "Тема не подошла", error);
    }

    static void showText(BaseFragment fragment, String title, String error) {
        AlertDialog.Builder builder = new AlertDialog.Builder(fragment.getParentActivity(), fragment.getResourceProvider());
        builder.setTitle(title);
        builder.setMessage(error);
        builder.setPositiveButton("Скопировать", (dialog, which) -> AndroidUtilities.addToClipboard(error));
        builder.setNegativeButton("Закрыть", null);
        fragment.showDialog(builder.create());
    }

    // ---- the theme --------------------------------------------------------------------------------

    /** Shows an installed theme from the list. */
    static void show(BaseFragment fragment, SpiderThemes.Installed installed, long dialogId) {
        Utilities.globalQueue.postRunnable(() -> {
            SpiderTheme theme = null;
            String error = null;
            try {
                theme = SpiderTheme.load(installed.dir);
            } catch (Throwable e) {
                FileLog.e(e);
                error = String.valueOf(e.getMessage());
            }
            final SpiderTheme t = theme;
            final String problem = error;
            AndroidUtilities.runOnUIThread(() -> {
                if (fragment.getParentActivity() == null) {
                    return;
                }
                if (problem != null) {
                    showError(fragment, problem);
                } else {
                    show(fragment, installed, t, null, null, dialogId, false);
                }
            });
        });
    }

    private static void show(BaseFragment fragment, SpiderThemes.Installed installed, SpiderTheme theme, List<String> notes, List<String> replacedKeys, long dialogId, boolean imported) {
        final Context context = fragment.getParentActivity();
        final Theme.ResourcesProvider colors = fragment.getResourceProvider();
        final SpiderThemeFormat.Manifest m = installed.manifest;
        final BottomSheet[] sheet = new BottomSheet[1];

        final LinearLayout box = new LinearLayout(context);
        box.setOrientation(LinearLayout.VERTICAL);
        box.addView(new SpiderThemePreview(context, theme), LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 190, 16, 16, 16, 0));
        box.addView(text(context, m.name, 20, true, Theme.key_dialogTextBlack, colors), LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 22, 14, 22, 0));
        final String by = (m.author.isEmpty() ? "" : "Автор: " + m.author + " · ") + AndroidUtilities.formatFileSize(installed.size);
        box.addView(text(context, by, 14, false, Theme.key_dialogTextGray3, colors), LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 22, 3, 22, 0));
        if (!m.description.isEmpty()) {
            box.addView(text(context, m.description, 15, false, Theme.key_dialogTextBlack, colors), LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 22, 8, 22, 0));
        }
        box.addView(text(context, contents(m), 14, false, Theme.key_dialogTextGray3, colors), LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 22, 8, 22, 0));
        if (notes != null && !notes.isEmpty()) {
            final String all = TextUtils.join("\n", notes);
            final TextView view = text(context, "Замечания для автора темы (нажмите, чтобы скопировать):\n" + all, 13, false, Theme.key_dialogTextGray3, colors);
            view.setMaxLines(8);
            view.setOnClickListener(v -> {
                AndroidUtilities.addToClipboard(all);
                BulletinFactory.of(fragment).createCopyBulletin("Скопировано").show();
            });
            box.addView(view, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 22, 8, 22, 0));
        }

        final ButtonWithCounterView all = new ButtonWithCounterView(context, true, colors);
        all.setText("Для всего Telegram", false);
        all.setOnClickListener(v -> {
            sheet[0].dismiss();
            apply(fragment, 0, installed, replacedKeys);
        });
        box.addView(all, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 48, 16, 16, 16, 0));
        if (dialogId != 0) {
            final ButtonWithCounterView one = new ButtonWithCounterView(context, false, colors);
            one.setText("Только для этого чата", false);
            one.setOnClickListener(v -> {
                sheet[0].dismiss();
                apply(fragment, dialogId, installed, replacedKeys);
            });
            box.addView(one, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 48, 16, 8, 16, 0));
        }
        final ButtonWithCounterView later = new ButtonWithCounterView(context, false, colors);
        later.setText(imported ? "Пока только сохранить" : "Удалить тему", false);
        later.setOnClickListener(v -> {
            sheet[0].dismiss();
            if (!imported) {
                askDelete(fragment, installed);
            }
        });
        box.addView(later, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 48, 16, 8, 16, 12));

        final ScrollView scroll = new ScrollView(context);
        scroll.addView(box);
        sheet[0] = new BottomSheet.Builder(context, false, colors).setCustomView(scroll).create();
        fragment.showDialog(sheet[0]);
    }

    /** What the theme changes, in a line. */
    static String contents(SpiderThemeFormat.Manifest m) {
        StringBuilder sb = new StringBuilder();
        if (m.background != null) {
            String type = m.background.type;
            sb.append("video".equals(type) ? "видеофон" : "shader".equals(type) ? "живой фон (шейдер)" : "фон");
        }
        if (!m.looks.isEmpty()) {
            sb.append(sb.length() == 0 ? "" : ", ").append(m.looks.size() > 1 ? "пузыри, видов: " + m.looks.size() : "пузыри");
        }
        if (!m.colors.isEmpty() || m.attheme != null || !"app".equals(m.base)) {
            sb.append(sb.length() == 0 ? "" : ", ").append("цвета");
        }
        if (m.fontText != null || m.fontBold != null) {
            sb.append(sb.length() == 0 ? "" : ", ").append("шрифт");
        }
        if (!m.icons.isEmpty()) {
            sb.append(sb.length() == 0 ? "" : ", ").append("иконки");
        }
        if (m.gap > 0 || m.gapNear > 0) {
            sb.append(sb.length() == 0 ? "" : ", ").append("отступы");
        }
        return sb.length() == 0 ? "Тема ничего не меняет" : "Меняет: " + sb;
    }

    private static void apply(BaseFragment fragment, long dialogId, SpiderThemes.Installed theme, List<String> replacedKeys) {
        final Object before = SpiderThemes.snapshot();
        SpiderThemes.use(dialogId, theme.key);
        SpiderThemes.finishReplace(replacedKeys, theme.key);
        onChosen(fragment);
        // An open chat is built anew with the theme; the message comes after that.
        AndroidUtilities.runOnUIThread(() -> {
            if (fragment.getParentActivity() != null && !fragment.isPaused()) {
                BulletinFactory.of(fragment).createSimpleBulletin(R.raw.contact_check, "Тема «" + theme.manifest.name + "» включена", "Отменить", () -> {
                    SpiderThemes.restore(before);
                    onChosen(fragment);
                }).show();
            }
        }, 500);
    }

    private static void onChosen(BaseFragment fragment) {
        if (fragment instanceof SpiderThemesActivity) {
            ((SpiderThemesActivity) fragment).reload();
        } else if (fragment instanceof ChatActivity) {
            SpiderThemeSession.onChatResumed((ChatActivity) fragment);
        }
    }

    static void askDelete(BaseFragment fragment, SpiderThemes.Installed theme) {
        AlertDialog.Builder builder = new AlertDialog.Builder(fragment.getParentActivity(), fragment.getResourceProvider());
        builder.setTitle("Удалить тему");
        builder.setMessage("Удалить «" + theme.manifest.name + "» с телефона? Чаты с ней вернутся к оформлению Telegram.");
        builder.setPositiveButton("Удалить", (dialog, which) -> {
            SpiderThemes.delete(theme.key);
            if (fragment instanceof SpiderThemesActivity) {
                AndroidUtilities.runOnUIThread(((SpiderThemesActivity) fragment)::reload, 150);
            }
        });
        builder.setNegativeButton("Отмена", null);
        builder.makeRed(AlertDialog.BUTTON_POSITIVE);
        fragment.showDialog(builder.create());
    }

    private static TextView text(Context context, String value, int size, boolean bold, int color, Theme.ResourcesProvider colors) {
        TextView view = new TextView(context);
        view.setText(value);
        view.setTextSize(TypedValue.COMPLEX_UNIT_DIP, size);
        view.setTextColor(Theme.getColor(color, colors));
        view.setGravity(Gravity.START);
        if (bold) {
            view.setTypeface(AndroidUtilities.bold());
        }
        return view;
    }
}
