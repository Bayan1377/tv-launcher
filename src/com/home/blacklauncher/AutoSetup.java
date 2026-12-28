package com.home.blacklauncher;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.FileNotFoundException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ConnectException;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * «Настроить всё»: одно согласие — и телевизор настроен как домашний TCL. Отключает рекламу, делает лаунчер
 * главным, ставит и настраивает ByeByeDPI и фильтр рекламы VK. В конце показывает, что получилось, а что нет.
 * Программы берёт из самого APK (сборка для флешки, build.ps1 -Usb), а без них качает ByeByeDPI с GitHub.
 */
final class AutoSetup {

    private static final String BYEDPI = ByeDpiUpdater.BYEDPI;
    private static final String VK_FILTER = ByeDpiController.VK_FILTER;
    private static final String VK_SERVICE = VK_FILTER + "/ru.dsh.vkfiltertv.TvWatcher";
    /** Команда обхода с домашних TCL и SEI. */
    private static final String STRATEGY = "-d1 -d3+s -s6+s -d9+s -s12+s -d15+s -s20+s -d25+s -s30+s -d35+s -r1+s -S -a1"
            + " -As -d1 -d3+s -s6+s -d9+s -s12+s -d15+s -s20+s -d25+s -s30+s -d35+s -S -a1";
    private static final String P_PENDING = "auto_setup_pending";
    private static final String P_BYEDPI_UNFINISHED = "auto_setup_byedpi_unfinished";
    /** Настройку начали и не довели до итога: выключили телевизор или лаунчер закрылся. */
    private static final String P_INTERRUPTED = "auto_setup_interrupted";
    private static final long PENDING_MS = 60 * 60_000L;
    private static final String P_REPORT = "auto_setup_report";
    private static final int INSTALL_WAIT_MS = 180_000;

    private static volatile boolean running;

    private final Activity activity;
    private final SetupFlow setup;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final StringBuilder report = new StringBuilder();
    private AlertDialog progress;

    AutoSetup(Activity activity, SetupFlow setup) {
        this.activity = activity;
        this.setup = setup;
    }

    static boolean isRunning() {
        return running;
    }

    private SharedPreferences prefs() {
        return activity.getSharedPreferences(MainActivity.PREFS, Context.MODE_PRIVATE);
    }

    /** Спросить один раз и настроить всё. */
    void offer() {
        if (running) return;
        dialog(interrupted() ? "Настройка не закончена. Продолжить?" : "Настроить этот телевизор?")
                .setMessage("Компьютер не нужен. Лаунчер сам:\n\n"
                        + "• отключит (не удалит) рекламу и стандартный экран\n"
                        + "• станет главным экраном и разрешит себе автозапуск и обновление\n"
                        + "• установит ByeByeDPI для YouTube и разрешит ему VPN"
                        + (hasAsset("vkfilter.apk") ? "\n• установит фильтр рекламы VK Видео и включит его службу" : "")
                        + "\n\nЗаймёт пару минут, экраны будут переключаться сами — пульт не трогайте. "
                        + "Рекламу и стандартный экран потом можно включить обратно: «Вернуть как было».")
                .setPositiveButton("Настроить всё", (d, w) -> begin())
                .setNeutralButton("Выборочно", (d, w) -> {
                    prefs().edit().remove(P_PENDING).apply();
                    setup.start();
                })
                .setNegativeButton("Позже", (d, w) -> prefs().edit().remove(P_PENDING).remove(P_INTERRUPTED).apply())
                .show();
    }

    /** Вернулись на главный экран: показать итог или продолжить, если человек ходил включать отладку. */
    void onResume() {
        if (running) return;
        showReport();
        // Согласие действует час: отладку могли включить позже и совсем для другого
        long asked = prefs().getLong(P_PENDING, 0), now = System.currentTimeMillis();
        if (asked != 0 && debuggingOn() && now >= asked && now - asked < PENDING_MS) begin();
    }

    boolean interrupted() {
        return !running && prefs().getBoolean(P_INTERRUPTED, false);
    }

    private boolean debuggingOn() {
        return Settings.Global.getInt(activity.getContentResolver(), Settings.Global.ADB_ENABLED, 0) == 1;
    }

    private void begin() {
        if (!debuggingOn()) {
            prefs().edit().putLong(P_PENDING, System.currentTimeMillis()).apply();
            setup.explainDebugging("3. Откройте «Домашний экран» снова — настройка продолжится сама.");
            return;
        }
        prefs().edit().remove(P_PENDING).apply();
        if (running) return;
        running = true;
        prefs().edit().putBoolean(P_INTERRUPTED, true).commit();
        report.setLength(0);
        progress = dialog("Настраиваю телевизор")
                .setMessage("Подключаюсь…\n\nЕсли телевизор спросит «Разрешить отладку?» — "
                        + "отметьте «Всегда разрешать» и нажмите «Разрешить».")
                .setCancelable(false)
                .show();
        new Thread(this::run).start();
    }

    private void run() {
        String error = null;
        try (AdbClient adb = connect()) {
            configure(adb);
        } catch (ConnectException e) {
            error = "Телевизор не открыл доступ для настройки, хотя «Отладка по USB» включена. "
                    + "Перезагрузите телевизор и попробуйте ещё раз. Не поможет — нужен ноутбук: папка «Запасной вариант» на флешке.";
        } catch (SecurityException e) {
            error = "Отладка не разрешена. Запустите настройку ещё раз и нажмите «Разрешить».";
        } catch (java.net.SocketTimeoutException e) {
            error = "Телевизор долго не отвечал. Запустите настройку ещё раз.";
        } catch (Exception e) {
            error = "Настройка прервалась" + (e.getMessage() == null ? ": телевизор закрыл соединение" : ": " + e.getMessage())
                    + ". Запустите её ещё раз.";
        }
        if (error != null) report.append(report.length() > 0 ? "\n" : "").append(error);
        prefs().edit().putString(P_REPORT, report.toString()).remove(P_INTERRUPTED).commit();
        running = false;
        ui.post(() -> {
            if (!activity.isDestroyed() && progress != null && progress.isShowing()) progress.dismiss();
            showReport();
        });
    }

    /** Сразу после включения отладки доступ открывается не мгновенно. */
    private AdbClient connect() throws Exception {
        for (int i = 0; ; i++) {
            try {
                return AdbClient.connect(activity, "127.0.0.1", SetupFlow.ADB_PORT, SetupFlow.WAIT_FOR_USER_MS);
            } catch (ConnectException e) {
                if (i >= 5) throw e;
                SystemClock.sleep(2000);
            }
        }
    }

    private void configure(AdbClient adb) throws Exception {
        adb.setTimeout(INSTALL_WAIT_MS);
        String me = activity.getPackageName();

        // Сначала главный экран: обычную программу в фоне Android замораживает через несколько секунд,
        // и настройка встала бы на полпути, пока открыты экраны ByeByeDPI
        step("Отключаю рекламу и меняю главный экран…");
        List<String> disable = new ArrayList<>();
        for (String[] p : setup.findStockHome(adb)) disable.add(p[0]);
        for (String[] p : setup.findAds(adb)) if (!SetupFlow.KEEP_IN_AUTO.equals(p[0])) disable.add(p[0]);
        adb.shell("appops set " + me + " REQUEST_INSTALL_PACKAGES allow");
        setup.applyChanges(adb, disable, new ArrayList<>());

        step("Устанавливаю ByeByeDPI…");
        // Прошлая настройка могла прерваться: тогда ByeByeDPI стоит, но ещё не настроен
        boolean unfinished = prefs().getBoolean(P_BYEDPI_UNFINISHED, false);
        boolean installed = setup.isEnabled(adb, BYEDPI);
        boolean ours = !installed || unfinished;
        String byeError = null;
        if (!installed) {
            prefs().edit().putBoolean(P_BYEDPI_UNFINISHED, true).commit();
            byeError = installByeDpi(adb);
        }
        boolean byeDpi = setup.isEnabled(adb, BYEDPI);
        step("Устанавливаю фильтр рекламы VK…");
        boolean withVk = hasAsset("vkfilter.apk");
        String vkError = withVk && !setup.isEnabled(adb, VK_FILTER) ? installAsset(adb, "vkfilter.apk") : null;
        boolean vk = setup.isEnabled(adb, VK_FILTER);

        boolean filterSet = true;
        if (byeDpi) {
            adb.shell("appops set " + BYEDPI + " ACTIVATE_VPN allow"
                    + "; pm grant " + BYEDPI + " android.permission.POST_NOTIFICATIONS");
            if (ours) {
                step("Настраиваю ByeByeDPI…");
                adb.shell("am start -n " + BYEDPI + "/.activities.ToggleActivity --es strategy '" + STRATEGY
                        + "' --ez only_update true");
                SystemClock.sleep(2000);
                filterSet = onlyYouTube(adb);
                adb.shell("am start -n " + me + "/.MainActivity");
                SystemClock.sleep(1000);
            }
        }
        if (vk) {
            adb.shell("appops set " + VK_FILTER + " ACTIVATE_VPN allow"
                    + "; appops set " + VK_FILTER + " ACCESS_RESTRICTED_SETTINGS allow"
                    + "; appops set " + VK_FILTER + " APP_AUTO_START allow");
            // Система дописывает список служб сразу после установки программ — даём ей закончить
            SystemClock.sleep(3000);
            List<String> services = new ArrayList<>();
            services.add(VK_SERVICE);
            setup.applyChanges(adb, new ArrayList<>(), services);
        }
        if (byeDpi && ours) {
            prefs().edit().putString(ByeDpiController.PREF_MODE, ByeDpiController.MODE_ALWAYS)
                    .remove(P_BYEDPI_UNFINISHED).commit();
        }

        step("Проверяю…");
        List<String> left = new ArrayList<>();
        for (String p : disable) if (setup.isEnabled(adb, p)) left.add(p);
        boolean home = adb.shell("cmd package resolve-activity --brief -a android.intent.action.MAIN"
                + " -c android.intent.category.HOME").contains(me + "/");
        boolean needVpn = byeDpi && ByeDpiController.MODE_ALWAYS.equals(ByeDpiController.mode(prefs()));
        boolean vpn = false;
        for (int i = 0; i < 25 && !(KeyService.connected && (vpn || !needVpn)); i++) {
            SystemClock.sleep(1000);
            vpn = adb.shell("ip -4 addr").contains("10.10.10.10/");
        }
        String bound = adb.shell("settings get secure enabled_accessibility_services");

        line(home, "Главный экран — наш", "Лаунчер не стал главным экраном");
        line(left.isEmpty(), disable.isEmpty() ? "Новой рекламы не найдено"
                        : "Отключено: реклама и стандартный экран, программ — " + disable.size(),
                "Не отключилось: " + android.text.TextUtils.join(", ", left));
        line(KeyService.connected, "Служба лаунчера работает",
                "Служба лаунчера не запустилась: перезагрузите телевизор");
        if (!byeDpi) line(false, "", "ByeByeDPI не установлен: " + byeError);
        else {
            if (needVpn) line(vpn, "ByeByeDPI включён",
                    "ByeByeDPI установлен, но не включился: откройте его и нажмите кнопку подключения");
            if (!ours) report.append("•  ByeByeDPI уже был установлен, его настройки не менял\n");
            else if (!filterSet) line(false, "", "ByeByeDPI работает для всех приложений. Чтобы только для YouTube: "
                    + "ByeByeDPI → Настройки → Фильтр приложений → Белый список → отметить YouTube");
        }
        if (vk) line(bound.contains(VK_SERVICE), "Фильтр рекламы VK включён", "Служба фильтра VK не включилась");
        else if (withVk) line(false, "", "Фильтр VK не установлен: " + vkError);
        report.append("\nЕсли YouTube не грузится: ByeByeDPI → Настройки → «Подбор стратегий». "
                + "У другого провайдера может понадобиться своя команда.");
    }

    private void line(boolean ok, String good, String bad) {
        report.append(ok ? "✓  " + good : "✗  " + bad).append('\n');
    }

    // ---------- Установка программ ----------

    private boolean hasAsset(String name) {
        try (InputStream in = activity.getAssets().open("apps/" + name)) {
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    /** Возвращает null или причину неудачи. */
    private String installByeDpi(AdbClient adb) {
        if (hasAsset("byedpi.apk")) return installAsset(adb, "byedpi.apk");
        File apk = new File(activity.getExternalFilesDir(null), "byedpi.apk");
        try {
            JSONObject rel = new JSONObject(ByeDpiUpdater.get(ByeDpiUpdater.LATEST));
            JSONArray assets = rel.getJSONArray("assets");
            String url = ByeDpiUpdater.pickApk(assets);
            if (url == null) return "нет файла для этого телевизора";
            String digest = "";
            for (int i = 0; i < assets.length(); i++) {
                JSONObject a = assets.getJSONObject(i);
                if (url.equals(a.getString("browser_download_url"))) digest = a.optString("digest");
            }
            ByeDpiUpdater.fetch(url, apk);
            // Здесь системного окна установки нет, поэтому файл сверяем сами
            PackageInfo info = activity.getPackageManager().getPackageArchiveInfo(apk.getPath(), 0);
            if (!digest.equalsIgnoreCase("sha256:" + LauncherUpdater.sha256(apk)) || info == null
                    || !BYEDPI.equals(info.packageName)) return "скачанный файл не прошёл проверку";
            return install(adb, apk);
        } catch (Exception e) {
            return "не скачался, проверьте интернет";
        } finally {
            apk.delete();
        }
    }

    private String installAsset(AdbClient adb, String name) {
        File apk = new File(activity.getExternalFilesDir(null), name);
        try {
            try (InputStream in = activity.getAssets().open("apps/" + name); OutputStream out = new FileOutputStream(apk)) {
                byte[] buf = new byte[65536];
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            }
            return install(adb, apk);
        } catch (Exception e) {
            return e.getMessage();
        } finally {
            apk.delete();
        }
    }

    /** Через поток: читать чужие файлы установщику Android не всегда разрешено, а оболочке можно. */
    private String install(AdbClient adb, File apk) throws Exception {
        if (apk.length() == 0) throw new FileNotFoundException(apk.getName());
        String answer = adb.shell("cat '" + apk.getPath() + "' | pm install -r -S " + apk.length() + " 2>&1").trim();
        return answer.contains("Success") ? null : answer.isEmpty() ? "телевизор не ответил" : answer;
    }

    // ---------- ByeByeDPI: белый список с YouTube ----------

    /** Снаружи список приложений не передать, поэтому проходим по экранам настроек ByeByeDPI. */
    private boolean onlyYouTube(AdbClient adb) {
        try {
            if (!setup.isEnabled(adb, ByeDpiController.YOUTUBE)) return false;
            adb.shell("am start -n " + BYEDPI + "/.activities.SettingsActivity");
            if (!tap(adb, "Фильтр приложений", "Apps filter", "App filter")) return false;
            if (!tap(adb, "Белый список", "Whitelist")) return false;
            if (!tap(adb, "Выбрать приложения", "Select apps")) return false;
            // Приложений больше сотни, поэтому не листаем, а набираем имя пакета в поиске
            String search = null;
            for (int i = 0; i < 10 && search == null; i++) {
                SystemClock.sleep(1000);
                search = match(screen(adb), "<node [^>]*resource-id=\"android:id/search_src_text\"[^>]*>");
            }
            if (search == null) return false;
            tapAt(adb, search);
            SystemClock.sleep(1000);
            adb.shell("input text " + ByeDpiController.YOUTUBE);
            SystemClock.sleep(1500);
            // Экранная клавиатура закрывает список
            if (adb.shell("dumpsys input_method").contains("mInputShown=true")) adb.shell("input keyevent KEYCODE_BACK");
            String row = null;
            for (int i = 0; i < 5 && row == null; i++) {
                SystemClock.sleep(700);
                row = youTubeRow(screen(adb));
            }
            if (row == null) return false;
            tapAt(adb, row);
            SystemClock.sleep(800);
            // Отметка стоит, если у строки YouTube включён флажок
            boolean on = checkedNear(screen(adb));
            adb.shell("input keyevent KEYCODE_BACK; sleep 1; input keyevent KEYCODE_BACK; sleep 1");
            return on;
        } catch (Exception e) {
            return false;
        }
    }

    private String screen(AdbClient adb) throws Exception {
        String f = "/data/local/tmp/setup-ui.xml";
        return adb.shell("rm -f " + f + "; uiautomator dump " + f + " >/dev/null 2>&1; cat " + f + "; rm -f " + f);
    }

    private void scrollDown(AdbClient adb) throws Exception {
        android.util.DisplayMetrics m = new android.util.DisplayMetrics();
        activity.getWindowManager().getDefaultDisplay().getRealMetrics(m);
        int x = m.widthPixels / 2;
        adb.shell("input swipe " + x + " " + m.heightPixels * 3 / 4 + " " + x + " " + m.heightPixels * 2 / 5 + " 500");
    }

    private boolean tap(AdbClient adb, String... names) throws Exception {
        for (int i = 0; i < 8; i++) {
            if (i >= 2) scrollDown(adb); // на небольшом экране строка может быть ниже края
            SystemClock.sleep(700);
            String xml = screen(adb);
            for (String name : names) {
                String node = find(xml, name);
                if (node != null) {
                    tapAt(adb, node);
                    return true;
                }
            }
        }
        return false;
    }

    private static String find(String xml, String text) {
        return match(xml, "<node [^>]*text=\"" + Pattern.quote(text) + "\"[^>]*>");
    }

    /** Строка YouTube в списке, а не то же имя в поле поиска. */
    private static String youTubeRow(String xml) {
        return match(xml, "<node [^>]*text=\"" + Pattern.quote(ByeDpiController.YOUTUBE)
                + "\"[^>]*resource-id=\"[^\"]*:id/appPackageName\"[^>]*>");
    }

    private static String match(String xml, String regex) {
        Matcher m = Pattern.compile(regex).matcher(xml);
        return m.find() ? m.group() : null;
    }

    private static int[] bounds(String node) {
        Matcher m = Pattern.compile("bounds=\"\\[(\\d+),(\\d+)]\\[(\\d+),(\\d+)]\"").matcher(node);
        if (!m.find()) return null;
        int[] b = new int[4];
        for (int i = 0; i < 4; i++) b[i] = Integer.parseInt(m.group(i + 1));
        return b;
    }

    private void tapAt(AdbClient adb, String node) throws Exception {
        int[] b = bounds(node);
        if (b != null) adb.shell("input tap " + (b[0] + b[2]) / 2 + " " + (b[1] + b[3]) / 2);
    }

    private static boolean checkedNear(String xml) {
        String row = youTubeRow(xml);
        if (row == null) return false;
        int y = bounds(row)[1];
        Matcher m = Pattern.compile("<node [^>]*checked=\"true\"[^>]*>").matcher(xml);
        while (m.find()) {
            int[] b = bounds(m.group());
            if (b != null && Math.abs((b[1] + b[3]) / 2 - y) < (b[3] - b[1])) return true;
        }
        return false;
    }

    // ---------- Окна ----------

    private AlertDialog.Builder dialog(String title) {
        return new AlertDialog.Builder(activity, android.R.style.Theme_DeviceDefault_Dialog_Alert).setTitle(title);
    }

    private void step(String text) {
        ui.post(() -> {
            if (progress != null && progress.isShowing()) progress.setMessage(text + "\n\nПульт пока не трогайте.");
        });
    }

    /** Итог храним в настройках: пока шла настройка, экран лаунчера мог быть закрыт или создан заново. */
    private void showReport() {
        String text = prefs().getString(P_REPORT, null);
        if (text == null || activity.isFinishing() || activity.isDestroyed()) return;
        prefs().edit().remove(P_REPORT).apply();
        dialog("Настройка закончена")
                .setMessage(text)
                .setPositiveButton("ОК", null)
                .setOnDismissListener(d -> setup.finish())
                .show();
    }
}
