package ru.home.tv;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TimeZone;

/** Программа передач с Кинопоиска (GraphQL, без авторизации). */
public class Epg {

    public static class Program {
        public final String title;
        public final long startMs;
        public final long endMs;
        public final String typeName;

        Program(String title, long startMs, long endMs, String typeName) {
            this.title = title;
            this.startMs = startMs;
            this.endMs = endMs;
            this.typeName = typeName;
        }
    }

    public interface Listener {
        void onUpdated();
    }

    private static final String URL = "https://graphql.kinopoisk.ru/graphql/?operationName=ChannelList";
    private static final String PREFS = "epg";
    private static final String KEY_DATA = "data";
    private static final long REFRESH_MS = 10 * 60 * 1000L;

    private static final Object LOCK = new Object();
    private static Map<String, List<Program>> byChannel = new HashMap<>();
    private static boolean cacheLoaded = false;
    private static boolean loading = false;
    private static long lastFetchMs = 0;

    public static void ensureFresh(Context ctx, Listener listener) {
        final Context app = ctx.getApplicationContext();
        final Handler main = new Handler(Looper.getMainLooper());
        synchronized (LOCK) {
            if (loading) return;
            loading = true;
        }
        new Thread(() -> {
            boolean updated = false;
            try {
                if (!cacheLoaded) {
                    loadCache(app);
                    cacheLoaded = true;
                    updated = true;
                    if (listener != null && updated) {
                        main.post(listener::onUpdated);
                    }
                }
                long now = System.currentTimeMillis();
                if (now - lastFetchMs > REFRESH_MS) {
                    fetch(app);
                    if (listener != null) {
                        main.post(listener::onUpdated);
                    }
                }
            } catch (Exception e) {
                Log.w("Epg", "update failed: " + e);
            } finally {
                synchronized (LOCK) {
                    loading = false;
                }
            }
        }, "epg-load").start();
    }

    public static Program current(String channelId) {
        long now = System.currentTimeMillis();
        List<Program> list;
        synchronized (LOCK) {
            list = byChannel.get(channelId);
        }
        if (list == null) return null;
        Program best = null;
        for (Program p : list) {
            if (p.startMs <= now && now < p.endMs) {
                if (best == null || p.startMs > best.startMs) best = p;
            }
        }
        return best;
    }

    public static String remaining(Program p) {
        long diff = p.endMs - System.currentTimeMillis();
        if (diff <= 0) return "";
        long mins = (diff + 59999) / 60000;
        if (mins < 1) mins = 1;
        if (mins < 60) return "ещё " + mins + " мин";
        long h = mins / 60;
        long m = mins % 60;
        return m == 0 ? ("ещё " + h + " ч") : ("ещё " + h + " ч " + m + " мин");
    }

    private static void loadCache(Context ctx) {
        try {
            SharedPreferences prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            String data = prefs.getString(KEY_DATA, null);
            if (data == null || data.isEmpty()) return;
            JSONObject root = new JSONObject(data);
            lastFetchMs = root.optLong("ts", 0);
            Map<String, List<Program>> map = parseChannels(root.optJSONObject("channels"));
            if (map != null) {
                synchronized (LOCK) {
                    byChannel = map;
                }
            }
        } catch (Exception e) {
            Log.w("Epg", "cache load failed: " + e);
        }
    }

    private static void fetch(Context ctx) throws Exception {
        String body;
        try (InputStream in = ctx.getAssets().open("epg_request.json")) {
            byte[] buf = new byte[in.available()];
            int off = 0;
            while (off < buf.length) {
                int n = in.read(buf, off, buf.length - off);
                if (n < 0) break;
                off += n;
            }
            String reqText = new String(buf, 0, off, StandardCharsets.UTF_8);
            JSONObject req = new JSONObject(reqText);
            JSONObject vars = req.getJSONObject("variables");
            vars.put("limit", 300);
            vars.put("offset", 0);
            vars.put("categoryIds", new JSONArray());
            vars.put("withPrograms", true);
            body = req.toString();
        }

        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(URL).openConnection();
            conn.setConnectTimeout(10000);
            conn.setReadTimeout(20000);
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            conn.setRequestProperty("Accept", "*/*");
            conn.setRequestProperty("service-id", "25");
            conn.setRequestProperty("Referer", "https://hd.kinopoisk.ru/");
            conn.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 9; TV)");
            byte[] out = body.getBytes(StandardCharsets.UTF_8);
            conn.setFixedLengthStreamingMode(out.length);
            try (OutputStream os = conn.getOutputStream()) {
                os.write(out);
            }
            int code = conn.getResponseCode();
            if (code != 200) throw new IllegalStateException("HTTP " + code);
            StringBuilder sb = new StringBuilder();
            try (BufferedReader br = new BufferedReader(
                    new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null) sb.append(line);
            }
            JSONObject resp = new JSONObject(sb.toString());
            JSONObject tv = resp.getJSONObject("data").getJSONObject("tvChannels");
            JSONArray items = tv.getJSONArray("items");
            Map<String, List<Program>> map = new HashMap<>();
            for (int i = 0; i < items.length(); i++) {
                JSONObject ch = items.getJSONObject(i).getJSONObject("tvChannel");
                String id = ch.optString("contentId", "");
                if (id.isEmpty()) continue;
                JSONArray progs = ch.optJSONArray("tvPrograms");
                if (progs == null || progs.length() == 0) continue;
                List<Program> list = new ArrayList<>();
                for (int j = 0; j < progs.length(); j++) {
                    JSONObject p = progs.getJSONObject(j);
                    long s = parseTime(p.optString("startTime", ""));
                    long e = parseTime(p.optString("endTime", ""));
                    if (s <= 0 || e <= s) continue;
                    list.add(new Program(p.optString("title", ""), s, e,
                            p.isNull("typeName") ? null : p.optString("typeName", null)));
                }
                if (!list.isEmpty()) map.put(id, list);
            }
            long now = System.currentTimeMillis();
            synchronized (LOCK) {
                byChannel = map;
                lastFetchMs = now;
            }
            saveCache(ctx, map, now);
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private static long parseTime(String s) {
        if (s == null || s.isEmpty()) return 0;
        try {
            SimpleDateFormat f = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US);
            f.setTimeZone(TimeZone.getTimeZone("UTC"));
            Date d = f.parse(s);
            return d == null ? 0 : d.getTime();
        } catch (Exception e) {
            return 0;
        }
    }

    private static Map<String, List<Program>> parseChannels(JSONObject channels) {
        if (channels == null) return null;
        try {
            Map<String, List<Program>> map = new HashMap<>();
            java.util.Iterator<String> it = channels.keys();
            while (it.hasNext()) {
                String id = it.next();
                JSONArray arr = channels.getJSONArray(id);
                List<Program> list = new ArrayList<>();
                for (int j = 0; j < arr.length(); j++) {
                    JSONArray a = arr.getJSONArray(j);
                    list.add(new Program(a.optString(0, ""), a.optLong(1, 0),
                            a.optLong(2, 0), a.isNull(3) ? null : a.optString(3, null)));
                }
                if (!list.isEmpty()) map.put(id, list);
            }
            return map;
        } catch (Exception e) {
            return null;
        }
    }

    private static void saveCache(Context ctx, Map<String, List<Program>> map, long ts) {
        try {
            JSONObject channels = new JSONObject();
            for (Map.Entry<String, List<Program>> ent : map.entrySet()) {
                JSONArray arr = new JSONArray();
                for (Program p : ent.getValue()) {
                    JSONArray a = new JSONArray();
                    a.put(p.title);
                    a.put(p.startMs);
                    a.put(p.endMs);
                    a.put(p.typeName == null ? JSONObject.NULL : p.typeName);
                    arr.put(a);
                }
                channels.put(ent.getKey(), arr);
            }
            JSONObject root = new JSONObject();
            root.put("ts", ts);
            root.put("channels", channels);
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .edit().putString(KEY_DATA, root.toString()).apply();
        } catch (Exception e) {
            Log.w("Epg", "cache save failed: " + e);
        }
    }
}
