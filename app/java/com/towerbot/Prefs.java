package com.towerbot;

import android.content.Context;
import android.content.SharedPreferences;

/** Сохранение настроек и откалиброванной поправки между запусками. */
public final class Prefs {
    private static final String NAME = "towerbot";

    private Prefs() {
    }

    private static SharedPreferences sp(Context c) {
        return c.getApplicationContext().getSharedPreferences(NAME, Context.MODE_PRIVATE);
    }

    public static float deltaMs(Context c) {
        return sp(c).getFloat("deltaMs", 0f);
    }

    public static void setDeltaMs(Context c, float v) {
        sp(c).edit().putFloat("deltaMs", v).apply();
    }

    public static boolean autoRestart(Context c) {
        return sp(c).getBoolean("autoRestart", true);
    }

    public static void setAutoRestart(Context c, boolean v) {
        sp(c).edit().putBoolean("autoRestart", v).apply();
    }

    public static boolean overlayVisible(Context c) {
        return sp(c).getBoolean("overlayVisible", true);
    }

    public static void setOverlayVisible(Context c, boolean v) {
        sp(c).edit().putBoolean("overlayVisible", v).apply();
    }
}
