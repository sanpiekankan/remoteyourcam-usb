package com.remotecam.app;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Typeface;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;

/** Brand splash: LSMORE · let's see more, then hands over to the shooting workspace. */
public final class SplashActivity extends Activity {
    private static final long SPLASH_DELAY_MS = 1200L;

    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable proceed = this::openWorkspace;
    private boolean started;

    @Override protected void onCreate(Bundle state) {
        boolean light = AppTheme.isLight(this);
        AppTheme.apply(this, light);
        super.onCreate(state);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setGravity(Gravity.CENTER);
        root.setBackgroundColor(AppTheme.color(this, R.attr.appBackground));
        root.setPadding(dp(24), dp(24), dp(24), dp(24));

        TextView brand = new TextView(this);
        brand.setText("LSMORE");
        brand.setTextColor(AppTheme.color(this, R.attr.appText));
        brand.setTextSize(40);
        brand.setTypeface(Typeface.DEFAULT_BOLD);
        brand.setLetterSpacing(0.32f);
        brand.setIncludeFontPadding(false);
        root.addView(brand);

        View divider = new View(this);
        divider.setBackgroundColor(AppTheme.color(this, R.attr.appAccent));
        LinearLayout.LayoutParams dividerParams = new LinearLayout.LayoutParams(dp(56), Math.max(2, dp(2)));
        dividerParams.topMargin = dp(14);
        root.addView(divider, dividerParams);

        TextView tagline = new TextView(this);
        tagline.setText("let's see more");
        tagline.setTextColor(AppTheme.color(this, R.attr.appMuted));
        tagline.setTextSize(13);
        tagline.setLetterSpacing(0.18f);
        LinearLayout.LayoutParams taglineParams = new LinearLayout.LayoutParams(-2, -2);
        taglineParams.topMargin = dp(14);
        root.addView(tagline, taglineParams);

        root.setOnClickListener(v -> openWorkspace());
        setContentView(root);
        AppTheme.updateWindow(this, light);

        root.setAlpha(0f);
        root.animate().alpha(1f).setDuration(360).setStartDelay(60).start();
        main.postDelayed(proceed, SPLASH_DELAY_MS);
    }

    @Override protected void onDestroy() {
        main.removeCallbacks(proceed);
        super.onDestroy();
    }

    private void openWorkspace() {
        if (started) return;
        started = true;
        main.removeCallbacks(proceed);
        startActivity(new Intent(this, MainActivity.class));
        overridePendingTransition(android.R.anim.fade_in, android.R.anim.fade_out);
        finish();
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}
