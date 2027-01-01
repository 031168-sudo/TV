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
    private int pauseVisibleTaps = 0;
    private int pauseActionTries = 0;
    private int pauseShowTries = 0;
    private int centerTaps = 0;
    private long stage2StartAt = 0;
    private long musicActiveAt = 0;
    private long lastControlsTapAt = 0;
    private int unmuteTaps = 0;
    private int unmuteWait = 0;
    private int fsTaps = 0;
    private int fsWait = 0;
    private int resumeTaps = 0;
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
        pauseVisibleTaps = 0;
        pauseActionTries = 0;
        pauseShowTries = 0;
        centerTaps = 0;
        stage2StartAt = 0;
        musicActiveAt = 0;
        lastControlsTapAt = 0;
        unmuteTaps = 0;
        unmuteWait = 0;
        fsTaps = 0;
        fsWait = 0;
        resumeTaps = 0;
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
            // Ждём, пока плеер появится в дереве доступности: у Кинопоиска
            // плеер — отдельный HTML-диалог, который может стать видимым
            // для специальных возможностей через несколько секунд после
            // старта потока. Само по себе наличие кнопки «Выключить звук»
            // ещё не значит, что звук играет, поэтому сначала ищем кнопки.
            if (stage2StartAt == 0) stage2StartAt = now;
            PlayerUi ui = scanUi(root);
            if (ui.any()) {
                Log.d("TV_AUTO", "player ui " + ui.describe());
                nextStage(3, 300);
                return;
            }
            if (musicActive && musicActiveAt == 0) musicActiveAt = now;
            boolean needShow = (musicActiveAt > 0 && now - musicActiveAt >= 1200)
                    || now - stage2StartAt >= 12000;
            if (needShow && now - lastControlsTapAt >= 8000 && centerTaps < 6) {
                centerTaps++;
                lastControlsTapAt = now;
                Log.d("TV_AUTO", "show player controls tap " + centerTaps
                        + " music=" + musicActive);
                dispatchTap(screenW / 2f, screenH / 2f);
                handler.postDelayed(autoRunnable, 900);
                return;
            }
            if (now - stage2StartAt > 40000) {
                Log.d("TV_AUTO", "player ui not found");
                logTreeState("no player ui", root);
                stopAuto();
                return;
            }
            handler.postDelayed(autoRunnable, 700);
            return;
        }

        if (autoStage == 3) {
            // Пауза: на паузе в дереве есть кнопка «Смотреть», при игре —
            // «Пауза». В мобильной вёрстке тап по центру видео переключает
            // паузу, в TV-вёрстке — показывает панель; поэтому после тапа
            // всегда перечитываем дерево, а не шлём тапы наугад.
            PlayerUi ui = scanUi(root);
            if (ui.play != null) {
                Log.d("TV_AUTO", "paused ok " + nodeStr(ui.play));
                nextStage(4, 400);
                return;
            }
            if (ui.pause != null) {
                if (isControlVisible(ui.pause)) {
                    if (pauseVisibleTaps < 2) {
                        pauseVisibleTaps++;
                        Log.d("TV_AUTO", "pause click " + nodeStr(ui.pause));
                        tapNode(ui.pause);
                        handler.postDelayed(autoRunnable, 1800);
                        return;
                    }
                } else if (pauseShowTries < 2) {
                    pauseShowTries++;
                    Log.d("TV_AUTO", "show controls for pause " + pauseShowTries);
                    dispatchTap(screenW / 2f, screenH / 2f);
                    handler.postDelayed(autoRunnable, 1800);
                    return;
                } else if (pauseActionTries < 1) {
                    pauseActionTries++;
                    Log.d("TV_AUTO", "pause hidden action " + nodeStr(ui.pause));
                    tapNode(ui.pause);
                    handler.postDelayed(autoRunnable, 1800);
                    return;
                }
            }
            if (!ui.any()) {
                if (now - stageTime > 8000 && now - stageTime < 8500) {
                    logTreeState("stage3 no ui", root);
                }
                if (now - stageTime > 20000) {
                    Log.d("TV_AUTO", "pause failed, abort");
                    logTreeState("stage3 timeout", root);
                    stopAuto();
                    return;
                }
                handler.postDelayed(autoRunnable, 700);
                return;
            }
            if (now - stageTime > 8000) {
                Log.d("TV_AUTO", "pause waiting, " + ui.describe());
            }
            if (now - stageTime > 25000) {
                Log.d("TV_AUTO", "pause failed, abort");
                logTreeState("stage3 timeout", root);
                stopAuto();
                return;
            }
            handler.postDelayed(autoRunnable, 700);
            return;
        }

        if (autoStage == 4) {
            // Полный экран включаем только на паузе и только по кнопке из
            // дерева доступности; после нажатия проверяем результат.
            PlayerUi ui = scanUi(root);
            if (ui.play == null) {
                Log.d("TV_AUTO", "not paused before fullscreen " + ui.describe());
                nextStage(3, 250);
                return;
            }
            if (ui.unmute != null) {
                // Кнопка «Включить звук» есть в дереве — звук выключен.
                if (!isControlVisible(ui.unmute) && unmuteWait < 5) {
                    unmuteWait++;
                    handler.postDelayed(autoRunnable, 700);
                    return;
                }
                if (unmuteTaps < 2) {
                    unmuteTaps++;
                    Log.d("TV_AUTO", "unmute click " + unmuteTaps + " " + nodeStr(ui.unmute));
                    tapNode(ui.unmute);
                    handler.postDelayed(autoRunnable, 2500);
                    return;
                }
                Log.d("TV_AUTO", "unmute failed, continue");
            } else if (ui.mute != null) {
                Log.d("TV_AUTO", "sound unmuted " + nodeStr(ui.mute));
            }
            if (ui.fsOut != null || isFullscreen(root)) {
                Log.d("TV_AUTO", "already fullscreen");
                nextStage(6, 400);
                return;
            }
            if (ui.fsIn == null) {
                if (now - stageTime < 9000) {
                    handler.postDelayed(autoRunnable, 700);
                    return;
                }
                Log.d("TV_AUTO", "fullscreen button not found");
                logTreeState("stage4 no fs", root);
                nextStage(6, 300);
                return;
            }
            if (!isControlVisible(ui.fsIn)) {
                // Панель на паузе остаётся открытой; даём дереву обновиться.
                if (fsWait < 5) {
                    fsWait++;
                    handler.postDelayed(autoRunnable, 700);
                    return;
                }
            }
            if (fsTaps >= 4) {
                Log.d("TV_AUTO", "fullscreen failed, resume");
                nextStage(6, 300);
                return;
            }
            fsTaps++;
            Log.d("TV_AUTO", "fullscreen click " + fsTaps + " " + nodeStr(ui.fsIn));
            tapNode(ui.fsIn);
            nextStage(5, 1800);
            return;
        }

        if (autoStage == 5) {
            PlayerUi ui = scanUi(root);
            if (ui.fsOut != null || isFullscreen(root)) {
                Log.d("TV_AUTO", "fullscreen ok");
                nextStage(6, 500);
                return;
            }
            if (now - stageTime > 3500) {
                Log.d("TV_AUTO", "fullscreen not confirmed " + ui.describe());
                nextStage(4, 500);
                return;
            }
            handler.postDelayed(autoRunnable, 600);
            return;
        }

        if (autoStage == 6) {
            PlayerUi ui = scanUi(root);
            if (ui.play == null) {
                if (ui.pause != null) {
                    Log.d("TV_AUTO", "playing ok");
                    nextStage(7, 500);
                    return;
                }
                if (now - stageTime < 3500) {
                    handler.postDelayed(autoRunnable, 600);
                    return;
                }
                Log.d("TV_AUTO", "no play button, assume playing");
                nextStage(7, 1000);
                return;
            }
            if (resumeTaps >= 3) {
                Log.d("TV_AUTO", "resume failed, stop");
                logTreeState("resume fail", root);
                stopAuto();
                return;
            }
            resumeTaps++;
            Log.d("TV_AUTO", "resume click " + resumeTaps + " " + nodeStr(ui.play));
            tapNode(ui.play);
            nextStage(7, 1800);
            return;
        }

        if (autoStage == 7) {
            PlayerUi ui = scanUi(root);
            if (ui.play != null) {
                Log.d("TV_AUTO", "still paused " + nodeStr(ui.play));
                nextStage(6, 500);
                return;
            }
            if (ui.pause != null) {
                Log.d("TV_AUTO", "done, playing music=" + musicActive);
                stopAuto();
                return;
            }
            if (now - stageTime > 3500) {
                Log.d("TV_AUTO", "done, playing (no buttons) music=" + musicActive);
                stopAuto();
                return;
            }
            handler.postDelayed(autoRunnable, 700);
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

    private class PlayerUi {
        AccessibilityNodeInfo play, pause, unmute, mute, fsIn, fsOut;
        int seen = 0;

        boolean any() {
            return play != null || pause != null || unmute != null
                    || mute != null || fsIn != null || fsOut != null;
        }

        String describe() {
            return "play=" + nodeStr(play) + " pause=" + nodeStr(pause)
                    + " unmute=" + nodeStr(unmute) + " mute=" + nodeStr(mute)
                    + " fsIn=" + nodeStr(fsIn) + " fsOut=" + nodeStr(fsOut)
                    + " seen=" + seen;
        }
    }

    private PlayerUi scanUi(AccessibilityNodeInfo root) {
        PlayerUi ui = new PlayerUi();
        scanNode(root, ui, 0);
        return ui;
    }

    private void scanNode(AccessibilityNodeInfo node, PlayerUi ui, int depth) {
        if (node == null || depth > 80 || ui.seen > 6000) return;
        ui.seen++;
        try {
            String label = labelOf(node);
            if (label != null) {
                if (ui.play == null && (label.equals("смотреть") || label.equals("воспроизвести")
                        || label.equals("продолжить") || label.equals("play"))) {
                    ui.play = node;
                } else if (ui.pause == null && (label.equals("пауза") || label.equals("pause"))) {
                    ui.pause = node;
                } else if (ui.unmute == null && label.equals("включить звук")) {
                    ui.unmute = node;
                } else if (ui.mute == null && (label.equals("выключить звук")
                        || label.equals("отключить звук"))) {
                    ui.mute = node;
                }
                boolean full = label.contains("полноэкр")
                        || label.contains("fullscreen") || label.contains("full screen");
                if (full) {
                    boolean exit = label.contains("выйти") || label.contains("выход")
                            || label.contains("свернуть") || label.contains("уменьшить")
                            || label.contains("exit");
                    if (exit) {
                        if (ui.fsOut == null) ui.fsOut = node;
                    } else if (ui.fsIn == null) {
                        ui.fsIn = node;
                    }
                }
            }
            int n = node.getChildCount();
            for (int i = 0; i < n; i++) {
                AccessibilityNodeInfo ch = null;
                try {
                    ch = node.getChild(i);
                } catch (Exception ignored) {
                }
                if (ch != null) scanNode(ch, ui, depth + 1);
            }
        } catch (Exception ignored) {
        }
    }

    private String labelOf(AccessibilityNodeInfo node) {
        try {
            CharSequence t = node.getText();
            if (t != null) {
                String s = t.toString().trim();
                if (!s.isEmpty()) return s.length() <= 80 ? s.toLowerCase() : null;
            }
            CharSequence cd = node.getContentDescription();
            if (cd != null) {
                String s = cd.toString().trim();
                if (!s.isEmpty()) return s.length() <= 80 ? s.toLowerCase() : null;
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    private String nodeStr(AccessibilityNodeInfo node) {
        if (node == null) return "none";
        return boundsStr(node) + (isControlVisible(node) ? "v" : "h");
    }

    private void logTreeState(String tag, AccessibilityNodeInfo root) {
        if (root == null) {
            Log.d("TV_AUTO", tag + ": root=null");
            return;
        }
        try {
            CharSequence cls = root.getClassName();
            Log.d("TV_AUTO", tag + ": root=" + cls + boundsStr(root)
                    + " " + scanUi(root).describe());
        } catch (Exception e) {
            Log.d("TV_AUTO", tag + ": err " + e);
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
