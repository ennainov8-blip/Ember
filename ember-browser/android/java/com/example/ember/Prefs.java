package com.example.ember;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.Uri;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/** Pengaturan, pintasan beranda, dan sesi tab. */
final class Prefs {
    static final String[] ENGINE_NAMES = {"Google", "DuckDuckGo", "Bing", "Ecosia"};
    private static final String[] ENGINE_URLS = {
            "https://www.google.com/search?q=",
            "https://duckduckgo.com/?q=",
            "https://www.bing.com/search?q=",
            "https://www.ecosia.org/search?q="
    };

    static final class Shortcut {
        String name;
        String url;

        Shortcut(String name, String url) {
            this.name = name;
            this.url = url;
        }
    }

    private final SharedPreferences store;

    Prefs(Context context) {
        store = context.getSharedPreferences("ember", Context.MODE_PRIVATE);
    }

    /** 0 ikuti sistem, 1 terang, 2 gelap. */
    int theme() {
        return store.getInt("theme", 0);
    }

    void theme(int value) {
        store.edit().putInt("theme", value).apply();
    }

    int engine() {
        return Math.min(store.getInt("engine", 0), ENGINE_NAMES.length - 1);
    }

    void engine(int value) {
        store.edit().putInt("engine", value).apply();
    }

    String engineName() {
        return ENGINE_NAMES[engine()];
    }

    String searchUrl(String query) {
        return ENGINE_URLS[engine()] + Uri.encode(query);
    }

    boolean restore() {
        return store.getBoolean("restore", true);
    }

    void restore(boolean value) {
        store.edit().putBoolean("restore", value).apply();
    }

    /** Jumlah tab latar yang WebView-nya tetap hidup. */
    int awake() {
        return store.getInt("awake", 2);
    }

    void awake(int value) {
        store.edit().putInt("awake", value).apply();
    }

    List<Shortcut> shortcuts() {
        List<Shortcut> list = new ArrayList<>();
        String saved = store.getString("shortcuts", null);
        if (saved == null) {
            list.add(new Shortcut("Google", "https://www.google.com/"));
            list.add(new Shortcut("YouTube", "https://m.youtube.com/"));
            list.add(new Shortcut("Wikipedia", "https://id.wikipedia.org/"));
            list.add(new Shortcut("GitHub", "https://github.com/"));
            return list;
        }
        try {
            JSONArray array = new JSONArray(saved);
            for (int i = 0; i < array.length(); i++) {
                JSONObject item = array.getJSONObject(i);
                list.add(new Shortcut(item.getString("name"), item.getString("url")));
            }
        } catch (Exception ignored) {
        }
        return list;
    }

    void shortcuts(List<Shortcut> list) {
        JSONArray array = new JSONArray();
        try {
            for (Shortcut item : list) {
                array.put(new JSONObject().put("name", item.name).put("url", item.url));
            }
        } catch (Exception ignored) {
        }
        store.edit().putString("shortcuts", array.toString()).apply();
    }

    void saveSession(List<Tab> tabs, int active) {
        JSONArray array = new JSONArray();
        int index = 0;
        try {
            for (int i = 0; i < tabs.size(); i++) {
                Tab tab = tabs.get(i);
                if (tab.home || !Ui.isWeb(tab.url)) continue;
                if (i <= active) index = array.length();
                array.put(new JSONObject().put("url", tab.url).put("title", tab.title)
                        .put("used", tab.lastUsed).put("desktop", tab.desktop));
            }
            JSONObject session = new JSONObject().put("tabs", array).put("active", index)
                    .put("home", active >= 0 && active < tabs.size() && tabs.get(active).home);
            store.edit().putString("session", session.toString()).apply();
        } catch (Exception ignored) {
        }
    }

    /** Isi {@code into} dengan tab sesi lalu; mengembalikan indeks tab aktif, atau -1. */
    int loadSession(List<Tab> into) {
        if (!restore()) return -1;
        try {
            JSONObject session = new JSONObject(store.getString("session", "{}"));
            JSONArray array = session.optJSONArray("tabs");
            if (array == null) return -1;
            for (int i = 0; i < array.length(); i++) {
                JSONObject item = array.getJSONObject(i);
                Tab tab = new Tab();
                tab.home = false;
                tab.url = item.getString("url");
                tab.title = item.optString("title");
                tab.lastUsed = item.optLong("used");
                tab.desktop = item.optBoolean("desktop");
                into.add(tab);
            }
            if (into.isEmpty()) return -1;
            if (session.optBoolean("home")) {
                into.add(new Tab());
                return into.size() - 1;
            }
            return Math.min(session.optInt("active"), into.size() - 1);
        } catch (Exception ignored) {
            return into.isEmpty() ? -1 : 0;
        }
    }
}
