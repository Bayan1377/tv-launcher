package com.home.blacklauncher;

import android.accessibilityservice.AccessibilityService;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.media.tv.TvContract;
import android.media.tv.TvInputInfo;
import android.media.tv.TvInputManager;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.view.KeyEvent;
import android.view.accessibility.AccessibilityEvent;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Замена функций отключённого экрана Google TV на телевизоре TCL:
 * <ul>
 * <li>кнопка ⚙ на пульте шлёт KEYCODE_NOTIFICATION — открываем настройки;</li>
 * <li>при выключении экрана возвращаемся на главный экран, иначе телевизор включается
 * на последнем HDMI-входе и по HDMI-CEC будит подключённую приставку;</li>
 * <li>когда устройство по HDMI-CEC объявляет себя активным (One Touch Play), переключаем
 * телевизор на его вход. Сигнал виден только в системном журнале, поэтому нужно
 * разрешение READ_LOGS (выдаётся через adb);</li>
 * <li>включилась PS5 (видно по домашней сети) — переключаем телевизор и Govee на неё;</li>
 * <li>приставка включилась — её лаунчер просит об этом лаунчер телевизора ({@link TvSignal}).</li>
 * </ul>
 */
public class KeyService extends AccessibilityService {

    private static final String LIVE_TV = "com.tcl.tv";
    private static final long SWITCH_DEBOUNCE_MS = 5000;
    private static final long BOOT_WINDOW_MS = 3 * 60 * 1000L;
    /** «<Active Source> 4F:82:30:00»: отправитель 4 (не телевизор 0), физический адрес 3.0.0.0. */
    private static final Pattern ACTIVE_SOURCE =
            Pattern.compile("<Active Source> ([1-9A-Ea-e])F:82:([1-9A-Fa-f])[0-9A-Fa-f]:");

    /** Служба подключена системой. Читает главный экран, чтобы перезапустить её, если TCL не дал. */
    static volatile boolean connected;
    /** Работающая служба — главный экран просит её включить ByeDPI перед запуском YouTube. */
    static volatile KeyService instance;

    private volatile boolean running;
    private Thread cecWatcher;
    private long lastSwitchAt;
    private ByeDpiController byeDpi;
    private Ps5Watcher ps5;
    private TvSignal tvSignal;

    private final BroadcastReceiver screenOff = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            goveeWaitsForKey = false;
            wakeNo++;
            try {
                startActivity(new Intent(Intent.ACTION_MAIN)
                        .addCategory(Intent.CATEGORY_HOME)
                        .setPackage(getPackageName())
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            } catch (Exception ignored) {
            }
        }
    };

    private final BroadcastReceiver screenOn = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            claimGovee();
        }
    };

    /** Экран включился, но Govee ещё не наш: ждём ответа про PS5 или кнопку на пульте. */
    private volatile boolean goveeWaitsForKey;
    /** Меняется при включении и выключении экрана: запоздавшая попытка не должна ничего переключать. */
    private volatile int wakeNo;
    private int tvAskedWake;
    private final Handler handler = new Handler(Looper.getMainLooper());

    /**
     * Приставка проснулась — переключить Govee на её вход (если настроено). Проснуться она может и сама,
     * поэтому у включённой PS5 экран не отбираем, пока на пульте приставки не нажмут любую кнопку.
     */
    private void claimGovee() {
        int wake = ++wakeNo;
        claimGovee(wake);
    }

    private void claimGovee(int wake) {
        if (wake != wakeNo) return;
        // Сразу после полного включения настройки ещё закрыты — дождёмся их
        if (!GoveeSwitch.settingsOpen(this)) {
            handler.postDelayed(() -> claimGovee(wake), 1000);
            return;
        }
        if (!GoveeSwitch.boxReady(this)) return;
        goveeWaitsForKey = true;
        new Thread(() -> {
            BooleanSupplier mayTake = () -> {
                if (!mayTakeGovee(wake)) return false;
                askTv(wake);
                return true;
            };
            if (GoveeSwitch.switchToBox(this, mayTake) && wake == wakeNo) goveeWaitsForKey = false;
        }, "govee").start();
    }

    /** Попросить телевизор перейти на приставку — одновременно с Govee, не дожидаясь его. Раз за включение. */
    private synchronized void askTv(int wake) {
        if (tvAskedWake == wake) return;
        tvAskedWake = wake;
        new Thread(() -> TvSignal.askTv(this, () -> wake == wakeNo), "ask-tv").start();
    }

    private boolean mayTakeGovee(int wake) {
        boolean ps5On = ps5.isOnNow();
        if (wake != wakeNo || !goveeWaitsForKey) return false;
        GoveeSwitch.event(ps5On ? "Woke up, PS5 is on: Govee stays until a key" : "Woke up, PS5 is not on");
        return !ps5On;
    }

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        connected = true;
        instance = this;
        running = true;
        ps5 = new Ps5Watcher(this, this::switchTvToHdmi);
        registerReceiver(screenOff, new IntentFilter(Intent.ACTION_SCREEN_OFF));
        registerReceiver(screenOn, new IntentFilter(Intent.ACTION_SCREEN_ON));
        // Включили после полного выключения — тоже переключаем Govee (но не при обновлении лаунчера)
        if (SystemClock.elapsedRealtime() < BOOT_WINDOW_MS) {
            claimGovee();
        }
        // На Android 13+ каждое чтение журнала система подтверждает окном — там автопереключение не запускаем
        if (android.os.Build.VERSION.SDK_INT < 33) {
            cecWatcher = new Thread(this::watchCec, "cec-watcher");
            cecWatcher.start();
        }
        // Создаём всегда: ByeDPI могут поставить или переустановить позже, контроллер проверяет это сам
        byeDpi = new ByeDpiController(this);
        ps5.start();
        tvSignal = new TvSignal(this, this::switchTvToHdmi);
        tvSignal.start();
    }

    @Override
    public void onDestroy() {
        connected = false;
        instance = null;
        running = false;
        goveeWaitsForKey = false;
        wakeNo++;
        if (byeDpi != null) byeDpi.stop();
        if (ps5 != null) ps5.stop();
        if (tvSignal != null) tvSignal.stop();
        if (cecWatcher != null) cecWatcher.interrupt();
        try {
            unregisterReceiver(screenOff);
            unregisterReceiver(screenOn);
        } catch (Exception ignored) {
        }
        super.onDestroy();
    }

    boolean launchWithVpn(Intent youtube) {
        return byeDpi != null && byeDpi.launchWithVpn(youtube);
    }

    // ---------- Кнопка ⚙ ----------

    @Override
    protected boolean onKeyEvent(KeyEvent event) {
        if (goveeWaitsForKey && event.getAction() == KeyEvent.ACTION_DOWN) {
            GoveeSwitch.event("Key " + KeyEvent.keyCodeToString(event.getKeyCode()) + ": Govee to this box");
            goveeWaitsForKey = false;
            int wake = wakeNo;
            askTv(wake);
            new Thread(() -> GoveeSwitch.switchToBox(this, () -> wake == wakeNo), "govee").start();
        }
        if (event.getKeyCode() != KeyEvent.KEYCODE_NOTIFICATION) return false;
        if (event.getAction() == KeyEvent.ACTION_UP) {
            try {
                startActivity(new Intent(Settings.ACTION_SETTINGS)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP));
            } catch (Exception ignored) {
            }
        }
        return true;
    }

    // ---------- Автопереключение входа по HDMI-CEC ----------

    private void watchCec() {
        while (running) {
            Process p = null;
            try {
                // -T 1 — только новые строки, без старой истории журнала
                p = Runtime.getRuntime().exec(new String[]{
                        "logcat", "-v", "brief", "-T", "1", "-s", "HdmiControlService:D"});
                try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream()))) {
                    String line;
                    while (running && (line = r.readLine()) != null) {
                        Matcher m = ACTIVE_SOURCE.matcher(line);
                        if (m.find()) onActiveSource(Integer.parseInt(m.group(2), 16));
                    }
                }
            } catch (Exception ignored) {
            } finally {
                if (p != null) p.destroy();
            }
            SystemClock.sleep(5000);
        }
    }

    private void onActiveSource(int port) {
        long now = SystemClock.elapsedRealtime();
        if (now - lastSwitchAt < SWITCH_DEBOUNCE_MS) return;
        if (switchTvToHdmi(port)) lastSwitchAt = now;
    }

    /** Переключить телевизор на HDMI-вход через приложение ТВ TCL. */
    private boolean switchTvToHdmi(int port) {
        String inputId = hdmiInputForPort(port);
        if (inputId == null) return false;
        try {
            startActivity(new Intent(Intent.ACTION_VIEW)
                    .setDataAndType(TvContract.buildChannelUriForPassthroughInput(inputId),
                            TvContract.Channels.CONTENT_ITEM_TYPE)
                    .setPackage(LIVE_TV)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    /** HDMI-вход с номером порта: по подписи «HDMI n», иначе по порядку аппаратных входов. */
    private String hdmiInputForPort(int port) {
        TvInputManager tim = (TvInputManager) getSystemService(Context.TV_INPUT_SERVICE);
        if (tim == null) return null;
        List<TvInputInfo> hdmi = new ArrayList<>();
        for (TvInputInfo info : tim.getTvInputList()) {
            if (info.isPassthroughInput() && info.getType() == TvInputInfo.TYPE_HDMI
                    && info.getParentId() == null) {
                hdmi.add(info);
            }
        }
        for (TvInputInfo info : hdmi) {
            CharSequence label = info.loadLabel(this);
            if (label != null && label.toString().trim().endsWith(" " + port)) return info.getId();
        }
        Collections.sort(hdmi, (a, b) -> a.getId().compareTo(b.getId()));
        return port >= 1 && port <= hdmi.size() ? hdmi.get(port - 1).getId() : null;
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        if (byeDpi != null && event.getEventType() == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            byeDpi.onWindowChanged();
        }
    }

    @Override
    public void onInterrupt() {
    }
}
