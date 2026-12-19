package ru.home.tv;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.graphics.Color;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.drawable.GradientDrawable;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.widget.TextView;
import android.widget.Toast;

/**
 * Курсор для браузера, управляемый пультом (D-pad), и автозапуск плеера.
 * При открытии канала из ТВ сам включает звук и полноэкранный режим;
 * курсор показывается только на первом запуске браузера или по кнопке Меню.
 */
public class MouseService extends AccessibilityService {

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

    private static MouseService instance;
    private static boolean wantMouse = false;

    private WindowManager wm;
    private TextView cursor;
    private WindowManager.LayoutParams lp;
    private boolean mouseOn = false;
    private String fgPackage = "";
    private String fgClass = "";
    private int screenW, screenH, size;
    private final Handler handler = new Handler(Looper.getMainLooper());

    private boolean autoUnmuteRunning = false;
    private boolean unmutedDone = false;
    private boolean fullscreenDone = false;
    private int fullscreenAttempts = 0;
    private long autoDeadline = 0;
    private long unmutedAt = 0;
    private long lastCenterTap = 0;
    private long lastActionTime = 0;
    private boolean playbackArmed = false;
    private boolean playbackActive = false;
    private AudioManager audioManager;
    private AudioFocusRequest focusRequest;
    private boolean holdingFocus = false;
    private final AudioManager.OnAudioFocusChangeListener focusListener = change -> {};

    public static void arm() {
        wantMouse = true;
        if (instance != null) {
            instance.playbackArmed = true;
            instance.playbackActive = false;
            instance.scheduleUnmute(2000);
        }
    }

    public static boolean isEnabledInSettings(android.content.Context ctx) {
        try {
            String s = android.provider.Settings.Secure.getString(
                    ctx.getContentResolver(),
                    android.provider.Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
            return s != null && s.contains(ctx.getPackageName() + "/");
        } catch (Exception e) {
            return false;
        }
    }

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        instance = this;
        wm = (WindowManager) getSystemService(WINDOW_SERVICE);
        audioManager = (AudioManager) getSystemService(AUDIO_SERVICE);
        screenW = getResources().getDisplayMetrics().widthPixels;
        screenH = getResources().getDisplayMetrics().heightPixels;
        size = dp(36);
        cursor = new TextView(this);
        GradientDrawable gd = new GradientDrawable();
        gd.setShape(GradientDrawable.OVAL);
        gd.setColor(0xAAFF7A00);
        gd.setStroke(dp(3), Color.WHITE);
        cursor.setBackground(gd);
        lp = new WindowManager.LayoutParams(
                size, size,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                        | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT);
        lp.gravity = Gravity.TOP | Gravity.START;
        if (wantMouse) enableMouse();
    }

    @Override
    public void onDestroy() {
        disableMouse(false);
        instance = null;
        super.onDestroy();
    }

    @Override
    public void onInterrupt() {
    }

    private boolean isBrowser(String pkg) {
        if (pkg == null) return false;
        for (String b : BROWSER_PACKAGES) {
            if (b.equals(pkg)) return true;
        }
        return false;
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        if (event == null || event.getEventType() != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return;
        CharSequence p = event.getPackageName();
        CharSequence c = event.getClassName();
        String pkg = p == null ? "" : p.toString();
        String cls = c == null ? "" : c.toString();
        if (isBrowser(pkg)) {
            fgPackage = pkg;
            fgClass = cls;
            if (cls.contains("FirstRunActivity") || cls.contains("FirstRun")) {
                wantMouse = true;
                enableMouse();
            } else if (cls.contains("ChromeTabbedActivity") || cls.contains("ChromeTabbed")) {
                if (playbackArmed) {
                    playbackActive = true;
                }
                if (wantMouse && !autoUnmuteRunning) {
                    scheduleUnmute(1800);
                }
            }
        } else if (pkg.equals(getPackageName()) && cls.contains("Activity")) {
            // вернулись в приложение ТВ — курсор и автозапуск больше не нужны
            if (playbackActive) pausePlayback();
            playbackArmed = false;
            autoUnmuteRunning = false;
            handler.removeCallbacks(unmuteRunnable);
            if (mouseOn) disableMouse(false);
            wantMouse = false;
        } else if (playbackActive && !pkg.isEmpty() && !pkg.equals("com.android.systemui")
                && cls.contains("Activity")) {
            // Ушли на домашний экран или в другое приложение — останавливаем вещание
            pausePlayback();
            playbackActive = false;
            playbackArmed = false;
            if (autoUnmuteRunning) finishUnmute();
            else wantMouse = false;
        }
    }

    @Override
    public boolean onKeyEvent(KeyEvent event) {
        int kc = event.getKeyCode();
        int act = event.getAction();
        if (mouseOn) {
            if (kc == KeyEvent.KEYCODE_BACK || kc == KeyEvent.KEYCODE_MENU) {
                if (act == KeyEvent.ACTION_DOWN) disableMouse(true);
                return true;
            }
            if (kc == KeyEvent.KEYCODE_DPAD_UP
                    || kc == KeyEvent.KEYCODE_DPAD_DOWN
                    || kc == KeyEvent.KEYCODE_DPAD_LEFT
                    || kc == KeyEvent.KEYCODE_DPAD_RIGHT) {
                if (act == KeyEvent.ACTION_DOWN) {
                    int step = Math.max(dp(40), screenW / 28);
                    int x = lp.x;
                    int y = lp.y;
                    if (kc == KeyEvent.KEYCODE_DPAD_LEFT) x -= step;
                    if (kc == KeyEvent.KEYCODE_DPAD_RIGHT) x += step;
                    if (kc == KeyEvent.KEYCODE_DPAD_UP) y -= step;
                    if (kc == KeyEvent.KEYCODE_DPAD_DOWN) y += step;
                    moveTo(x, y);
                }
                return true;
            }
            if (kc == KeyEvent.KEYCODE_DPAD_CENTER || kc == KeyEvent.KEYCODE_ENTER) {
                if (act == KeyEvent.ACTION_DOWN) click();
                return true;
            }
            if (kc == KeyEvent.KEYCODE_HOME) {
                disableMouse(false);
                wantMouse = false;
                return false;
            }
            return false;
        }
        if (isBrowser(fgPackage) && kc == KeyEvent.KEYCODE_MENU) {
            if (act == KeyEvent.ACTION_DOWN) {
                wantMouse = true;
                enableMouse();
            }
            return true;
        }
        return false;
    }

    private void enableMouse() {
        if (mouseOn || wm == null || cursor == null) return;
        lp.x = screenW / 2 - size / 2;
        lp.y = screenH / 2 - size / 2;
        try {
            wm.addView(cursor, lp);
            mouseOn = true;
            Toast.makeText(this,
                    "Курсор: стрелки — двигать, OK — клик, Назад — выключить",
                    Toast.LENGTH_LONG).show();
        } catch (Exception ignored) {
        }
    }

    private void disableMouse(boolean toast) {
        if (!mouseOn) return;
        try {
            wm.removeView(cursor);
        } catch (Exception ignored) {
        }
        mouseOn = false;
        if (toast) {
            Toast.makeText(this, "Курсор выключен. Кнопка Меню — включить снова",
                    Toast.LENGTH_SHORT).show();
        }
    }

    private void moveTo(int x, int y) {
        int minX = 0, minY = 0;
        int maxX = Math.max(0, screenW - size), maxY = Math.max(0, screenH - size);
        if (x < minX) x = minX;
        if (y < minY) y = minY;
        if (x > maxX) x = maxX;
        if (y > maxY) y = maxY;
        lp.x = x;
        lp.y = y;
        try {
            wm.updateViewLayout(cursor, lp);
        } catch (Exception ignored) {
        }
    }

    private void click() {
        dispatchTap(lp.x + size / 2f, lp.y + size / 2f);
    }

    private void dispatchTap(float cx, float cy) {
        Path path = new Path();
        path.moveTo(cx, cy);
        path.lineTo(cx + 1, cy);
        GestureDescription.StrokeDescription stroke =
                new GestureDescription.StrokeDescription(path, 0, 60);
        GestureDescription gesture = new GestureDescription.Builder()
                .addStroke(stroke)
                .build();
        dispatchGesture(gesture, null, handler);
    }

    // ---------- Автовключение звука и полного экрана в плеере ----------

    private void scheduleUnmute(long delay) {
        if (!wantMouse) return;
        unmutedDone = false;
        fullscreenDone = false;
        fullscreenAttempts = 0;
        autoUnmuteRunning = true;
        autoDeadline = SystemClock.uptimeMillis() + 90000L;
        unmutedAt = 0;
        lastCenterTap = 0;
        lastActionTime = 0;
        handler.removeCallbacks(unmuteRunnable);
        handler.postDelayed(unmuteRunnable, delay);
    }

    private final Runnable unmuteRunnable = new Runnable() {
        @Override
        public void run() {
            if (!autoUnmuteRunning) return;
            tryAutoUnmute();
        }
    };

    private void tryAutoUnmute() {
        if (!isBrowser(fgPackage) || !wantMouse || fgClass.contains("FirstRun")) {
            autoUnmuteRunning = false;
            return;
        }
        long now = SystemClock.uptimeMillis();
        if (now > autoDeadline) {
            finishUnmute();
            return;
        }
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (isFullscreen(root)) {
            fullscreenDone = true;
        }
        if (root != null) {
            if (!unmutedDone) {
                boolean unmuted = clickNodeByText(root, "включить звук");
                if (!unmuted && (findNodeByText(root, "выключить звук")
                        || findNodeByText(root, "отключить звук"))) {
                    unmuted = true;
                }
                if (unmuted) {
                    unmutedDone = true;
                    unmutedAt = now;
                    lastActionTime = now;
                    Log.d("TV_AUTO", "unmuted, fsAttempts=" + fullscreenAttempts);
                }
            }
            if (unmutedDone && !fullscreenDone) {
                if (findNodeByText(root, "выйти из полно")
                        || findNodeByText(root, "exit fullscreen")) {
                    fullscreenDone = true;
                } else if (now - lastActionTime >= 600) {
                    AccessibilityNodeInfo fs = findFullscreenButton(root);
                    if (fs != null) {
                        fullscreenAttempts++;
                        lastActionTime = now;
                        Rect dbg = new Rect();
                        fs.getBoundsInScreen(dbg);
                        Log.d("TV_AUTO", "fs button text=" + fs.getText() + " cd=" + fs.getContentDescription() + " bounds=" + dbg + " clickable=" + fs.isClickable());
                        tapNode(fs);
                        handler.postDelayed(unmuteRunnable, 1200);
                        return;
                    } else {
                        Log.d("TV_AUTO", "fs button null; controls=" + findNodeByText(root, "выключить звук") + " hasMute=" + findNodeByText(root, "включить звук") + " fsText=" + findNodeByText(root, "полноэкран"));
                    }
                }
            }
        }
        if (unmutedDone && fullscreenDone) {
            finishUnmute();
            return;
        }
        if (unmutedDone && now - unmutedAt > 8000) {
            finishUnmute();
            return;
        }
        if (fullscreenAttempts >= 4 && now - lastActionTime > 1200) {
            finishUnmute();
            return;
        }
        Log.d("TV_AUTO", "step root=" + (root != null) + " unmuted=" + unmutedDone + " full=" + fullscreenDone + " fsTry=" + fullscreenAttempts + " dtCenter=" + (now - lastCenterTap));
        // показываем элементы управления плеером тапом по центру, но не чаще раза в 2,5 с
        if (now - lastCenterTap >= 2500) {
            dispatchTap(screenW / 2f, screenH / 2f);
            lastCenterTap = now;
        }
        handler.postDelayed(unmuteRunnable, 700);
    }

    private boolean isFullscreen(AccessibilityNodeInfo root) {
        if (root == null) return false;
        try {
            CharSequence cls = root.getClassName();
            if (cls != null && cls.toString().contains("WebView")) {
                Rect r = new Rect();
                root.getBoundsInScreen(r);
                if (r.top <= 20) return true;
            }
            for (int i = 0; i < root.getChildCount(); i++) {
                AccessibilityNodeInfo ch = root.getChild(i);
                if (ch != null && isFullscreen(ch)) return true;
            }
        } catch (Exception ignored) {
        }
        return false;
    }

    private void tapNode(AccessibilityNodeInfo node) {
        try {
            AccessibilityNodeInfo target = node;
            if (!target.isClickable()) {
                AccessibilityNodeInfo p = node.getParent();
                for (int d = 0; d < 3 && p != null; d++) {
                    if (p.isClickable()) {
                        target = p;
                        break;
                    }
                    p = p.getParent();
                }
            }
            Rect r = new Rect();
            target.getBoundsInScreen(r);
            if (r.width() > 0 && r.height() > 0) {
                float tx = r.centerX();
                float ty = r.centerY();
                // у нижнего края кнопка может быть обрезана — жмём чуть выше
                if (r.bottom >= screenH - 4) ty = screenH - 36;
                if (r.right >= screenW - 4) tx = screenW - 36;
                dispatchTap(tx, ty);
            } else if (target.isClickable()) {
                target.performAction(AccessibilityNodeInfo.ACTION_CLICK);
            }
        } catch (Exception ignored) {
        }
    }

    private void pausePlayback() {
        try {
            if (audioManager == null) return;
            if (Build.VERSION.SDK_INT >= 26) {
                if (focusRequest == null) {
                    focusRequest = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                            .setAudioAttributes(new AudioAttributes.Builder()
                                    .setUsage(AudioAttributes.USAGE_MEDIA)
                                    .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                                    .build())
                            .setOnAudioFocusChangeListener(focusListener)
                            .build();
                }
                audioManager.requestAudioFocus(focusRequest);
            } else {
                audioManager.requestAudioFocus(focusListener, AudioManager.STREAM_MUSIC,
                        AudioManager.AUDIOFOCUS_GAIN);
            }
            holdingFocus = true;
            Log.d("TV_AUTO", "pausePlayback: audio focus requested");
        } catch (Exception e) {
            Log.d("TV_AUTO", "pausePlayback focus err: " + e);
        }
        try {
            long now = SystemClock.uptimeMillis();
            audioManager.dispatchMediaKeyEvent(new KeyEvent(now, now,
                    KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PAUSE, 0));
            audioManager.dispatchMediaKeyEvent(new KeyEvent(now, now,
                    KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_PAUSE, 0));
            Log.d("TV_AUTO", "pausePlayback: media pause sent");
        } catch (Exception e) {
            Log.d("TV_AUTO", "pausePlayback media key err: " + e);
        }
        handler.postDelayed(this::releaseFocus, 1200);
    }

    private void releaseFocus() {
        if (!holdingFocus || audioManager == null) return;
        try {
            if (Build.VERSION.SDK_INT >= 26 && focusRequest != null) {
                audioManager.abandonAudioFocusRequest(focusRequest);
            } else {
                audioManager.abandonAudioFocus(focusListener);
            }
        } catch (Exception ignored) {
        }
        holdingFocus = false;
    }

    private void finishUnmute() {
        Log.d("TV_AUTO", "finish unmuted=" + unmutedDone + " full=" + fullscreenDone);
        autoUnmuteRunning = false;
        handler.removeCallbacks(unmuteRunnable);
        disableMouse(false);
        wantMouse = false;
    }

    private boolean labelContains(AccessibilityNodeInfo node, String needle) {
        try {
            CharSequence t = node.getText();
            if (t != null && t.length() <= 80 && t.toString().toLowerCase().contains(needle)) {
                return true;
            }
            CharSequence cd = node.getContentDescription();
            if (cd != null && cd.length() <= 80 && cd.toString().toLowerCase().contains(needle)) {
                return true;
            }
        } catch (Exception ignored) {
        }
        return false;
    }

    private boolean findNodeByText(AccessibilityNodeInfo root, String needle) {
        try {
            if (labelContains(root, needle)) return true;
            for (int i = 0; i < root.getChildCount(); i++) {
                AccessibilityNodeInfo ch = root.getChild(i);
                if (ch != null && findNodeByText(ch, needle)) return true;
            }
        } catch (Exception ignored) {
        }
        return false;
    }

    private boolean clickNodeByText(AccessibilityNodeInfo root, String needle) {
        try {
            if (labelContains(root, needle)) {
                AccessibilityNodeInfo target = root;
                if (!target.isClickable()) {
                    AccessibilityNodeInfo p = root.getParent();
                    for (int d = 0; d < 3 && p != null; d++) {
                        if (p.isClickable()) {
                            target = p;
                            break;
                        }
                        p = p.getParent();
                    }
                }
                if (target.isClickable()
                        && target.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                    return true;
                }
                Rect r = new Rect();
                target.getBoundsInScreen(r);
                if (r.width() > 0 && r.height() > 0) {
                    dispatchTap(r.centerX(), r.centerY());
                    return true;
                }
            }
            for (int i = 0; i < root.getChildCount(); i++) {
                AccessibilityNodeInfo ch = root.getChild(i);
                if (ch != null && clickNodeByText(ch, needle)) return true;
            }
        } catch (Exception ignored) {
        }
        return false;
    }

    private AccessibilityNodeInfo findFullscreenButton(AccessibilityNodeInfo root) {
        AccessibilityNodeInfo byLabel = findFullscreenByLabel(root);
        if (byLabel != null) return byLabel;
        return findBottomRightButton(root);
    }

    private AccessibilityNodeInfo findFullscreenByLabel(AccessibilityNodeInfo root) {
        try {
            CharSequence t = root.getText();
            CharSequence cd = root.getContentDescription();
            boolean small = (t != null && t.length() <= 80) || (cd != null && cd.length() <= 80);
            boolean full = labelContains(root, "полноэкран")
                    || labelContains(root, "полный экран")
                    || labelContains(root, "на весь экран")
                    || labelContains(root, "во весь экран")
                    || labelContains(root, "fullscreen")
                    || labelContains(root, "full screen");
            boolean exit = labelContains(root, "выйти") || labelContains(root, "выход")
                    || labelContains(root, "закрыть") || labelContains(root, "свернуть")
                    || labelContains(root, "уменьшить") || labelContains(root, "exit");
            if (small && full && !exit) return root;
            for (int i = 0; i < root.getChildCount(); i++) {
                AccessibilityNodeInfo ch = root.getChild(i);
                if (ch != null) {
                    AccessibilityNodeInfo res = findFullscreenByLabel(ch);
                    if (res != null) return res;
                }
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    private AccessibilityNodeInfo findBottomRightButton(AccessibilityNodeInfo root) {
        AccessibilityNodeInfo best = null;
        try {
            if (root.isClickable()) {
                Rect r = new Rect();
                root.getBoundsInScreen(r);
                boolean exit = labelContains(root, "выйти") || labelContains(root, "выход")
                        || labelContains(root, "закрыть") || labelContains(root, "свернуть")
                        || labelContains(root, "уменьшить") || labelContains(root, "exit");
                if (!exit && r.width() > 0 && r.height() > 0
                        && r.width() < screenW / 4 && r.height() < screenH / 4
                        && r.top > screenH * 0.75f && r.left > screenW * 0.65f) {
                    best = root;
                }
            }
            for (int i = 0; i < root.getChildCount(); i++) {
                AccessibilityNodeInfo ch = root.getChild(i);
                if (ch != null) {
                    AccessibilityNodeInfo res = findBottomRightButton(ch);
                    if (res != null) {
                        if (best == null) {
                            best = res;
                        } else {
                            Rect ra = new Rect();
                            Rect rb = new Rect();
                            best.getBoundsInScreen(ra);
                            res.getBoundsInScreen(rb);
                            if (rb.centerX() > ra.centerX()) best = res;
                        }
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return best;
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }
}
