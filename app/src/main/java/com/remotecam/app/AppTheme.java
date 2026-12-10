package com.remotecam.app;

import android.app.Activity;
import android.content.Context;
import android.graphics.drawable.ColorDrawable;
import android.os.Build;
import android.util.TypedValue;
import android.view.View;
import android.view.Window;
import android.view.WindowInsetsController;

final class AppTheme {
    private static final String PREFERENCES = "appearance";
    private static final String LIGHT = "light_theme";

    private AppTheme() { }

    static boolean isLight(Context context) {
        return context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE).getBoolean(LIGHT, false);
    }

    static void save(Context context, boolean light) {
        context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE).edit().putBoolean(LIGHT, light).apply();
    }

    static void apply(Activity activity, boolean light) {
        activity.setTheme(light ? R.style.Theme_RemoteCam_Light : R.style.Theme_RemoteCam);
    }

    static void updateWindow(Activity activity, boolean light) {
        Window window = activity.getWindow();
        int background = color(activity, R.attr.appBackground);
        window.setBackgroundDrawable(new ColorDrawable(background));
        if (Build.VERSION.SDK_INT < 35 || activity.getApplicationInfo().targetSdkVersion < 35) {
            window.setStatusBarColor(background);
            window.setNavigationBarColor(background);
        }
        if (Build.VERSION.SDK_INT >= 30) {
            int bars = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                    | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
            window.getInsetsController().setSystemBarsAppearance(light ? bars : 0, bars);
        } else {
            int bars = View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
            View decor = window.getDecorView();
            decor.setSystemUiVisibility((decor.getSystemUiVisibility() & ~bars) | (light ? bars : 0));
        }
    }

    static int color(Context context, int attr) {
        TypedValue value = new TypedValue();
        if (!context.getTheme().resolveAttribute(attr, value, true)) {
            throw new IllegalArgumentException("Missing theme color: " + context.getResources().getResourceName(attr));
        }
        return value.data;
    }
}
