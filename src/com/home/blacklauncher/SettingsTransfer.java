package com.home.blacklauncher;

import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Collection;
import java.util.HashSet;
import java.util.Iterator;
import java.util.Map;
import java.util.Set;

/**
 * Перенос настроек лаунчера через adb (pc/settings.ps1): вернуть их или записать в новую установку.
 * Данные — JSON в base64: {"prefs": {...}}. В них есть ключ Govee, поэтому
 * приёмник закрыт разрешением DUMP: обычным приложениям его не дают, оно есть у оболочки adb и системы.
 * Фото записывается отдельно и по частям (extra avatar, append; чтение — photo_from). Импорт меняет только перечисленные в файле настройки; открытый лаунчер увидит их после перезапуска.
 */
public class SettingsTransfer extends BroadcastReceiver {

    /** Больше за один ответ система может не пропустить. */
    private static final int PART = 60_000;

    @Override
    public void onReceive(Context context, Intent intent) {
        try {
            String data = intent.getStringExtra("import");
            String photo = intent.getStringExtra("avatar");
            if (photo != null) {
                try (FileOutputStream f = new FileOutputStream(avatar(context), intent.getBooleanExtra("append", false))) {
                    f.write(Base64.decode(photo, Base64.DEFAULT));
                }
                setResultCode(Activity.RESULT_OK);
                setResultData("avatar ok");
                return;
            }
            int from = intent.getIntExtra("photo_from", -1);
            if (from >= 0) {
                String all = avatar(context).exists()
                        ? Base64.encodeToString(Files.readAllBytes(avatar(context).toPath()), Base64.NO_WRAP) : "";
                setResultCode(Activity.RESULT_OK);
                setResultData(all.substring(Math.min(from, all.length()), Math.min(from + PART, all.length())));
                return;
            }
            setResultCode(Activity.RESULT_OK);
            setResultData(data == null ? export(context) : "imported " + load(context, data));
        } catch (Exception e) {
            setResultCode(Activity.RESULT_FIRST_USER);
            setResultData("error " + e);
        }
    }

    private static File avatar(Context c) {
        return new File(c.getFilesDir(), "avatar.png");
    }

    private static String export(Context c) throws Exception {
        JSONObject prefs = new JSONObject();
        for (Map.Entry<String, ?> e : c.getSharedPreferences(MainActivity.PREFS, Context.MODE_PRIVATE).getAll().entrySet()) {
            Object v = e.getValue();
            prefs.put(e.getKey(), v instanceof Set ? new JSONArray((Collection<?>) v) : v);
        }
        return Base64.encodeToString(new JSONObject().put("prefs", prefs).toString().getBytes(StandardCharsets.UTF_8), Base64.NO_WRAP);
    }

    private static int load(Context c, String data) throws Exception {
        JSONObject in = new JSONObject(new String(Base64.decode(data, Base64.DEFAULT), StandardCharsets.UTF_8));
        JSONObject prefs = in.optJSONObject("prefs");
        SharedPreferences.Editor e = c.getSharedPreferences(MainActivity.PREFS, Context.MODE_PRIVATE).edit();
        int n = 0;
        if (prefs != null) {
            for (Iterator<String> it = prefs.keys(); it.hasNext(); n++) {
                String k = it.next();
                Object v = prefs.get(k);
                if (v instanceof Boolean) e.putBoolean(k, (Boolean) v);
                else if (v instanceof Integer) e.putInt(k, (Integer) v);
                else if (v instanceof String) e.putString(k, (String) v);
                else if (v instanceof JSONArray) {
                    Set<String> s = new HashSet<>();
                    for (int i = 0; i < ((JSONArray) v).length(); i++) s.add(((JSONArray) v).getString(i));
                    e.putStringSet(k, s);
                } else throw new IllegalArgumentException(k);
            }
        }
        if (!e.commit()) throw new IllegalStateException("commit");
        return n;
    }
}
