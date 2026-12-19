package ru.home.tv;

import android.content.Context;
import android.content.res.AssetManager;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.util.LruCache;
import android.view.KeyEvent;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.RecyclerView;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class ChannelAdapter extends RecyclerView.Adapter<ChannelAdapter.Holder> {

    public interface Listener {
        void onOpen(Channel ch);
        void onToggleFavorite(Channel ch);
        void onUpFromFirstRow();
    }

    private static final ExecutorService EXECUTOR = Executors.newFixedThreadPool(2);
    private static LruCache<String, Bitmap> sCache;

    private final AssetManager assets;
    private final Set<String> favorites;
    private final Listener listener;
    private final List<Channel> items = new ArrayList<>();
    private RecyclerView recyclerView;

    public ChannelAdapter(Context ctx, Set<String> favorites, Listener listener) {
        this.assets = ctx.getAssets();
        this.favorites = favorites;
        this.listener = listener;
        getCache();
    }

    private static synchronized LruCache<String, Bitmap> getCache() {
        if (sCache == null) {
            int maxSize = 12 * 1024 * 1024;
            sCache = new LruCache<String, Bitmap>(maxSize) {
                @Override
                protected int sizeOf(String key, Bitmap value) {
                    return value.getByteCount();
                }
            };
        }
        return sCache;
    }

    public void setItems(List<Channel> list) {
        items.clear();
        items.addAll(list);
        notifyDataSetChanged();
    }

    public void refreshPrograms() {
        if (recyclerView == null) return;
        for (int i = 0; i < recyclerView.getChildCount(); i++) {
            View child = recyclerView.getChildAt(i);
            int pos = recyclerView.getChildAdapterPosition(child);
            if (pos >= 0 && pos < items.size()) {
                bindProgram(child, items.get(pos));
            }
        }
    }

    private void bindProgram(View v, Channel ch) {
        TextView program = v.findViewById(R.id.program);
        TextView programTime = v.findViewById(R.id.programTime);
        android.widget.ProgressBar progress = v.findViewById(R.id.progress);
        Epg.Program p = Epg.current(ch.id);
        if (p == null || p.title == null || p.title.trim().isEmpty()) {
            program.setVisibility(View.GONE);
            programTime.setVisibility(View.GONE);
            progress.setVisibility(View.GONE);
            return;
        }
        program.setVisibility(View.VISIBLE);
        program.setText(p.title.trim());
        String rem = Epg.remaining(p);
        if (rem.isEmpty()) {
            programTime.setVisibility(View.GONE);
        } else {
            programTime.setVisibility(View.VISIBLE);
            programTime.setText(rem);
        }
        long now = System.currentTimeMillis();
        float frac = (now - p.startMs) / (float) Math.max(1L, p.endMs - p.startMs);
        if (frac < 0f) frac = 0f;
        if (frac > 1f) frac = 1f;
        progress.setVisibility(View.VISIBLE);
        progress.setProgress(Math.round(frac * 1000f));
    }

    public void refreshStars() {
        if (recyclerView == null) return;
        for (int i = 0; i < recyclerView.getChildCount(); i++) {
            View child = recyclerView.getChildAt(i);
            int pos = recyclerView.getChildAdapterPosition(child);
            if (pos >= 0 && pos < items.size()) {
                TextView star = child.findViewById(R.id.star);
                star.setVisibility(favorites.contains(items.get(pos).id) ? View.VISIBLE : View.GONE);
            }
        }
    }

    @Override
    public void onAttachedToRecyclerView(@NonNull RecyclerView rv) {
        super.onAttachedToRecyclerView(rv);
        recyclerView = rv;
    }

    @Override
    public void onDetachedFromRecyclerView(@NonNull RecyclerView rv) {
        super.onDetachedFromRecyclerView(rv);
        if (recyclerView == rv) recyclerView = null;
    }

    public int getItemCount() {
        return items.size();
    }

    @NonNull
    @Override
    public Holder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
        View v = LayoutInflater.from(parent.getContext())
                .inflate(R.layout.item_channel, parent, false);
        return new Holder(v);
    }

    @Override
    public void onBindViewHolder(@NonNull final Holder h, int position) {
        final Channel ch = items.get(position);
        h.title.setText(ch.title);
        bindProgram(h.itemView, ch);
        h.star.setVisibility(favorites.contains(ch.id) ? View.VISIBLE : View.GONE);
        h.logo.setTag(ch.id);

        Bitmap bmp = getCache().get(ch.id);
        if (bmp != null) {
            h.logo.setImageBitmap(bmp);
        } else {
            h.logo.setImageDrawable(null);
            EXECUTOR.execute(() -> {
                Bitmap b = loadLogo(ch.id);
                if (b != null) {
                    getCache().put(ch.id, b);
                    h.logo.post(() -> {
                        if (ch.id.equals(h.logo.getTag())) {
                            h.logo.setImageBitmap(b);
                        }
                    });
                }
            });
        }

        h.itemView.setOnClickListener(v -> listener.onOpen(ch));
        h.itemView.setOnLongClickListener(v -> {
            listener.onToggleFavorite(ch);
            return true;
        });
        h.itemView.setOnKeyListener((v, keyCode, event) -> {
            if (event.getAction() != KeyEvent.ACTION_DOWN) return false;
            if (keyCode == KeyEvent.KEYCODE_MENU
                    || keyCode == KeyEvent.KEYCODE_INFO
                    || keyCode == KeyEvent.KEYCODE_SETTINGS) {
                listener.onToggleFavorite(ch);
                return true;
            }
            if (keyCode == KeyEvent.KEYCODE_DPAD_UP) {
                int pos = h.getBindingAdapterPosition();
                if (pos >= 0 && pos < 4) {
                    listener.onUpFromFirstRow();
                    return true;
                }
            }
            return false;
        });
    }

    private Bitmap loadLogo(String id) {
        try (InputStream in = assets.open("logos/" + id + ".png")) {
            BitmapFactory.Options o = new BitmapFactory.Options();
            o.inPreferredConfig = Bitmap.Config.ARGB_8888;
            return BitmapFactory.decodeStream(in, null, o);
        } catch (Exception e) {
            return null;
        }
    }

    static class Holder extends RecyclerView.ViewHolder {
        final ImageView logo;
        final TextView title;
        final TextView star;

        Holder(View v) {
            super(v);
            logo = v.findViewById(R.id.logo);
            title = v.findViewById(R.id.title);
            star = v.findViewById(R.id.star);
        }
    }
}
