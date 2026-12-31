package com.home.blacklauncher;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.PowerManager;
import android.os.SystemClock;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.function.IntPredicate;

/**
 * Следит за PS5 по домашней сети тем же способом, каким её находит Remote Play
 * (UDP 9302, «SRCH»): включена — «200 Ok», режим покоя — «620 Server Standby».
 * Через HDMI-CEC PS5 не отличить от приставки: Govee показывает все свои входы под одним адресом.
 * Когда PS5 перешла в «включена», переключаем телевизор на вход Govee и Govee на вход PS5.
 * Пока экран телевизора выключен, не спрашиваем — переключим сразу после его включения.
 */
final class Ps5Watcher {

    static final String P_PS5_PORT = "ps5_govee_port";
    private static final String P_PS5_TV_PORT = "ps5_tv_port";
    private static final String P_PS5_HOST = "ps5_host";
    private static final String P_PS5_LAST = "ps5_last";

    private static final int PS5_DISCOVERY_PORT = 9302;
    private static final long POLL_MS = 4000;
    private static final String ON = "on", STANDBY = "standby", OFF = "off";
    /** Вопрос не ушёл: про саму PS5 это ничего не говорит. */
    private static final String NO_NETWORK = "no network";

    private final Context context;
    private final IntPredicate switchTv;
    private volatile boolean running;
    private int misses;

    Ps5Watcher(Context context, IntPredicate switchTv) {
        this.context = context;
        this.switchTv = switchTv;
    }

    /** Это телевизор, за которым стоит Govee с PS5 (а не приставка). */
    static boolean isTv(Context c) {
        try {
            return c.getSharedPreferences(MainActivity.PREFS, Context.MODE_PRIVATE).getInt(P_PS5_PORT, 0) > 0;
        } catch (IllegalStateException storageLocked) {
            return false;
        }
    }

    /** Вход телевизора, к которому подключён Govee. */
    static int tvPort(SharedPreferences p) {
        return p.getInt(P_PS5_TV_PORT, 3);
    }

    void start() {
        running = true;
        new Thread(this::loop, "ps5-watcher").start();
    }

    void stop() {
        running = false;
    }

    private void loop() {
        PowerManager pm = (PowerManager) context.getSystemService(Context.POWER_SERVICE);
        GoveeSwitch.event("PS5 watcher started");
        String lastRaw = "";
        boolean lastInteractive = true;
        while (running) {
            SharedPreferences p = prefs();
            boolean interactive = pm.isInteractive();
            if (interactive != lastInteractive) {
                GoveeSwitch.event("TV screen " + (interactive ? "on" : "off"));
                lastInteractive = interactive;
            }
            if (p != null && p.getInt(P_PS5_PORT, 0) > 0 && interactive) {
                String state = query(p);
                if (NO_NETWORK.equals(state)) state = OFF;
                if (!state.equals(lastRaw)) {
                    GoveeSwitch.event("PS5 answers: " + state);
                    lastRaw = state;
                }
                String last = p.getString(P_PS5_LAST, OFF);
                // Один потерянный ответ не значит, что PS5 выключили, — иначе при возврате ответа
                // переключали бы вход посреди игры. Уход из «включена» засчитываем после 3 подряд.
                // Счётчик сбрасываем только по настоящему ответу «включена», не по подменённому выше
                if (ON.equals(state)) misses = 0;
                else if (ON.equals(last) && ++misses < 3) state = ON;
                if (!state.equals(last)) {
                    GoveeSwitch.event("PS5 " + last + " -> " + state);
                    p.edit().putString(P_PS5_LAST, state).apply();
                    if (ON.equals(state)) {
                        GoveeSwitch.event("TV -> HDMI " + tvPort(p) + ": "
                                + switchTv.test(tvPort(p)));
                        GoveeSwitch.switchTo(context, p.getInt(P_PS5_PORT, 0));
                    }
                }
            }
            SystemClock.sleep(POLL_MS);
        }
    }

    /** Спросить PS5: on / standby; нет ответа — off (выключена полностью или нет сети). */
    private String query(SharedPreferences p) {
        String host = p.getString(P_PS5_HOST, "255.255.255.255");
        byte[] req = "SRCH * HTTP/1.1\ndevice-discovery-protocol-version:00030010\n".getBytes(StandardCharsets.US_ASCII);
        try (DatagramSocket s = new DatagramSocket()) {
            s.setBroadcast(true);
            s.setSoTimeout(1500);
            s.send(new DatagramPacket(req, req.length, InetAddress.getByName(host), PS5_DISCOVERY_PORT));
            byte[] buf = new byte[1024];
            DatagramPacket resp = new DatagramPacket(buf, buf.length);
            s.receive(resp);
            String text = new String(buf, 0, resp.getLength(), StandardCharsets.US_ASCII);
            if (!text.contains("host-type:PS5")) return OFF;
            p.edit().putString(P_PS5_HOST, resp.getAddress().getHostAddress()).apply();
            if (text.startsWith("HTTP/1.1 200")) return ON;
            if (text.startsWith("HTTP/1.1 620")) return STANDBY;
        } catch (SocketTimeoutException noAnswer) {
            // Адрес PS5 мог смениться — в следующий раз ищем широковещательно
            if (!"255.255.255.255".equals(host)) p.edit().remove(P_PS5_HOST).apply();
        } catch (Exception notSent) {
            // Адрес мог остаться от другой сети — тоже ищем заново
            if (!"255.255.255.255".equals(host)) p.edit().remove(P_PS5_HOST).apply();
            return NO_NETWORK;
        }
        return OFF;
    }

    /**
     * Включена ли PS5 прямо сейчас — для приставки, которая сама за PS5 не следит. Блокирующий.
     * Ответ может потеряться, поэтому «выключена» — только после трёх вопросов без ответа. Пока после сна
     * нет сети, это не ответ: ждём её до минуты.
     */
    boolean isOnNow() {
        long deadline = SystemClock.elapsedRealtime() + 60_000;
        for (int unanswered = 0; unanswered < 3 && SystemClock.elapsedRealtime() < deadline; ) {
            SharedPreferences p = prefs();
            if (p == null) return false;
            String state = query(p);
            if (ON.equals(state)) return true;
            if (STANDBY.equals(state)) return false;
            if (NO_NETWORK.equals(state)) SystemClock.sleep(1000);
            else unanswered++;
        }
        return false;
    }

    private SharedPreferences prefs() {
        try {
            return context.getSharedPreferences(MainActivity.PREFS, Context.MODE_PRIVATE);
        } catch (IllegalStateException storageLocked) {
            return null;
        }
    }
}
