package ru.home.tv;

import java.util.ArrayList;
import java.util.List;

public class Channel {
    public final String id;
    public final String title;
    public final String searchTitle;
    public final List<Integer> categories;

    public Channel(String id, String title, List<Integer> categories) {
        this.id = id;
        this.title = title;
        this.searchTitle = normalize(title);
        this.categories = categories;
    }

    public static String normalize(String s) {
        if (s == null) return "";
        return s.toLowerCase().replace('ё', 'е').trim();
    }
}
