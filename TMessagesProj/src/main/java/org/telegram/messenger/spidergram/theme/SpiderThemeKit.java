/*
 * Spidergram: custom chat themes (.spidertheme).
 * Licensed under GNU GPL v. 2 or later, like the rest of this source tree.
 */

package org.telegram.messenger.spidergram.theme;

import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.AssetManager;
import android.net.Uri;
import android.os.Build;

import androidx.core.content.FileProvider;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.MediaController;
import org.telegram.messenger.R;
import org.telegram.messenger.Utilities;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.BasePermissionsActivity;
import org.telegram.ui.Components.BulletinFactory;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * The instruction for an AI agent with its checking script and examples. It is a part of the app (assets/spidertheme),
 * so it always describes the format this version reads.
 */
final class SpiderThemeKit {

    private static final String ASSETS = "spidertheme";
    private static final String NAME = "spidertheme-kit.zip";

    private SpiderThemeKit() {
    }

    /** Puts the kit into the phone's Downloads and offers to send it on. */
    static void save(BaseFragment fragment) {
        final Activity activity = fragment.getParentActivity();
        if (activity == null) {
            return;
        }
        final String permission = android.Manifest.permission.WRITE_EXTERNAL_STORAGE;
        if (Build.VERSION.SDK_INT >= 23 && Build.VERSION.SDK_INT <= 28 && activity.checkSelfPermission(permission) != PackageManager.PERMISSION_GRANTED) {
            activity.requestPermissions(new String[]{permission}, BasePermissionsActivity.REQUEST_CODE_EXTERNAL_STORAGE);
            return;
        }
        Utilities.globalQueue.postRunnable(() -> {
            final File file;
            try {
                file = build();
            } catch (IOException e) {
                FileLog.e(e);
                return;
            }
            AndroidUtilities.runOnUIThread(() -> MediaController.saveFile(file.getPath(), activity, 2, NAME, "application/zip", uri -> {
                if (fragment.getParentActivity() != null && !fragment.isPaused()) {
                    BulletinFactory.of(fragment).createSimpleBulletin(R.raw.ic_download, "Сохранено в «Загрузки»: " + NAME, "Отправить", () -> share(fragment, file)).show();
                }
            }));
        });
    }

    private static void share(BaseFragment fragment, File file) {
        final Activity activity = fragment.getParentActivity();
        if (activity == null) {
            return;
        }
        try {
            final Uri uri = FileProvider.getUriForFile(activity, ApplicationLoader.getApplicationId() + ".provider", file);
            final Intent intent = new Intent(Intent.ACTION_SEND);
            intent.setType("application/zip");
            intent.putExtra(Intent.EXTRA_STREAM, uri);
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            activity.startActivity(Intent.createChooser(intent, "Отправить набор"));
        } catch (Exception e) {
            FileLog.e(e);
        }
    }

    private static File build() throws IOException {
        final File file = new File(AndroidUtilities.getCacheDir(), NAME);
        final AssetManager assets = ApplicationLoader.applicationContext.getAssets();
        try (ZipOutputStream zip = new ZipOutputStream(new FileOutputStream(file))) {
            add(assets, ASSETS, zip);
        }
        return file;
    }

    private static void add(AssetManager assets, String path, ZipOutputStream zip) throws IOException {
        final String[] children = assets.list(path);
        if (children != null && children.length > 0) {
            for (String child : children) {
                add(assets, path + "/" + child, zip);
            }
            return;
        }
        zip.putNextEntry(new ZipEntry(path));
        try (InputStream in = assets.open(path)) {
            final byte[] buffer = new byte[16 << 10];
            int n;
            while ((n = in.read(buffer)) > 0) {
                zip.write(buffer, 0, n);
            }
        }
        zip.closeEntry();
    }
}
