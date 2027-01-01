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

    private static final long UNMUTE_START_MS = 5000L;
    private static final int MAX_SOUND_ATTEMPTS = 12;
    private static final long AUTO_MAX_MS = 240000L;

    // 0 — ждём плеер, 1 — ждём старт, 2 — включаем звук (он же признак воспроизведения),
    // 3 — ставим на паузу и проверяем по кнопке «Смотреть», 4 — жмём полноэкранную
    // кнопку из дерева доступности, 5 — проверяем полный экран, 6 — возобновляем
    // воспроизведение, 7 — проверяем, что плеер не на паузе.
    private int autoStage = 0;
    private boolean autoRunning = false;
    private boolean soundDone = false;
    private int soundAttempts = 0;
    private int autoGen = 0;
    private long autoDeadline = 0;
    private long armedAt = 0;
    private long playerSeenAt = 0;
    private long lastSoundAttemptAt = 0;
    private long stageTime = 0;
    private int pauseNodeTaps = 0;
    private int pauseVisibleTaps = 0;
    private int pauseMediaTries = 0;
    private int pauseShowTries = 0;
    private int fsTaps = 0;
    private int fsShowTries = 0;
    private int resumeTaps = 0;
    private int resumeMediaTries = 0;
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
        Log.d("TV_AUTO", "win " + pkg + "/" + cls + " play=" + playbackActive + " armed=" + playbackArmed);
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
            // Во время запуска канала окно MainActivity может прислать событие
            // уже после arm(), но до открытия Chrome — такое событие не сбрасывает автозапуск.
            if (playbackActive || !playbackArmed) {
                if (playbackActive) pausePlayback();
                playbackArmed = false;
                stopAuto();
                if (mouseOn) disableMouse(false);
                wantMouse = false;
            }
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
        dispatchGesture(gesture, new AccessibilityService.GestureResultCallback() {
            @Override
            public void onCompleted(GestureDescription g) {
                Log.d("TV_AUTO", "tap ok " + (int) cx + "," + (int) cy);
            }

            @Override
            public void onCancelled(GestureDescription g) {
                Log.d("TV_AUTO", "tap cancelled " + (int) cx + "," + (int) cy);
            }
        }, handler);
    }

    // ---------- Автопереход в полный экран ----------

    private void scheduleAuto(long delay) {
        if (!wantMouse) return;
        autoGen++;
        autoStage = 0;
        soundDone = false;
        soundAttempts = 0;
        pauseNodeTaps = 0;
        pauseVisibleTaps = 0;
        pauseMediaTries = 0;
        pauseShowTries = 0;
        fsTaps = 0;
        fsShowTries = 0;
        resumeTaps = 0;
        resumeMediaTries = 0;
        autoRunning = true;
        armedAt = SystemClock.uptimeMillis();
        autoDeadline = armedAt + AUTO_MAX_MS;
        playerSeenAt = 0;
        lastSoundAttemptAt = 0;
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
        if (!wantMouse) {
            stopAuto();
            return;
        }
        long now = SystemClock.uptimeMillis();
        if (!isBrowser(fgPackage)) {
            // Chrome на Mi Box может открываться дольше, чем идёт первичная задержка:
            // ждём его окно до 30 секунд, а не сбрасываем автозапуск сразу.
            if (now - armedAt > 30000) {
                Log.d("TV_AUTO", "browser did not open, stop");
                stopAuto();
                return;
            }
            handler.postDelayed(autoRunnable, 500);
            return;
        }
        if (fgClass.contains("FirstRun")) {
            stopAuto();
            return;
        }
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
            // Метка кнопки «Выключить звук» бывает в дереве ещё до старта потока,
            // поэтому звук считаем включённым только по реальному аудиопотоку.
            if (musicActive) {
                soundDone = true;
                Log.d("TV_AUTO", "sound active");
                nextStage(3, 3500);
                return;
            }
            if (uiUnmuted) {
                Log.d("TV_AUTO", "ui unmuted, audio not active yet");
            }
            if (soundAttempts < MAX_SOUND_ATTEMPTS && now - lastSoundAttemptAt >= 1800) {
                soundAttempts++;
                lastSoundAttemptAt = now;
                final int gen = autoGen;
                Log.d("TV_AUTO", "unmute attempt " + soundAttempts);
                dispatchTap(screenW * 0.25f, screenH * 0.30f);
                handler.postDelayed(() -> {
                    if (!autoRunning || gen != autoGen) return;
                    // Звук мог включиться сам между тапом и этой проверкой —
                    // тогда повторный тап по кнопке звука снова его выключит.
                    if (audioManager != null && audioManager.isMusicActive()) return;
                    AccessibilityNodeInfo r = getRootInActiveWindow();
                    if (r != null && (findNodeByText(r, "выключить звук")
                            || findNodeByText(r, "отключить звук"))) return;
                    AccessibilityNodeInfo unmute = findNodeByLabel(r, "включить звук");
                    Log.d("TV_AUTO", "unmute node=" + (unmute != null ? boundsStr(unmute) : "none"));
                    if (unmute != null) {
                        Log.d("TV_AUTO", "unmute by node");
                        tapNode(unmute);
                    } else if (soundAttempts % 2 == 1) {
                        // Старая TV-вёрстка: кнопка звука в левом нижнем углу.
                        dispatchTap(screenW * 0.024f, screenH - 38f);
                    } else {
                        // Мобильная вёрстка с нижней панелью: кнопка звука левее центра.
                        dispatchTap(screenW * 0.42f, screenH - 40f);
                    }
                }, 550);
            }
            handler.postDelayed(autoRunnable, 700);
            return;
        }

        if (autoStage == 3) {
            // Сначала проверяем, что плеер действительно на паузе: на паузе
            // в дереве есть кнопка «Смотреть». Пока её нет, шлём медиаклавишу
            // Pause (она не переключает воспроизведение, в отличие от тапа).
            AccessibilityNodeInfo playBtn = findPlayButton(root);
            if (playBtn != null) {
                Log.d("TV_AUTO", "paused ok " + boundsStr(playBtn));
                nextStage(4, 350);
                return;
            }
            AccessibilityNodeInfo pauseBtn = findPauseButton(root);
            Log.d("TV_AUTO", "pause check play=none pause="
                    + (pauseBtn == null ? "none" : boundsStr(pauseBtn)
                    + " vis=" + isControlVisible(pauseBtn)));
            // Сначала пробуем медиаклавишу: она не переключает паузу/плей,
            // когда поток уже реально играет и медиасессия активна.
            if (pauseMediaTries < 2) {
                pauseMediaTries++;
                Log.d("TV_AUTO", "pause media key " + pauseMediaTries);
                sendMediaKey(KeyEvent.KEYCODE_MEDIA_PAUSE);
                handler.postDelayed(autoRunnable, 1600);
                return;
            }
            if (pauseBtn != null && isControlVisible(pauseBtn) && pauseVisibleTaps == 0) {
                pauseVisibleTaps++;
                Log.d("TV_AUTO", "pause click visible " + boundsStr(pauseBtn));
                tapNode(pauseBtn);
                handler.postDelayed(autoRunnable, 1800);
                return;
            }
            if (pauseBtn == null && pauseShowTries < 1) {
                pauseShowTries++;
                Log.d("TV_AUTO", "show controls for pause");
                dispatchTap(screenW * 0.25f, screenH * 0.30f);
                handler.postDelayed(autoRunnable, 1200);
                return;
            }
            if (!musicActive) {
                Log.d("TV_AUTO", "paused assumed by audio");
                nextStage(4, 200);
                return;
            }
            Log.d("TV_AUTO", "pause failed, abort");
            stopAuto();
            return;
        }

        if (autoStage == 4) {
            // Полный экран включаем только на паузе и только по кнопке из
            // дерева доступности; после нажатия проверяем результат.
            if (findFullscreenExitNode(root) != null || isFullscreen(root)) {
                Log.d("TV_AUTO", "already fullscreen");
                nextStage(6, 250);
                return;
            }
            if (findPlayButton(root) == null) {
                Log.d("TV_AUTO", "not paused before fullscreen");
                nextStage(3, 200);
                return;
            }
            AccessibilityNodeInfo fs = findFullscreenEnterNode(root);
            if (fs != null) {
                if (fsTaps >= 5) {
                    Log.d("TV_AUTO", "fullscreen failed, resume");
                    nextStage(6, 200);
                    return;
                }
                fsTaps++;
                Log.d("TV_AUTO", "fullscreen click " + fsTaps + " " + boundsStr(fs)
                        + " vis=" + isControlVisible(fs));
                tapNode(fs);
                nextStage(5, 1500);
                return;
            }
            if (fsShowTries < 2) {
                fsShowTries++;
                Log.d("TV_AUTO", "show controls for fullscreen " + fsShowTries);
                dispatchTap(screenW * 0.25f, screenH * 0.30f);
                handler.postDelayed(autoRunnable, 1000);
                return;
            }
            Log.d("TV_AUTO", "fullscreen button not found");
            nextStage(6, 200);
            return;
        }

        if (autoStage == 5) {
            if (findFullscreenExitNode(root) != null || isFullscreen(root)) {
                Log.d("TV_AUTO", "fullscreen ok");
                nextStage(6, 300);
            } else {
                Log.d("TV_AUTO", "fullscreen not confirmed");
                nextStage(4, 400);
            }
            return;
        }

        if (autoStage == 6) {
            AccessibilityNodeInfo playBtn = findPlayButton(root);
            if (playBtn == null) {
                Log.d("TV_AUTO", "playing, no play button");
                nextStage(7, 2000);
                return;
            }
            if (resumeTaps < 2) {
                resumeTaps++;
                Log.d("TV_AUTO", "resume click " + resumeTaps + " " + boundsStr(playBtn));
                tapNode(playBtn);
                nextStage(7, 2000);
                return;
            }
            if (resumeMediaTries < 1) {
                resumeMediaTries++;
                Log.d("TV_AUTO", "resume media key");
                sendMediaKey(KeyEvent.KEYCODE_MEDIA_PLAY);
                nextStage(7, 2000);
                return;
            }
            Log.d("TV_AUTO", "resume failed, stop");
            stopAuto();
            return;
        }

        if (autoStage == 7) {
            AccessibilityNodeInfo playBtn = findPlayButton(root);
            if (playBtn == null) {
                Log.d("TV_AUTO", "done, playing");
                stopAuto();
                return;
            }
            Log.d("TV_AUTO", "still paused " + boundsStr(playBtn));
            nextStage(6, 200);
            return;
        }

        stopAuto();
    }

    private void sendMediaKey(int keyCode) {
        try {
            if (audioManager == null) {
                audioManager = (AudioManager) getSystemService(AUDIO_SERVICE);
            }
            if (audioManager == null) {
                Log.d("TV_AUTO", "media key: no audio manager");
                return;
            }
            long now = SystemClock.uptimeMillis();
            audioManager.dispatchMediaKeyEvent(new KeyEvent(now, now,
                    KeyEvent.ACTION_DOWN, keyCode, 0));
            audioManager.dispatchMediaKeyEvent(new KeyEvent(now, now,
                    KeyEvent.ACTION_UP, keyCode, 0));
            Log.d("TV_AUTO", "media key sent " + keyCode);
        } catch (Throwable e) {
            Log.d("TV_AUTO", "media key err: " + e);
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

    private boolean isControlVisible(AccessibilityNodeInfo node) {
        if (node == null) return false;
        try {
            Rect r = new Rect();
            node.getBoundsInScreen(r);
            if (r.width() <= 0 || r.height() <= 0) return false;
            // У скрытой панели кнопки сдвинуты вниз на 30 CSS px (60 px на этом
            // экране), поэтому их верх оказывается почти у нижнего края.
            return r.top < screenH - dp(20);
        } catch (Exception e) {
            return false;
        }
    }

    private void tapNode(AccessibilityNodeInfo node) {
        try {
            Rect r = new Rect();
            node.getBoundsInScreen(r);
            boolean vis = isControlVisible(node);
            if (vis && r.width() >= 6 && r.height() >= 6) {
                // Кликаем по центру видимой части кнопки: у кнопки, вылезающей
                // за правый край (мобильная вёрстка при 1024 px), центр сдвинут.
                float tx = r.centerX();
                float ty = r.centerY();
                if (r.right >= screenW - 2) tx = (Math.max(0, r.left) + screenW) / 2f;
                if (r.bottom >= screenH - 2) ty = (Math.max(0, r.top) + screenH) / 2f;
                tx = Math.max(2f, Math.min(screenW - 2f, tx));
                ty = Math.max(2f, Math.min(screenH - 2f, ty));
                Log.d("TV_AUTO", "tap node " + (int) tx + "," + (int) ty
                        + " " + boundsStr(node));
                dispatchTap(tx, ty);
                return;
            }
            boolean clicked = false;
            if (node.isClickable()) {
                clicked = node.performAction(AccessibilityNodeInfo.ACTION_CLICK);
            }
            Log.d("TV_AUTO", "node action " + boundsStr(node) + " vis=" + vis
                    + " clickable=" + node.isClickable() + " ret=" + clicked);
            if (clicked) return;
            if (r.width() > 0 && r.height() > 0) {
                float tx = r.centerX();
                float ty = r.centerY();
                if (r.right >= screenW - 2) tx = (Math.max(0, r.left) + screenW) / 2f;
                if (r.bottom >= screenH - 2) ty = (Math.max(0, r.top) + screenH) / 2f;
                tx = Math.max(2f, Math.min(screenW - 2f, tx));
                ty = Math.max(2f, Math.min(screenH - 2f, ty));
                dispatchTap(tx, ty);
            }
        } catch (Exception e) {
            Log.d("TV_AUTO", "tap node err " + e);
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
