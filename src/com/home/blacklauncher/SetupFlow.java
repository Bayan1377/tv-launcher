package com.home.blacklauncher;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ComponentName;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.TextUtils;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.net.ConnectException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * Настройка телевизора без компьютера: лаунчер подключается к доступу разработчика самого
 * телевизора (AdbClient), показывает, что изменит, и после подтверждения делает себя главным экраном.
 * Перед изменениями сохраняет копию прежнего состояния — по ней работает «Вернуть как было».
 */
final class SetupFlow {

    /** Стандартные главные экраны и мастер Google, который умеет их возвращать. */
    private static final String[][] STOCK_HOME = {
            {"com.google.android.apps.tv.launcherx", "Стандартный экран Google TV"},
            {"com.google.android.tungsten.setupwraith", "Мастер настройки Google TV (возвращает стандартный экран)"},
            {"com.google.android.tvlauncher", "Стандартный экран Android TV"},
            {"com.google.android.leanbacklauncher", "Старый стандартный экран Android TV"},
            {"com.mitv.tvhome.atv", "Стандартный экран Xiaomi (PatchWall)"},
    };
    /** Известная реклама TCL, Xiaomi и Google TV (по TCL 65C8K и MiTV-AFMU0). На других моделях найдётся только то, что есть. */
    private static final String[][] ADS = {
            {"com.tcl.waterfall.overseas", "Рекламная лента TCL"},
            {"com.tcl.tv.tclhome_passive", "Фоновый сервис главного экрана TCL"},
            {"com.tcl.esticker", "Рекламные стикеры и всплывающие промо TCL"},
            {"com.tcl.messagebox", "Рекламные уведомления TCL"},
            {"com.tcl.channelplus", "TCL Channel — каналы с рекламой"},
            {"com.tcl.exhibit", "Демо-режим для магазинов"},
            {"com.mitv.tvhome.michannel", "Mi Channel — рекламные подборки"},
            {"com.mitv.tvhome.mitvplus", "Xiaomi TV+ — каналы с рекламой"},
            {"com.mitv.tvhome.oemtab", "Вкладка Xiaomi с промо на главном экране"},
            {"com.miui.tv.analytics", "Аналитика и телеметрия Xiaomi"},
            {"com.xiaomi.android.tvsetup.partnercustomizer", "Партнёрские предустановки Xiaomi"},
            {"com.google.android.apps.tv.dreamx", "Заставка Google с рекомендациями"},
            {"com.google.android.tvrecommendations", "Рекомендации Android TV"},
    };
    private static final String STOCK_HOME_ACTIVITY = "com.google.android.apps.tv.launcherx/.home.HomeActivity";
    static final int ADB_PORT = 5555;
    /** На домашнем TCL оставлено включённым — «Настроить всё» его тоже не трогает. */
    static final String KEEP_IN_AUTO = "com.tcl.messagebox";
    static final int WAIT_FOR_USER_MS = 90_000;

    private final Activity activity;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private AlertDialog progress;

    SetupFlow(Activity activity) {
        this.activity = activity;
    }

    private File backupFile() {
        return new File(activity.getFilesDir(), "setup-backup.json");
    }

    private String me() {
        return activity.getPackageName();
    }

    // ---------- Настроить ----------

    void start() {
        if (!debuggingEnabled()) return;
        connectThen("Настройка этого телевизора", adb -> {
            List<String[]> stock = findStockHome(adb);
            List<String[]> ads = findAds(adb);
            ui.post(() -> {
                if (ads.isEmpty()) confirm(stock, new ArrayList<>());
                else chooseAds(stock, ads);
            });
        });
    }

    List<String[]> findStockHome(AdbClient adb) throws Exception {
        List<String[]> stock = new ArrayList<>();
        for (String[] p : STOCK_HOME) if (isEnabled(adb, p[0])) stock.add(p);
        return stock;
    }

    List<String[]> findAds(AdbClient adb) throws Exception {
        List<String[]> ads = new ArrayList<>();
        for (String[] p : ADS) if (isEnabled(adb, p[0])) ads.add(p);
        // Автоустановщики «рекомендованных» приложений бывают и от Google, и от производителя
        for (String line : adb.shell("pm list packages -e android.autoinstalls.config").split("\n")) {
            String pkg = line.trim().replace("package:", "");
            if (!pkg.isEmpty()) ads.add(new String[]{pkg, "Автоустановка «рекомендованных» приложений"});
        }
        return ads;
    }

    /** Найденная реклама с галочками: по умолчанию отмечено всё, лишнее можно снять. */
    private void chooseAds(List<String[]> stock, List<String[]> ads) {
        String[] names = new String[ads.size()];
        boolean[] checked = new boolean[ads.size()];
        for (int i = 0; i < ads.size(); i++) {
            names[i] = ads.get(i)[1];
            checked[i] = true;
        }
        new AlertDialog.Builder(activity, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("Найдена реклама — отключить?")
                .setMultiChoiceItems(names, checked, (d, which, on) -> checked[which] = on)
                .setPositiveButton("Дальше", (d, w) -> {
                    List<String[]> chosen = new ArrayList<>();
                    for (int i = 0; i < ads.size(); i++) if (checked[i]) chosen.add(ads.get(i));
                    confirm(stock, chosen);
                })
                .setNegativeButton("Без рекламы", (d, w) -> confirm(stock, new ArrayList<>()))
                .show();
    }

    private void confirm(List<String[]> stock, List<String[]> ads) {
        List<String> disable = new ArrayList<>();
        StringBuilder text = new StringBuilder();
        for (String[] p : stock) {
            disable.add(p[0]);
            text.append("• Отключить (не удалить): ").append(p[1]).append('\n');
        }
        for (String[] p : ads) {
            disable.add(p[0]);
            text.append("• Отключить рекламу: ").append(p[1]).append('\n');
        }
        text.append("• Сделать «Домашний экран» главным\n")
                .append("• Включить службу лаунчера: кнопка ⚙, ByeDPI")
                .append(Build.VERSION.SDK_INT < 33 ? ", автопереключение HDMI\n" : "\n")
                .append("• Выдать лаунчеру нужные разрешения\n\n")
                .append("Перед изменениями сохраню копию — потом можно «Вернуть как было».");
        new AlertDialog.Builder(activity, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("Будет изменено")
                .setMessage(text.toString())
                .setPositiveButton("Применить", (d, w) -> apply(disable))
                .setNegativeButton("Отмена", null)
                .show();
    }

    private void apply(List<String> disable) {
        connectThen("Применяю…", adb -> {
            applyChanges(adb, disable, new ArrayList<>());
            ui.post(() -> new AlertDialog.Builder(activity, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                    .setTitle("Готово")
                    .setMessage("«Домашний экран» стал главным. Нажмите «Домой» на пульте.\n\n"
                            + "Вернуть всё обратно: долгое нажатие на «Настройки» → «Вернуть как было».")
                    .setPositiveButton("ОК", null)
                    .setOnDismissListener(d -> finish())
                    .show());
        });
    }

    /**
     * Последний шаг, когда итог уже прочитан: доступ к журналу. Android 12 при его выдаче и отзыве перезапускает
     * программу. Журнал нужен только для автопереключения HDMI; на Android 13+ каждое его чтение спрашивает
     * разрешение окном, поэтому там автопереключение не включаем.
     */
    void finish() {
        goHome();
        if (Build.VERSION.SDK_INT < 33 && !hasLogs()) quietly("pm grant " + me() + " android.permission.READ_LOGS");
    }

    private boolean hasLogs() {
        return activity.checkSelfPermission("android.permission.READ_LOGS")
                == android.content.pm.PackageManager.PERMISSION_GRANTED;
    }

    private void quietly(String command) {
        new Thread(() -> {
            try (AdbClient adb = AdbClient.connect(activity, "127.0.0.1", ADB_PORT, WAIT_FOR_USER_MS)) {
                adb.shell(command);
            } catch (Exception ignored) {
                // Без журнала не работает только автопереключение HDMI
            }
        }).start();
    }

    /** Сохранить копию прежнего состояния, отключить лишнее, стать главным экраном и включить службы. */
    void applyChanges(AdbClient adb, List<String> disable, List<String> extraServices) throws Exception {
        String a11yBefore = adb.shell("settings get secure enabled_accessibility_services").trim();
        String a11yOnBefore = adb.shell("settings get secure accessibility_enabled").trim();
        // Повторная настройка дополняет копию, а не затирает: исходное состояние — из самой первой
        JSONObject backup = readBackup();
        if (backup == null) {
            backup = new JSONObject();
            backup.put("disabled", new JSONArray());
            backup.put("a11y", a11yBefore);
            backup.put("a11yOn", a11yOnBefore);
        }
        JSONArray all = backup.getJSONArray("disabled");
        for (String p : disable) if (!all.toString().contains("\"" + p + "\"")) all.put(p);
        writeBackup(backup);

        String service = new ComponentName(activity, KeyService.class).flattenToString();
        List<String> services = new ArrayList<>();
        if (!"null".equals(a11yBefore) && !a11yBefore.isEmpty()) {
            for (String s : a11yBefore.split(":")) if (!s.isEmpty() && !s.equals(service) && !extraServices.contains(s)) services.add(s);
        }
        services.addAll(extraServices);
        services.add(service);

        List<String> cmds = new ArrayList<>();
        for (String p : disable) cmds.add("pm disable-user --user 0 " + p);
        cmds.add("cmd package set-home-activity " + me() + "/.MainActivity");
        cmds.add("pm grant " + me() + " android.permission.WRITE_SECURE_SETTINGS");
        // Android 13+: служба специальных возможностей у приложения не из магазина — «ограниченная настройка»
        if (Build.VERSION.SDK_INT >= 33) cmds.add("appops set " + me() + " ACCESS_RESTRICTED_SETTINGS allow");
        // TCL иначе не даёт службе подняться после обновления лаунчера; на других устройствах команда не сработает
        cmds.add("appops set " + me() + " APP_AUTO_START allow");
        cmds.add("settings put secure enabled_accessibility_services " + TextUtils.join(":", services));
        cmds.add("settings put secure accessibility_enabled 1");
        adb.shell(TextUtils.join(" ; ", cmds));
    }

    // ---------- Вернуть как было ----------

    void revert() {
        final JSONObject backup = readBackup();
        if (backup == null) {
            message("Вернуть как было", "Копии нет: этот телевизор настраивали не через лаунчер.\n\n"
                    + "Чтобы вернуть стандартный экран, выберите «Вернуть стандартный экран».");
            return;
        }
        if (!debuggingEnabled()) return;
        new AlertDialog.Builder(activity, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("Вернуть как было?")
                .setMessage("Включу обратно стандартный экран и отключённую рекламу, сниму разрешения и службу лаунчера. "
                        + "Сам лаунчер останется — его можно удалить в настройках приложений.")
                .setPositiveButton("Вернуть", (d, w) -> connectThen("Возвращаю…", adb -> {
                    List<String> cmds = new ArrayList<>();
                    JSONArray disabled = backup.getJSONArray("disabled");
                    for (int i = 0; i < disabled.length(); i++) cmds.add("pm enable " + disabled.getString(i));
                    if (disabled.toString().contains("launcherx")) cmds.add("cmd package set-home-activity " + STOCK_HOME_ACTIVITY);
                    String a11y = backup.optString("a11y", "null");
                    cmds.add("null".equals(a11y) || a11y.isEmpty()
                            ? "settings delete secure enabled_accessibility_services"
                            : "settings put secure enabled_accessibility_services " + a11y);
                    String on = backup.optString("a11yOn", "null");
                    cmds.add("null".equals(on) ? "settings delete secure accessibility_enabled"
                            : "settings put secure accessibility_enabled " + on);
                    cmds.add("settings delete secure always_on_vpn_app");
                    cmds.add("pm revoke " + me() + " android.permission.WRITE_SECURE_SETTINGS");
                    adb.shell(TextUtils.join(" ; ", cmds));
                    backupFile().delete();
                    ui.post(() -> message("Готово", "Стандартный экран включён. Нажмите «Домой» на пульте.", () -> {
                        if (hasLogs()) quietly("pm revoke " + me() + " android.permission.READ_LOGS");
                    }));
                }))
                .setNegativeButton("Отмена", null)
                .show();
    }

    /** Без доступа разработчика: открыть страницу стандартного экрана в настройках, там нажать «Включить». */
    void openStockHomeSettings() {
        for (String[] p : STOCK_HOME) {
            try {
                activity.getPackageManager().getApplicationInfo(p[0], 0);
            } catch (Exception notInstalled) {
                continue;
            }
            message("Вернуть стандартный экран", "Откроется страница «" + p[1] + "». Нажмите «Включить», "
                    + "затем «Домой» на пульте.", () -> activity.startActivity(
                    new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + p[0]))
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)));
            return;
        }
        message("Вернуть стандартный экран", "Стандартный экран на этом устройстве не найден.");
    }

    // ---------- Общее ----------

    private interface AdbJob {
        void run(AdbClient adb) throws Exception;
    }

    /** Подключиться к доступу разработчика, показывая подсказку про окно «Разрешить отладку?». */
    private void connectThen(String title, AdbJob job) {
        progress = new AlertDialog.Builder(activity, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle(title)
                .setMessage("Подключаюсь к доступу разработчика…\n\nЕсли телевизор спросит «Разрешить отладку?» — "
                        + "отметьте «Всегда разрешать» и нажмите «Разрешить».")
                .setCancelable(false)
                .show();
        new Thread(() -> {
            String error = null;
            try (AdbClient adb = AdbClient.connect(activity, "127.0.0.1", ADB_PORT, WAIT_FOR_USER_MS)) {
                ui.post(this::dismissProgress);
                job.run(adb);
            } catch (ConnectException e) {
                error = "Телевизор не открыл доступ разработчика по сети. Проверьте, что «Отладка по USB» включена. "
                        + "Если включена — на этой модели нужен компьютер или телефон.";
            } catch (SecurityException e) {
                error = "Отладка не разрешена. Попробуйте ещё раз и нажмите «Разрешить».";
            } catch (java.net.SocketTimeoutException e) {
                error = "Телевизор не ответил. Если было окно «Разрешить отладку?» — попробуйте ещё раз.";
            } catch (Exception e) {
                error = "Не получилось: " + e.getMessage();
            }
            ui.post(this::dismissProgress);
            if (error != null) {
                final String msg = error;
                ui.post(() -> message("Не получилось", msg));
            }
        }).start();
    }

    private void dismissProgress() {
        if (progress != null && progress.isShowing()) progress.dismiss();
    }

    /** Отладка выключена — объяснить, как включить, и открыть нужный раздел настроек. */
    private boolean debuggingEnabled() {
        if (Settings.Global.getInt(activity.getContentResolver(), Settings.Global.ADB_ENABLED, 0) == 1) return true;
        explainDebugging("3. Вернитесь сюда и запустите настройку снова.");
        return false;
    }

    void explainDebugging(String lastStep) {
        message("Нужна «Отладка по USB»",
                "1. Настройки → Система → Об устройстве → 7 раз нажмите «Сборка ОС Android TV».\n"
                        + "2. Настройки → Система → Для разработчиков → включите «Отладка по USB».\n"
                        + lastStep,
                () -> activity.startActivity(new Intent(Settings.ACTION_DEVICE_INFO_SETTINGS)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)));
    }

    /** Установлен и включён. pm ищет по подстроке, поэтому сверяем строки целиком. */
    boolean isEnabled(AdbClient adb, String pkg) throws Exception {
        for (String line : adb.shell("pm list packages -e " + pkg).split("\n")) {
            if (line.trim().equals("package:" + pkg)) return true;
        }
        return false;
    }

    void goHome() {
        activity.startActivity(new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
    }

    private void message(String title, String text) {
        message(title, text, null);
    }

    private void message(String title, String text, Runnable onOk) {
        new AlertDialog.Builder(activity, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle(title)
                .setMessage(text)
                .setPositiveButton("ОК", (d, w) -> {
                    if (onOk != null) onOk.run();
                })
                .show();
    }

    private void writeBackup(JSONObject o) throws Exception {
        try (FileOutputStream f = new FileOutputStream(backupFile())) {
            f.write(o.toString().getBytes(StandardCharsets.UTF_8));
        }
    }

    private JSONObject readBackup() {
        File f = backupFile();
        if (!f.exists()) return null;
        try (FileInputStream in = new FileInputStream(f)) {
            byte[] b = new byte[(int) f.length()];
            int n = 0;
            while (n < b.length) n += in.read(b, n, b.length - n);
            return new JSONObject(new String(b, StandardCharsets.UTF_8));
        } catch (Exception e) {
            return null;
        }
    }
}
