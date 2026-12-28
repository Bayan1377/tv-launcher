package com.home.blacklauncher;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;

/**
 * Сетевые запросы погоды и местоположения. Все методы блокирующие — вызывать не из UI-потока.
 * У каждого запроса есть запасной сервис: часть из них может быть недоступна у провайдера.
 */
final class Weather {

    static final class Place {
        final String name;
        final double lat, lon;

        Place(String name, double lat, double lon) {
            this.name = name;
            this.lat = lat;
            this.lon = lon;
        }
    }

    /** Город по IP-адресу подключения. */
    static Place locateByIp() throws Exception {
        JSONObject o = new JSONObject(get("http://ip-api.com/json/?lang=ru&fields=status,city,lat,lon"));
        if (!"success".equals(o.optString("status"))) throw new Exception("ip-api: " + o);
        return new Place(o.getString("city"), o.getDouble("lat"), o.getDouble("lon"));
    }

    /** Поиск города по названию; null, если не найден. */
    static Place geocode(String query) throws Exception {
        String q = URLEncoder.encode(query.trim(), "UTF-8");
        try {
            JSONArray results = new JSONObject(get(
                    "https://geocoding-api.open-meteo.com/v1/search?count=1&language=ru&name=" + q))
                    .optJSONArray("results");
            if (results == null || results.length() == 0) return null;
            JSONObject r = results.getJSONObject(0);
            return new Place(r.getString("name"), r.getDouble("latitude"), r.getDouble("longitude"));
        } catch (Exception openMeteoDown) {
            JSONArray results = new JSONArray(get(
                    "https://nominatim.openstreetmap.org/search?format=json&limit=1&accept-language=ru&q=" + q));
            if (results.length() == 0) return null;
            JSONObject r = results.getJSONObject(0);
            String name = r.optString("name", r.getString("display_name").split(",")[0]);
            return new Place(name, r.getDouble("lat"), r.getDouble("lon"));
        }
    }

    /** Строка вида «☁ +4°». */
    static String current(double lat, double lon) throws Exception {
        try {
            return fromOpenMeteo(lat, lon);
        } catch (Exception openMeteoDown) {
            return fromMetNo(lat, lon);
        }
    }

    private static String fromOpenMeteo(double lat, double lon) throws Exception {
        String url = "https://api.open-meteo.com/v1/forecast?current=temperature_2m,weather_code&timezone=auto"
                + "&latitude=" + lat + "&longitude=" + lon;
        JSONObject cur = new JSONObject(get(url)).getJSONObject("current");
        return glyph(cur.getInt("weather_code")) + " " + temp(cur.getDouble("temperature_2m"));
    }

    private static String fromMetNo(double lat, double lon) throws Exception {
        String url = String.format(java.util.Locale.US,
                "https://api.met.no/weatherapi/locationforecast/2.0/compact?lat=%.3f&lon=%.3f", lat, lon);
        JSONObject now = new JSONObject(get(url)).getJSONObject("properties")
                .getJSONArray("timeseries").getJSONObject(0).getJSONObject("data");
        double t = now.getJSONObject("instant").getJSONObject("details").getDouble("air_temperature");
        String symbol = "";
        JSONObject next = now.optJSONObject("next_1_hours");
        if (next != null) symbol = next.getJSONObject("summary").optString("symbol_code");
        return symbolGlyph(symbol) + " " + temp(t);
    }

    private static String temp(double celsius) {
        long t = Math.round(celsius);
        return (t > 0 ? "+" : "") + t + "°";
    }

    /** Коды WMO (Open-Meteo). */
    private static String glyph(int code) {
        if (code == 0) return "☀";
        if (code <= 2) return "⛅";
        if (code == 3) return "☁";
        if (code == 45 || code == 48) return "🌫";
        if (code >= 51 && code <= 67) return "🌧";
        if (code >= 71 && code <= 77) return "❄";
        if (code >= 80 && code <= 82) return "🌦";
        if (code == 85 || code == 86) return "🌨";
        if (code >= 95) return "⛈";
        return "☁";
    }

    /** Коды символов MET Norway, например «partlycloudy_day». */
    private static String symbolGlyph(String s) {
        if (s.contains("thunder")) return "⛈";
        if (s.contains("snow") || s.contains("sleet")) return "❄";
        if (s.contains("rain")) return "🌧";
        if (s.contains("fog")) return "🌫";
        if (s.startsWith("partlycloudy") || s.startsWith("fair")) return "⛅";
        if (s.startsWith("clearsky")) return "☀";
        return "☁";
    }

    private static String get(String url) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(5000);
        c.setReadTimeout(8000);
        // met.no и nominatim требуют осмысленный User-Agent
        c.setRequestProperty("User-Agent", "BlackLauncher/1.0 (Android TV home screen)");
        try (BufferedReader r = new BufferedReader(new InputStreamReader(c.getInputStream(), StandardCharsets.UTF_8))) {
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = r.readLine()) != null) sb.append(line);
            return sb.toString();
        } finally {
            c.disconnect();
        }
    }

    private Weather() {
    }
}
