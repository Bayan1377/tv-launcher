package com.home.blacklauncher;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.wifi.WifiManager;
import android.os.PowerManager;
import android.os.SystemClock;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.IntPredicate;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * Приставка просит телевизор показать её — по домашней сети, без HDMI-CEC: с CEC телевизор и PS5
 * будят приставку, когда её никто не включал.
 * Приставка рассылает «SHOW номер подпись», лаунчер телевизора переходит на вход Govee и отвечает «OK номер».
 * Подпись — от ключа Govee, он на обоих устройствах один; сам ключ в сеть не попадает.
 * Выключенный телевизор не отвечает и не включается.
 */
final class TvSignal {

    private static final int PORT = 47655;
    private static final String SHOW = "HOMESCREEN SHOW ", OK = "HOMESCREEN OK ";
    /** Телевизор могут включить чуть позже приставки — просим до минуты. */
    private static final long ASK_MS = 60_000;

    private final Context context;
    private final IntPredicate switchTv;
    private volatile boolean running;
    private volatile DatagramSocket socket;

    TvSignal(Context context, IntPredicate switchTv) {
        this.context = context;
        this.switchTv = switchTv;
    }

    // ---------- Приставка ----------

    /** Просить телевизор перейти на приставку, пока не ответит. Блокирующий. */
    static void askTv(Context c, BooleanSupplier stillWanted) {
        SharedPreferences p = prefs(c);
        if (p == null) return;
        // Один номер на всю просьбу: повторы не должны переключать телевизор второй раз
        String id = UUID.randomUUID().toString();
        String sign = sign(p, id);
        if (sign == null) return;
        byte[] ask = (SHOW + id + " " + sign).getBytes(StandardCharsets.US_ASCII);
        long deadline = SystemClock.elapsedRealtime() + ASK_MS;
        while (stillWanted.getAsBoolean() && SystemClock.elapsedRealtime() < deadline) {
            try (DatagramSocket s = new DatagramSocket()) {
                s.setBroadcast(true);
                s.setSoTimeout(1000);
                s.send(new DatagramPacket(ask, ask.length, InetAddress.getByName("255.255.255.255"), PORT));
                if (receive(s).getText().equals(OK + id)) {
                    GoveeSwitch.event("TV switched to this box");
                    return;
                }
                SystemClock.sleep(1000);
            } catch (SocketTimeoutException noAnswer) {
                // Телевизор выключен или ответ потерялся
            } catch (Exception noNetwork) {
                SystemClock.sleep(1000);
            }
        }
        if (stillWanted.getAsBoolean()) GoveeSwitch.event("TV did not answer");
    }

    // ---------- Телевизор ----------

    void start() {
        running = true;
        new Thread(this::listen, "tv-signal").start();
    }

    void stop() {
        running = false;
        DatagramSocket s = socket;
        if (s != null) s.close();
    }

    private void listen() {
        PowerManager pm = (PowerManager) context.getSystemService(Context.POWER_SERVICE);
        String lastId = "", failedId = "";
        // По Wi-Fi Android без этого может не отдавать рассылки
        WifiManager.MulticastLock wifi = null;
        try {
            WifiManager wm = (WifiManager) context.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            if (wm != null) wifi = wm.createMulticastLock("tv-signal");
        } catch (Exception noWifi) {
            // Телевизор подключён только кабелем
        }
        while (running) {
            // Слушает только телевизор, за которым стоит Govee; приставка услышала бы саму себя
            if (!Ps5Watcher.isTv(context)) {
                SystemClock.sleep(10_000);
                continue;
            }
            try (DatagramSocket s = new DatagramSocket(null)) {
                socket = s;
                s.setReuseAddress(true);
                s.bind(new InetSocketAddress(PORT));
                if (wifi != null && !wifi.isHeld()) wifi.acquire();
                while (running) {
                    Message m = receive(s);
                    if (!m.getText().startsWith(SHOW)) continue;
                    String[] parts = m.getText().substring(SHOW.length()).split(" ");
                    SharedPreferences p = prefs(context);
                    if (parts.length != 2 || p == null) continue;
                    String expected = sign(p, parts[0]);
                    if (expected == null || !MessageDigest.isEqual(expected.getBytes(StandardCharsets.US_ASCII),
                            parts[1].getBytes(StandardCharsets.US_ASCII))) continue;
                    if (!pm.isInteractive()) continue;
                    if (!parts[0].equals(lastId)) {
                        int port = Ps5Watcher.tvPort(p);
                        boolean done = switchTv.test(port);
                        if (!parts[0].equals(failedId)) GoveeSwitch.event("Box is on, TV -> HDMI " + port + ": " + done);
                        failedId = done ? "" : parts[0];
                        if (!done) continue;
                        lastId = parts[0];
                    }
                    byte[] ok = (OK + parts[0]).getBytes(StandardCharsets.US_ASCII);
                    s.send(new DatagramPacket(ok, ok.length, m.packet.getSocketAddress()));
                }
            } catch (Exception e) {
                if (running) SystemClock.sleep(5000);
            }
        }
        if (wifi != null && wifi.isHeld()) wifi.release();
    }

    // ---------- Общее ----------

    private static final class Message {
        final DatagramPacket packet;

        Message(DatagramPacket packet) {
            this.packet = packet;
        }

        String getText() {
            return new String(packet.getData(), 0, packet.getLength(), StandardCharsets.US_ASCII);
        }
    }

    private static Message receive(DatagramSocket s) throws java.io.IOException {
        byte[] buf = new byte[256];
        DatagramPacket packet = new DatagramPacket(buf, buf.length);
        s.receive(packet);
        return new Message(packet);
    }

    private static String sign(SharedPreferences p, String id) {
        String key = p.getString(GoveeSwitch.P_KEY, "");
        if (key.isEmpty()) return null;
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            StringBuilder hex = new StringBuilder();
            for (byte b : mac.doFinal((SHOW + id).getBytes(StandardCharsets.US_ASCII))) {
                hex.append(String.format(java.util.Locale.US, "%02x", b));
            }
            return hex.toString();
        } catch (Exception e) {
            return null;
        }
    }

    private static SharedPreferences prefs(Context c) {
        try {
            return c.getSharedPreferences(MainActivity.PREFS, Context.MODE_PRIVATE);
        } catch (IllegalStateException storageLocked) {
            return null;
        }
    }
}
