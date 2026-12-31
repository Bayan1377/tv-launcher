package com.home.blacklauncher;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.SystemClock;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.function.BooleanSupplier;

/**
 * Govee AI Sync Box (H6604) сам входы HDMI не переключает. Когда приставка просыпается,
 * просим его через официальный Govee API переключиться на её вход. Телевизор на HDMI Govee
 * переводит {@link TvSignal}.
 * Ключ API хранится только в настройках лаунчера на этом устройстве.
 */
final class GoveeSwitch {

    static final String P_KEY = "govee_key";
    static final String P_PORT = "govee_port";
    static final String P_ON = "govee_on";
    private static final String P_DEVICE = "govee_device";
    private static final String P_SKU = "govee_sku";

    private static final String API = "https://openapi.api.govee.com/router/api/v1";
    private static final String TAG = "GoveeSwitch";
    /** Телевизор, разбуженный PS5, поднимает сеть не сразу — пробуем до минуты. */
    private static final int ATTEMPTS = 12;
    private static final long RETRY_MS = 5000;

    /** Переключить Govee на вход этого устройства (приставки), если это включено. Блокирующий. true — переключили. */
    static boolean switchToBox(Context c, BooleanSupplier stillWanted) {
        SharedPreferences p = prefs(c);
        return p != null && switchTo(c, p.getInt(P_PORT, 0), stillWanted);
    }

    /** Настройки доступны: сразу после полного включения устройства они ещё закрыты. */
    static boolean settingsOpen(Context c) {
        return prefs(c) != null;
    }

    /** Есть что переключать: Govee настроен на вход этого устройства. */
    static boolean boxReady(Context c) {
        SharedPreferences p = prefs(c);
        int port = p == null ? 0 : p.getInt(P_PORT, 0);
        return port >= 1 && port <= 4 && p.getBoolean(P_ON, false) && !p.getString(P_KEY, "").isEmpty();
    }

    /** Свой журнал последних событий: системный журнал TCL переполнен и быстро их вытесняет. */
    private static final java.util.ArrayDeque<String> events = new java.util.ArrayDeque<>();

    static synchronized void event(String text) {
        android.util.Log.i(TAG, text);
        events.addLast(new java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US).format(new java.util.Date())
                + " " + text);
        while (events.size() > 60) events.removeFirst();
    }

    static synchronized String events() {
        return android.text.TextUtils.join("\n", events);
    }

    private static SharedPreferences prefs(Context c) {
        try {
            return c.getSharedPreferences(MainActivity.PREFS, Context.MODE_PRIVATE);
        } catch (IllegalStateException storageLocked) {
            return null;
        }
    }

    /** Переключить Govee на вход port (1–4). Блокирующий — вызывать в фоне. */
    static void switchTo(Context c, int port) {
        switchTo(c, port, () -> true);
    }

    /** То же, но перед каждой попыткой спрашиваем, нужно ли ещё: попытки могут растянуться на минуту. */
    private static boolean switchTo(Context c, int port, BooleanSupplier stillWanted) {
        SharedPreferences p = prefs(c);
        if (p == null) return false;
        String key = p.getString(P_KEY, "");
        if (!p.getBoolean(P_ON, false) || key.isEmpty() || port < 1 || port > 4) return false;
        // Сразу после пробуждения сети может ещё не быть — несколько попыток
        for (int i = 0; i < ATTEMPTS; i++) {
            if (!stillWanted.getAsBoolean()) return false;
            try {
                String device = p.getString(P_DEVICE, ""), sku = p.getString(P_SKU, "");
                if (device.isEmpty()) {
                    String[] found = findSyncBox(key);
                    if (found == null) return false;
                    sku = found[0];
                    device = found[1];
                    p.edit().putString(P_SKU, sku).putString(P_DEVICE, device).apply();
                }
                JSONObject body = new JSONObject()
                        .put("requestId", UUID.randomUUID().toString())
                        .put("payload", new JSONObject()
                                .put("sku", sku)
                                .put("device", device)
                                .put("capability", new JSONObject()
                                        .put("type", "devices.capabilities.mode")
                                        .put("instance", "hdmiSource")
                                        .put("value", port)));
                JSONObject r = new JSONObject(request(key, "/device/control", body.toString()));
                event("Govee HDMI " + port + " -> " + r.optInt("code") + " " + r.optString("msg"));
                if (r.optInt("code") == 200) return true;
            } catch (Exception e) {
                event("Govee HDMI " + port + " attempt " + (i + 1) + " failed: " + e);
            }
            SystemClock.sleep(RETRY_MS);
        }
        return false;
    }

    /** Первое устройство Govee с выбором входа HDMI: {sku, device}. */
    private static String[] findSyncBox(String key) throws Exception {
        JSONArray devices = new JSONObject(request(key, "/user/devices", null)).getJSONArray("data");
        for (int i = 0; i < devices.length(); i++) {
            JSONObject d = devices.getJSONObject(i);
            JSONArray caps = d.optJSONArray("capabilities");
            if (caps == null) continue;
            for (int j = 0; j < caps.length(); j++) {
                if ("hdmiSource".equals(caps.getJSONObject(j).optString("instance"))) {
                    return new String[]{d.getString("sku"), d.getString("device")};
                }
            }
        }
        return null;
    }

    private static String request(String key, String path, String json) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(API + path).openConnection();
        c.setConnectTimeout(5000);
        c.setReadTimeout(8000);
        c.setRequestProperty("Govee-API-Key", key);
        c.setRequestProperty("Content-Type", "application/json");
        if (json != null) {
            c.setRequestMethod("POST");
            c.setDoOutput(true);
            try (OutputStream o = c.getOutputStream()) {
                o.write(json.getBytes(StandardCharsets.UTF_8));
            }
        }
        try (BufferedReader r = new BufferedReader(new InputStreamReader(c.getInputStream(), StandardCharsets.UTF_8))) {
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = r.readLine()) != null) sb.append(line);
            return sb.toString();
        } finally {
            c.disconnect();
        }
    }

    /**
     * Настройка с компьютера, чтобы не вводить длинный ключ пультом:
     * am broadcast -n com.home.blacklauncher/.GoveeSwitch\$Config --es key KEY --ei port 2
     * На телевизоре вместо port — вход Govee для PS5 (её включение видно по сети): --ei ps5port 4
     * Принимает только от оболочки adb (нужно разрешение DUMP).
     */
    public static class Config extends BroadcastReceiver {
        @Override
        public void onReceive(Context context, Intent intent) {
            SharedPreferences.Editor e = context.getSharedPreferences(MainActivity.PREFS, Context.MODE_PRIVATE).edit();
            String key = intent.getStringExtra("key");
            if (key != null) e.putString(P_KEY, key.trim()).remove(P_DEVICE).remove(P_SKU);
            if (intent.getBooleanExtra("dump", false) && key == null && !intent.hasExtra("on")) {
                setResultData(events());
                return;
            }
            int port = intent.getIntExtra("port", 0);
            if (port >= 1 && port <= 4) e.putInt(P_PORT, port);
            int ps5 = intent.getIntExtra("ps5port", 0);
            if (ps5 >= 1 && ps5 <= 4) e.putInt(Ps5Watcher.P_PS5_PORT, ps5);
            if (intent.hasExtra("on")) e.putBoolean(P_ON, intent.getBooleanExtra("on", true));
            else if (key != null) e.putBoolean(P_ON, true);
            e.apply();
            // --ez dump true — вернуть журнал событий (am broadcast покажет его в ответе)
            setResultData(intent.getBooleanExtra("dump", false) ? events() : "ok");
        }
    }
}
