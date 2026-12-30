package com.towerbot;

import android.app.Activity;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.graphics.Point;
import android.graphics.drawable.GradientDrawable;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.Image;
import android.media.ImageReader;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.Log;
import android.util.TypedValue;
import android.view.Display;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.nio.ByteBuffer;
import java.util.Locale;

/**
 * Основная служба: захватывает экран (MediaProjection -> ImageReader), каждый кадр
 * прогоняет через Detector + BotEngine и, когда бот решит, отправляет тап через
 * PlayerAccessibilityService (dispatchGesture с точным временем начала).
 */
public class AutoPlayService extends Service {

    public static final String ACTION_START = "com.towerbot.START";
    public static final String ACTION_STOP = "com.towerbot.STOP";
    public static final String EXTRA_RESULT_CODE = "resultCode";
    public static final String EXTRA_DATA = "data";

    private static final String TAG = "TowerBot";
    private static final String CHANNEL_ID = "towerbot";
    private static final int NOTIF_ID = 1001;

    public static volatile boolean running = false;

    private MediaProjection projection;
    private VirtualDisplay virtualDisplay;
    private ImageReader reader;
    private HandlerThread workerThread;
    private Handler worker;
    private final Handler main = new Handler(Looper.getMainLooper());

    private Detector detector;
    private BotEngine bot;
    private final BotEngine.Action action = new BotEngine.Action();

    private int frameW, frameH;
    private volatile String status = "запуск…";
    private volatile long frames, taps, failTaps;
    private volatile int placeCount, lastOffset;
    private volatile float deltaMs;
    private volatile int state;

    private WindowManager wm;
    private View overlay;
    private TextView tvStatus;
    private WindowManager.LayoutParams overlayLp;
    private String lastStatusText = "";

    private long lastSaveMs = 0;

    // ---------------------------------------------------------------- lifecycle

    @Override
    public void onCreate() {
        super.onCreate();
        wm = (WindowManager) getSystemService(WINDOW_SERVICE);
        workerThread = new HandlerThread("towerbot-worker");
        workerThread.start();
        worker = new Handler(workerThread.getLooper());
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null) {
            stopSelf();
            return START_NOT_STICKY;
        }
        if (ACTION_STOP.equals(intent.getAction())) {
            stopSelf();
            return START_NOT_STICKY;
        }
        int resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED);
        Intent data = intent.getParcelableExtra(EXTRA_DATA);
        if (resultCode != Activity.RESULT_OK || data == null) {
            stopSelf();
            return START_NOT_STICKY;
        }
        try {
            startForegroundCompat();
            startProjection(resultCode, data);
            showOverlay();
            running = true;
            status = "работает";
        } catch (Throwable t) {
            Log.e(TAG, "start failed", t);
            status = "ошибка: " + t.getMessage();
            stopSelf();
        }
        return START_NOT_STICKY;
    }

    @Override
    public void onDestroy() {
        running = false;
        try {
            if (bot != null) Prefs.setDeltaMs(this, bot.deltaMs);
        } catch (Throwable ignored) {
        }
        hideOverlay();
        main.removeCallbacksAndMessages(null);
        try {
            if (virtualDisplay != null) virtualDisplay.release();
        } catch (Throwable ignored) {
        }
        try {
            if (reader != null) reader.close();
        } catch (Throwable ignored) {
        }
        try {
            if (projection != null) projection.stop();
        } catch (Throwable ignored) {
        }
        virtualDisplay = null;
        reader = null;
        projection = null;
        if (workerThread != null) workerThread.quitSafely();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    // ---------------------------------------------------------------- foreground

    private void startForegroundCompat() {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationChannel ch = new NotificationChannel(CHANNEL_ID, "Автоплеер «Башня»",
                    NotificationManager.IMPORTANCE_LOW);
            ch.setDescription("Работа автоплеера");
            nm.createNotificationChannel(ch);
        }
        Intent stop = new Intent(this, AutoPlayService.class).setAction(ACTION_STOP);
        PendingIntent pi = PendingIntent.getService(this, 1, stop,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder b;
        if (Build.VERSION.SDK_INT >= 26) {
            b = new Notification.Builder(this, CHANNEL_ID);
        } else {
            b = new Notification.Builder(this);
        }
        b.setSmallIcon(android.R.drawable.ic_media_play)
                .setContentTitle("Автоплеер «Башня» работает")
                .setContentText("Нажмите, чтобы остановить")
                .setOngoing(true)
                .setContentIntent(pi);
        Notification n = b.build();
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
        } else {
            startForeground(NOTIF_ID, n);
        }
    }

    // ---------------------------------------------------------------- projection

    private void startProjection(int resultCode, Intent data) {
        MediaProjectionManager mpm = (MediaProjectionManager) getSystemService(MEDIA_PROJECTION_SERVICE);
        projection = mpm.getMediaProjection(resultCode, data);
        if (projection == null) throw new IllegalStateException("MediaProjection = null");

        Display d = wm.getDefaultDisplay();
        Point p = new Point();
        d.getRealSize(p);
        frameW = p.x;
        frameH = p.y;
        int dpi = getResources().getDisplayMetrics().densityDpi;

        detector = new Detector(frameW, frameH);
        bot = new BotEngine();
        float saved = Prefs.deltaMs(this);
        if (Math.abs(saved) > 400f) saved = 0f;   // «улетевшее» значение сбрасываем
        bot.deltaMs = saved;
        deltaMs = bot.deltaMs;

        reader = ImageReader.newInstance(frameW, frameH, PixelFormat.RGBA_8888, 3);
        reader.setOnImageAvailableListener(onImage, worker);

        projection.registerCallback(new MediaProjection.Callback() {
            @Override
            public void onStop() {
                main.post(new Runnable() {
                    @Override
                    public void run() {
                        stopSelf();
                    }
                });
            }
        }, worker);

        virtualDisplay = projection.createVirtualDisplay("towerbot", frameW, frameH, dpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, reader.getSurface(), null, worker);
        Log.i(TAG, "projection started " + frameW + "x" + frameH);
    }

    private final ImageReader.OnImageAvailableListener onImage = new ImageReader.OnImageAvailableListener() {
        @Override
        public void onImageAvailable(ImageReader r) {
            Image img = null;
            try {
                img = r.acquireLatestImage();
            } catch (Throwable t) {
                return;
            }
            if (img == null) return;
            try {
                Image.Plane plane = img.getPlanes()[0];
                ByteBuffer buf = plane.getBuffer();
                int rowStride = plane.getRowStride();
                int pixelStride = plane.getPixelStride();
                long tsNs = img.getTimestamp();
                long nowMs = SystemClock.uptimeMillis();

                int n = detector.detect(buf, rowStride, pixelStride);
                bot.onFrame(tsNs, nowMs, detector.array(), n, frameW, frameH, action);
                frames++;
                state = bot.state;
                placeCount = bot.placeCount;
                lastOffset = bot.lastOffsetPx;
                deltaMs = bot.deltaMs;

                if (action.tap) {
                    // dispatchGesture вызываем прямо здесь (рабочий поток) — без лишней
                    // пересылки на главный поток, чтобы не добавлять дрожание к моменту тапа.
                    // Время старта жеста абсолютное: внутри tap() оно переводится в задержку.
                    PlayerAccessibilityService acc = PlayerAccessibilityService.get();
                    boolean ok = acc != null && acc.tap(action.tapX, action.tapY, action.tapStartUptime, 40);
                    if (ok) {
                        taps++;
                    } else {
                        failTaps++;
                    }
                }
                long t = SystemClock.uptimeMillis();
                if (t - lastSaveMs > 4000) {
                    lastSaveMs = t;
                    Prefs.setDeltaMs(AutoPlayService.this, bot.deltaMs);
                }
            } catch (Throwable t) {
                // один плохой кадр не должен ронять службу
            } finally {
                try {
                    img.close();
                } catch (Throwable ignored) {
                }
            }
        }
    };

    // ---------------------------------------------------------------- overlay

    private void showOverlay() {
        if (!Settings.canDrawOverlays(this)) return;
        if (!Prefs.overlayVisible(this)) return;
        try {
            LinearLayout box = new LinearLayout(this);
            box.setOrientation(LinearLayout.VERTICAL);
            GradientDrawable bg = new GradientDrawable();
            bg.setColor(0xCC101820);
            bg.setCornerRadius(dp(10));
            bg.setStroke(dp(1), 0x66FFFFFF);
            box.setBackground(bg);
            int pad = dp(8);
            box.setPadding(pad, pad, pad, pad);

            tvStatus = new TextView(this);
            tvStatus.setTextColor(Color.WHITE);
            tvStatus.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
            tvStatus.setTypeface(android.graphics.Typeface.MONOSPACE);
            tvStatus.setText("Автоплеер: запуск…");
            box.addView(tvStatus, new LinearLayout.LayoutParams(dp(190), LinearLayout.LayoutParams.WRAP_CONTENT));

            Button stop = new Button(this);
            stop.setText("СТОП");
            stop.setAllCaps(false);
            stop.setTextColor(Color.WHITE);
            stop.setBackgroundColor(0xFFB3261E);
            stop.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
            stop.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    stopSelf();
                }
            });
            LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(dp(120), dp(36));
            blp.topMargin = dp(4);
            box.addView(stop, blp);

            WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                            | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                    PixelFormat.TRANSLUCENT);
            lp.gravity = Gravity.TOP | Gravity.START;
            lp.x = dp(4);
            lp.y = Math.round(frameH * 0.15f);
            wm.addView(box, lp);
            overlay = box;
            overlayLp = lp;
            main.post(tick);
        } catch (Throwable t) {
            Log.e(TAG, "overlay failed", t);
        }
    }

    private void hideOverlay() {
        main.removeCallbacks(tick);
        if (overlay != null) {
            try {
                wm.removeView(overlay);
            } catch (Throwable ignored) {
            }
            overlay = null;
        }
        tvStatus = null;
    }

    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            if (tvStatus != null) {
                String s = buildStatus();
                if (!s.equals(lastStatusText)) {
                    lastStatusText = s;
                    tvStatus.setText(s);
                    if (overlay != null && overlayLp != null) {
                        try {
                            wm.updateViewLayout(overlay, overlayLp);   // окно перемеряет высоту
                        } catch (Throwable ignored) {
                        }
                    }
                }
            }
            main.postDelayed(this, 200);
        }
    };

    private String buildStatus() {
        StringBuilder sb = new StringBuilder(96);
        sb.append(stateName(state))
                .append(PlayerAccessibilityService.isReady() ? "  дост.OK" : "  дост.НЕТ").append('\n');
        sb.append("ц ").append(bot != null ? Math.round(bot.targetX) : -1)
                .append(" ш ").append(bot != null ? bot.towerW : 0)
                .append(" п ").append(String.format(Locale.US, "%+.1f", deltaMs)).append('\n');
        sb.append("тап ").append(taps).append(" отк ").append(failTaps)
                .append(" бл ").append(placeCount)
                .append(" пр").append(bot != null ? bot.passCount : 0).append('\n');
        String err = PlayerAccessibilityService.lastError;
        if (err == null) err = "";
        if (err.length() > 26) err = err.substring(0, 26);
        sb.append(err.length() > 0 ? ("err " + err) : ("кадр " + frames));
        return sb.toString();
    }

    private static String stateName(int s) {
        switch (s) {
            case BotEngine.S_WAIT_TOWER: return "ждём башню";
            case BotEngine.S_WAIT_BLOCK: return "ждём блок";
            case BotEngine.S_TRACK: return "ведём блок";
            case BotEngine.S_TAP_SENT: return "тап отправлен";
            default: return "?";
        }
    }

    private int dp(int v) {
        return Math.round(getResources().getDisplayMetrics().density * v);
    }
}
