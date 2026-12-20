package ru.home.tv;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.res.ColorStateList;
import android.net.Uri;
import android.os.Bundle;
import android.provider.Browser;
import android.os.Handler;
import android.os.Looper;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.recyclerview.widget.GridLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * ТВ — список каналов Кинопоиска для управления пультом.
 *
 * Канал открывается в Chrome по ссылке
 * https://hd.kinopoisk.ru/channels?openedChannelId=<id>.
 * Категории, поиск и избранное — внутри приложения.
 */
public class MainActivity extends Activity {

    private static final int CAT_SEARCH = -3;
    private static final int CAT_ALL = -1;
    private static final int CAT_FAV = -2;

    private static final String URL_BASE =
            "https://hd.kinopoisk.ru/channels?openedChannelId=";
    private static final String PREFS = "tv";
    private static final String FAV_KEY = "favorites";
    private static final String HINT_PREFS = "app";
    private static final String HINT_KEY = "hint_shown";

    private Catalog catalog;
    private SharedPreferences prefs;
    private final Set<String> favorites = new HashSet<>();
    private int activeCategory = CAT_ALL;
    private final List<Chip> chips = new ArrayList<>();

    private LinearLayout mainRoot;
    private LinearLayout chipsContainer;
    private HorizontalScrollView chipsScroll;
    private RecyclerView grid;
    private GridLayoutManager gridLayoutManager;
    private ChannelAdapter adapter;
    private TextView emptyView;
    private TextView hintBar;

    private LinearLayout searchPanel;
    private LinearLayout keyboardArea;
    private TextView searchQueryText;
    private TextView searchCount;
    private RecyclerView searchGrid;
    private GridLayoutManager searchLayoutManager;
    private ChannelAdapter searchAdapter;
    private TextView searchEmpty;
    private View firstKeyView;
    private View lastKeyView;
    private boolean searchMode = false;
    private String searchQuery = "";
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable epgTick = new Runnable() {
        @Override
        public void run() {
            refreshPrograms();
            Epg.ensureFresh(MainActivity.this, () -> runOnUiThread(MainActivity.this::refreshPrograms));
            handler.postDelayed(this, 30000);
        }
    };

    private static class Chip {
        final int code;
        final TextView view;

        Chip(int code, TextView view) {
            this.code = code;
            this.view = view;
        }
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        hideSystemUi();
        setContentView(R.layout.activity_main);

        mainRoot = findViewById(R.id.mainRoot);
        chipsContainer = findViewById(R.id.chipsContainer);
        chipsScroll = findViewById(R.id.chipsScroll);
        grid = findViewById(R.id.grid);
        emptyView = findViewById(R.id.emptyView);
        hintBar = findViewById(R.id.hintBar);

        searchPanel = findViewById(R.id.searchPanel);
        keyboardArea = findViewById(R.id.keyboardArea);
        searchQueryText = findViewById(R.id.searchQueryText);
        searchCount = findViewById(R.id.searchCount);
        searchGrid = findViewById(R.id.searchGrid);
        searchEmpty = findViewById(R.id.searchEmpty);

        prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
        favorites.addAll(prefs.getStringSet(FAV_KEY, new HashSet<>()));

        try {
            catalog = Catalog.load(this);
        } catch (Exception e) {
            Toast.makeText(this, "Не удалось загрузить список каналов", Toast.LENGTH_LONG).show();
            finish();
            return;
        }

        gridLayoutManager = new GridLayoutManager(this, 4);
        grid.setLayoutManager(gridLayoutManager);
        grid.setHasFixedSize(true);
        grid.setItemAnimator(null);
        adapter = new ChannelAdapter(this, favorites, new ChannelAdapter.Listener() {
            @Override
            public void onOpen(Channel ch) {
                openChannel(ch);
            }

            @Override
            public void onToggleFavorite(Channel ch) {
                toggleFavorite(ch);
            }

            @Override
            public void onUpFromFirstRow() {
                focusActiveChip();
            }
        });
        grid.setAdapter(adapter);

        searchLayoutManager = new GridLayoutManager(this, 4);
        searchGrid.setLayoutManager(searchLayoutManager);
        searchGrid.setHasFixedSize(true);
        searchGrid.setItemAnimator(null);
        searchAdapter = new ChannelAdapter(this, favorites, new ChannelAdapter.Listener() {
            @Override
            public void onOpen(Channel ch) {
                openChannel(ch);
            }

            @Override
            public void onToggleFavorite(Channel ch) {
                toggleFavorite(ch);
            }

            @Override
            public void onUpFromFirstRow() {
                focusKeyboard();
            }
        });
        searchGrid.setAdapter(searchAdapter);

        buildChips();
        buildKeyboard();
        selectCategory(CAT_FAV, false);
        Epg.ensureFresh(this, () -> runOnUiThread(this::refreshPrograms));
        handler.postDelayed(epgTick, 30000);

        SharedPreferences p = getSharedPreferences(HINT_PREFS, 0);
        if (!p.getBoolean(HINT_KEY, false)) {
            p.edit().putBoolean(HINT_KEY, true).apply();
            Toast.makeText(this,
                    "Стрелки — выбор, OK — смотреть, Меню (или удержание OK) — в избранное",
                    Toast.LENGTH_LONG).show();
        }
    }

    private void refreshPrograms() {
        if (adapter != null) adapter.refreshPrograms();
        if (searchAdapter != null) searchAdapter.refreshPrograms();
    }

    @Override
    protected void onDestroy() {
        handler.removeCallbacks(epgTick);
        super.onDestroy();
    }

    private boolean initialFocusDone = false;

    // ---------- Категории и список каналов ----------

    private void buildChips() {
        chips.clear();
        chipsContainer.removeAllViews();
        addChip("Поиск", CAT_SEARCH);
        addChip("Все каналы", CAT_ALL);
        addChip("★ Избранное", CAT_FAV);
        for (Catalog.Category c : catalog.categories) {
            addChip(c.title, c.id);
        }
    }

    private void addChip(String title, final int code) {
        final TextView tv = new TextView(this);
        tv.setText(title);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17);
        tv.setSingleLine(true);
        ColorStateList colors = getResources().getColorStateList(R.color.chip_text);
        tv.setTextColor(colors);
        tv.setBackgroundResource(R.drawable.bg_chip);
        tv.setFocusable(true);
        tv.setFocusableInTouchMode(true);
        tv.setClickable(true);
        int pxH = dp(18);
        int pxV = dp(8);
        tv.setPadding(pxH, pxV, pxH, pxV);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(dp(4), 0, dp(4), dp(4));
        tv.setLayoutParams(lp);
        tv.setOnClickListener(v -> onChipClicked(code));
        tv.setOnKeyListener((v, keyCode, event) -> {
            if (event.getAction() == KeyEvent.ACTION_DOWN
                    && keyCode == KeyEvent.KEYCODE_DPAD_DOWN) {
                focusFirstCard();
                return true;
            }
            return false;
        });
        tv.setOnFocusChangeListener((v, hasFocus) -> {
            if (hasFocus) {
                chipsScroll.post(() -> {
                    int x = Math.max(0, tv.getLeft() - dp(120));
                    chipsScroll.smoothScrollTo(x, 0);
                });
            }
        });
        chips.add(new Chip(code, tv));
        chipsContainer.addView(tv);
    }

    private void onChipClicked(int code) {
        if (code == CAT_SEARCH) {
            openSearch();
            return;
        }
        selectCategory(code, true);
    }

    private void selectCategory(int code, boolean focusGrid) {
        activeCategory = code;
        for (Chip c : chips) {
            c.view.setSelected(c.code == activeCategory);
        }
        refreshMainList();
        if (focusGrid) focusFirstCard();
    }

    private List<Channel> channelsFor(int code) {
        List<Channel> res = new ArrayList<>();
        if (code == CAT_ALL) {
            res.addAll(catalog.channels);
        } else if (code == CAT_FAV) {
            for (Channel ch : catalog.channels) {
                if (favorites.contains(ch.id)) res.add(ch);
            }
        } else {
            for (Channel ch : catalog.channels) {
                if (ch.categories.contains(code)) res.add(ch);
            }
        }
        return res;
    }

    private void refreshMainList() {
        List<Channel> list = channelsFor(activeCategory);
        adapter.setItems(list);
        boolean empty = list.isEmpty();
        emptyView.setVisibility(empty ? View.VISIBLE : View.GONE);
        if (empty) {
            if (activeCategory == CAT_FAV) {
                emptyView.setText("В избранном пока нет каналов.\nНажмите «Меню» на канале или удерживайте OK, чтобы добавить его сюда.");
            } else {
                emptyView.setText("В этой категории нет каналов");
            }
        }
        hintBar.setText("OK — смотреть   ·   Меню / долгое OK — в избранное   ·   Вверх — категории и поиск");
    }

    private void focusFirstCard() {
        grid.post(() -> {
            if (adapter.getItemCount() == 0) return;
            View v = gridLayoutManager.findViewByPosition(0);
            if (v != null) {
                v.requestFocus();
            } else {
                gridLayoutManager.scrollToPosition(0);
                grid.post(() -> {
                    View v2 = gridLayoutManager.findViewByPosition(0);
                    if (v2 != null) v2.requestFocus();
                });
            }
        });
    }

    private void focusActiveChip() {
        for (Chip c : chips) {
            if (c.code == activeCategory) {
                c.view.requestFocus();
                return;
            }
        }
    }

    // ---------- Действия с каналом ----------

    private static final String[] BROWSER_PACKAGES = {
            "com.android.chrome",
            "com.chrome.beta",
            "com.chrome.dev",
            "com.chrome.canary",
            "com.microsoft.emmx",
            "com.brave.browser",
            "com.brave.browser_beta",
            "com.vivaldi.browser",
            "com.opera.browser",
            "com.yandex.browser",
            "com.yandex.browser.tv",
            "org.mozilla.firefox"
    };

    private boolean warnedA11y = false;

    private void openChannel(Channel ch) {
        MouseService.arm();
        if (!MouseService.isEnabledInSettings(this)) {
            warnedA11y = true;
            Toast.makeText(this,
                    "Звук не включится сам: включите «ТВ» в Настройки → Специальные возможности",
                    Toast.LENGTH_LONG).show();
        }
        Uri uri = Uri.parse(URL_BASE + ch.id);
        Intent base = new Intent(Intent.ACTION_VIEW, uri);
        base.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        // Чтобы Chrome открывал новые каналы в одной и той же своей вкладке,
        // а не плодил вкладку на каждый канал.
        base.putExtra(Browser.EXTRA_APPLICATION_ID, getPackageName());
        for (String pkg : BROWSER_PACKAGES) {
            Intent i = new Intent(base);
            i.setPackage(pkg);
            try {
                startActivity(i);
                return;
            } catch (Exception ignored) {
            }
        }
        try {
            startActivity(base);
        } catch (Exception e) {
            Toast.makeText(this, "Не найден браузер", Toast.LENGTH_LONG).show();
        }
    }

    private void toggleFavorite(Channel ch) {
        boolean added;
        if (favorites.contains(ch.id)) {
            favorites.remove(ch.id);
            added = false;
        } else {
            favorites.add(ch.id);
            added = true;
        }
        prefs.edit().putStringSet(FAV_KEY, new HashSet<>(favorites)).apply();
        Toast.makeText(this,
                added ? ("★ " + ch.title + " — в избранном")
                      : (ch.title + " — убран из избранного"),
                Toast.LENGTH_SHORT).show();

        if (activeCategory == CAT_FAV) {
            refreshMainList();
            if (adapter.getItemCount() > 0) focusFirstCard();
            else focusActiveChip();
        } else {
            adapter.refreshStars();
        }
        searchAdapter.refreshStars();
    }

    // ---------- Поиск ----------

    private void buildKeyboard() {
        keyboardArea.removeAllViews();
        final String letters = "АБВГДЕЖЗИЙКЛМНОПРСТУФХЦЧШЩЪЫЬЭЮЯЁ";
        firstKeyView = null;
        lastKeyView = null;
        int idx = 0;
        for (int r = 0; r < 3; r++) {
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setLayoutParams(new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT));
            for (int c = 0; c < 11; c++) {
                final char ch = letters.charAt(idx++);
                TextView key = makeKey(String.valueOf(ch));
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, dp(46), 1f);
                lp.setMargins(dp(2), dp(2), dp(2), dp(2));
                key.setLayoutParams(lp);
                if (firstKeyView == null) firstKeyView = key;
                key.setOnClickListener(v -> {
                    searchQuery += ch;
                    updateSearch();
                });
                row.addView(key);
            }
            keyboardArea.addView(row);
        }

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));
        addKeyButton(row, "Стереть", 3f, v -> backspaceSearch());
        addKeyButton(row, "Очистить", 3f, v -> {
            searchQuery = "";
            updateSearch();
        });
        addKeyButton(row, "К результатам", 5f, v -> focusSearchResults());
        keyboardArea.addView(row);
    }

    private TextView makeKey(String label) {
        TextView tv = new TextView(this);
        tv.setText(label);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18);
        tv.setGravity(Gravity.CENTER);
        tv.setTextColor(getResources().getColorStateList(R.color.key_text));
        tv.setBackgroundResource(R.drawable.bg_key);
        tv.setFocusable(true);
        tv.setFocusableInTouchMode(true);
        tv.setClickable(true);
        tv.setSingleLine(true);
        tv.setOnFocusChangeListener((v, hasFocus) -> {
            if (hasFocus) lastKeyView = v;
        });
        return tv;
    }

    private void addKeyButton(LinearLayout row, String label, float weight,
                              View.OnClickListener click) {
        TextView tv = makeKey(label);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, dp(44), weight);
        lp.setMargins(dp(2), dp(2), dp(2), dp(4));
        tv.setLayoutParams(lp);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        tv.setOnClickListener(click);
        tv.setOnKeyListener((v, keyCode, event) -> {
            if (event.getAction() == KeyEvent.ACTION_DOWN
                    && keyCode == KeyEvent.KEYCODE_DPAD_DOWN) {
                focusSearchResults();
                return true;
            }
            return false;
        });
        row.addView(tv);
    }

    private void openSearch() {
        searchMode = true;
        searchQuery = "";
        updateSearch();
        mainRoot.setVisibility(View.GONE);
        searchPanel.setVisibility(View.VISIBLE);
        if (firstKeyView != null) firstKeyView.requestFocus();
    }

    private void closeSearch() {
        searchMode = false;
        searchPanel.setVisibility(View.GONE);
        mainRoot.setVisibility(View.VISIBLE);
        focusActiveChip();
    }

    private void updateSearch() {
        searchQueryText.setText(searchQuery.isEmpty() ? "…" : searchQuery);
        String q = Channel.normalize(searchQuery);
        List<Channel> res = new ArrayList<>();
        for (Channel ch : catalog.channels) {
            if (q.isEmpty() || ch.searchTitle.contains(q)) res.add(ch);
        }
        searchAdapter.setItems(res);
        searchCount.setText("Найдено каналов: " + res.size());
        searchEmpty.setVisibility(res.isEmpty() ? View.VISIBLE : View.GONE);
    }

    private void backspaceSearch() {
        if (!searchQuery.isEmpty()) {
            searchQuery = searchQuery.substring(0, searchQuery.length() - 1);
            updateSearch();
        }
    }

    private void focusSearchResults() {
        if (searchAdapter.getItemCount() == 0) return;
        searchGrid.post(() -> {
            View v = searchLayoutManager.findViewByPosition(0);
            if (v != null) {
                v.requestFocus();
            } else {
                searchLayoutManager.scrollToPosition(0);
                searchGrid.post(() -> {
                    View v2 = searchLayoutManager.findViewByPosition(0);
                    if (v2 != null) v2.requestFocus();
                });
            }
        });
    }

    private void focusKeyboard() {
        View v = lastKeyView != null ? lastKeyView : firstKeyView;
        if (v != null) v.requestFocus();
    }

    // ---------- Клавиши и системный UI ----------

    private void handleBack() {
        if (searchMode) {
            if (!searchQuery.isEmpty()) {
                backspaceSearch();
            } else {
                closeSearch();
            }
        } else {
            finish();
        }
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (keyCode == KeyEvent.KEYCODE_BACK) {
            handleBack();
            return true;
        }
        if (keyCode == KeyEvent.KEYCODE_MENU && !searchMode) {
            openSearch();
            return true;
        }
        return super.onKeyDown(keyCode, event);
    }

    @Override
    public void onBackPressed() {
        handleBack();
    }

    private void hideSystemUi() {
        getWindow().getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                        | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) {
            hideSystemUi();
            if (!initialFocusDone) {
                initialFocusDone = true;
                chipsContainer.post(this::focusActiveChip);
            }
        }
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }
}
