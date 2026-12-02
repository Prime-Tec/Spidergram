package org.telegram.ui;

import android.content.ComponentName;
import android.content.Context;
import android.content.pm.PackageManager;

import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.R;

public class LauncherIconController {
    public static void tryFixLauncherIconIfNeeded() {
        for (LauncherIcon icon : LauncherIcon.values()) {
            if (isEnabled(icon)) {
                return;
            }
        }

        setIcon(LauncherIcon.DEFAULT);
    }

    public static boolean isEnabled(LauncherIcon icon) {
        return isEnabled(icon, false) || isEnabled(icon, true);
    }

    private static boolean isEnabled(LauncherIcon icon, boolean telegramName) {
        Context ctx = ApplicationLoader.applicationContext;
        int i = ctx.getPackageManager().getComponentEnabledSetting(icon.getComponentName(ctx, telegramName));
        return i == PackageManager.COMPONENT_ENABLED_STATE_ENABLED || i == PackageManager.COMPONENT_ENABLED_STATE_DEFAULT && icon == LauncherIcon.DEFAULT && !telegramName;
    }

    /** Spidergram: the launcher shows "Telegram" under the icon. Each icon has a second alias with that label. */
    public static boolean isTelegramName() {
        for (LauncherIcon icon : LauncherIcon.values()) {
            if (isEnabled(icon, true)) {
                return true;
            }
        }
        return false;
    }

    public static void setTelegramName(boolean telegramName) {
        LauncherIcon current = LauncherIcon.DEFAULT;
        for (LauncherIcon icon : LauncherIcon.values()) {
            if (isEnabled(icon)) {
                current = icon;
                break;
            }
        }
        setIcon(current, telegramName);
    }

    public static void setIcon(LauncherIcon icon) {
        setIcon(icon, isTelegramName());
    }

    private static void setIcon(LauncherIcon icon, boolean telegramName) {
        Context ctx = ApplicationLoader.applicationContext;
        PackageManager pm = ctx.getPackageManager();
        ComponentName chosen = icon.getComponentName(ctx, telegramName);
        // the new one first: the launcher never sees the app without an icon
        pm.setComponentEnabledSetting(chosen, PackageManager.COMPONENT_ENABLED_STATE_ENABLED, PackageManager.DONT_KILL_APP);
        for (LauncherIcon i : LauncherIcon.values()) {
            for (int a = 0; a < 2; a++) {
                ComponentName name = i.getComponentName(ctx, a == 1);
                if (!name.equals(chosen)) {
                    pm.setComponentEnabledSetting(name, PackageManager.COMPONENT_ENABLED_STATE_DISABLED, PackageManager.DONT_KILL_APP);
                }
            }
        }
    }

    public enum LauncherIcon {
        DEFAULT("DefaultIcon", R.drawable.spider_icon_background, R.drawable.spider_icon_foreground, R.string.AppIconDefault), // Spidergram's own
        TELEGRAM("TelegramIcon", R.drawable.icon_background_sa, R.mipmap.icon_foreground_sa, R.string.AppIconDefault),
        VINTAGE("VintageIcon", R.drawable.icon_6_background_sa, R.mipmap.icon_6_foreground_sa, R.string.AppIconVintage),
        AQUA("AquaIcon", R.drawable.icon_4_background_sa, R.mipmap.icon_foreground_sa, R.string.AppIconAqua),
        PREMIUM("PremiumIcon", R.drawable.icon_3_background_sa, R.mipmap.icon_3_foreground_sa, R.string.AppIconPremium, true),
        TURBO("TurboIcon", R.drawable.icon_5_background_sa, R.mipmap.icon_5_foreground_sa, R.string.AppIconTurbo, true),
        NOX("NoxIcon", R.mipmap.icon_2_background_sa, R.mipmap.icon_foreground_sa, R.string.AppIconNox, true);

        public final String key;
        public final int background;
        public final int foreground;
        public final int title;
        public final boolean premium;

        private ComponentName componentName;
        private ComponentName telegramComponentName;

        /** The aliases are in AndroidManifest_standalone.xml; the ones ending with "Tg" are labeled "Telegram". */
        ComponentName getComponentName(Context ctx, boolean telegramName) {
            if (componentName == null || telegramComponentName == null) {
                componentName = new ComponentName(ctx.getPackageName(), "org.telegram.messenger." + key);
                telegramComponentName = new ComponentName(ctx.getPackageName(), "org.telegram.messenger." + key + "Tg");
            }
            return telegramName ? telegramComponentName : componentName;
        }

        public String getTitle() {
            return this == DEFAULT ? "Spidergram" : this == TELEGRAM ? "Telegram" : LocaleController.getString(title);
        }

        LauncherIcon(String key, int background, int foreground, int title) {
            this(key, background, foreground, title, false);
        }

        LauncherIcon(String key, int background, int foreground, int title, boolean premium) {
            this.key = key;
            this.background = background;
            this.foreground = foreground;
            this.title = title;
            this.premium = premium;
        }
    }
}
