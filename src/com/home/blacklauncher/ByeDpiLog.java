package com.home.blacklauncher;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/** Журнал ByeDPI: когда пропадал и за сколько вернулся. Хранит последние записи, переживает перезагрузку. */
final class ByeDpiLog {

    private static final String FILE = "byedpi_log";
    private static final String KEY = "lines";
    private static final int MAX = 60;

    private ByeDpiLog() {
    }

    /** Новые записи сверху. */
    static synchronized void add(Context c, String text) {
        Log.i("ByeDpiLog", text);
        try {
            SharedPreferences p = c.getSharedPreferences(FILE, Context.MODE_PRIVATE);
            StringBuilder out = new StringBuilder(
                    new SimpleDateFormat("dd.MM HH:mm:ss", Locale.US).format(new Date())).append("  ").append(text);
            String[] old = p.getString(KEY, "").split("\n");
            for (int i = 0; i < old.length && i < MAX - 1; i++) {
                if (!old[i].isEmpty()) out.append('\n').append(old[i]);
            }
            p.edit().putString(KEY, out.toString()).apply();
        } catch (IllegalStateException storageLocked) {
            // сразу после загрузки хранилище недоступно — запись останется только в системном журнале
        }
    }

    static String text(Context c) {
        String s = c.getSharedPreferences(FILE, Context.MODE_PRIVATE).getString(KEY, "");
        return s.isEmpty() ? "Пока пусто: ByeDPI не отключался." : s;
    }
}
