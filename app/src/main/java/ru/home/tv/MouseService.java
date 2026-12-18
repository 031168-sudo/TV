package ru.home.tv;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.graphics.Color;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.widget.TextView;
import android.widget.Toast;

/**
 * Курсор для браузера, управляемый пультом (D-pad).
 * Включается автоматически на первом запуске Chrome и при открытии канала из ТВ;
 * переключается кнопкой Меню; Назад выключает курсор.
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
    private int unmuteAttempts = 0;
    private int fullscreenAttempts = 0;
    private boolean unmutedDone = false;
    private boolean fullscreenDone = false;
    private boolean autoUnmuteRunning = false;

    public static void arm() {
        wantMouse = true;
        if (instance != null) {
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
            } else if (wantMouse) {
                if (cls.contains("ChromeTabbedActivity") || cls.contains("ChromeTabbed")) {
                    scheduleUnmute(1800);
                }
            }
        } else if (pkg.equals(getPackageName()) && cls.contains("Activity")) {
            // вернулись в приложение ТВ — курсор больше не нужен
            if (mouseOn) disableMouse(false);
            wantMouse = false;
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

    // ---------- Автовключение звука в плеере Кинопоиска ----------

    private void scheduleUnmute(long delay) {
        if (!wantMouse) return;
        unmuteAttempts = 0;
        fullscreenAttempts = 0;
        unmutedDone = false;
        fullscreenDone = false;
        autoUnmuteRunning = true;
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
        if (handlePlayerControls()) return;
        if (unmutedDone) {
            fullscreenAttempts++;
            if (fullscreenAttempts > 12) {
                finishUnmute();
                return;
            }
        } else {
            unmuteAttempts++;
            if (unmuteAttempts > 35) {
                finishUnmute();
                return;
            }
        }
        // показываем элементы управления плеером тапом по центру видео
        dispatchTap(screenW / 2f, screenH / 2f);
        handler.postDelayed(() -> {
            if (!autoUnmuteRunning) return;
            if (!isBrowser(fgPackage) || !wantMouse || fgClass.contains("FirstRun")) {
                autoUnmuteRunning = false;
                return;
            }
            if (handlePlayerControls()) return;
            handler.postDelayed(unmuteRunnable, 1800);
        }, 900);
    }

    private boolean handlePlayerControls() {
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root == null) return false;
        if (!unmutedDone) {
            if (clickNodeByText(root, "включить звук")) {
                unmutedDone = true;
            } else if (findNodeByText(root, "выключить звук")
                    || findNodeByText(root, "отключить звук")) {
                unmutedDone = true;
            }
        }
        if (!fullscreenDone) {
            if (findNodeByText(root, "выйти из полно")
                    || findNodeByText(root, "exit fullscreen")) {
                fullscreenDone = true;
            } else {
                AccessibilityNodeInfo fs = findFullscreenButton(root);
                if (fs != null) {
                    AccessibilityNodeInfo target = fs;
                    AccessibilityNodeInfo p = fs.getParent();
                    for (int d = 0; d < 3 && p != null; d++) {
                        if (p.isClickable()) {
                            target = p;
                            break;
                        }
                        p = p.getParent();
                    }
                    Rect r = new Rect();
                    target.getBoundsInScreen(r);
                    if (r.width() > 0 && r.height() > 0) {
                        dispatchTap(r.centerX(), r.centerY());
                        fullscreenDone = true;
                    } else if (target.isClickable()
                            && target.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                        fullscreenDone = true;
                    }
                }
            }
        }
        if (unmutedDone && fullscreenDone) {
            finishUnmute();
            return true;
        }
        return false;
    }

    private AccessibilityNodeInfo findFullscreenButton(AccessibilityNodeInfo root) {
        try {
            CharSequence t = root.getText();
            CharSequence cd = root.getContentDescription();
            boolean tSmall = t != null && t.length() <= 80;
            boolean cdSmall = cd != null && cd.length() <= 80;
            if ((tSmall || cdSmall) && (labelContains(root, "полноэкран")
                    || labelContains(root, "на весь экран") || labelContains(root, "fullscreen"))) {
                if (!labelContains(root, "выйти") && !labelContains(root, "выход")
                        && !labelContains(root, "закрыть") && !labelContains(root, "свернуть")
                        && !labelContains(root, "exit")) {
                    return root;
                }
            }
            for (int i = 0; i < root.getChildCount(); i++) {
                AccessibilityNodeInfo ch = root.getChild(i);
                if (ch != null) {
                    AccessibilityNodeInfo res = findFullscreenButton(ch);
                    if (res != null) return res;
                }
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    private void finishUnmute() {
        autoUnmuteRunning = false;
        handler.removeCallbacks(unmuteRunnable);
        // видео играет со звуком — курсор больше не нужен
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
                AccessibilityNodeInfo p = root.getParent();
                for (int d = 0; d < 3 && p != null; d++) {
                    if (p.isClickable()) {
                        target = p;
                        break;
                    }
                    p = p.getParent();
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

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }
}
