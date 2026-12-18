package ru.home.tv;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.util.ArrayList;
import java.util.List;

public class Catalog {
    public static class Category {
        public final int id;
        public final String title;

        public Category(int id, String title) {
            this.id = id;
            this.title = title;
        }
    }

    public final List<Category> categories = new ArrayList<>();
    public final List<Channel> channels = new ArrayList<>();

    public static Catalog load(Context ctx) throws Exception {
        StringBuilder sb = new StringBuilder();
        try (BufferedReader br = new BufferedReader(
                new InputStreamReader(ctx.getAssets().open("catalog.json"), "UTF-8"))) {
            String line;
            while ((line = br.readLine()) != null) sb.append(line);
        }
        JSONObject root = new JSONObject(sb.toString());
        Catalog c = new Catalog();

        JSONArray cats = root.getJSONArray("categories");
        for (int i = 0; i < cats.length(); i++) {
            JSONObject o = cats.getJSONObject(i);
            c.categories.add(new Category(o.getInt("id"), o.getString("title")));
        }

        JSONArray chs = root.getJSONArray("channels");
        for (int i = 0; i < chs.length(); i++) {
            JSONObject o = chs.getJSONObject(i);
            JSONArray cj = o.getJSONArray("categories");
            List<Integer> ids = new ArrayList<>();
            for (int j = 0; j < cj.length(); j++) ids.add(cj.getInt(j));
            c.channels.add(new Channel(o.getString("id"), o.getString("title"), ids));
        }
        return c;
    }
}
