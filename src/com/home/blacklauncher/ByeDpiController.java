package com.home.blacklauncher;

import android.accessibilityservice.AccessibilityService;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;
import android.os.UserManager;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;

import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Включает и выключает ByeDPI по режиму из настроек: вместе с YouTube или постоянно.
 * Сначала даём ByeDPI прямую команду (ToggleActivity, без окна). Если она не сработала — открываем
 * его окно, нажимаем кнопку подключения и возвращаемся в то приложение, из которого пришли.
 * Если VPN пропал, пока он нужен, — включаем снова; если YouTube не грузится и с ним — перезапускаем.
 * VPN фильтра рекламы VK отличаем от ByeDPI и, пока открыто VK Видео, не трогаем.
 */
final class ByeDpiController {

    static final String YOUTUBE = "com.google.android.youtube.tv";
    private static final String BYEDPI = "io.github.romanvht.byedpi";
    private static final String BUTTON_ID = BYEDPI + ":id/status_button_card";
    private static final String TOGGLE = BYEDPI + ".activities.ToggleActivity";
    /** Фильтр рекламы VK Видео: тоже VPN, узнаём его по адресу (VkFilterTv, VkAdFilterService). */
    static final String VK_FILTER = "ru.dsh.vkfilter.tv";
    private static final String VK_FILTER_ADDRESS = "10.111.0.1";
    private static final String VK = "com.vk.tv";
    private static final String VPN_DIALOG = "com.android.vpndialogs";
    /** Экран «Нет подключения к сети» в YouTube и его кнопка «Повторить попытку». */
    private static final String YT_ERROR_FRAME = YOUTUBE + ":id/error_frame";
    private static final String YT_RETRY = YOUTUBE + ":id/button_1";
    /** Адрес VPN у ByeDPI. */
    private static final String BYEDPI_ADDRESS = "10.10.10.10";
    private static final long RETRY_SCREEN_WAIT_MS = 10_000;
    private static final long RETRY_CLICK_GAP_MS = 10_000;
    /** Ключ прошлой версии: автоматика ByeDPI вкл/выкл. */
    static final String PREF_AUTO = "byedpi_auto";
    /** Режим ByeDPI в настройках лаунчера. */
    static final String PREF_MODE = "byedpi_mode";
    static final String MODE_OFF = "off";
    static final String MODE_YOUTUBE = "youtube";
    static final String MODE_ALWAYS = "always";
    /** Окна поверх YouTube (голосовой поиск, клавиатура, системные диалоги) — не считаем выходом из него. */
    private static final Set<String> NEUTRAL = new HashSet<>(Arrays.asList(
            BYEDPI, "android", "com.android.systemui", VPN_DIALOG,
            "com.google.android.katniss", "com.google.android.inputmethod.latin",
            "com.tcl.inputmethod.international", "com.tcl.globalkeyoverlay", "mitv.service"));

    /** Пауза после смены окна, чтобы не дёргаться на всплывающих панелях. */
    private static final long SETTLE_MS = 1500;
    private static final long POLL_MS = 5000;
    private static final long ALWAYS_POLL_MS = 30_000;
    /** Первая проверка после старта службы и повтор, пока хранилище не разблокировано. */
    private static final long BOOT_CHECK_MS = 3000;
    private static final long UNLOCK_WAIT_MS = 2000;
    /** Система сообщила, что VPN появился или пропал: короткая пауза, вдруг его сразу взял другой. */
    private static final long VPN_CHANGE_MS = 700;
    /** Сколько ждать результата прямой команды, прежде чем открывать окно ByeDPI. */
    private static final long DIRECT_WAIT_MS = 5000;
    /** Сколько после выхода из VK Видео фильтр может сам отдавать VPN обратно. */
    private static final long FILTER_GRACE_MS = 6000;
    /** Экран ошибки YouTube не уходит после стольких нажатий «Повторить» — перезапускаем ByeDPI. */
    private static final int ERRORS_BEFORE_RESTART = 3;
    private static final long ERROR_WINDOW_MS = 60_000;
    private static final long RESTART_GAP_MS = 5 * 60_000L;
    private static final long WINDOW_WAIT_MS = 5000;
    /** Не больше стольких попыток включения подряд, чтобы не зациклиться, если ByeDPI не запускается. */
    private static final int MAX_RETRIES = 3;
    private static final long RETRY_WINDOW_MS = 60_000;

    private final AccessibilityService service;
    private final ConnectivityManager cm;
    private final Handler worker;

    private volatile boolean automating;
    private int retries;
    private long retriesSince;
    private long lastRetryAt;
    private int errors;
    private long lastRestartAt;
    private long vkSeenAt;
    private boolean wasInVk;
    /** Сколько серий попыток подряд не помогли: с каждой пауза вдвое длиннее. */
    private int failedSeries;
    /** Когда система сообщила о пропаже VPN и с какого момента ByeDPI нужен, но не работает (0 — работает). */
    private long lostAt;
    private long downSince;

    /** Работает на Android 12+: только там подписка сообщает о VPN, который на лаунчер не распространяется. */
    private ConnectivityManager.NetworkCallback vpnCallback;

    private final Runnable check = this::syncState;
    private SharedPreferences prefs;

    private final SharedPreferences.OnSharedPreferenceChangeListener prefsChanged = this::onPrefsChanged;

    /** Выключили в настройках лаунчера — гасим ByeDPI, если его включала автоматика. */
    private void onPrefsChanged(SharedPreferences p, String key) {
        if (!PREF_MODE.equals(key)) return;
        String m = mode(p);
        worker.post(() -> {
            if (!isInstalled()) return;
            downSince = 0;
            if (MODE_OFF.equals(m) && isOwnByeDpiUp()) turn(false, service.getPackageName());
            else if (MODE_ALWAYS.equals(m)) syncState();
        });
    }

    ByeDpiController(AccessibilityService service) {
        this.service = service;
        cm = (ConnectivityManager) service.getSystemService(Context.CONNECTIVITY_SERVICE);
        HandlerThread t = new HandlerThread("byedpi");
        t.start();
        worker = new Handler(t.getLooper());
        // После загрузки: в режиме постоянного VPN ByeDPI нужно запустить, TCL не даёт системе сделать это самой
        worker.postDelayed(check, BOOT_CHECK_MS);
        watchVpn();
    }

    /** Узнавать о пропаже VPN сразу, а не при следующей проверке. Не вышло — остаются регулярные проверки. */
    private void watchVpn() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return;
        ConnectivityManager.NetworkCallback cb = new ConnectivityManager.NetworkCallback() {
            @Override
            public void onAvailable(Network network) {
                recheck();
            }

            @Override
            public void onLost(Network network) {
                lostAt = SystemClock.elapsedRealtime();
                recheck();
            }

            private void recheck() {
                worker.removeCallbacks(check);
                worker.postDelayed(check, VPN_CHANGE_MS);
            }
        };
        try {
            cm.registerNetworkCallback(new NetworkRequest.Builder()
                    .clearCapabilities()
                    .addTransportType(NetworkCapabilities.TRANSPORT_VPN)
                    .setIncludeOtherUidNetworks(true)
                    .build(), cb, worker);
            vpnCallback = cb;
        } catch (RuntimeException ignored) {
        }
    }

    /**
     * Режим «постоянно» (для ByeDPI включён системный «Постоянный VPN»; прочитать эту системную
     * настройку приложению не дают, поэтому режим хранится в настройках лаунчера). Держим ByeDPI включённым всегда
     * (через ByeDPI идёт только YouTube — так настроено в самом ByeDPI) и никогда не выключаем.
     * Сам Android перезапускает VPN в фоне, пока ByeDPI запущен; но запустить его с нуля
     * TCL системе не даёт (TclAppBoot), это делаем мы через окно ByeDPI.
     */
    private boolean isAlwaysOn() {
        return MODE_ALWAYS.equals(mode());
    }

    /** Режим из настроек лаунчера: выкл / с YouTube / постоянно. */
    static String mode(SharedPreferences p) {
        if (p.contains(PREF_MODE)) return p.getString(PREF_MODE, MODE_YOUTUBE);
        return p.getBoolean(PREF_AUTO, true) ? MODE_YOUTUBE : MODE_OFF; // настройка из прошлой версии
    }

    private String mode() {
        try {
            if (prefs == null) {
                prefs = service.getSharedPreferences(MainActivity.PREFS, Context.MODE_PRIVATE);
                prefs.registerOnSharedPreferenceChangeListener(prefsChanged);
            }
            return mode(prefs);
        } catch (IllegalStateException storageLocked) {
            return MODE_OFF;
        }
    }

    /**
     * Включена ли автоматика в настройках лаунчера. Настройки читаем лениво: служба стартует
     * ещё до разблокировки хранилища, тогда они недоступны.
     */
    private boolean isEnabled() {
        return MODE_YOUTUBE.equals(mode());
    }

    /** Проверяем каждый раз: ByeDPI могли удалить или переустановить. */
    private boolean isInstalled() {
        return service.getPackageManager().getLaunchIntentForPackage(BYEDPI) != null;
    }

    void stop() {
        if (vpnCallback != null) cm.unregisterNetworkCallback(vpnCallback);
        worker.getLooper().quitSafely();
    }

    /**
     * Запуск YouTube с главного экрана: сначала включаем ByeDPI, потом открываем YouTube.
     * Так YouTube сразу стартует с рабочей сетью и не показывает «Нет подключения».
     * Возвращает false, если автоматика выключена или ByeDPI не установлен — тогда лаунчер откроет YouTube сам.
     */
    boolean launchWithVpn(Intent youtube) {
        if (!isInstalled() || automating) return false;
        if (isAlwaysOn() ? isByeDpiUp() : !isEnabled()) return false;
        worker.removeCallbacks(check);
        worker.post(() -> {
            if (!isByeDpiUp()) turn(true, null);
            try {
                service.startActivity(youtube);
            } catch (Exception ignored) {
            }
        });
        return true;
    }

    /** Вызывается на каждую смену окна. */
    void onWindowChanged() {
        if (!automating) scheduleCheck();
    }

    private void scheduleCheck() {
        worker.removeCallbacks(check);
        worker.postDelayed(check, SETTLE_MS);
    }

    private void syncState() {
        worker.removeCallbacks(check);
        if (automating) return;
        if (!isUnlocked()) {
            // Сразу после загрузки настройки и ByeDPI ещё недоступны
            worker.postDelayed(check, UNLOCK_WAIT_MS);
            return;
        }
        if (!isInstalled()) return;
        boolean always = isAlwaysOn();
        if (!always && !isEnabled()) return;
        String fg = foregroundPackage();
        if (fg != null && NEUTRAL.contains(fg)) {
            if (always) worker.postDelayed(check, ALWAYS_POLL_MS);
            return;
        }
        if (fg == null && !always) return;
        boolean inYouTube = YOUTUBE.equals(fg);
        boolean want = always || inYouTube;
        // Проверяем регулярно: ByeDPI мог упасть или его выключили. В YouTube — чаще.
        if (want) worker.postDelayed(check, inYouTube ? POLL_MS : ALWAYS_POLL_MS);

        long now = SystemClock.elapsedRealtime();
        if (VK.equals(fg)) {
            vkSeenAt = now;
            wasInVk = true;
        } else if (fg != null && wasInVk) {
            vkSeenAt = now; // только что вышли: отсюда считаем паузу для фильтра
            wasInVk = false;
        }
        if (want && isVpnUp(true)) {
            // VPN у фильтра VK. В VK Видео так и нужно; после выхода фильтр сам возвращает ByeDPI — ждём
            if (VK.equals(fg)) return;
            if (fg == null) return; // не видно, что на экране: вдруг это VK Видео
            if (vkSeenAt != 0 && now - vkSeenAt < FILTER_GRACE_MS && !inYouTube) {
                worker.removeCallbacks(check);
                worker.postDelayed(check, 1000);
                return;
            }
        }

        if (want == (want ? isByeDpiUp() : isOwnByeDpiUp())) {
            if (want) {
                noteUp("сам");
                retries = 0;
                failedSeries = 0;
                if (clickRetryIfShown()) restartIfStuck();
            }
            return;
        }
        if (want) {
            noteDown(now);
            if (now - retriesSince > RETRY_WINDOW_MS << failedSeries) {
                if (retries > MAX_RETRIES) failedSeries = Math.min(failedSeries + 1, 5);
                else failedSeries = 0;
                retriesSince = now;
                retries = 0;
            }
            if (++retries > MAX_RETRIES) return;
        }
        turn(want, fg != null ? fg : service.getPackageName());
        if (inYouTube && isByeDpiUp()) {
            // YouTube успел открыться без сети — ждём его экран ошибки и жмём «Повторить попытку»
            long deadline = SystemClock.elapsedRealtime() + RETRY_SCREEN_WAIT_MS;
            while (SystemClock.elapsedRealtime() < deadline && !clickRetryIfShown()
                    && YOUTUBE.equals(foregroundPackage())) SystemClock.sleep(500);
        }
    }

    /** ByeDPI включён, но YouTube раз за разом показывает ошибку: перезапустить ByeDPI, не чаще раза в 5 минут. */
    private void restartIfStuck() {
        long now = SystemClock.elapsedRealtime();
        if (errors < ERRORS_BEFORE_RESTART) return;
        if (lastRestartAt != 0 && now - lastRestartAt < RESTART_GAP_MS) return;
        errors = 0;
        if (!hasInternet()) {
            ByeDpiLog.add(service, "YouTube не грузится: нет интернета, ByeDPI не трогаю");
            return;
        }
        lastRestartAt = now;
        ByeDpiLog.add(service, "YouTube не грузится при включённом ByeDPI — перезапускаю");
        automating = true;
        boolean stopped;
        try {
            stopped = direct(false);
        } finally {
            automating = false;
        }
        if (!stopped) return;
        downSince = now;
        turn(true, YOUTUBE);
    }

    private void noteDown(long now) {
        if (downSince != 0) return;
        // Точное время знаем, если система сообщила о пропаже только что
        boolean justLost = lostAt != 0 && now - lostAt < SETTLE_MS * 2;
        downSince = justLost ? lostAt : now;
        // Вместе с YouTube ByeDPI включается каждый раз — это не обрыв
        if (justLost || isAlwaysOn()) ByeDpiLog.add(service, "ByeDPI нужен, но не работает");
    }

    private void noteUp(String how) {
        if (downSince == 0) return;
        ByeDpiLog.add(service, String.format(Locale.US, "ByeDPI работает (%s), прошло %.1f с",
                how, (SystemClock.elapsedRealtime() - downSince) / 1000f));
        downSince = 0;
    }

    /** Нажать «Повторить попытку» на экране ошибки YouTube, если он открыт. Не чаще раза в 10 секунд. */
    private boolean clickRetryIfShown() {
        long now = SystemClock.elapsedRealtime();
        if (now - lastRetryAt < RETRY_CLICK_GAP_MS) return false;
        try {
            AccessibilityNodeInfo root = service.getRootInActiveWindow();
            if (root == null || !YOUTUBE.contentEquals(root.getPackageName())) return false;
            if (root.findAccessibilityNodeInfosByViewId(YT_ERROR_FRAME).isEmpty()) return false;
            List<AccessibilityNodeInfo> retry = root.findAccessibilityNodeInfosByViewId(YT_RETRY);
            if (retry.isEmpty()) return false;
            errors = now - lastRetryAt < ERROR_WINDOW_MS ? errors + 1 : 1;
            lastRetryAt = now;
            return retry.get(0).performAction(AccessibilityNodeInfo.ACTION_CLICK);
        } catch (Exception e) {
            return false;
        }
    }

    /** Включить или выключить ByeDPI: прямой командой, а если не вышло — через его окно. */
    private void turn(boolean on, String returnTo) {
        if (on && downSince == 0) downSince = SystemClock.elapsedRealtime();
        automating = true;
        boolean done;
        try {
            done = direct(on);
        } finally {
            automating = false;
        }
        if (!done) toggle(on, returnTo);
        if (!on) return;
        if (isByeDpiUp()) noteUp(done ? "команда" : "через окно");
        else ByeDpiLog.add(service, "Не удалось включить ByeDPI");
    }

    /**
     * Прямая команда ByeDPI: экран без окна, который сразу закрывается. only_start и only_stop ничего
     * не делают, если ByeDPI уже в нужном состоянии. Возвращает true, когда состояние действительно сменилось.
     */
    private boolean direct(boolean on) {
        try {
            service.startActivity(new Intent().setClassName(BYEDPI, TOGGLE)
                    .putExtra(on ? "only_start" : "only_stop", true)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_NO_ANIMATION));
        } catch (RuntimeException noSuchCommand) {
            return false;
        }
        long deadline = SystemClock.elapsedRealtime() + DIRECT_WAIT_MS;
        while (isByeDpiUp() != on) {
            if (SystemClock.elapsedRealtime() >= deadline) return false;
            SystemClock.sleep(100);
        }
        return true;
    }

    /** Открыть ByeDPI, нажать кнопку, вернуться в приложение returnTo (null — никуда не возвращаться). */
    private void toggle(boolean on, String returnTo) {
        Intent i = service.getPackageManager().getLaunchIntentForPackage(BYEDPI);
        if (i == null) return;
        automating = true;
        boolean goBack = true;
        try {
            service.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));

            AccessibilityNodeInfo button = null;
            long deadline = SystemClock.elapsedRealtime() + WINDOW_WAIT_MS;
            while (button == null && SystemClock.elapsedRealtime() < deadline) {
                SystemClock.sleep(250);
                AccessibilityNodeInfo root = service.getRootInActiveWindow();
                if (root == null || !BYEDPI.contentEquals(root.getPackageName())) continue;
                List<AccessibilityNodeInfo> found = root.findAccessibilityNodeInfosByViewId(BUTTON_ID);
                if (!found.isEmpty()) button = found.get(0);
            }
            if (button == null) return;

            if (on != isByeDpiUp()) button.performAction(AccessibilityNodeInfo.ACTION_CLICK);
            deadline = SystemClock.elapsedRealtime() + WINDOW_WAIT_MS;
            while (isByeDpiUp() != on && SystemClock.elapsedRealtime() < deadline) {
                SystemClock.sleep(200);
                // После переустановки ByeDPI Android спрашивает разрешение на VPN —
                // это решение пользователя, окно не закрываем и не нажимаем
                AccessibilityNodeInfo root = service.getRootInActiveWindow();
                if (root != null && VPN_DIALOG.contentEquals(root.getPackageName())) {
                    goBack = false;
                    break;
                }
            }
        } catch (Exception ignored) {
        } finally {
            if (goBack && returnTo != null) returnTo(returnTo);
            SystemClock.sleep(SETTLE_MS);
            automating = false;
        }
    }

    /**
     * Вернуться в приложение, открыв его заново (существующая задача просто выходит на передний план).
     * Не «Назад»: ByeDPI уходит по нажатию, а отпускание кнопки достаётся YouTube, и тот закрывается.
     */
    private void returnTo(String pkg) {
        Intent back;
        if (service.getPackageName().equals(pkg)) {
            back = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME).setPackage(pkg);
        } else {
            back = service.getPackageManager().getLeanbackLaunchIntentForPackage(pkg);
            if (back == null) back = service.getPackageManager().getLaunchIntentForPackage(pkg);
        }
        if (back == null) {
            service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME);
            return;
        }
        try {
            service.startActivity(back.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED));
        } catch (Exception e) {
            service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME);
        }
    }

    /** Пакет полноэкранного приложения, которое сейчас в фокусе (без всплывающих панелей). */
    private String foregroundPackage() {
        try {
            for (AccessibilityWindowInfo w : service.getWindows()) {
                if (w.getType() != AccessibilityWindowInfo.TYPE_APPLICATION || !w.isActive()) continue;
                AccessibilityNodeInfo root = w.getRoot();
                if (root != null && root.getPackageName() != null) return root.getPackageName().toString();
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    private boolean isByeDpiUp() {
        return isVpnUp(false);
    }

    /**
     * Работает ли VPN: фильтра VK (filter) или ByeDPI (любой другой). Чей VPN, система не говорит,
     * поэтому узнаём фильтр по его адресу.
     */
    private boolean isVpnUp(boolean filter) {
        for (Network n : cm.getAllNetworks()) {
            NetworkCapabilities c = cm.getNetworkCapabilities(n);
            if (c == null || !c.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) continue;
            if (isFilter(cm.getLinkProperties(n)) == filter) return true;
        }
        return false;
    }

    /** Точно ByeDPI, а не другой VPN: выключать можно только его. */
    private boolean isOwnByeDpiUp() {
        for (Network n : cm.getAllNetworks()) {
            NetworkCapabilities c = cm.getNetworkCapabilities(n);
            if (c != null && c.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
                    && hasAddress(cm.getLinkProperties(n), BYEDPI_ADDRESS)) return true;
        }
        return false;
    }

    private static boolean isFilter(LinkProperties p) {
        return hasAddress(p, VK_FILTER_ADDRESS);
    }

    private static boolean hasAddress(LinkProperties p, String address) {
        if (p == null) return false;
        for (LinkAddress a : p.getLinkAddresses()) {
            if (address.equals(a.getAddress().getHostAddress())) return true;
        }
        return false;
    }

    /** Есть ли проверенный системой интернет помимо VPN. */
    private boolean hasInternet() {
        for (Network n : cm.getAllNetworks()) {
            NetworkCapabilities c = cm.getNetworkCapabilities(n);
            if (c != null && !c.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
                    && c.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) return true;
        }
        return false;
    }

    private boolean isUnlocked() {
        UserManager um = (UserManager) service.getSystemService(Context.USER_SERVICE);
        return um == null || um.isUserUnlocked();
    }
}
