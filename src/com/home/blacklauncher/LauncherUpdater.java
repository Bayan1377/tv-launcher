package com.home.blacklauncher;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.PackageInstaller;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileNotFoundException;
import java.nio.file.Files;
import java.security.MessageDigest;

/**
 * Обновление самого лаунчера: кнопкой в настройках и само раз в 12 часов, как в «ByeDPI Автозапуск». Последний выпуск на GitHub скачивается на устройство
 * и ставится поверх, настройки сохраняются. Работает, только пока выпуски подписаны одним и тем же ключом.
 */
final class LauncherUpdater {

    private static final String LATEST = "https://api.github.com/repos/Bayan1377/tv-launcher/releases/latest";

    private static final long PERIOD_MS = 12 * 60 * 60 * 1000L;

    private static volatile boolean busy;
    /** Живут до перезапуска лаунчера: «Не сейчас» откладывает вопрос до следующего включения. */
    private static boolean postponed;
    private static volatile long lastCheckAt;

    private final Activity activity;
    private final Handler ui = new Handler(Looper.getMainLooper());

    LauncherUpdater(Activity activity) {
        this.activity = activity;
    }

    static String version(Context c) {
        try {
            return c.getPackageManager().getPackageInfo(c.getPackageName(), 0).versionName;
        } catch (Exception e) {
            return "?";
        }
    }

    /** Тихая проверка: окно появится, только если есть новая версия и главный экран на виду. */
    void checkIfDue() {
        long now = SystemClock.elapsedRealtime();
        if (postponed || busy || lastCheckAt != 0 && now - lastCheckAt < PERIOD_MS) return;
        lastCheckAt = now;
        busy = true;
        check(false);
    }

    void checkNow() {
        if (busy) {
            toast("Уже проверяю или скачиваю обновление");
            return;
        }
        busy = true;
        toast("Проверяю обновление…");
        check(true);
    }

    private void check(boolean manual) {
        new Thread(() -> {
            try {
                JSONObject rel = new JSONObject(ByeDpiUpdater.get(LATEST));
                String latest = rel.getString("tag_name").replaceAll("^[^0-9]*", "");
                JSONObject apk = apk(rel.getJSONArray("assets"));
                String notes = plain(rel.optString("body", ""));
                String current = version(activity);
                if (apk == null || ByeDpiUpdater.compare(latest, current) <= 0) {
                    if (manual) message("Установлена последняя версия: " + current + ".");
                } else {
                    String url = apk.getString("browser_download_url");
                    String sha256 = apk.optString("digest").replace("sha256:", "");
                    ui.post(() -> ask(manual, current, latest, notes, url, sha256, 10));
                }
            } catch (FileNotFoundException e) {
                if (manual) message("На GitHub пока нет ни одного выпуска лаунчера.");
            } catch (Exception e) {
                if (!manual) lastCheckAt = 0; // нет сети — проверим, когда снова откроют главный экран
                if (manual) message("Не удалось проверить обновление. Проверьте интернет и попробуйте ещё раз.");
            } finally {
                busy = false;
            }
        }).start();
    }

    private static JSONObject apk(JSONArray assets) throws Exception {
        for (int i = 0; i < assets.length(); i++) {
            JSONObject a = assets.getJSONObject(i);
            if (a.getString("name").endsWith(".apk")) return a;
        }
        return null;
    }

    /** Описание выпуска без разметки Markdown. */
    private static String plain(String md) {
        String s = md.replace("\r", "").replaceAll("(?m)^#+\\s*", "").replaceAll("(?m)^[-*]\\s+", "• ")
                .replace("**", "").replace("`", "").trim();
        return s.length() > 1500 ? s.substring(0, 1500) + "…" : s;
    }

    private void ask(boolean manual, String current, String latest, String notes, String url, String sha256, int tries) {
        if (activity.isFinishing() || activity.isDestroyed()) {
            if (!manual) lastCheckAt = 0;
            return;
        }
        if (!manual && postponed) return;
        if (!manual && !activity.hasWindowFocus()) {
            // Экран ещё открывается или на нём другое окно: подождём, а потом спросим при возвращении на него
            if (tries > 0) ui.postDelayed(() -> ask(manual, current, latest, notes, url, sha256, tries - 1), 3000);
            else lastCheckAt = 0;
            return;
        }
        new AlertDialog.Builder(activity, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("Вышло обновление лаунчера")
                .setMessage("Установлена версия " + current + ", вышла " + latest + "."
                        + (notes.isEmpty() ? "" : "\n\n" + notes)
                        + "\n\nНастройки сохранятся, главный экран на несколько секунд закроется.")
                .setPositiveButton("Обновить", (d, w) -> download(url, sha256))
                .setNegativeButton("Не сейчас", (d, w) -> postponed = true)
                .setOnCancelListener(d -> postponed = true)
                .show();
    }

    private void download(String url, String sha256) {
        if (busy) return;
        busy = true;
        toast("Скачиваю обновление…");
        Context app = activity.getApplicationContext();
        new Thread(() -> {
            try {
                File apk = new File(app.getCacheDir(), "launcher.apk");
                ByeDpiUpdater.fetch(url, apk);
                PackageInfo fresh = app.getPackageManager().getPackageArchiveInfo(apk.getPath(), 0);
                if (!sha256.equalsIgnoreCase(sha256(apk))) {
                    message("Файл скачался с ошибкой: контрольная сумма не совпала. Попробуйте ещё раз.");
                } else if (fresh == null || !app.getPackageName().equals(fresh.packageName)) {
                    message("Скачанный файл повреждён или это не лаунчер. Ничего не установлено.");
                } else if (fresh.versionCode <= app.getPackageManager().getPackageInfo(app.getPackageName(), 0).versionCode) {
                    message("В выпуске лежит не более новая версия, чем установлена. Ничего не установлено.");
                } else if (!ByeDpiUpdater.sameSigner(app, apk, app.getPackageName())) {
                    message("Обновление подписано другим ключом, поверх его не поставить. Ничего не установлено.");
                } else {
                    ByeDpiUpdater.install(app, apk, app.getPackageName(), Result.class);
                }
            } catch (Exception e) {
                message("Не удалось скачать обновление. Попробуйте ещё раз.");
            } finally {
                busy = false;
            }
        }).start();
    }

    private static String sha256(File f) throws Exception {
        StringBuilder sb = new StringBuilder();
        for (byte b : MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(f.toPath()))) {
            sb.append(String.format("%02x", b));
        }
        return sb.toString();
    }

    private void toast(String text) {
        Toast.makeText(activity.getApplicationContext(), text, Toast.LENGTH_SHORT).show();
    }

    private void message(String text) {
        ui.post(() -> {
            if (activity.isFinishing() || activity.isDestroyed()) return;
            new AlertDialog.Builder(activity, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                    .setTitle("Обновление лаунчера")
                    .setMessage(text)
                    .setPositiveButton("ОК", null)
                    .show();
        });
    }

    /** Ответ системы. При успехе его получает уже новая версия. */
    public static class Result extends BroadcastReceiver {
        @Override
        public void onReceive(Context context, Intent intent) {
            int status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE);
            if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
                Intent confirm = intent.getParcelableExtra(Intent.EXTRA_INTENT);
                if (confirm != null) context.startActivity(confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            } else if (status == PackageInstaller.STATUS_SUCCESS) {
                Toast.makeText(context, "Лаунчер обновлён до версии " + version(context), Toast.LENGTH_LONG).show();
            } else if (status != PackageInstaller.STATUS_FAILURE_ABORTED) {
                Toast.makeText(context, "Лаунчер не обновлён: "
                        + intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE), Toast.LENGTH_LONG).show();
            }
        }
    }
}
