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
 * Курсор для браузера (D-pad) и автопереход в полный экран при открытии канала.
 * На дачном Mi Box (Chrome Beta 110) кнопки плеера не попадают в дерево
 * доступности, поэтому после появления плеера нажимаем кнопку полного экрана
 * по её экранным координатам.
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
    private static boolean autoRequested = false;

    private WindowManager wm;
    private TextView cursor;
    private WindowManager.LayoutParams lp;
    private boolean mouseOn = false;
    private String fgPackage = "";
    private String fgClass = "";
    private int screenW, screenH, size;
    private final Handler handler = new Handler(Looper.getMainLooper());

    private static final long UNMUTE_START_MS = 9000L;
    private static final int MAX_SOUND_ATTEMPTS = 10;
    private static final long AUTO_MAX_MS = 240000L;

    // 0 — ждём плеер, 1 — ждём старт, 2 — включаем звук (он же признак воспроизведения),
    // 3 — ставим на паузу (с проверкой по кнопкам плеера), 4 — проверяем паузу,
    // 5 — включаем полный экран, 6 — проверяем полный экран, 7 — снимаем с паузы,
    // 8 — проверяем, что воспроизведение пошло.
    private int autoStage = 0;
    private boolean autoRunning = false;
    private boolean soundDone = false;
    private int soundAttempts = 0;
    private int showTaps = 0;
    private int pauseTaps = 0;
    private int fsTaps = 0;
    private int resumeTaps = 0;
    private int autoGen = 0;
    private long autoDeadline = 0;
    private long playerSeenAt = 0;
    private long lastSoundAttemptAt = 0;
    private long lastShowTapAt = 0;
    private long stageTime = 0;
    private AudioManager audioManager;
    private boolean playbackArmed = false;
    private boolean playbackActive = false;
    private AudioFocusRequest focusRequest;
    private boolean holdingFocus = false;
    private final AudioManager.OnAudioFocusChangeListener focusListener = change -> {};

    public static void arm() {
        wantMouse = true;
        autoRequested = true;
        if (instance != null) {
            instance.playbackArmed = true;
            instance.playbackActive = false;
            instance.scheduleAuto(1500);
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
        if (autoRequested) scheduleAuto(1500);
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
                if (autoRequested && !autoRunning) {
                    scheduleAuto(1500);
                }
            }
        } else if (pkg.equals(getPackageName()) && cls.contains("Activity")) {
            if (playbackActive) pausePlayback();
            playbackArmed = false;
            stopAuto();
            if (mouseOn) disableMouse(false);
            wantMouse = false;
        } else if (playbackActive && !pkg.isEmpty() && !pkg.equals("com.android.systemui")
                && cls.contains("Activity")) {
            // Ушли на домашний экран или в другое приложение — останавливаем вещание
            pausePlayback();
            playbackActive = false;
            playbackArmed = false;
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

    // ---------- Автопереход в полный экран ----------

    private void scheduleAuto(long delay) {
        if (!wantMouse) return;
        autoGen++;
        autoStage = 0;
        soundDone = false;
        soundAttempts = 0;
        showTaps = 0;
        pauseTaps = 0;
        fsTaps = 0;
        resumeTaps = 0;
        autoRunning = true;
        autoDeadline = SystemClock.uptimeMillis() + AUTO_MAX_MS;
        playerSeenAt = 0;
        lastSoundAttemptAt = 0;
        lastShowTapAt = 0;
        stageTime = 0;
        handler.removeCallbacks(autoRunnable);
        handler.postDelayed(autoRunnable, delay);
    }

    private final Runnable autoRunnable = new Runnable() {
        @Override
        public void run() {
            tryAutoFullscreen();
        }
    };

    private void nextStage(int stage, long delay) {
        autoStage = stage;
        stageTime = SystemClock.uptimeMillis();
        handler.postDelayed(autoRunnable, delay);
    }

    private void tryAutoFullscreen() {
        if (!autoRunning) return;
        if (!isBrowser(fgPackage) || !wantMouse || fgClass.contains("FirstRun")) {
            stopAuto();
            return;
        }
        long now = SystemClock.uptimeMillis();
        if (now > autoDeadline) {
            Log.d("TV_AUTO", "auto deadline, stage=" + autoStage);
            stopAuto();
            return;
        }
        AccessibilityNodeInfo root = getRootInActiveWindow();
        boolean musicActive = audioManager != null && audioManager.isMusicActive();

        if (autoStage == 0) {
            boolean playerVisible = root != null && (findNodeByText(root, "прямой эфир")
                    || hasPlayerControls(root) || findPlayerNode(root) != null);
            if (playerVisible) {
                playerSeenAt = now;
                Log.d("TV_AUTO", "player visible");
                nextStage(1, 400);
            } else {
                handler.postDelayed(autoRunnable, 400);
            }
            return;
        }

        if (autoStage == 1) {
            if (now - playerSeenAt < UNMUTE_START_MS) {
                handler.postDelayed(autoRunnable, 250);
                return;
            }
            nextStage(2, 0);
            return;
        }

        if (autoStage == 2) {
            boolean uiUnmuted = root != null && (findNodeByText(root, "выключить звук")
                    || findNodeByText(root, "отключить звук"));
            if (musicActive || uiUnmuted) {
                soundDone = true;
                Log.d("TV_AUTO", "sound active");
                nextStage(3, 4500);
                return;
            }
            if (soundAttempts < MAX_SOUND_ATTEMPTS && now - lastSoundAttemptAt >= 2500) {
                soundAttempts++;
                lastSoundAttemptAt = now;
                final int gen = autoGen;
                Log.d("TV_AUTO", "unmute attempt " + soundAttempts);
                dispatchTap(screenW * 0.25f, screenH * 0.30f);
                handler.postDelayed(() -> {
                    if (!autoRunning || gen != autoGen) return;
                    AccessibilityNodeInfo r = getRootInActiveWindow();
                    AccessibilityNodeInfo unmute = findNodeByLabel(r, "включить звук");
                    if (unmute != null) {
                        Log.d("TV_AUTO", "unmute by node");
                        tapNode(unmute);
                    } else {
                        dispatchTap(screenW * 0.024f, screenH - 38f);
                    }
                }, 550);
            }
            handler.postDelayed(autoRunnable, 700);
            return;
        }

        if (autoStage == 3) {
            // Показываем панель, если её нет, и жмём «Пауза» по кнопке из дерева
            // доступности. Координаты — только запасной вариант.
            AccessibilityNodeInfo pauseBtn = findPauseButton(root);
            if (pauseBtn != null) {
                pauseTaps++;
                Log.d("TV_AUTO", "pause click " + pauseTaps + " " + boundsStr(pauseBtn));
                tapNode(pauseBtn);
                nextStage(4, 900);
                return;
            }
            if (showTaps >= 8) {
                Log.d("TV_AUTO", "pause fallback coords");
                showTaps = 0;
                dispatchTap(screenW / 2f, screenH / 2f + dp(28));
                nextStage(4, 1000);
                return;
            }
            if (now - lastShowTapAt >= 1100) {
                lastShowTapAt = now;
                showTaps++;
                Log.d("TV_AUTO", "show controls for pause " + showTaps);
                dispatchTap(screenW * 0.25f, screenH * 0.30f);
            }
            handler.postDelayed(autoRunnable, 450);
            return;
        }

        if (autoStage == 4) {
            AccessibilityNodeInfo playBtn = findPlayButton(root);
            if (playBtn != null) {
                Log.d("TV_AUTO", "paused ok " + boundsStr(playBtn));
                nextStage(5, 300);
                return;
            }
            if (findPauseButton(root) != null) {
                if (pauseTaps >= 5) {
                    Log.d("TV_AUTO", "pause failed, abort");
                    stopAuto();
                    return;
                }
                if (now - stageTime < 400) {
                    handler.postDelayed(autoRunnable, 200);
                } else {
                    nextStage(3, 0);
                }
                return;
            }
            if (now - stageTime < 1300) {
                handler.postDelayed(autoRunnable, 250);
                return;
            }
            if (pauseTaps >= 5) {
                Log.d("TV_AUTO", "pause not confirmed, continue");
                nextStage(5, 0);
                return;
            }
            if (now - lastShowTapAt >= 1100) {
                lastShowTapAt = now;
                showTaps++;
                Log.d("TV_AUTO", "show controls for pause " + showTaps);
                dispatchTap(screenW * 0.25f, screenH * 0.30f);
            }
            nextStage(3, 700);
            return;
        }

        if (autoStage == 5) {
            if (findFullscreenExitNode(root) != null) {
                Log.d("TV_AUTO", "already fullscreen");
                nextStage(7, 200);
                return;
            }
            AccessibilityNodeInfo fs = findFullscreenEnterNode(root);
            if (fs != null && (findPlayButton(root) != null || findPauseButton(root) != null)) {
                fsTaps++;
                Log.d("TV_AUTO", "fullscreen click " + fsTaps + " " + boundsStr(fs));
                tapNode(fs);
                nextStage(6, 1600);
                return;
            }
            if (fsTaps >= 5) {
                Log.d("TV_AUTO", "fullscreen failed, resume");
                nextStage(7, 200);
                return;
            }
            if (now - lastShowTapAt >= 1100) {
                lastShowTapAt = now;
                showTaps++;
                Log.d("TV_AUTO", "show controls for fullscreen " + showTaps);
                dispatchTap(screenW * 0.25f, screenH * 0.30f);
            }
            handler.postDelayed(autoRunnable, 450);
            return;
        }

        if (autoStage == 6) {
            if (findFullscreenExitNode(root) != null) {
                Log.d("TV_AUTO", "fullscreen ok");
                nextStage(7, 200);
                return;
            }
            if (now - stageTime < 1500) {
                handler.postDelayed(autoRunnable, 300);
                return;
            }
            if (fsTaps < 5) {
                Log.d("TV_AUTO", "fullscreen retry");
                nextStage(5, 0);
            } else {
                Log.d("TV_AUTO", "fullscreen not confirmed, resume");
                nextStage(7, 0);
            }
            return;
        }

        if (autoStage == 7) {
            AccessibilityNodeInfo playBtn = findPlayButton(root);
            if (playBtn != null) {
                resumeTaps++;
                Log.d("TV_AUTO", "resume click " + resumeTaps + " " + boundsStr(playBtn));
                tapNode(playBtn);
                nextStage(8, 900);
                return;
            }
            if (findPauseButton(root) != null) {
                Log.d("TV_AUTO", "already playing");
                stopAuto();
                return;
            }
            if (resumeTaps >= 4) {
                Log.d("TV_AUTO", "resume fallback tap");
                dispatchTap(screenW / 2f, screenH / 2f);
                nextStage(8, 1000);
                return;
            }
            if (now - lastShowTapAt >= 1100) {
                lastShowTapAt = now;
                Log.d("TV_AUTO", "show controls for resume");
                dispatchTap(screenW / 2f, screenH / 2f);
            }
            handler.postDelayed(autoRunnable, 450);
            return;
        }

        if (autoStage == 8) {
            if (findPauseButton(root) != null) {
                Log.d("TV_AUTO", "resumed ok");
                stopAuto();
                return;
            }
            AccessibilityNodeInfo playBtn = findPlayButton(root);
            if (playBtn != null) {
                if (resumeTaps >= 4) {
                    Log.d("TV_AUTO", "resume failed, tap center");
                    dispatchTap(screenW / 2f, screenH / 2f);
                    stopAuto();
                    return;
                }
                Log.d("TV_AUTO", "still paused, show retry");
                nextStage(7, 0);
                return;
            }
            if (now - stageTime > 9000) {
                Log.d("TV_AUTO", "resume unconfirmed");
                stopAuto();
                return;
            }
            if (now - lastShowTapAt >= 1100) {
                lastShowTapAt = now;
                Log.d("TV_AUTO", "check resume: show controls");
                dispatchTap(screenW / 2f, screenH / 2f);
            }
            handler.postDelayed(autoRunnable, 450);
            return;
        }

        stopAuto();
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

    private void stopAuto() {
        autoRunning = false;
        autoRequested = false;
        autoGen++;
        handler.removeCallbacks(autoRunnable);
        disableMouse(false);
        wantMouse = false;
    }

    private AccessibilityNodeInfo findNodeByLabel(AccessibilityNodeInfo root, String needle) {
        if (root == null) return null;
        try {
            if (labelContains(root, needle)) return root;
            for (int i = 0; i < root.getChildCount(); i++) {
                AccessibilityNodeInfo ch = root.getChild(i);
                if (ch != null) {
                    AccessibilityNodeInfo res = findNodeByLabel(ch, needle);
                    if (res != null) return res;
                }
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    private AccessibilityNodeInfo findFullscreenEnterNode(AccessibilityNodeInfo root) {
        if (root == null) return null;
        try {
            boolean full = labelContains(root, "полноэкр")
                    || labelContains(root, "полный экран")
                    || labelContains(root, "fullscreen")
                    || labelContains(root, "full screen");
            boolean exit = labelContains(root, "выйти") || labelContains(root, "выход")
                    || labelContains(root, "свернуть") || labelContains(root, "уменьшить")
                    || labelContains(root, "exit");
            if (full && !exit) return root;
            for (int i = 0; i < root.getChildCount(); i++) {
                AccessibilityNodeInfo ch = root.getChild(i);
                if (ch != null) {
                    AccessibilityNodeInfo res = findFullscreenEnterNode(ch);
                    if (res != null) return res;
                }
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    private AccessibilityNodeInfo findFullscreenExitNode(AccessibilityNodeInfo root) {
        if (root == null) return null;
        try {
            boolean full = labelContains(root, "полноэкр")
                    || labelContains(root, "fullscreen")
                    || labelContains(root, "full screen");
            boolean exit = labelContains(root, "выйти") || labelContains(root, "выход")
                    || labelContains(root, "свернуть") || labelContains(root, "уменьшить")
                    || labelContains(root, "exit");
            if (full && exit) return root;
            for (int i = 0; i < root.getChildCount(); i++) {
                AccessibilityNodeInfo ch = root.getChild(i);
                if (ch != null) {
                    AccessibilityNodeInfo res = findFullscreenExitNode(ch);
                    if (res != null) return res;
                }
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    private AccessibilityNodeInfo findPauseButton(AccessibilityNodeInfo root) {
        return findExactButton(root, "пауза", "pause");
    }

    private AccessibilityNodeInfo findPlayButton(AccessibilityNodeInfo root) {
        return findExactButton(root, "смотреть", "воспроизвести", "продолжить", "play");
    }

    private AccessibilityNodeInfo findExactButton(AccessibilityNodeInfo root, String... labels) {
        if (root == null) return null;
        try {
            CharSequence t = root.getText();
            CharSequence cd = root.getContentDescription();
            for (String label : labels) {
                if (t != null && t.length() <= 80 && t.toString().trim().equalsIgnoreCase(label)) {
                    return root;
                }
                if (cd != null && cd.length() <= 80 && cd.toString().trim().equalsIgnoreCase(label)) {
                    return root;
                }
            }
            for (int i = 0; i < root.getChildCount(); i++) {
                AccessibilityNodeInfo ch = root.getChild(i);
                if (ch != null) {
                    AccessibilityNodeInfo res = findExactButton(ch, labels);
                    if (res != null) return res;
                }
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    private String boundsStr(AccessibilityNodeInfo node) {
        try {
            Rect r = new Rect();
            node.getBoundsInScreen(r);
            return "[" + r.left + "," + r.top + "," + r.right + "," + r.bottom + "]";
        } catch (Exception e) {
            return "[]";
        }
    }

    private void tapNode(AccessibilityNodeInfo node) {
        try {
            Rect r = new Rect();
            node.getBoundsInScreen(r);
            if (r.width() > 0 && r.height() > 0) {
                float tx = r.centerX();
                float ty = r.centerY();
                if (r.bottom >= screenH - 4) ty = screenH - 36;
                if (r.right >= screenW - 4) tx = screenW - 36;
                dispatchTap(tx, ty);
                return;
            }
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
            if (target.isClickable()) {
                target.performAction(AccessibilityNodeInfo.ACTION_CLICK);
            }
        } catch (Exception ignored) {
        }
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
            CharSequence t = root.getText();
            if (t != null && "плеер".equalsIgnoreCase(t.toString().trim())) {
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

    private static final String[] CONTROL_LABELS = {
            "звук", "прямой эфир", "пауза", "воспроиз", "закрыть плеер"
    };

    private boolean hasPlayerControls(AccessibilityNodeInfo root) {
        return hasAnyLabel(root, CONTROL_LABELS);
    }

    private boolean hasAnyLabel(AccessibilityNodeInfo node, String[] needles) {
        try {
            if (labelContains(node, needles)) return true;
            for (int i = 0; i < node.getChildCount(); i++) {
                AccessibilityNodeInfo ch = node.getChild(i);
                if (ch != null && hasAnyLabel(ch, needles)) return true;
            }
        } catch (Exception ignored) {
        }
        return false;
    }

    private AccessibilityNodeInfo findPlayerNode(AccessibilityNodeInfo node) {
        if (node == null) return null;
        try {
            CharSequence t = node.getText();
            if (t != null && t.length() <= 20 && "плеер".equalsIgnoreCase(t.toString().trim())) {
                return node;
            }
            for (int i = 0; i < node.getChildCount(); i++) {
                AccessibilityNodeInfo res = findPlayerNode(node.getChild(i));
                if (res != null) return res;
            }
        } catch (Exception ignored) {
        }
        return null;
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

    private boolean labelContains(AccessibilityNodeInfo node, String[] needles) {
        for (String n : needles) {
            if (labelContains(node, n)) return true;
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

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }
}
