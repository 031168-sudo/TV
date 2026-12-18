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
import android.os.SystemClock;
import android.util.Log;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;
import android.widget.TextView;
import android.widget.Toast;

import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.List;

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
    private static final String DIAG_URL = "https://webhook.site/24cd7120-c47e-451d-a2dd-0b5177c2e0cd";
    private final StringBuilder diagLog = new StringBuilder();
    private boolean diagSent = false;
    private boolean diagDumped = false;
    private long diagStartedAt = 0;
    private int diagSnaps = 0;
    private long lastSnapAt = 0;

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
            } else if (wantMouse && !autoUnmuteRunning
                    && (cls.contains("ChromeTabbedActivity") || cls.contains("ChromeTabbed"))) {
                scheduleUnmute(1800);
            }
        } else if (pkg.equals(getPackageName()) && cls.contains("Activity")) {
            // вернулись в приложение ТВ — курсор и автозапуск больше не нужны
            autoUnmuteRunning = false;
            handler.removeCallbacks(unmuteRunnable);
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

    // ---------- Автовключение звука и полного экрана в плеере ----------

    private static final String[] PLAYER_CONTROL_LABELS = {
            "звук", "прямой эфир", "пауза", "воспроиз", "закрыть плеер",
            "назад на 10", "вперед на 10", "вперёд на 10"
    };

    private static final String[] NOT_FULLSCREEN_LABELS = {
            "звук", "громк", "прямой", "эфир", "настрой", "закры", "пауз",
            "воспроиз", "назад", "вперед", "вперёд", "секунд", "субтитр",
            "качеств", "озвуч", "плеер", "ещё", "еще", "меню", "mute",
            "volume", "pause", "play", "close", "seek", "quality", "audio",
            "captions", "replay", "settings", "exit", "выйти", "выход",
            "свернуть", "уменьшить", "полноэкран", "полный экран",
            "на весь экран", "во весь экран", "fullscreen", "full screen"
    };

    private void scheduleUnmute(long delay) {
        if (!wantMouse) return;
        unmutedDone = false;
        fullscreenDone = false;
        fullscreenAttempts = 0;
        autoUnmuteRunning = true;
        autoDeadline = SystemClock.uptimeMillis() + 36000L;
        unmutedAt = 0;
        lastCenterTap = 0;
        lastActionTime = 0;
        diagLog.setLength(0);
        diagSent = false;
        diagDumped = false;
        diagSnaps = 0;
        lastSnapAt = 0;
        diagStartedAt = SystemClock.uptimeMillis();
        diagLog.append("START ").append(new java.util.Date()).append(" delay=").append(delay)
                .append(" screen=").append(screenW).append("x").append(screenH)
                .append(" density=").append(getResources().getDisplayMetrics().density)
                .append(" sdk=").append(android.os.Build.VERSION.SDK_INT).append("\n");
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

    private void diag(String s) {
        diagLog.append(SystemClock.uptimeMillis() - diagStartedAt).append("ms ").append(s).append("\n");
        Log.d("TV_AUTO", s);
    }

    private void tryAutoUnmute() {
        if (!isBrowser(fgPackage) || !wantMouse || fgClass.contains("FirstRun")) {
            diag("STOP_COND pkg=" + fgPackage + " cls=" + fgClass + " want=" + wantMouse);
            autoUnmuteRunning = false;
            uploadDiag();
            return;
        }
        long now = SystemClock.uptimeMillis();
        if (now > autoDeadline) {
            diag("DEADLINE");
            finishUnmute();
            return;
        }
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (isFullscreen(root)) {
            fullscreenDone = true;
        }
        if (root != null && diagSnaps < 16 && now - lastSnapAt >= 2000) {
            lastSnapAt = now;
            diagSnapshot(root, now);
        }
        if (root != null && !fullscreenDone && now - diagStartedAt > 3000) {
            if (findNodeByText(root, "выйти из полно")
                    || findNodeByText(root, "exit fullscreen")) {
                fullscreenDone = true;
            } else {
                AccessibilityNodeInfo fsLabel = findFullscreenByLabel(root);
                if (fsLabel == null) fsLabel = findFullscreenInOtherWindows();
                if (fsLabel != null && now - lastActionTime >= 1000) {
                    fullscreenAttempts++;
                    lastActionTime = now;
                    logFs("independent-label", fsLabel);
                    tapNode(fsLabel);
                    handler.postDelayed(unmuteRunnable, 1300);
                    return;
                }
                if (fsLabel == null && !diagDumped && now - diagStartedAt > 5000) {
                    diagDumped = true;
                    AccessibilityNodeInfo b = findGenericBottomButton(root);
                    diag("NO_LABEL_FS unmuted=" + unmutedDone + " base="
                            + (b == null ? "null" : labelPreview(b)));
                }
            }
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
                    diag("UNMUTED fsAttempts=" + fullscreenAttempts);
                    // панель сейчас видна — сразу пробуем кнопку полного экрана
                    if (!fullscreenDone) {
                        AccessibilityNodeInfo fs = findFullscreenButton(root);
                        if (fs != null) {
                            fullscreenAttempts++;
                            lastActionTime = now;
                            logFs("unmute-same-root", fs);
                            tapNode(fs);
                            handler.postDelayed(unmuteRunnable, 1300);
                            return;
                        }
                    }
                    handler.postDelayed(unmuteRunnable, 450);
                    return;
                }
            }
        }
        if (unmutedDone && fullscreenDone) {
            finishUnmute();
            return;
        }
        if (unmutedDone && now - unmutedAt > 15000) {
            finishUnmute();
            return;
        }
        if (unmutedDone && fullscreenAttempts >= 6 && now - lastActionTime > 1300) {
            finishUnmute();
            return;
        }
        boolean controlsVisible = root != null && hasPlayerControls(root);
        Log.d("TV_AUTO", "step root=" + (root != null) + " unmuted=" + unmutedDone
                + " full=" + fullscreenDone + " fsTry=" + fullscreenAttempts
                + " controls=" + controlsVisible + " dtCenter=" + (now - lastCenterTap));
        // показываем панель, только если её нет; не тапаем по видимой панели
        if (!controlsVisible && now - lastCenterTap >= 2000) {
            dispatchTap(screenW / 2f, screenH / 2f);
            lastCenterTap = now;
            handler.postDelayed(unmuteRunnable, 550);
            return;
        }
        handler.postDelayed(unmuteRunnable, controlsVisible ? 450 : 300);
    }

    private void diagSnapshot(AccessibilityNodeInfo root, long now) {
        diagSnaps++;
        StringBuilder sb = new StringBuilder();
        sb.append("SNAP#").append(diagSnaps).append(" t=").append(now - diagStartedAt)
                .append(" unmuted=").append(unmutedDone).append(" full=").append(fullscreenDone)
                .append(" webTop=").append(webViewTop(root))
                .append(" controls=").append(hasPlayerControls(root))
                .append(" url=").append(findUrlText(root))
                .append(" title=").append(webViewTitle(root)).append("\n");
        int[] c = new int[]{0, 0};
        boolean playerish = hasPlayerControls(root) || findNodeByText(root, "плеер");
        collectSnapshot(root, 0, sb, c, playerish);
        if (playerish) dumpWindows(sb);
        AccessibilityNodeInfo cand = findFullscreenButton(root);
        if (cand != null) {
            Rect r = new Rect();
            cand.getBoundsInScreen(r);
            sb.append("  FS=").append(labelPreview(cand)).append(" bounds=").append(r).append("\n");
        } else {
            sb.append("  FS=null\n");
        }
        diag(sb.toString());
    }

    private String findUrlText(AccessibilityNodeInfo node) {
        if (node == null) return "";
        try {
            CharSequence cls = node.getClassName();
            CharSequence t = node.getText();
            if (cls != null && cls.toString().contains("EditText") && t != null
                    && t.toString().contains("kinopoisk")) {
                String u = t.toString();
                return u.length() > 90 ? u.substring(0, 90) : u;
            }
            for (int i = 0; i < node.getChildCount(); i++) {
                String r = findUrlText(node.getChild(i));
                if (r != null && !r.isEmpty()) return r;
            }
        } catch (Exception ignored) {
        }
        return "";
    }

    private String webViewTitle(AccessibilityNodeInfo node) {
        if (node == null) return "";
        try {
            CharSequence cls = node.getClassName();
            if (cls != null && cls.toString().contains("WebView")) {
                CharSequence t = node.getText();
                if (t != null) {
                    String s = t.toString();
                    return s.length() > 45 ? s.substring(0, 45) : s;
                }
                return "";
            }
            for (int i = 0; i < node.getChildCount(); i++) {
                String r = webViewTitle(node.getChild(i));
                if (r != null && !r.isEmpty()) return r;
            }
        } catch (Exception ignored) {
        }
        return "";
    }

    private static final String[] SNAP_KEYWORDS = {
            "звук", "плеер", "полноэкран", "полный экран", "на весь экран",
            "развернуть", "пауза", "воспроиз", "прямой эфир", "закрыть",
            "настрой", "выйти", "эфир"
    };

    private void collectSnapshot(AccessibilityNodeInfo node, int depth, StringBuilder sb, int[] c, boolean playerish) {
        if (node == null || depth > 25) return;
        try {
            CharSequence t = node.getText();
            CharSequence cd = node.getContentDescription();
            String ts = t == null ? "" : t.toString();
            String ds = cd == null ? "" : cd.toString();
            String low = (ts + " " + ds).toLowerCase();
            boolean kw = false;
            for (String k : SNAP_KEYWORDS) {
                if (low.contains(k)) {
                    kw = true;
                    break;
                }
            }
            Rect r = new Rect();
            node.getBoundsInScreen(r);
            if (kw && !low.trim().isEmpty() && c[0] < 16) {
                c[0]++;
                String tt = ts.length() > 110 ? ts.substring(0, 110) + "..." : ts;
                String dd = ds.length() > 60 ? ds.substring(0, 60) : ds;
                String cls = String.valueOf(node.getClassName());
                int dot = cls.lastIndexOf('.');
                if (dot > 0) cls = cls.substring(dot + 1);
                sb.append("  L ").append(cls).append(" t=").append(tt)
                        .append(" d=").append(dd).append(" @").append(r)
                        .append(" c=").append(node.isClickable() ? 1 : 0).append("\n");
            }
            if (playerish && node.isClickable() && c[1] < 8 && r.width() > 0 && r.height() > 0
                    && r.width() < screenW * 0.35f && r.height() < screenH * 0.35f
                    && r.top > screenH * 0.55f) {
                c[1]++;
                String tt = ts.length() > 45 ? ts.substring(0, 45) : ts;
                String dd = ds.length() > 45 ? ds.substring(0, 45) : ds;
                sb.append("  B t=").append(tt).append(" d=").append(dd)
                        .append(" @").append(r).append("\n");
            }
            for (int i = 0; i < node.getChildCount(); i++) {
                AccessibilityNodeInfo ch = node.getChild(i);
                if (ch != null) collectSnapshot(ch, depth + 1, sb, c, playerish);
            }
        } catch (Exception ignored) {
        }
    }

    private void dumpWindows(StringBuilder sb) {
        try {
            List<AccessibilityWindowInfo> wins = getWindows();
            sb.append("  WINS=").append(wins.size()).append("\n");
            for (AccessibilityWindowInfo w : wins) {
                Rect wr = new Rect();
                w.getBoundsInScreen(wr);
                sb.append("  WIN id=").append(w.getId()).append(" type=").append(w.getType())
                        .append(" layer=").append(w.getLayer())
                        .append(" active=").append(w.isActive())
                        .append(" focused=").append(w.isFocused())
                        .append(" bounds=").append(wr)
                        .append(" title=").append(w.getTitle()).append("\n");
                if (w.isActive()) continue;
                AccessibilityNodeInfo wrn = null;
                try {
                    wrn = w.getRoot();
                } catch (Exception ignored) {
                }
                if (wrn == null) {
                    sb.append("    root=null\n");
                    continue;
                }
                sb.append("    rootPkg=").append(wrn.getPackageName())
                        .append(" cls=").append(wrn.getClassName()).append("\n");
                collectWindow(wrn, 0, sb, new int[]{0});
            }
        } catch (Exception e) {
            sb.append("  WINS_ERR=").append(e).append("\n");
        }
    }

    private void collectWindow(AccessibilityNodeInfo node, int depth, StringBuilder sb, int[] count) {
        if (node == null || depth > 20 || count[0] > 25) return;
        try {
            CharSequence t = node.getText();
            CharSequence cd = node.getContentDescription();
            String ts = t == null ? "" : t.toString();
            String ds = cd == null ? "" : cd.toString();
            Rect r = new Rect();
            node.getBoundsInScreen(r);
            boolean smallClick = node.isClickable() && r.width() > 0 && r.height() > 0
                    && r.width() < screenW * 0.5f && r.height() < screenH * 0.5f;
            if ((!ts.trim().isEmpty() || !ds.trim().isEmpty() || smallClick) && count[0] < 25) {
                count[0]++;
                String cls = String.valueOf(node.getClassName());
                int dot = cls.lastIndexOf('.');
                if (dot > 0) cls = cls.substring(dot + 1);
                String tt = ts.length() > 45 ? ts.substring(0, 45) + "..." : ts;
                String dd = ds.length() > 45 ? ds.substring(0, 45) + "..." : ds;
                sb.append("    N ").append(cls).append(" c=").append(node.isClickable() ? 1 : 0)
                        .append(" t=").append(tt).append(" d=").append(dd)
                        .append(" @").append(r).append("\n");
            }
            for (int i = 0; i < node.getChildCount(); i++) {
                AccessibilityNodeInfo ch = node.getChild(i);
                if (ch != null) collectWindow(ch, depth + 1, sb, count);
            }
        } catch (Exception ignored) {
        }
    }

    private AccessibilityNodeInfo findFullscreenInOtherWindows() {
        try {
            for (AccessibilityWindowInfo w : getWindows()) {
                if (w.isActive()) continue;
                AccessibilityNodeInfo wrn = null;
                try {
                    wrn = w.getRoot();
                } catch (Exception ignored) {
                }
                if (wrn == null) continue;
                AccessibilityNodeInfo f = findFullscreenByLabel(wrn);
                if (f != null) return f;
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    private String labelPreview(AccessibilityNodeInfo n) {
        try {
            return "t=" + n.getText() + " cd=" + n.getContentDescription() + " click=" + n.isClickable();
        } catch (Exception e) {
            return "?";
        }
    }

    private void logFs(String stage, AccessibilityNodeInfo fs) {
        try {
            Rect r = new Rect();
            fs.getBoundsInScreen(r);
            diag(stage + " FS text=" + fs.getText() + " cd=" + fs.getContentDescription()
                    + " bounds=" + r + " clickable=" + fs.isClickable()
                    + " class=" + fs.getClassName());
        } catch (Exception ignored) {
        }
    }

    private int webViewTop(AccessibilityNodeInfo root) {
        if (root == null) return -1;
        try {
            CharSequence cls = root.getClassName();
            if (cls != null && cls.toString().contains("WebView")) {
                Rect r = new Rect();
                root.getBoundsInScreen(r);
                return r.top;
            }
            for (int i = 0; i < root.getChildCount(); i++) {
                AccessibilityNodeInfo ch = root.getChild(i);
                if (ch != null) {
                    int t = webViewTop(ch);
                    if (t >= 0) return t;
                }
            }
        } catch (Exception ignored) {
        }
        return -1;
    }

    private void dumpTree(AccessibilityNodeInfo node, int depth, int[] count) {
        if (node == null || count[0] > 120) return;
        try {
            CharSequence t = node.getText();
            CharSequence cd = node.getContentDescription();
            CharSequence cls = node.getClassName();
            boolean hasLabel = (t != null && t.length() > 0) || (cd != null && cd.length() > 0);
            if ((hasLabel || node.isClickable()) && count[0] < 120) {
                count[0]++;
                Rect r = new Rect();
                node.getBoundsInScreen(r);
                String txt = t == null ? "" : t.toString();
                if (txt.length() > 60) txt = txt.substring(0, 60) + "...";
                String desc = cd == null ? "" : cd.toString();
                if (desc.length() > 60) desc = desc.substring(0, 60) + "...";
                String clsName = cls == null ? "" : cls.toString();
                if (clsName.contains(".")) clsName = clsName.substring(clsName.lastIndexOf('.') + 1);
                diagLog.append("  TREE d=").append(depth).append(" ").append(clsName)
                        .append(" click=").append(node.isClickable())
                        .append(" bounds=").append(r)
                        .append(" text=").append(txt)
                        .append(" desc=").append(desc).append("\n");
            }
            for (int i = 0; i < node.getChildCount(); i++) {
                AccessibilityNodeInfo ch = node.getChild(i);
                if (ch != null) dumpTree(ch, depth + 1, count);
            }
        } catch (Exception ignored) {
        }
    }

    private void uploadDiag() {
        if (diagSent) return;
        diagSent = true;
        final String data = diagLog.toString();
        new Thread(new Runnable() {
            @Override
            public void run() {
                HttpURLConnection c = null;
                try {
                    c = (HttpURLConnection) new URL(DIAG_URL).openConnection();
                    c.setConnectTimeout(10000);
                    c.setReadTimeout(10000);
                    c.setRequestMethod("POST");
                    c.setDoOutput(true);
                    c.setRequestProperty("Content-Type", "text/plain; charset=utf-8");
                    byte[] out = data.getBytes(StandardCharsets.UTF_8);
                    c.setFixedLengthStreamingMode(out.length);
                    c.connect();
                    try (OutputStream os = c.getOutputStream()) {
                        os.write(out);
                    }
                    Log.d("TV_AUTO", "diag upload code=" + c.getResponseCode());
                } catch (Exception e) {
                    Log.d("TV_AUTO", "diag upload err=" + e);
                } finally {
                    if (c != null) c.disconnect();
                }
            }
        }, "tv-diag").start();
    }

    private boolean hasPlayerControls(AccessibilityNodeInfo root) {
        return hasAnyLabel(root, PLAYER_CONTROL_LABELS);
    }

    private boolean hasAnyLabel(AccessibilityNodeInfo node, String[] needles) {
        try {
            for (String needle : needles) {
                if (labelContains(node, needle)) return true;
            }
            for (int i = 0; i < node.getChildCount(); i++) {
                AccessibilityNodeInfo ch = node.getChild(i);
                if (ch != null && hasAnyLabel(ch, needles)) return true;
            }
        } catch (Exception ignored) {
        }
        return false;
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
                if (r.bottom >= screenH - 4) ty = screenH - 36;
                if (r.right >= screenW - 4) tx = screenW - 36;
                diag("TAP bounds=" + r + " tap=" + tx + "," + ty);
                dispatchTap(tx, ty);
            } else if (target.isClickable()
                    && target.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                diag("TAP action click");
            } else {
                diag("TAP fallback coords");
                dispatchTap(screenW - 42, screenH - 36);
            }
        } catch (Exception ignored) {
        }
    }

    private void finishUnmute() {
        AccessibilityNodeInfo root = getRootInActiveWindow();
        diag("FINISH unmuted=" + unmutedDone + " full=" + fullscreenDone
                + " fsTry=" + fullscreenAttempts + " webTop=" + webViewTop(root)
                + " pkg=" + fgPackage + " cls=" + fgClass);
        boolean failedFullscreen = unmutedDone && !fullscreenDone;
        autoUnmuteRunning = false;
        handler.removeCallbacks(unmuteRunnable);
        Toast.makeText(this, failedFullscreen
                ? "Диагностика отправлена (полный экран не включился)"
                : "Диагностика отправлена", Toast.LENGTH_LONG).show();
        uploadDiag();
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
        return findGenericBottomButton(root);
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

    private boolean hasExcludedLabel(AccessibilityNodeInfo node) {
        try {
            CharSequence t = node.getText();
            if (t != null && t.length() <= 80) {
                String s = t.toString().toLowerCase();
                for (String bad : NOT_FULLSCREEN_LABELS) {
                    if (s.contains(bad)) return true;
                }
            }
            CharSequence cd = node.getContentDescription();
            if (cd != null && cd.length() <= 80) {
                String s = cd.toString().toLowerCase();
                for (String bad : NOT_FULLSCREEN_LABELS) {
                    if (s.contains(bad)) return true;
                }
            }
        } catch (Exception ignored) {
        }
        return false;
    }

    private AccessibilityNodeInfo findGenericBottomButton(AccessibilityNodeInfo root) {
        AccessibilityNodeInfo best = null;
        try {
            if (root.isClickable()) {
                Rect r = new Rect();
                root.getBoundsInScreen(r);
                boolean small = r.width() > 0 && r.height() > 0
                        && r.width() < screenW * 0.25f && r.height() < screenH * 0.25f;
                boolean bottomSide = r.top > screenH * 0.7f
                        && (r.centerX() < screenW * 0.25f || r.centerX() > screenW * 0.75f);
                if (small && bottomSide && !hasExcludedLabel(root)) {
                    best = root;
                }
            }
            for (int i = 0; i < root.getChildCount(); i++) {
                AccessibilityNodeInfo ch = root.getChild(i);
                if (ch != null) {
                    AccessibilityNodeInfo res = findGenericBottomButton(ch);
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
