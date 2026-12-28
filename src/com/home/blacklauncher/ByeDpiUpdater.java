package com.home.blacklauncher;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.PackageInstaller;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/**
 * Установка и обновление ByeDPI с официальной страницы автора на GitHub.
 * Ничего не ставит без спроса: сначала наше окно «Установить / Не сейчас», потом системное окно установки Android.
 * «Не сейчас» откладывает вопрос до следующего запуска лаунчера (включения телевизора) —
 * чтобы случайное нажатие, например ребёнком, ничего не отменяло насовсем.
 */
final class ByeDpiUpdater {

    static final String BYEDPI = "io.github.romanvht.byedpi";
    private static final String LATEST = "https://api.github.com/repos/romanvht/ByeByeDPI/releases/latest";
    private static final long CHECK_PERIOD_MS = 24 * 60 * 60 * 1000L;

    /** Живут до перезапуска процесса лаунчера — то есть до следующего включения телевизора. */
    private static boolean postponed;
    private static long lastCheckAt;
    private static boolean busy;

    private final Activity activity;
    private final Handler ui = new Handler(Looper.getMainLooper());

    ByeDpiUpdater(Activity activity) {
        this.activity = activity;
    }

    /** Проверить, если давно не проверяли. Окно покажется, только если главный экран ещё открыт. */
    void checkIfDue(boolean byeDpiWanted) {
        if (postponed || busy) return;
        long now = SystemClock.elapsedRealtime();
        if (lastCheckAt != 0 && now - lastCheckAt < CHECK_PERIOD_MS) return;
        lastCheckAt = now;
        final String installed = installedVersion();
        if (installed == null && !byeDpiWanted) return;
        new Thread(() -> {
            try {
                JSONObject rel = new JSONObject(get(LATEST));
                final String latest = rel.getString("tag_name").replaceAll("^[^0-9]*", "");
                final String apkUrl = pickApk(rel.getJSONArray("assets"));
                if (apkUrl == null) return;
                if (installed != null && compare(latest, installed) <= 0) return;
                ui.post(() -> ask(installed, latest, apkUrl));
            } catch (Exception e) {
                // Нет сети или GitHub недоступен — попробуем при следующей проверке
                lastCheckAt = 0;
            }
        }).start();
    }

    private void ask(String installed, String latest, String apkUrl) {
        if (activity.isFinishing() || !activity.hasWindowFocus()) {
            lastCheckAt = 0; // главный экран не на виду — спросим, когда вернутся на него
            return;
        }
        String title = installed == null ? "Установить ByeDPI?" : "Вышло обновление ByeDPI";
        String text = installed == null
                ? "ByeDPI не установлен, без него YouTube может не работать.\n\nУстановить ByeDPI " + latest
                + " с официальной страницы автора на GitHub?"
                : "Установлена версия " + installed + ", вышла " + latest + ".\n\nОбновить? Настройки ByeDPI сохранятся.";
        new AlertDialog.Builder(activity, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle(title)
                .setMessage(text)
                .setPositiveButton(installed == null ? "Установить" : "Обновить", (d, w) -> download(installed, apkUrl))
                .setNegativeButton("Не сейчас", (d, w) -> postponed = true)
                .setOnCancelListener(d -> postponed = true)
                .show();
    }

    private void download(String installed, String apkUrl) {
        busy = true;
        Toast.makeText(activity, "Скачиваю ByeDPI…", Toast.LENGTH_SHORT).show();
        final Context app = activity.getApplicationContext();
        new Thread(() -> {
            String error = null;
            try {
                File apk = new File(app.getCacheDir(), "byedpi.apk");
                fetch(apkUrl, apk);
                if (installed != null && !sameSigner(app, apk, BYEDPI)) {
                    error = "Обновление не подходит: установленный ByeDPI подписан не автором с GitHub. "
                            + "Удалите его и установите заново из лаунчера (настройки ByeDPI сбросятся).";
                } else {
                    install(app, apk, BYEDPI, InstallResult.class);
                }
            } catch (Exception e) {
                error = "Не удалось скачать ByeDPI. Попробую при следующем включении.";
            } finally {
                busy = false;
            }
            if (error != null) {
                final String msg = error;
                ui.post(() -> Toast.makeText(app, msg, Toast.LENGTH_LONG).show());
            }
        }).start();
    }

    /** Подпись скачанного файла совпадает с подписью установленного приложения — иначе Android обновление не примет. */
    static boolean sameSigner(Context c, File apk, String pkg) throws Exception {
        PackageManager pm = c.getPackageManager();
        PackageInfo fresh = pm.getPackageArchiveInfo(apk.getPath(), PackageManager.GET_SIGNATURES);
        PackageInfo cur = pm.getPackageInfo(pkg, PackageManager.GET_SIGNATURES);
        if (fresh == null || fresh.signatures == null || cur.signatures == null) return false;
        Signature[] a = fresh.signatures, b = cur.signatures;
        return Arrays.equals(a, b);
    }

    static void install(Context c, File apk, String pkg, Class<? extends BroadcastReceiver> receiver) throws Exception {
        PackageInstaller pi = c.getPackageManager().getPackageInstaller();
        PackageInstaller.SessionParams params = new PackageInstaller.SessionParams(
                PackageInstaller.SessionParams.MODE_FULL_INSTALL);
        params.setAppPackageName(pkg);
        // Своё обновление Android 12+ ставит без второго вопроса: человек уже нажал «Обновить» у нас
        if (Build.VERSION.SDK_INT >= 31 && pkg.equals(c.getPackageName())) {
            params.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED);
        }
        int id = pi.createSession(params);
        try (PackageInstaller.Session s = pi.openSession(id)) {
            try (InputStream in = new FileInputStream(apk); OutputStream out = s.openWrite("app.apk", 0, apk.length())) {
                byte[] buf = new byte[65536];
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                s.fsync(out);
            }
            int flags = PendingIntent.FLAG_UPDATE_CURRENT;
            if (Build.VERSION.SDK_INT >= 31) flags |= PendingIntent.FLAG_MUTABLE;
            PendingIntent result = PendingIntent.getBroadcast(c, id,
                    new Intent(c, receiver), flags);
            s.commit(result.getIntentSender());
        }
    }

    /** Ответ системы об установке: показать окно подтверждения Android или сообщить результат. */
    public static class InstallResult extends BroadcastReceiver {
        @Override
        public void onReceive(Context context, Intent intent) {
            int status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE);
            if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
                Intent confirm = intent.getParcelableExtra(Intent.EXTRA_INTENT);
                if (confirm != null) context.startActivity(confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            } else if (status == PackageInstaller.STATUS_SUCCESS) {
                Toast.makeText(context, "ByeDPI установлен. Если ставили впервые — откройте его, "
                        + "выберите приложения: YouTube и разрешите VPN.", Toast.LENGTH_LONG).show();
            } else if (status != PackageInstaller.STATUS_FAILURE_ABORTED) {
                Toast.makeText(context, "ByeDPI не установлен: "
                        + intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE), Toast.LENGTH_LONG).show();
            }
        }
    }

    private String installedVersion() {
        try {
            return activity.getPackageManager().getPackageInfo(BYEDPI, 0).versionName;
        } catch (PackageManager.NameNotFoundException e) {
            return null;
        }
    }

    /** Файл под процессор устройства, иначе универсальный. */
    private static String pickApk(JSONArray assets) throws Exception {
        String universal = null;
        for (String abi : Build.SUPPORTED_ABIS) {
            for (int i = 0; i < assets.length(); i++) {
                JSONObject a = assets.getJSONObject(i);
                String name = a.getString("name");
                if (!name.endsWith(".apk")) continue;
                if (name.contains("-" + abi + "-")) return a.getString("browser_download_url");
                if (name.contains("universal")) universal = a.getString("browser_download_url");
            }
        }
        return universal;
    }

    /** Сравнение версий вида 1.8.2. */
    static int compare(String a, String b) {
        String[] x = a.split("[^0-9]+"), y = b.split("[^0-9]+");
        for (int i = 0; i < Math.max(x.length, y.length); i++) {
            int p = i < x.length && !x[i].isEmpty() ? Integer.parseInt(x[i]) : 0;
            int q = i < y.length && !y[i].isEmpty() ? Integer.parseInt(y[i]) : 0;
            if (p != q) return Integer.compare(p, q);
        }
        return 0;
    }

    static String get(String url) throws Exception {
        HttpURLConnection c = open(url);
        int code = c.getResponseCode();
        if (code == 404) throw new FileNotFoundException(url);
        if (code != 200) throw new IOException("HTTP " + code);
        try (BufferedReader r = new BufferedReader(new InputStreamReader(c.getInputStream(), StandardCharsets.UTF_8))) {
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = r.readLine()) != null) sb.append(line);
            return sb.toString();
        } finally {
            c.disconnect();
        }
    }

    static void fetch(String url, File to) throws Exception {
        HttpURLConnection c = open(url);
        try (InputStream in = c.getInputStream(); OutputStream out = new FileOutputStream(to)) {
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        } finally {
            c.disconnect();
        }
    }

    private static HttpURLConnection open(String url) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(10000);
        c.setReadTimeout(30000);
        c.setRequestProperty("User-Agent", "BlackLauncher/1.0 (Android TV home screen)");
        c.setInstanceFollowRedirects(true);
        return c;
    }
}
