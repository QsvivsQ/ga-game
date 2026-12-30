package com.towerbot;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.content.Intent;
import android.graphics.Path;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.accessibility.AccessibilityEvent;

/**
 * Служба специальных возможностей: только один метод — «тап в точке экрана в заданный момент».
 *
 * Важно: dispatchGesture принимает startTime в шкале uptimeMillis(). Бот планирует тап на
 * абсолютное время T (см. BotEngine), и система вводит касание именно в момент T, а не когда
 * успела обработаться картинка. Это убирает дрожание задержки.
 */
public class PlayerAccessibilityService extends AccessibilityService {

    private static volatile PlayerAccessibilityService instance;
    private final Handler main = new Handler(Looper.getMainLooper());

    public static boolean isReady() {
        return instance != null;
    }

    public static PlayerAccessibilityService get() {
        return instance;
    }

    @Override
    public void onServiceConnected() {
        super.onServiceConnected();
        instance = this;
    }

    @Override
    public boolean onUnbind(Intent intent) {
        instance = null;
        return super.onUnbind(intent);
    }

    @Override
    public void onDestroy() {
        instance = null;
        super.onDestroy();
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        // события не нужны
    }

    @Override
    public void onInterrupt() {
    }

    public static volatile String lastError = "";

    /**
     * Тап в точке (x, y) экрана. Жест начинается в момент startUptime (uptimeMillis);
     * если момент уже прошёл — в ближайшем будущем. Если система отклоняет запланированное
     * время, пробуем другие варианты (через 30 мс и «сразу», startTime=0).
     */
    public boolean tap(float x, float y, long startUptime, long durationMs) {
        if (instance == null) {
            lastError = "нет службы";
            return false;
        }
        long now = SystemClock.uptimeMillis();
        // ВАЖНО: startTime в StrokeDescription — задержка (мс) от момента вызова dispatchGesture,
        // а не абсолютное время. Переводим абсолютный момент T в задержку.
        long delay = startUptime - now;
        if (delay < 0) delay = 0;
        if (delay > 5000) delay = 5000;
        long dur = Math.max(25, Math.min(durationMs, 120));
        if (dispatchTap(x, y, delay, dur)) return true;
        return dispatchTap(x, y, 0, dur);
    }

    private boolean dispatchTap(float x, float y, long delay, long dur) {
        try {
            long start = delay;
            Path p = new Path();
            p.moveTo(x, y);
            GestureDescription.StrokeDescription stroke =
                    new GestureDescription.StrokeDescription(p, start, dur);
            GestureDescription gd = new GestureDescription.Builder().addStroke(stroke).build();
            boolean ok = dispatchGesture(gd, new GestureResultCallback() {
                @Override
                public void onCompleted(GestureDescription gestureDescription) {
                }

                @Override
                public void onCancelled(GestureDescription gestureDescription) {
                }
            }, main);
            if (!ok) lastError = "dispatch=false d=" + start;
            return ok;
        } catch (Throwable t) {
            lastError = t.getClass().getSimpleName() + ":" + t.getMessage();
            return false;
        }
    }
}
