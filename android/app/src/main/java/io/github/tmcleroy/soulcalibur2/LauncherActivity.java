// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 Tommy McLeroy. Taken from cps2recomp's android/.
package io.github.tmcleroy.soulcalibur2;

import android.content.ClipData;
import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;
import android.provider.Settings;
import android.util.Log;
import android.widget.Toast;

import org.libsdl.app.SDLActivity;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;

// The launcher (libsoulcalibur2-launcher.so: recomp-common's launcher). What a launcher does elsewhere by
// starting a program, it asks this activity for, from its own thread (recomp-common/launcher/src/game_process.cpp):
// startGame() starts a game's activity in the next process slot, and gameResult() says how it ended; importFiles()
// asks the player for a disc image with the system's Storage Access Framework picker and keeps a direct persistable
// URI reference so the launcher and game read the ISO in place without copying; installPackage() hands a new
// version's APK, downloaded and checked, to Android's installer (recomp-common/launcher/src/update.cpp).
public class LauncherActivity extends SDLActivity {
    static final int STILL_RUNNING = Integer.MIN_VALUE;
    private static final Class<?>[] SLOTS = {
        GameActivity.Slot0.class, GameActivity.Slot1.class, GameActivity.Slot2.class, GameActivity.Slot3.class};
    private static final int REQUEST_GAME = 1;
    private static final int REQUEST_IMPORT = 2;
    private static final int REQUEST_INSTALLS = 3;

    private int nextSlot = 0;
    private volatile int result = 0;
    private volatile String lastGameLog = null;
    private volatile String imported = "";
    private volatile long importCopiedBytes = 0;
    private volatile long importTotalBytes = 0;
    private volatile String importErrorMessage = null;
    private String importFolder;
    private volatile String pendingInstall;

    @Override
    protected String[] getLibraries() {
        return new String[] {"SDL3", "soulcalibur2-launcher"};
    }

    @Override
    protected void onCreate(android.os.Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        unpackGame();
    }

    // A development build's own disc image and guests (tools/release/android.sh GAME_DISC: assets/game/), copied into
    // the launcher's folder once, away from the activity's thread (they are gigabytes), and the launcher set to them;
    // then the launcher starts again to find them
    private void unpackGame() {
        final String[] files;
        try {
            files = getAssets().list("game");
        } catch (Exception e) {
            return;
        }
        if (files == null || files.length == 0) {
            return;
        }
        final File home = new File(getExternalFilesDir(null), "Soulcalibur II");
        final File done = new File(home, "imported/.packed-" + packedVersion());
        if (done.exists()) {
            return;
        }
        Toast.makeText(this, "Unpacking the game files packed in this build (a minute or two); "
            + "the launcher starts again when done", Toast.LENGTH_LONG).show();
        new Thread(() -> {
            try {
                File importedDir = new File(home, "imported");
                File guest = new File(home, "guest");
                importedDir.mkdirs();
                guest.mkdirs();
                for (String name : files) {
                    File to = new File(name.equals("disc.iso") ? importedDir : guest, name);
                    File partial = new File(to.getPath() + ".part");
                    try (InputStream in = getAssets().open("game/" + name); OutputStream out = new FileOutputStream(partial)) {
                        byte[] buffer = new byte[1 << 20];
                        for (int got; (got = in.read(buffer)) > 0;) {
                            out.write(buffer, 0, got);
                        }
                    }
                    to.delete();
                    partial.renameTo(to);
                }
                // (launcher.ini: the game's disc, in its [game] section; the rest of the file kept)
                File ini = new File(home, "launcher.ini");
                String text = ini.exists() ? new String(java.nio.file.Files.readAllBytes(ini.toPath()),
                    java.nio.charset.StandardCharsets.UTF_8) : "";
                String disc = "disc=" + new File(importedDir, "disc.iso").getPath();
                StringBuilder out = new StringBuilder();
                boolean inGame = false, written = false;
                for (String line : text.split("\n", -1)) {
                    if (line.startsWith("[")) {
                        if (inGame && !written) {
                            out.append(disc).append('\n');
                            written = true;
                        }
                        inGame = line.trim().equals("[game]");
                    } else if (inGame && line.startsWith("disc=")) {
                        if (!written) {
                            out.append(disc).append('\n');
                            written = true;
                        }
                        continue;
                    }
                    out.append(line).append('\n');
                }
                if (!written) {
                    out.append(inGame ? "" : "[game]\n").append(disc).append('\n');
                }
                java.nio.file.Files.write(ini.toPath(), out.toString().replaceAll("\n+$", "\n")
                    .getBytes(java.nio.charset.StandardCharsets.UTF_8));
                done.createNewFile();
                Log.v("soulcalibur2", "unpacked the packed game files");
                // (the launcher again, in a new process: it reads launcher.ini when it starts)
                Intent again = getPackageManager().getLaunchIntentForPackage(getPackageName());
                again.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK);
                startActivity(again);
                System.exit(0);
            } catch (Exception e) {
                Log.w("soulcalibur2", "the packed game files: " + e);
            }
        }).start();
    }

    // This install's time, so a new build's files are unpacked again
    private long packedVersion() {
        try {
            return getPackageManager().getPackageInfo(getPackageName(), 0).lastUpdateTime;
        } catch (Exception e) {
            return 0;
        }
    }

    // Starts the game whose library is lib<library>.so, with these arguments, in its folder, its output to log
    public boolean startGame(String library, String[] arguments, String folder, String log) {
        final Intent intent = new Intent(this, SLOTS[nextSlot]);
        nextSlot = (nextSlot + 1) % SLOTS.length;
        intent.putExtra(GameActivity.EXTRA_LIBRARY, library);
        intent.putExtra(GameActivity.EXTRA_ARGUMENTS, arguments);
        intent.putExtra(GameActivity.EXTRA_FOLDER, folder);
        intent.putExtra(GameActivity.EXTRA_LOG, log);
        lastGameLog = log;
        attachContentUriGrants(intent, arguments);
        result = STILL_RUNNING;
        runOnUiThread(() -> startActivityForResult(intent, REQUEST_GAME));
        return true;
    }

    static void attachContentUriGrants(Intent intent, String[] arguments) {
        if (arguments == null) {
            return;
        }
        ClipData clip = null;
        for (String arg : arguments) {
            if (arg != null && arg.startsWith("content://")) {
                Uri uri = Uri.parse(stripDisplayFragment(arg));
                if (clip == null) {
                    clip = ClipData.newRawUri("disc", uri);
                } else {
                    clip.addItem(new ClipData.Item(uri));
                }
            }
        }
        if (clip != null) {
            intent.setClipData(clip);
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        }
    }

    static String stripDisplayFragment(String uriSpec) {
        if (uriSpec == null) {
            return "";
        }
        int hash = uriSpec.indexOf("#/");
        if (hash < 0) {
            hash = uriSpec.indexOf('#');
        }
        return hash >= 0 ? uriSpec.substring(0, hash) : uriSpec;
    }

    // Opens a SAF content:// URI directly and detaches its native file descriptor for C/C++ pread()/fdopen().
    public int openContentUri(String uriSpec) {
        return openContentUriDescriptor(this, uriSpec);
    }

    static int openContentUriDescriptor(android.content.Context context, String uriSpec) {
        if (uriSpec == null || uriSpec.isEmpty()) {
            return -1;
        }
        String clean = stripDisplayFragment(uriSpec);
        try {
            Uri uri = Uri.parse(clean);
            ParcelFileDescriptor pfd = context.getContentResolver().openFileDescriptor(uri, "r");
            if (pfd == null) {
                Log.w("soulcalibur2", "openContentUri: null ParcelFileDescriptor for " + clean);
                return -1;
            }
            return pfd.detachFd();
        } catch (SecurityException e) {
            Log.e("soulcalibur2", "openContentUri permission denied for " + clean + ": " + e);
            return -1;
        } catch (FileNotFoundException e) {
            Log.e("soulcalibur2", "openContentUri file not found for " + clean + ": " + e);
            return -1;
        } catch (Exception e) {
            Log.e("soulcalibur2", "openContentUri failed for " + clean + ": " + e);
            return -1;
        }
    }

    // An HTTP request, from curl's arguments (recomp-common/launcher/src/run_program.cpp): Curl.java
    public String curl(String[] arguments) {
        return Curl.run(arguments);
    }

    // A new version's APK (in the app's cache: UpdateProvider) opened with Android's installer, which asks the player
    // and installs it over this app: 0. Android lets an app open the installer only once the player allows it to
    // install apps, so the first time Android's Settings for that open instead, and the installer after them: 1.
    // -1: neither could be opened.
    public int installPackage(String path) {
        final File apk = new File(path);
        if (UpdateProvider.uri(this, apk) == null || !apk.isFile()) {
            return -1;
        }
        if (!getPackageManager().canRequestPackageInstalls()) {
            pendingInstall = path;
            final Intent settings = new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + getPackageName()));
            runOnUiThread(() -> {
                try {
                    startActivityForResult(settings, REQUEST_INSTALLS);
                } catch (Exception e) {
                    Log.w("soulcalibur2", "no Settings for installing apps: " + e);
                }
            });
            return 1;
        }
        return openInstaller(apk) ? 0 : -1;
    }

    private boolean openInstaller(File apk) {
        final Intent intent = new Intent(Intent.ACTION_VIEW);
        intent.setDataAndType(UpdateProvider.uri(this, apk), UpdateProvider.MIME);
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
        if (intent.resolveActivity(getPackageManager()) == null) {
            Log.w("soulcalibur2", "no installer for " + apk);
            return false;
        }
        runOnUiThread(() -> {
            try {
                startActivity(intent);
            } catch (Exception e) {
                Log.w("soulcalibur2", "the installer: " + e);
            }
        });
        return true;
    }

    // How the game ended: its main()'s value (-1: some other way), or STILL_RUNNING
    public int gameResult() {
        return result;
    }

    // Opens the Android Storage Access Framework (SAF) document picker so the player can choose an ISO directly
    // from any directory on the device without copying it into app storage.
    public void importFiles(String folder, boolean many) {
        importFolder = folder;
        imported = null;
        importCopiedBytes = 0;
        importTotalBytes = 0;
        importErrorMessage = null;
        final Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("*/*");
        intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, many);
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
            | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
        runOnUiThread(() -> {
            try {
                startActivityForResult(intent, REQUEST_IMPORT);
            } catch (Exception e) {
                Log.w("soulcalibur2", "could not open picker: " + e);
                importErrorMessage = e.getMessage() != null ? e.getMessage() : e.toString();
                imported = "";
            }
        });
    }

    // The chosen direct URI references, one per line ("" for none), or null while the player is choosing
    public String importResult() {
        return imported;
    }

    public long importCopied() {
        return importCopiedBytes;
    }

    public long importTotal() {
        return importTotalBytes;
    }

    public String importError() {
        return importErrorMessage;
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQUEST_INSTALLS) {
            // (back from Settings: the installer, if the player allowed it; otherwise the update card's Install asks again)
            String path = pendingInstall;
            pendingInstall = null;
            if (path != null && getPackageManager().canRequestPackageInstalls()) {
                openInstaller(new File(path));
            }
        } else if (requestCode == REQUEST_GAME) {
            int exit = resultCode >= RESULT_FIRST_USER ? resultCode - RESULT_FIRST_USER : -1;
            if (exit != 0 && logSaysNormalExit(lastGameLog)) {
                exit = 0;
            }
            result = exit;
        } else if (requestCode == REQUEST_IMPORT) {
            final List<Uri> chosen = new ArrayList<>();
            final int flags = data != null ? data.getFlags() : 0;
            if (resultCode == RESULT_OK && data != null) {
                if (data.getClipData() != null) {
                    for (int i = 0; i < data.getClipData().getItemCount(); i++) {
                        Uri itemUri = data.getClipData().getItemAt(i).getUri();
                        if (itemUri != null) {
                            chosen.add(itemUri);
                        }
                    }
                } else if (data.getData() != null) {
                    chosen.add(data.getData());
                }
            }
            new Thread(() -> {
                StringBuilder paths = new StringBuilder();
                for (Uri uri : chosen) {
                    String directUri = resolveDirectUri(uri, flags);
                    if (directUri != null) {
                        paths.append(directUri).append('\n');
                    }
                }
                imported = paths.toString();
            }).start();
        }
    }

    private void showErrorToast(final String message) {
        runOnUiThread(() -> Toast.makeText(this, message, Toast.LENGTH_LONG).show());
    }

    // Persists read permission on the chosen SAF document URI, verifies it can be opened directly via
    // ParcelFileDescriptor without copying any data, and appends #/<displayName> so native path utilities see the
    // original filename and extension.
    private String resolveDirectUri(Uri uri, int grantFlags) {
        if (uri == null) {
            return null;
        }
        final int takeFlags = (grantFlags & Intent.FLAG_GRANT_READ_URI_PERMISSION) != 0
            ? (grantFlags & Intent.FLAG_GRANT_READ_URI_PERMISSION)
            : Intent.FLAG_GRANT_READ_URI_PERMISSION;
        try {
            getContentResolver().takePersistableUriPermission(uri, takeFlags);
        } catch (SecurityException e) {
            Log.w("soulcalibur2", "persistable URI permission not supported by provider for " + uri + ": " + e);
        } catch (Exception e) {
            Log.w("soulcalibur2", "takePersistableUriPermission warning for " + uri + ": " + e);
        }

        try (ParcelFileDescriptor pfd = getContentResolver().openFileDescriptor(uri, "r")) {
            if (pfd == null) {
                Log.e("soulcalibur2", "cannot open file descriptor for " + uri);
                importErrorMessage = "Cannot read the selected ISO file.";
                showErrorToast(importErrorMessage);
                return null;
            }
            long size = pfd.getStatSize();
            if (size == 0) {
                Log.e("soulcalibur2", "selected file is empty: " + uri);
                importErrorMessage = "The selected file is empty.";
                showErrorToast(importErrorMessage);
                return null;
            }
        } catch (SecurityException e) {
            Log.e("soulcalibur2", "permission denied opening " + uri + ": " + e);
            importErrorMessage = "Permission denied to read the selected ISO file.";
            showErrorToast(importErrorMessage);
            return null;
        } catch (FileNotFoundException e) {
            Log.e("soulcalibur2", "file not found for " + uri + ": " + e);
            importErrorMessage = "The selected ISO file could not be found.";
            showErrorToast(importErrorMessage);
            return null;
        } catch (Exception e) {
            Log.e("soulcalibur2", "failed to inspect " + uri + ": " + e);
            importErrorMessage = "Failed to open the selected ISO file.";
            showErrorToast(importErrorMessage);
            return null;
        }

        String name = null;
        long total = 0;
        try (Cursor cursor = getContentResolver().query(uri,
                new String[] {OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE}, null, null, null)) {
            if (cursor != null && cursor.moveToFirst()) {
                name = cursor.getString(0);
                if (!cursor.isNull(1)) {
                    total = cursor.getLong(1);
                }
            }
        } catch (Exception e) {
            Log.w("soulcalibur2", "no display name for " + uri + ": " + e);
        }
        importCopiedBytes = 0;
        importTotalBytes = total > 0 ? total : 0;
        if (name == null || name.isEmpty()) {
            name = "disc.iso";
        }
        name = new File(name).getName();  // (never a path)
        if (name.isEmpty()) {
            name = "disc.iso";
        }
        return uri.toString() + "#/" + name;
    }

    private static boolean logSaysNormalExit(String logPath) {
        if (logPath == null || logPath.isEmpty()) {
            return false;
        }
        File file = new File(logPath);
        if (!file.isFile()) {
            return false;
        }
        boolean normalExit = false;
        try (java.io.BufferedReader reader = new java.io.BufferedReader(
                new java.io.InputStreamReader(new java.io.FileInputStream(file), java.nio.charset.StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.contains("recomp stop: ")) {
                    normalExit = line.contains("kind=normal-exit") || line.contains("exit_code=0");
                }
            }
        } catch (Exception e) {
            Log.w("soulcalibur2", "could not read game log " + logPath + ": " + e);
            return false;
        }
        return normalExit;
    }
}
